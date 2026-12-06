package gg.scala.universe.minecraft.velocity

import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.server.ServerInfo
import org.slf4j.Logger
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

class ServerRegistry(
    private val proxy: ProxyServer,
    private val logger: Logger
) {
    // Only servers registered by this plugin may be unregistered, never the static ones.
    private val registeredNames = ConcurrentHashMap.newKeySet<String>()

    /**
     * Registers a server with Velocity. If a server with the same name
     * already exists, it is unregistered first to allow address updates.
     */
    fun register(name: String, address: String, port: Int) {
        val existing = proxy.getServer(name)
        if (existing.isPresent) {
            if (name !in registeredNames) {
                logger.warn("Not registering Universe server '$name': a server with that name is defined in the proxy config")
                return
            }
            val oldInfo = existing.get().serverInfo
            if (oldInfo.address == InetSocketAddress.createUnresolved(address, port)) {
                return // Already registered with same address
            }
            proxy.unregisterServer(oldInfo)
            logger.info("Updated Universe server: $name -> $address:$port")
        } else {
            logger.info("Registered Universe server: $name -> $address:$port")
        }

        val info = ServerInfo(name, InetSocketAddress.createUnresolved(address, port))
        proxy.registerServer(info)
        registeredNames.add(name)
    }

    /**
     * Unregisters a server from Velocity.
     */
    fun unregister(name: String) {
        if (!registeredNames.remove(name)) return
        val existing = proxy.getServer(name)
        if (existing.isPresent) {
            proxy.unregisterServer(existing.get().serverInfo)
            logger.info("Unregistered Universe server: $name")
        }
    }

    /**
     * Returns the names of all currently registered Universe servers.
     */
    fun getRegisteredNames(): List<String> {
        return registeredNames.toList()
    }
}
