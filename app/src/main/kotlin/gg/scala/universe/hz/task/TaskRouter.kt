package gg.scala.universe.hz.task

import com.google.inject.Inject
import com.google.inject.Singleton
import com.hazelcast.core.HazelcastInstance
import gg.scala.universe.console.LogLevel
import gg.scala.universe.console.log
import gg.scala.universe.hz.ClusterStateService
import gg.scala.universe.runtime.PortAllocator
import gg.scala.universe.runtime.RuntimeRegistry
import gg.scala.universe.schema.InstanceInfo
import gg.scala.universe.schema.InstanceState
import gg.scala.universe.task.DeployInstanceTask
import gg.scala.universe.task.ExecuteCommandTask
import gg.scala.universe.task.ShutdownNodeTask
import gg.scala.universe.task.StopInstanceTask
import gg.scala.universe.task.TemplateSyncTask
import gg.scala.universe.task.UniverseTask
import gg.scala.universe.template.TemplateManager
import gg.scala.universe.template.TemplateSyncService
import gg.scala.universe.template.TemplateVariableRegistry
import gg.scala.universe.util.json.Serializers
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Comparator

@Singleton
class TaskRouter @Inject constructor(
    private val runtimeRegistry: RuntimeRegistry,
    private val clusterStateService: ClusterStateService,
    private val portAllocator: PortAllocator,
    private val templateManager: TemplateManager,
    private val variableRegistry: TemplateVariableRegistry,
    private val hazelcastInstance: HazelcastInstance,
    private val templateSyncService: TemplateSyncService
) {
    fun route(task: UniverseTask) {
        when (task) {
            is DeployInstanceTask -> handleDeploy(task)
            is StopInstanceTask -> handleStop(task)
            is ExecuteCommandTask -> handleExecute(task)
            is ShutdownNodeTask -> handleShutdown(task)
            is TemplateSyncTask -> templateSyncService.receiveSync(task)
        }
    }

    private fun handleDeploy(task: DeployInstanceTask) {
        log("Routing deploy task for instance ${task.instanceId}")

        val configuration = clusterStateService.getConfiguration(task.configurationName)
            ?: return failDeploy(task.instanceId, "Configuration ${task.configurationName} not found for instance ${task.instanceId}")

        val runtimeProvider = runtimeRegistry.get(configuration.runtime)
            ?: return failDeploy(task.instanceId, "Runtime '${configuration.runtime}' not registered for instance ${task.instanceId}")

        val allocatedPort = portAllocator.allocate(configuration.availablePorts)
            ?: return failDeploy(task.instanceId, "No available ports for instance ${task.instanceId} in range ${configuration.availablePorts.min}-${configuration.availablePorts.max}")

        val workingDir = try {
            if (configuration.static) {
                TemplateManager.resolveInside(Paths.get("./static"), configuration.name)
            } else {
                Paths.get("./running/${task.instanceId}").toAbsolutePath().normalize()
            }
        } catch (e: IllegalArgumentException) {
            return failDeploy(
                task.instanceId,
                "Invalid working directory for instance ${task.instanceId}: ${e.message}",
                allocatedPort = allocatedPort
            )
        }

        val (envVars, resolvedHostAddress) = try {
            workingDir.toFile().mkdirs()

            if (!configuration.static) {
                templateManager.installTemplates(
                    configuration = configuration,
                    instanceId = task.instanceId,
                    allocatedPort = allocatedPort,
                    targetDir = workingDir
                )
            }

            // Build variable map for env var replacement
            val variables = variableRegistry.collectVariables(configuration, task.instanceId, allocatedPort)
            val resolvedEnvVars = configuration.environmentVariables.mapValues { (_, value) ->
                var replaced = value
                variables.forEach { (placeholder, replacement) ->
                    replaced = replaced.replace(placeholder, replacement)
                }
                replaced
            }

            // Resolve template variables in hostAddress BEFORE passing to runtime provider.
            // Docker/K8s runtimes need the actual IP for port binding, not raw placeholders.
            val resolvedAddress = run {
                var addr = configuration.hostAddress
                variables.forEach { (placeholder, replacement) ->
                    addr = addr.replace(placeholder, replacement)
                }
                addr
            }
            resolvedEnvVars to resolvedAddress
        } catch (e: Exception) {
            val cause = e.cause ?: e
            return failDeploy(
                task.instanceId,
                "Failed to prepare instance ${task.instanceId}: ${cause.javaClass.simpleName}: ${cause.message ?: "no details"}",
                configuration.static,
                workingDir,
                allocatedPort
            )
        }
        val resolvedConfiguration = configuration.copy(hostAddress = resolvedHostAddress)

        val processHandle = try {
            runtimeProvider.start(
                instanceId = task.instanceId,
                workingDir = workingDir,
                port = allocatedPort,
                command = configuration.command,
                ramMB = configuration.ramMB,
                cpu = configuration.cpu,
                configuration = resolvedConfiguration,
                environmentVariables = envVars,
            )
        } catch (e: Exception) {
            val cause = e.cause ?: e
            val reason = "${cause.javaClass.simpleName}: ${cause.message ?: "no details"}"
            return failDeploy(
                task.instanceId,
                "Failed to start instance ${task.instanceId}: $reason",
                configuration.static,
                workingDir,
                allocatedPort
            )
        }

        // Runtime may override the resolved host address (e.g. K8s pod IP).
        val finalHostAddress = runtimeProvider.getHostAddress(task.instanceId)
            .ifBlank { resolvedHostAddress }

        // Update instance info in Hazelcast
        val existing = clusterStateService.getInstance(task.instanceId)
        val nodeId = existing?.wrapperNodeId ?: hazelcastInstance.cluster.localMember.uuid.toString()

        // One final record for both the cluster map and the recovery state file
        val online = (existing ?: InstanceInfo(
            id = task.instanceId,
            configurationName = configuration.name,
            wrapperNodeId = nodeId,
            hostAddress = finalHostAddress,
            allocatedPort = allocatedPort,
            state = InstanceState.ONLINE,
            lastHeartbeat = System.currentTimeMillis(),
            processPid = processHandle.pid(),
            allocatedRamMB = configuration.ramMB,
            allocatedCpu = configuration.cpu,
            runtime = configuration.runtime
        )).copy(
            state = InstanceState.ONLINE,
            allocatedPort = allocatedPort,
            processPid = processHandle.pid(),
            hostAddress = finalHostAddress,
            runtime = configuration.runtime
        )

        if (existing != null) {
            clusterStateService.putInstance(online)
        }

        // Track node resources
        clusterStateService.addNodeResources(nodeId, configuration.ramMB, configuration.cpu)

        // Write state file for recovery after node restart
        writeStateFile(workingDir, online)

        log("Instance ${task.instanceId} deployed with PID ${processHandle.pid()}", LogLevel.SUCCESS)
    }

    /**
     * Logs [message] and rolls back a failed deploy: marks a still-CREATING record OFFLINE,
     * releases the port and deletes the working directory (never for static instances).
     */
    private fun failDeploy(
        instanceId: String,
        message: String,
        static: Boolean = false,
        workingDir: Path? = null,
        allocatedPort: Int? = null
    ) {
        log(message, LogLevel.ERROR)

        // Never touch a record that is not CREATING: it may belong to a running instance with the same id
        val current = clusterStateService.getInstance(instanceId)
        if (current != null && current.state == InstanceState.CREATING) {
            clusterStateService.putInstance(
                current.copy(state = InstanceState.OFFLINE, lastHeartbeat = System.currentTimeMillis())
            )
        }

        if (!static && workingDir != null) {
            try {
                if (Files.exists(workingDir)) {
                    Files.walk(workingDir)
                        .sorted(Comparator.reverseOrder())
                        .forEach { Files.deleteIfExists(it) }
                    log("Cleaned up working directory for instance $instanceId")
                }
            } catch (cleanupEx: Exception) {
                log("Failed to clean up working directory for instance $instanceId: ${cleanupEx.message}", LogLevel.WARNING)
            }
        }

        if (allocatedPort != null) {
            portAllocator.release(allocatedPort)
        }
    }

    private fun handleStop(task: StopInstanceTask) {
        log("Routing stop task for instance ${task.instanceId}")

        val instance = clusterStateService.getInstance(task.instanceId)
            ?: return log("Instance ${task.instanceId} not found", LogLevel.WARNING)

        // Use the runtime that was stored at instance creation time, not the current config,
        // so config reloads/changes don't break stopping existing instances.
        val runtimeKey = instance.runtime

        val runtimeProvider = runtimeRegistry.get(runtimeKey)
            ?: return log("No runtime provider '$runtimeKey' available to stop instance ${task.instanceId}", LogLevel.ERROR)

        val configuration = clusterStateService.getConfiguration(instance.configurationName)

        // Try graceful shutdown first (e.g., send "stop" to a Minecraft server)
        try {
            if (runtimeProvider.isRunning(task.instanceId)) {
                runtimeProvider.executeCommand(task.instanceId, "stop")
                log("Sent graceful stop command to instance ${task.instanceId}, waiting up to 30s...")
                val deadline = System.currentTimeMillis() + 30_000L
                while (runtimeProvider.isRunning(task.instanceId) && System.currentTimeMillis() < deadline) {
                    Thread.sleep(500)
                }
            }
        } catch (e: Exception) {
            log("Graceful stop failed for instance ${task.instanceId}: ${e.message}, forcing...", LogLevel.WARNING)
        }

        // A failing stop must not skip the port/resource release below
        try {
            runtimeProvider.stop(task.instanceId)
        } catch (e: Exception) {
            log("Failed to stop instance ${task.instanceId}: ${e.message}", LogLevel.ERROR)
        }
        portAllocator.release(instance.allocatedPort)

        // Clean up working directory (skip for static instances)
        if (configuration?.static != true) {
            val workingDir = Paths.get("./running/${task.instanceId}").toAbsolutePath().normalize()
            deleteStateFile(workingDir)
            try {
                if (Files.exists(workingDir)) {
                    Files.walk(workingDir)
                        .sorted(Comparator.reverseOrder())
                        .forEach { Files.deleteIfExists(it) }
                    log("Cleaned up working directory for instance ${task.instanceId}")
                }
            } catch (cleanupEx: Exception) {
                log("Failed to clean up working directory for instance ${task.instanceId}: ${cleanupEx.message}", LogLevel.WARNING)
            }
        }

        // Release node resources
        clusterStateService.removeNodeResources(instance.wrapperNodeId, instance.allocatedRamMB, instance.allocatedCpu)

        clusterStateService.updateInstanceState(task.instanceId, InstanceState.STOPPED)
        log("Instance ${task.instanceId} stopped")
    }

    private fun handleExecute(task: ExecuteCommandTask) {
        log("Routing execute command for instance ${task.instanceId}: ${task.command}")

        val instance = clusterStateService.getInstance(task.instanceId)
            ?: return log("Instance ${task.instanceId} not found", LogLevel.WARNING)

        // Use the runtime stored on the instance, not the (mutable) current configuration.
        val runtimeProvider = runtimeRegistry.get(instance.runtime)
            ?: return log("No runtime provider '${instance.runtime}' available to execute command on instance ${task.instanceId}", LogLevel.ERROR)

        runtimeProvider.executeCommand(task.instanceId, task.command)
    }

    private fun handleShutdown(task: ShutdownNodeTask) {
        log("Routing shutdown task — stopping all local instances and exiting")

        // Stop all instances assigned to this node
        val localInstances = clusterStateService.getAllInstances()
            .filter { it.wrapperNodeId == hazelcastInstance.cluster.localMember.uuid.toString() }
            .filter { it.state == InstanceState.ONLINE || it.state == InstanceState.CREATING }

        localInstances.forEach { instance ->
            try {
                runtimeRegistry.get(instance.runtime)?.stop(instance.id)
                portAllocator.release(instance.allocatedPort)
                clusterStateService.updateInstanceState(instance.id, InstanceState.STOPPED)
                log("Stopped instance ${instance.id} during shutdown")
            } catch (e: Exception) {
                log("Failed to stop instance ${instance.id} during shutdown: ${e.message}", LogLevel.WARNING)
            }
        }

        // Give Hazelcast a moment to propagate state changes
        Thread.sleep(500)

        log("Node shutdown complete, exiting JVM")
        Runtime.getRuntime().exit(0)
    }

    private fun writeStateFile(workingDir: Path, instance: InstanceInfo) {
        try {
            val stateFile = workingDir.resolve(".universe-state.json")
            val json = Serializers.GSON.toJson(instance)
            Files.writeString(stateFile, json)
        } catch (e: Exception) {
            log("Failed to write state file for instance ${instance.id}: ${e.message}", LogLevel.WARNING)
        }
    }

    private fun deleteStateFile(workingDir: Path) {
        try {
            val stateFile = workingDir.resolve(".universe-state.json")
            Files.deleteIfExists(stateFile)
        } catch (_: Exception) {
            // ignored
        }
    }
}
