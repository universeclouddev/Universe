package gg.scala.universe.hz

import com.google.inject.Inject
import com.hazelcast.config.Config as HazelcastConfig
import com.hazelcast.core.Hazelcast
import com.hazelcast.core.HazelcastInstance
import gg.scala.universe.config.UniverseMainConfiguration
import gg.scala.universe.console.LogLevel
import gg.scala.universe.console.log
import org.slf4j.LoggerFactory

class HazelcastService {
    private val logger = LoggerFactory.getLogger(HazelcastService::class.java)

    @Inject lateinit var configuration: UniverseMainConfiguration

    lateinit var hzInstance: HazelcastInstance

    fun start() {
        // Loopback binds do not need task authentication; anything else fails closed
        // unless a shared secret is configured or the operator explicitly opts out.
        val loopbackBind = configuration.bindAddress == "localhost" ||
            configuration.bindAddress == "::1" ||
            configuration.bindAddress.startsWith("127.")

        if (!loopbackBind && configuration.clusterSecret.isBlank()) {
            if (!configuration.allowInsecureCluster) {
                throw IllegalStateException(
                    "Refusing to start Hazelcast: bindAddress '${configuration.bindAddress}' is not loopback " +
                        "and clusterSecret is empty. Set clusterSecret to the same shared secret on every node, " +
                        "or set allowInsecureCluster=true to accept unauthenticated cluster tasks."
                )
            }

            log(
                "clusterSecret is not set and allowInsecureCluster=true. Any host that can reach port " +
                    "${configuration.port} can join the cluster and submit tasks. Set clusterSecret on every node.",
                LogLevel.WARNING
            )
        }

        // Force Hazelcast to use SLF4J so it respects our Logback level controls

        val hzConfig = HazelcastConfig()
        hzConfig.clusterName = configuration.clusterName
        hzConfig.jetConfig.isEnabled = true

        // Reject known Java deserialization gadget classes. Hazelcast's default
        // blacklist stays enabled (no whitelist, no defaultsDisabled).
        val serializationConfig = hzConfig.serializationConfig
        serializationConfig.setAllowUnsafe(false)
        serializationConfig.javaSerializationFilterConfig.blacklist.apply {
            addPackages(
                "org.apache.commons.collections.functors",
                "org.apache.commons.collections4.functors"
            )
            addClasses(
                "com.sun.org.apache.xalan.internal.xsltc.trax.TemplatesImpl",
                "javax.management.BadAttributeValueExpException",
                "java.rmi.server.UnicastRemoteObject"
            )
        }

        // set hazelcast logging to slf4j to respect our logback configuration
        System.setProperty("hazelcast.logging.type", "slf4j")
        hzConfig.setProperty("hazelcast.logging.type", "slf4j")

        // disable auto shutdown hook - we'll manage shutdown ourselves to ensure proper cleanup
        hzConfig.setProperty("hazelcast.shutdownhook.enabled", "false")

        // Network
        val network = hzConfig.networkConfig
        network.port = configuration.port
        network.isPortAutoIncrement = false // do not auto increment - we want to fail if the port is already in use (indicates a config issue)

        // publicAddress is what other cluster members use to reach this node.
        // In Docker + Tailscale setups, set this to the Tailscale IP so nodes
        // can find each other over the mesh network.
        val pubAddress = "${configuration.publicAddress}:${configuration.port}"
        network.publicAddress = pubAddress

        // bindAddress controls which local interface Hazelcast binds to.
        // "0.0.0.0" means all interfaces (required in Docker so port forwarding works).
        // Any other value restricts binding to that specific interface.
        if (configuration.bindAddress == "0.0.0.0") {
            network.interfaces.isEnabled = false
            log("Hazelcast binding to all interfaces (0.0.0.0), advertising $pubAddress")
        } else {
            network.interfaces.isEnabled = true
            network.interfaces.addInterface(configuration.bindAddress)
            log("Hazelcast binding to ${configuration.bindAddress}, advertising $pubAddress")
        }

        if (configuration.clusterName == "universe-cluster" && !loopbackBind) {
            log(
                "Cluster name is the default 'universe-cluster' and Hazelcast is not bound to loopback. " +
                    "Anyone who can reach port ${configuration.port} can join the cluster and run tasks. " +
                    "Firewall the port and change clusterName.",
                LogLevel.WARNING
            )
        }

        // Discovery
        val join = network.join
        join.autoDetectionConfig.isEnabled = false
        join.multicastConfig.isEnabled = false

        val tcpIpConfig = join.tcpIpConfig
        tcpIpConfig.isEnabled = true

        if (configuration.isMasterNode) {
            tcpIpConfig.addMember(configuration.publicAddress)

            log("Starting Universe in MASTER mode on port ${network.port}")
        } else {
            val masterAddress = "${configuration.masterAddress}:${configuration.masterPort}"
            tcpIpConfig.addMember(masterAddress)

            log("Starting Universe in WRAPPER mode, connecting to Master at $masterAddress")
        }

        // Set node ID as a member attribute so it can be read by other members
        hzConfig.memberAttributeConfig.setAttribute("nodeId", configuration.nodeId)
        hzConfig.memberAttributeConfig.setAttribute("maxRamMB", configuration.maxRamMB.toString())
        hzConfig.memberAttributeConfig.setAttribute("maxCpu", configuration.maxCpu.toString())

        this.hzInstance = Hazelcast.newHazelcastInstance(hzConfig)
    }
}