package homegap.alerts

import homegap.api.ActionResponse
import homegap.api.AlertMuteRequest
import homegap.api.AlertTestResultDto
import homegap.api.AlertsDto
import homegap.api.ApiJson
import homegap.config.AppConfig
import homegap.config.parseDuration
import homegap.identity.DashboardApi
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlin.time.Instant

/** `homegap alerts`: shows the alerts, sends a test message and mutes them, from a shell in the orchestrator container. */
class AlertsCommand(config: AppConfig, private val args: List<String>) {
    private val api = DashboardApi(config, "/api/alerts")

    fun run(): Unit = runBlocking {
        HttpClient(CIO).use { http ->
            when (args.firstOrNull()) {
                null -> show(ApiJson.decodeFromString(api.call(http, HttpMethod.Get, "")))
                "test" -> {
                    val channel = args.getOrNull(1)?.let { "?channel=$it" }.orEmpty()
                    val results = ApiJson.decodeFromString<List<AlertTestResultDto>>(api.call(http, HttpMethod.Post, "/test$channel"))
                    results.forEach { println("${it.channel}  " + if (it.ok) "sent" else "failed: ${it.error}") }
                    check(results.all { it.ok }) { "a channel did not take the test message" }
                }
                "mute" -> {
                    val time = args.getOrNull(1) ?: error(USAGE)
                    val minutes = if (time == "off") 0 else parseDuration(time).inWholeMinutes.toInt()
                    val body = ApiJson.encodeToString(AlertMuteRequest(minutes))
                    println(ApiJson.decodeFromString<ActionResponse>(api.call(http, HttpMethod.Post, "/mute", body)).message)
                }
                else -> error(USAGE)
            }
        }
    }

    private fun show(alerts: AlertsDto) {
        if (alerts.channels.isEmpty()) println("The config has no alert channel (alerts.channels).")
        for ((name, type, target, ready, failing, _, lastOk, lastError) in alerts.channels) {
            val state = when {
                !ready -> "the secret is not set"
                failing -> "fails: $lastError"
                lastOk == true -> "last message sent"
                lastOk == false -> "last message failed: $lastError"
                else -> "no message yet"
            }
            println("$name  $type  $target  $state")
        }
        alerts.muteUntil?.let { println("Muted until ${Instant.fromEpochMilliseconds(it)}.") }
        if (alerts.open.isEmpty()) println("No alert is open.")
        for (alert in alerts.open) {
            val sent = if (alert.firedAt == null) "not sent yet" else "sent"
            println("${alert.severity}  ${alert.title}  ($sent)")
        }
        if (alerts.waiting > 0) println("${alerts.waiting} message(s) wait for a new try.")
    }

    private companion object {
        const val USAGE = "homegap alerts | alerts test [CHANNEL] | alerts mute TIME|off"
    }
}
