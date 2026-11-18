package homegap.trust

import homegap.brand.Brand
import homegap.mesh.TunnelCarrier
import homegap.platform.Subprocess
import homegap.platform.nowMillis
import homegap.platform.runCatchingCancellable
import homegap.provision.Trust
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * The checks of a trusted node from outside: it opens each public name through each node, as a
 * visitor does. The homelab cannot do this, because it is behind its own front.
 *
 * A check connects to the public address of the node with the name as SNI, and reads the status
 * of the answer. It fails if the connection or TLS fails, or if the status is 500 or more. A
 * name that asks for a sign-in (a 3xx or 4xx status) works.
 */
internal object OutsideChecks {
    private val TIMEOUT = 8.seconds
    private const val TIMEOUT_SECONDS = "8"
    private const val PARALLEL = 4
    private const val SERVER_ERROR = 500
    private const val ERROR_LENGTH = 160
    private const val MILLIS = 1000.0
    private val NAME = Regex("^[a-z0-9]([a-z0-9.-]*[a-z0-9])?$")
    private val ADDRESS = Regex("^[0-9a-fA-F.:]+$")

    /** Runs each of [probes], a few at a time. */
    suspend fun run(probes: List<Trust.Probe>): List<Trust.Check> = coroutineScope {
        val limit = Semaphore(PARALLEL)
        probes.filter { NAME.matches(it.name) && ADDRESS.matches(it.address) }
            .map { probe -> async { limit.withPermit { check(probe) } } }
            .awaitAll()
    }

    private suspend fun check(probe: Trust.Probe): Trust.Check {
        val address = if (':' in probe.address) "[${probe.address}]" else probe.address
        val argv = listOf(
            "curl", "--silent", "--show-error", "--output", "/dev/null", "--max-time", TIMEOUT_SECONDS,
            "--write-out", "%{http_code} %{time_total}", "--resolve", "${probe.name}:443:$address", "https://${probe.name}/",
        )
        val result = runCatchingCancellable { Subprocess.run(argv, timeout = TIMEOUT + 2.seconds) }.getOrNull()
        val parts = result?.stdout?.trim()?.split(' ').orEmpty()
        val status = parts.firstOrNull()?.toIntOrNull() ?: 0
        val millis = ((parts.getOrNull(1)?.toDoubleOrNull() ?: 0.0) * MILLIS).toLong()
        val error = when {
            result == null -> "curl did not start"
            !result.ok -> result.stderr.trim().removePrefix("curl: ").take(ERROR_LENGTH).ifEmpty { "curl exit ${result.exitCode}" }
            status >= SERVER_ERROR -> "status $status"
            else -> null
        }
        return Trust.Check(probe.name, probe.node, ok = error == null, status = status, millis = millis, error = error)
    }
}

/**
 * The status page of a trusted node. A node sends the name of the status page here while it
 * does not reach the homelab, so a visitor reads what is true: since when the homelab is away,
 * and which node answers. The page is plain HTML with no script.
 */
internal object TrustedStatusPage {
    /** What the page shows. [awaySince] is null while the homelab answers the trusted node. */
    class View(
        val page: Trust.StatusPage,
        val node: String,
        val awaySince: Long?,
        val heardAt: Long,
        val links: List<Trust.Link>,
    )

    fun render(view: View, now: Long = nowMillis()): String {
        val away = view.awaySince
        val title = escape(view.page.title)
        val headline = when (away) {
            null -> "${escape(view.page.name)} answers"
            else -> "${escape(view.page.name)} does not answer"
        }
        val detail = when (away) {
            null -> "The homelab answers the trusted node. A node did not reach it a moment ago."
            else -> "The homelab is away since ${time(away)} UTC. The services come back when it does."
        }
        val seconds = now / MILLIS
        val rows = view.links.joinToString("\n") { link ->
            val alive = seconds - link.handshakeAt < TunnelCarrier.ALIVE_SECONDS
            val state = if (alive) "<span class=\"ok\">answers</span>" else "<span class=\"down\">no answer</span>"
            "  <li><b>${escape(link.id)}</b>$state</li>"
        }
        val heard = if (view.heardAt > 0) "The last word of the homelab: ${time(view.heardAt)} UTC." else ""
        return """
            |<!doctype html>
            |<html lang="en">
            |<head>
            |<meta charset="utf-8">
            |<meta name="viewport" content="width=device-width, initial-scale=1">
            |<meta http-equiv="refresh" content="30">
            |<meta name="robots" content="noindex">
            |<meta name="color-scheme" content="dark">
            |<title>$title</title>
            |<style>
            |:root { --bg: #070A1F; --surface: #0A0E2A; --text: #E6E8F5; --text-2: #C3C8E6; --muted: #A9AFD6;
            |  --border: #1E2452; --warn: #FFC46B; --ok: #7BE0A5; --down: #FF8A8A; color-scheme: dark; }
            |* { box-sizing: border-box; }
            |body { margin: 0; min-height: 100vh; display: grid; place-items: center; padding: 24px 16px; background: var(--bg);
            |  color: var(--text); font: 15px/1.6 ui-sans-serif, system-ui, -apple-system, "Segoe UI", Roboto, sans-serif; }
            |main { width: 100%; max-width: 480px; padding: 32px; border-radius: 14px; background: var(--surface); border: 1px solid var(--border); }
            |.caption { color: var(--muted); font-size: 12.5px; }
            |h1 { margin: 6px 0 8px; font-size: 24px; line-height: 1.25; letter-spacing: -.02em; color: ${if (away == null) "var(--ok)" else "var(--warn)"}; }
            |p { margin: 0 0 12px; color: var(--text-2); }
            |ul { list-style: none; margin: 18px 0 0; padding: 0; border-top: 1px solid var(--border); }
            |li { display: flex; justify-content: space-between; padding: 8px 0; border-bottom: 1px solid var(--border); }
            |.ok { color: var(--ok); } .down { color: var(--down); }
            |footer { margin-top: 18px; display: flex; justify-content: space-between; gap: 12px; flex-wrap: wrap; color: var(--muted); font-size: 12.5px; }
            |.by { display: inline-flex; align-items: center; gap: 6px; } .hg-mark { width: 14px; height: 14px; flex: none; }
            |</style>
            |</head>
            |<body>
            |<main>
            |  <div class="caption">$title</div>
            |  <h1>$headline</h1>
            |  <p>$detail</p>
            |  <p class="caption">Nodes, as the trusted node sees them:</p>
            |  <ul>
            |$rows
            |  </ul>
            |  <footer><span>$heard</span><span class="by">${Brand.MARK_SVG}Served by ${escape(view.node)}</span></footer>
            |</main>
            |</body>
            |</html>
            |""".trimMargin()
    }

    private const val MILLIS = 1000L
    private const val MINUTE_LENGTH = 16

    /** `2026-11-17 04:30` from the time [epochMillis]. */
    private fun time(epochMillis: Long): String =
        Instant.fromEpochMilliseconds(epochMillis).toString().take(MINUTE_LENGTH).replace('T', ' ')

    private fun escape(text: String) =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
