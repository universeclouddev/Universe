package gg.scala.universe.minecraft.bungee

import net.md_5.bungee.api.ProxyServer
import net.md_5.bungee.api.config.ServerInfo
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

class BungeeServerRegistry(private val logger: Logger) {

    private val proxy = ProxyServer.getInstance()

    // Only servers registered by this plugin may be replaced or unregistered, never the static ones.
    private val registeredNames = ConcurrentHashMap.newKeySet<String>()

    fun register(name: String, address: String, port: Int) {
        val existing = proxy.servers[name]
        if (existing != null) {
            if (name !in registeredNames) {
                logger.warning("Not registering Universe server '$name': a server with that name is defined in the proxy config")
                return
            }
            if (existing.address.address.hostAddress != address || existing.address.port != port) {
                logger.info("Updating Universe server $name: ${existing.address} -> $address:$port")
                proxy.servers.remove(name)
            } else {
                return // Already registered with correct address
            }
        }

        val socketAddress = InetSocketAddress(address, port)
        val serverInfo = proxy.constructServerInfo(name, socketAddress, "Universe instance", false)
        proxy.servers[name] = serverInfo
        registeredNames.add(name)
        logger.info("Registered Universe server: $name at $address:$port")
    }

    fun unregister(name: String) {
        if (!registeredNames.remove(name)) return
        val removed = proxy.servers.remove(name)
        if (removed != null) {
            logger.info("Unregistered Universe server: $name")
        }
    }

    fun getRegisteredServers(): Map<String, ServerInfo> {
        return proxy.servers.filterKeys { it in registeredNames }
    }
}
