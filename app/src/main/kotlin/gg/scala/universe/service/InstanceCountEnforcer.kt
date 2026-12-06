package gg.scala.universe.service

import com.google.inject.Inject
import com.google.inject.Singleton
import gg.scala.universe.console.LogLevel
import gg.scala.universe.console.log
import gg.scala.universe.config.UniverseMainConfiguration
import gg.scala.universe.hz.ClusterStateService
import gg.scala.universe.schema.InstanceState
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Automatically enforces [Configuration.minimumServiceCount] by spawning
 * new instances when the running count drops below the configured minimum.
 *
 * Runs on the master node every 5 seconds. Uses a single-threaded executor
 * to avoid race conditions. Static configurations are ignored.
 */
@Singleton
class InstanceCountEnforcer @Inject constructor(
    private val clusterStateService: ClusterStateService,
    private val instanceCreationService: InstanceCreationService,
    private val configuration: UniverseMainConfiguration
) {
    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "universe-instance-enforcer").apply { isDaemon = true }
    }

    @Volatile
    private var shuttingDown = false

    private companion object {
        // STOPPED/OFFLINE records older than this are removed from the cluster map
        const val DEAD_RECORD_RETENTION_MS = 10 * 60 * 1000L
        // A configuration with more than this many recent failures is not respawned for a while
        const val MAX_RECENT_FAILURES = 3
        const val FAILURE_WINDOW_MS = 60_000L
    }

    fun start() {
        if (!configuration.isMasterNode) {
            log("InstanceCountEnforcer disabled on non-master node", LogLevel.INFO)
            return
        }

        executor.scheduleAtFixedRate(
            ::enforce,
            15,   // initial delay
            5,   // period
            TimeUnit.SECONDS
        )
        log("InstanceCountEnforcer started (interval=5s)", LogLevel.INFO)
    }

    fun stop() {
        shuttingDown = true
        executor.shutdown()
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow()
            }
        } catch (_: InterruptedException) {
            executor.shutdownNow()
        }
    }

    private fun enforce() {
        if (shuttingDown) return
        try {
            val configs = clusterStateService.configurations.values
            val now = System.currentTimeMillis()
            val allInstances = clusterStateService.getAllInstances().toList()

            // Prune dead records so the instance map does not grow forever
            allInstances
                .filter { it.state == InstanceState.STOPPED || it.state == InstanceState.OFFLINE }
                .filter { now - it.lastHeartbeat > DEAD_RECORD_RETENTION_MS }
                .forEach { clusterStateService.removeInstance(it.id) }

            for (config in configs) {
                if (config.minimumServiceCount <= 0) continue

                // Backoff: do not respawn a configuration that keeps failing or crashing
                val recentFailures = allInstances.count {
                    it.configurationName == config.name &&
                    it.state == InstanceState.OFFLINE &&
                    now - it.lastHeartbeat <= FAILURE_WINDOW_MS
                }
                if (recentFailures > MAX_RECENT_FAILURES) continue

                val activeCount = allInstances.count {
                    it.configurationName == config.name &&
                    (it.state == InstanceState.ONLINE || it.state == InstanceState.CREATING)
                }

                val deficit = if (config.static) min(config.minimumServiceCount - activeCount, 1) else config.minimumServiceCount - activeCount
                if (deficit <= 0) continue

                log(
                    "Config '${config.name}' has $activeCount active instance(s), " +
                    "minimum=${config.minimumServiceCount}. Spawning $deficit...",
                    LogLevel.WARNING
                )

                repeat(deficit) { i ->
                    val instanceInfo = instanceCreationService.createInstance(config)
                    if (instanceInfo == null) {
                        log(
                            "Failed to spawn instance #$i for config '${config.name}': no node has enough resources.",
                            LogLevel.WARNING
                        )
                        return@repeat
                    }
                    log(
                        "Auto-spawned instance ${instanceInfo.id} for config '${config.name}' on node ${instanceInfo.wrapperNodeId}",
                        LogLevel.SUCCESS
                    )
                }
            }
        } catch (e: Exception) {
            log("InstanceCountEnforcer encountered an error: ${e.message}", LogLevel.ERROR)
        }
    }
}
