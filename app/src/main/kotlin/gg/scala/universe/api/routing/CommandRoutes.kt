package gg.scala.universe.api.routing

import gg.scala.universe.command.CommandProvider
import gg.scala.universe.command.CommandSource
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.auth.authenticate
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeoutOrNull

fun Application.configureCommandRoutes(commandProvider: CommandProvider) {
    routing {
        authenticate("protected") {
            route("/api/commands/execute") {
                post {
                    val request = call.receive<ExecuteCommandRequest>()
                    val command = request.command

                    val output = java.util.Collections.synchronizedList(mutableListOf<String>())
                    val capturingSource = CapturingCommandSource(output)

                    val future = commandProvider.execute(capturingSource, command)
                    val completed = try {
                        withTimeoutOrNull(30_000L) {
                            future.await()
                            true
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val cause = e.cause ?: e
                        return@post call.respond(
                            HttpStatusCode.BadRequest,
                            mapOf("error" to (cause.message ?: cause.javaClass.simpleName))
                        )
                    }

                    if (completed == null) {
                        return@post call.respond(
                            HttpStatusCode.GatewayTimeout,
                            mapOf("error" to "Command did not finish within 30 seconds")
                        )
                    }

                    call.respond(HttpStatusCode.OK, mapOf(
                        "command" to command,
                        "output" to output.toList()
                    ))
                }
            }
        }
    }
}

data class ExecuteCommandRequest(val command: String)

private class CapturingCommandSource(private val output: MutableList<String>) : CommandSource {
    override fun sendMessage(message: String) {
        output.add(message)
    }

    override fun sendMessage(vararg messages: String) {
        messages.forEach { output.add(it) }
    }

    override fun sendMessage(messages: MutableCollection<String>) {
        output.addAll(messages)
    }

    override fun checkPermission(permission: String): Boolean = true
}
