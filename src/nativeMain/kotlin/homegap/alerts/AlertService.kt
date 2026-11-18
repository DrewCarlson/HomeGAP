package homegap.alerts

import homegap.api.AlertChannelDto
import homegap.api.AlertDto
import homegap.api.AlertSentDto
import homegap.api.AlertsDto
import homegap.api.AlertTestResultDto
import homegap.api.StatusSnapshot
import homegap.config.AlertsConfig
import homegap.platform.Files
import homegap.platform.nowMillis
import homegap.platform.runCatchingCancellable
import homegap.reconcile.ReconcileLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.milliseconds

/**
 * The alerts of the homelab: it tells the owner when an attention item of the dashboard starts
 * and when it ends, through the channels of the config.
 *
 * The service has no monitor of its own and no interval. It acts when the status changes, when
 * the hold of an alert ends, and when a message is due again. What it knows is in one file, so a
 * start of the orchestrator sends nothing twice.
 */
class AlertService(
    private val file: String,
    private val sender: AlertSender,
    private val log: ReconcileLog,
    private val now: () -> Long = ::nowMillis,
) {
    /** What the service needs from the orchestrator for one step. */
    class Input(
        val config: AlertsConfig,
        /** The newest status, or null before the first pass. */
        val status: StatusSnapshot?,
        /** The public address of the dashboard for the links, or null. */
        val dashboard: String?,
    )

    @Serializable
    private data class Saved(
        val open: Map<String, AlertEngine.Tracked> = emptyMap(),
        val muteUntil: Long? = null,
        val queue: List<AlertDelivery.Queued> = emptyList(),
        val history: List<AlertDelivery.Sent> = emptyList(),
    )

    private val lock = Mutex()
    private val saved = load()
    private val delivery = AlertDelivery(sender, now).also {
        it.queue = saved.queue
        it.history = saved.history
    }
    private var open = saved.open
    private var problems = emptySet<String>()

    /** The end of the mute (epoch ms), or null with none. A trusted node gets it too. */
    private val mute = MutableStateFlow(saved.muteUntil)
    val muteUntil: StateFlow<Long?> = mute

    /** Wakes [run] after a change that the status does not show: a mute or a test. */
    private val wake = MutableStateFlow(0)

    /** The channels of [config] with their secrets, for the homelab and for a trusted node. */
    fun channels(config: AlertsConfig): List<AlertChannel> {
        val resolved = config.channels.map { it.name to it.resolve() }
        val missing = resolved.filter { it.second == null }.map { it.first }.toSet()
        (missing - problems).forEach { log.error(DOMAIN, "a secret of the channel is not set: the channel sends nothing", it) }
        problems = missing
        return resolved.mapNotNull { it.second }
    }

    /** Runs for the life of the orchestrator. [input] gives the config and the status of now. */
    suspend fun run(status: StateFlow<StatusSnapshot?>, input: () -> Input) {
        while (true) {
            val seen = status.value
            val woke = wake.value
            val due = runCatchingCancellable { step(input()) }
                .onFailure { log.error(DOMAIN, "the alerts stopped for a moment: ${it.message}") }
                .getOrNull()
            // The next step: a new status, a mute or a test, or the time that an alert or a retry is due.
            val wait = due?.let { (it - now()).coerceAtLeast(MIN_WAIT_MS) }
            val changed = merge(status.filter { it !== seen }.map { }, wake.filter { it != woke }.map { })
            if (wait == null) changed.first() else withTimeoutOrNull(wait.milliseconds) { changed.first() }
        }
    }

    /**
     * One step: takes the attention items of the status, sends what is ready and tries the queue
     * again. Returns the time of the next step that needs no new status, or null.
     */
    suspend fun step(input: Input): Long? = lock.withLock {
        val config = input.config
        val channels = channels(config)
        val status = input.status
        // Before the first pass, the status has no items: that is not "all is well".
        val ready = status?.lastReconcile != null && !status.dryRun
        var nextDue: Long? = null
        if (ready && channels.isNotEmpty()) {
            val failing = delivery.failing().filter { name -> channels.any { it.name == name } }.map(::failingAlert)
            val current = status.attention.map { Alert.of(it, input.dashboard) } + failing
            val engine = AlertEngine(config.holdMs, config.repeatMs, open)
            val muted = (mute.value ?: 0) > now()
            if (!muted && mute.value != null) mute.value = null
            val result = engine.update(current, now(), muted)
            open = engine.open
            nextDue = result.nextDue ?: mute.value
            if (result.events.isNotEmpty()) logged { delivery.deliver(channels, result.events) }
        }
        logged { delivery.retry(channels) }
        save()
        listOfNotNull(nextDue, delivery.nextRetry()).minOrNull()
    }

    /** Runs [send], and writes each try that it made to the activity log: what went out, and what did not. */
    private suspend fun logged(send: suspend () -> Unit) {
        val before = delivery.tries
        send()
        val made = (delivery.tries - before).toInt().coerceAtMost(delivery.history.size)
        for ((channel, _, ok, sent, error) in delivery.history.take(made).reversed()) {
            val titles = sent.joinToString("; ")
            when {
                ok -> log.change(DOMAIN, "sent: $titles", channel)
                error.orEmpty().startsWith(AlertDelivery.GAVE_UP) -> log.error(DOMAIN, "dropped: $titles ($error)", channel)
                else -> log.warn(DOMAIN, "not sent: $titles ($error). HomeGAP tries again.", channel)
            }
        }
    }

    private fun failingAlert(name: String): Alert {
        val key = AlertChannel.failingKey(name)
        return Alert(
            key = key,
            kind = "alerts.failing",
            severity = Severity.WARNING,
            title = "The alert channel $name fails",
            text = "Three messages in a row did not go out. See the activity log.",
            since = open[key]?.alert?.since ?: now(),
        )
    }

    /** Sends a test message now to the channel [name], or to each channel. Returns the result of each. */
    suspend fun test(config: AlertsConfig, name: String?): List<AlertTestResultDto> = lock.withLock {
        val channels = channels(config).filter { name == null || it.name == name }
        require(channels.isNotEmpty()) { if (name == null) "the config has no alert channel" else "there is no channel $name" }
        val alert = Alert("alerts:test", "alerts.test", Severity.CRITICAL, "Test message of HomeGAP", TEST_TEXT, now())
        channels.map { channel ->
            val error = runCatchingCancellable { sender.send(channel, listOf(AlertEvent(AlertEvent.FIRING, alert))) }
                .exceptionOrNull()?.let { channel.scrub(it.message ?: it.toString()) }
            log.info(DOMAIN, if (error == null) "sent a test message" else "the test message failed: $error", channel.name)
            AlertTestResultDto(channel.name, ok = error == null, error = error)
        }
    }

    /** Sends nothing until [until] (epoch ms). With null, the mute ends now. */
    suspend fun mute(until: Long?): String = lock.withLock {
        mute.value = until?.takeIf { it > now() }
        save()
        wake.value++
        val text = mute.value?.let { "muted the alerts for ${AlertMessages.duration(it - now())}" } ?: "ended the mute of the alerts"
        log.change(DOMAIN, text)
        text.replaceFirstChar { it.uppercase() }
    }

    /** What the dashboard and the command line show. It holds no address and no secret of a channel. */
    fun overview(config: AlertsConfig): AlertsDto {
        val failing = delivery.failing()
        val last = delivery.history.groupBy { it.channel }.mapValues { it.value.first() }
        return AlertsDto(
            channels = config.channels.map { channel ->
                val resolved = channel.resolve()
                AlertChannelDto(
                    name = channel.name,
                    type = channel.type,
                    target = resolved?.target ?: "the secret is not set",
                    ready = resolved != null,
                    failing = channel.name in failing,
                    lastAt = last[channel.name]?.at,
                    lastOk = last[channel.name]?.ok,
                    lastError = last[channel.name]?.error,
                )
            },
            open = open.values.sortedBy { it.firstSeen }.map {
                AlertDto(it.alert.key, it.alert.severity.wire, it.alert.title, it.alert.text, it.alert.since, it.firedAt)
            },
            muteUntil = mute.value?.takeIf { it > now() },
            history = delivery.history.map { AlertSentDto(it.channel, it.at, it.ok, it.titles, it.error) },
            waiting = delivery.queue.size,
        )
    }

    private fun load(): Saved {
        val text = Files.readTextOrNull(file) ?: return Saved()
        return runCatching { JSON.decodeFromString<Saved>(text) }.getOrDefault(Saved())
    }

    private fun save() {
        val text = JSON.encodeToString(Saved(open, mute.value, delivery.queue, delivery.history))
        if (Files.readTextOrNull(file) != text) Files.writeAtomic(file, text, OWNER_ONLY)
    }

    private companion object {
        const val DOMAIN = "alerts"
        const val MIN_WAIT_MS = 1000L
        const val TEST_TEXT = "The channel works. HomeGAP sends a message here when something needs you."
        val OWNER_ONLY = "600".toInt(8)
        val JSON = Json { ignoreUnknownKeys = true }
    }
}
