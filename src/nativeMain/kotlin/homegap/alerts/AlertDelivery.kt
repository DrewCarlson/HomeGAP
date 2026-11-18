package homegap.alerts

import homegap.platform.Crypto
import homegap.platform.Files
import homegap.platform.Subprocess
import homegap.platform.runCatchingCancellable
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.seconds

/** Sends the events of one message to one channel. It throws if the channel did not take them. */
fun interface AlertSender {
    suspend fun send(channel: AlertChannel, events: List<AlertEvent>)
}

/** The senders of the two channel types. */
class ChannelSenders(private val http: HttpClient, private val now: () -> Long) : AlertSender {
    override suspend fun send(channel: AlertChannel, events: List<AlertEvent>) = when (channel.type) {
        AlertChannel.SMTP -> mail(channel, events)
        else -> webhook(channel, events)
    }

    /** One POST. Each answer with a 2xx status is a success. */
    private suspend fun webhook(channel: AlertChannel, events: List<AlertEvent>) {
        val request = AlertMessages.webhook(channel, events)
        val response = http.post(channel.url) {
            timeout { requestTimeoutMillis = WEBHOOK_TIMEOUT_MS }
            contentType(ContentType.parse(request.contentType))
            (request.headers + channel.headers).forEach { (name, value) -> header(name, value) }
            setBody(request.body)
        }
        check(response.status.isSuccess()) { "the address answered ${response.status.value}" }
    }

    /**
     * One mail, through the `curl` program, which speaks SMTP with STARTTLS and with a login.
     * The password goes to `curl` on its standard input, never in its arguments.
     */
    private suspend fun mail(channel: AlertChannel, events: List<AlertEvent>) {
        val file = "$MAIL_DIR/homegap-mail-${Crypto.token(MAIL_NAME_LENGTH)}"
        Files.writeAtomic(file, AlertMessages.mail(channel, events, now()), OWNER_ONLY)
        try {
            val scheme = if (channel.security == "tls") "smtps" else "smtp"
            val argv = buildList {
                addAll(listOf("curl", "--silent", "--show-error", "--max-time", MAIL_TIMEOUT_SECONDS.toString()))
                addAll(listOf("--url", "$scheme://${channel.host}:${channel.port}"))
                if (channel.security == AlertChannel.STARTTLS) add("--ssl-reqd")
                addAll(listOf("--mail-from", AlertMessages.address(channel.from)))
                channel.to.forEach { addAll(listOf("--mail-rcpt", AlertMessages.address(it))) }
                addAll(listOf("--upload-file", file, "--config", "-"))
            }
            val login = if (channel.username.isEmpty()) "" else "user = \"${quoted(channel.username + ":" + channel.password)}\"\n"
            val result = Subprocess.run(argv, stdin = login, timeout = (MAIL_TIMEOUT_SECONDS + MAIL_GRACE_SECONDS).seconds)
            check(result.ok) { result.stderr.trim().removePrefix("curl: ").ifEmpty { "curl exit ${result.exitCode}" } }
        } finally {
            Files.delete(file)
        }
    }

    /** [text] inside the double quotes of a config line of `curl`. */
    private fun quoted(text: String): String = text.replace("\\", "\\\\").replace("\"", "\\\"")

    private companion object {
        const val WEBHOOK_TIMEOUT_MS = 10_000L
        const val MAIL_TIMEOUT_SECONDS = 30
        const val MAIL_GRACE_SECONDS = 5
        const val MAIL_DIR = "/tmp"
        const val MAIL_NAME_LENGTH = 16
        val OWNER_ONLY = "600".toInt(8)
    }
}

/**
 * Gives each message to each channel that takes it, and tries again after a failure: after 1,
 * 5, 15 and 60 minutes, then each hour, for one day.
 *
 * - A `resolved` whose `firing` still waits takes that `firing` away, and neither goes out.
 * - Three failures in a row make the channel "failing", which is an alert for the other channels.
 */
class AlertDelivery(private val sender: AlertSender, private val now: () -> Long) {
    /** A message that a channel did not take yet. */
    @Serializable
    data class Queued(val channel: String, val events: List<AlertEvent>, val firstAt: Long, val attempts: Int, val nextAt: Long)

    /** One try to send, for the history. */
    @Serializable
    data class Sent(
        val channel: String,
        val at: Long,
        val ok: Boolean,
        val titles: List<String>,
        val error: String? = null,
    )

    var queue: List<Queued> = emptyList()
    var history: List<Sent> = emptyList()

    /** The number of tries since the start. The history holds only the last ones. */
    var tries = 0L
        private set
    private val failures = mutableMapOf<String, Int>()

    /** The names of the channels that failed three times in a row. */
    fun failing(): Set<String> = failures.filterValues { it >= FAILING_AFTER }.keys

    /** The time of the next retry, or null with nothing in the queue. */
    fun nextRetry(): Long? = queue.minOfOrNull { it.nextAt }

    /** Sends [events] to each of [channels] that takes them. */
    suspend fun deliver(channels: List<AlertChannel>, events: List<AlertEvent>) {
        for (channel in channels) {
            val wanted = events.filter(channel::takes).filterNot { cancels(channel.name, it) }
            if (wanted.isEmpty()) continue
            val error = attempt(channel, wanted)
            if (error != null) queue = queue + Queued(channel.name, wanted, now(), attempts = 1, nextAt = now() + RETRY_MS.first())
        }
    }

    /** Sends each message of the queue that is due. A channel that the config has no more loses its messages. */
    suspend fun retry(channels: List<AlertChannel>) {
        val byName = channels.associateBy { it.name }
        val (due, later) = queue.filter { it.channel in byName }.partition { it.nextAt <= now() }
        queue = later
        for (waiting in due) {
            val error = attempt(byName.getValue(waiting.channel), waiting.events) ?: continue
            if (now() - waiting.firstAt >= GIVE_UP_MS) {
                record(waiting.channel, waiting.events, "$GAVE_UP: $error")
                continue
            }
            val wait = RETRY_MS.getOrElse(waiting.attempts) { RETRY_MS.last() }
            queue = queue + waiting.copy(attempts = waiting.attempts + 1, nextAt = now() + wait)
        }
    }

    /**
     * True if [event] is a `resolved` whose `firing` still waits for the channel [name]. The
     * `firing` leaves the queue, and the caller drops the `resolved`: the channel heard nothing.
     */
    private fun cancels(name: String, event: AlertEvent): Boolean {
        if (event.firing) return false
        val key = event.alert.key
        val waits = queue.any { it.channel == name && it.events.any { queued -> queued.firing && queued.alert.key == key } }
        if (!waits) return false
        queue = queue.mapNotNull { queued ->
            if (queued.channel != name) return@mapNotNull queued
            val rest = queued.events.filterNot { it.firing && it.alert.key == key }
            queued.copy(events = rest).takeIf { rest.isNotEmpty() }
        }
        return true
    }

    /** Returns the error, or null after a success. */
    private suspend fun attempt(channel: AlertChannel, events: List<AlertEvent>): String? {
        val error = runCatchingCancellable { sender.send(channel, events) }.exceptionOrNull()
            ?.let { channel.scrub(it.message ?: it.toString()) }
        failures[channel.name] = if (error == null) 0 else (failures[channel.name] ?: 0) + 1
        record(channel.name, events, error)
        return error
    }

    private fun record(channel: String, events: List<AlertEvent>, error: String?) {
        val entry = Sent(channel, now(), ok = error == null, titles = events.map(AlertMessages::title), error = error?.take(ERROR_LENGTH))
        history = (listOf(entry) + history).take(HISTORY_SIZE)
        tries++
    }

    companion object {
        private const val MINUTE_MS = 60_000L
        private const val HISTORY_SIZE = 100
        private const val ERROR_LENGTH = 300
        const val FAILING_AFTER = 3

        /** The start of the error of a message that HomeGAP does not try again. */
        const val GAVE_UP = "gave up after one day"

        /** The wait before each new try. The last one repeats. */
        val RETRY_MS = listOf(1 * MINUTE_MS, 5 * MINUTE_MS, 15 * MINUTE_MS, 60 * MINUTE_MS)
        const val GIVE_UP_MS = 24 * 60 * MINUTE_MS
    }
}
