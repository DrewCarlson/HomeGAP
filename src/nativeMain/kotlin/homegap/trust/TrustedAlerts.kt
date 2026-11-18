package homegap.trust

import homegap.alerts.Alert
import homegap.alerts.AlertDelivery
import homegap.alerts.AlertEngine
import homegap.alerts.AlertSender
import homegap.alerts.Severity
import homegap.mesh.TunnelCarrier
import homegap.platform.Files
import homegap.platform.nowMillis
import homegap.provision.Trust
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile

/**
 * The alerts of a trusted node: it tells the owner that the homelab is away, which the homelab
 * cannot say itself. It has the channels and their secrets from the homelab, and no node has
 * them.
 *
 * The trusted node sees more than a node does. It knows if the homelab answers through no node
 * (the home connection or the machine is down), and which node answers nobody. It uses the
 * same engine as the homelab: a hold, one message at the start and one at the end, and the mute
 * of the homelab.
 */
internal class TrustedAlerts(
    private val file: String,
    sender: AlertSender,
    private val now: () -> Long = ::nowMillis,
) {
    /** What the agent saw: its id, the time of the last state of the homelab, and its links to the nodes. */
    class Seen(val node: String, val heardAt: Long, val links: List<Trust.Link>)

    @Serializable
    private data class Saved(
        val open: Map<String, AlertEngine.Tracked> = emptyMap(),
        val queue: List<AlertDelivery.Queued> = emptyList(),
        /** The time that the homelab stopped to answer (epoch ms), or null while it answers. */
        val awaySince: Long? = null,
    )

    private val logger = KotlinLogging.logger("alerts")
    private val saved = load()
    private val delivery = AlertDelivery(sender, now).also { it.queue = saved.queue }
    private var open = saved.open
    private var awaySince = saved.awaySince
    private val startedAt = now()

    @Volatile private var spec: Trust.Alerts? = null

    /** Takes the channels, the hold and the mute of the homelab. With null, the node sends nothing. */
    fun apply(wanted: Trust.Alerts?) {
        spec = wanted
    }

    /** One step, at each round of the agent: what is open now, what to send, and the queue again. */
    suspend fun tick(seen: Seen) {
        val wanted = spec ?: return
        if (wanted.channels.isEmpty()) return
        val engine = AlertEngine(wanted.holdMs, wanted.repeatMs, open)
        val result = engine.update(current(wanted, seen), now(), muted = (wanted.muteUntil ?: 0) > now())
        open = engine.open
        if (result.events.isNotEmpty()) {
            logger.info { "sending: " + result.events.joinToString("; ") { "${it.status} ${it.alert.title}" } }
            delivery.deliver(wanted.channels, result.events)
        }
        delivery.retry(wanted.channels)
        save()
    }

    /** The alerts that are open now. While the homelab answers, there is none. */
    private fun current(wanted: Trust.Alerts, seen: Seen): List<Alert> {
        // After a start, the node gives the homelab the same time as after a state.
        val heard = maxOf(seen.heardAt, startedAt)
        if (now() - heard < AWAY_AFTER_MS) {
            awaySince = null
            return emptyList()
        }
        val since = awaySince ?: heard.also { awaySince = it }
        val seconds = now() / MILLIS
        val (alive, dead) = seen.links.partition { seconds - it.handshakeAt < TunnelCarrier.ALIVE_SECONDS }
        val home = Alert(
            key = HOMELAB_KEY,
            kind = "homelab.unreachable",
            severity = Severity.CRITICAL,
            title = "The homelab of ${wanted.name} does not answer",
            text = when {
                alive.isEmpty() -> "The trusted node ${seen.node} reaches no node either, so its own connection can be the cause."
                else -> "The trusted node ${seen.node} reaches ${alive.size} of ${seen.links.size} nodes, and the homelab " +
                    "answers through none of them. The home connection or the machine is down. Visitors see the maintenance page."
            },
            since = since,
            sender = seen.node,
        )
        // A node that answers nobody matters only if another node does: if not, this node is the one that is cut off.
        val nodes = dead.takeIf { alive.isNotEmpty() }.orEmpty().map { link ->
            Alert(
                key = "node:${link.id}:unreachable",
                kind = "node.unreachable",
                severity = Severity.WARNING,
                title = "Node ${link.id} does not answer the trusted node",
                text = "Seen by ${seen.node} while the homelab is away.",
                since = since,
                sender = seen.node,
            )
        }
        return listOf(home) + nodes
    }

    private fun load(): Saved {
        val text = Files.readTextOrNull(file) ?: return Saved()
        return runCatching { JSON.decodeFromString<Saved>(text) }.getOrDefault(Saved())
    }

    private fun save() {
        val text = JSON.encodeToString(Saved(open, delivery.queue, awaySince))
        if (Files.readTextOrNull(file) != text) Files.writeAtomic(file, text, OWNER_ONLY)
    }

    private companion object {
        const val HOMELAB_KEY = "homelab:unreachable"
        const val MILLIS = 1000L

        /** The homelab sends its state each 15 seconds. Without one for this long, it is away. */
        const val AWAY_AFTER_MS = 45_000L
        val OWNER_ONLY = "600".toInt(8)
        val JSON = Json { ignoreUnknownKeys = true }
    }
}
