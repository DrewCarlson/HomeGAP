package homegap.trust

import homegap.api.ActionResponse
import homegap.api.ApiJson
import homegap.api.TrustedInviteResponse
import homegap.api.TrustedNodeDto
import homegap.config.AppConfig
import homegap.identity.DashboardApi
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking

/** `homegap trusted-node`: manages the trusted nodes, from a shell in the orchestrator container. */
class TrustedCommand(config: AppConfig, private val args: List<String>) {
    private val api = DashboardApi(config, "/api/trusted")

    fun run(): Unit = runBlocking {
        HttpClient(CIO).use { http ->
            when (args.firstOrNull()) {
                "list" -> nodes(http).forEach { println(line(it)) }
                "invite" -> {
                    val answer = api.call(http, HttpMethod.Post, "/${id()}/invite")
                    val invite = ApiJson.decodeFromString<TrustedInviteResponse>(answer)
                    println(invite.message)
                    println()
                    println("  ${invite.command}")
                    println()
                    println(invite.note)
                    println("Then accept the machine: homegap trusted-node accept ${id()}")
                }
                "accept" -> {
                    val request = nodes(http).firstOrNull { it.id == id() }?.request
                        ?: error("no machine asks to join as ${id()}")
                    println("The machine at ${request.from} has the check code: ${request.checkCode}")
                    println(action(api.call(http, HttpMethod.Post, "/${id()}/accept")))
                }
                "decline" -> println(action(api.call(http, HttpMethod.Post, "/${id()}/decline")))
                "remove" -> println(action(api.call(http, HttpMethod.Delete, "/${id()}")))
                else -> error(USAGE)
            }
        }
    }

    private fun line(node: TrustedNodeDto): String {
        val detail = when {
            node.request != null -> "a machine at ${node.request?.from} asks to join: ${node.request?.checkCode}"
            node.state == TrustedNodes.JOINED && node.reachable -> "answers, through ${node.via ?: "no node"}"
            node.state == TrustedNodes.JOINED -> "does not answer${node.error?.let { " ($it)" }.orEmpty()}"
            else -> ""
        }
        return "${node.id}  ${node.state}  $detail".trimEnd()
    }

    private fun action(answer: String): String = ApiJson.decodeFromString<ActionResponse>(answer).message

    private fun id(): String = args.getOrNull(1)?.takeIf { !it.startsWith("--") } ?: error("ID required")

    private suspend fun nodes(http: HttpClient): List<TrustedNodeDto> =
        ApiJson.decodeFromString(api.call(http, HttpMethod.Get, ""))

    private companion object {
        const val USAGE = "homegap trusted-node list | invite ID | accept ID | decline ID | remove ID"
    }
}
