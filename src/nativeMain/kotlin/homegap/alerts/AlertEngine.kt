package homegap.alerts

import kotlinx.serialization.Serializable

/**
 * Decides which alerts send a message, from the list of what is open now. It has no clock and no
 * timer of its own: each call gets the time, so a test uses any time it wants.
 *
 * - **Hold.** An alert sends only after it stayed open for the hold time. One that ends before
 *   that sends nothing.
 * - **Parents.** While the alert that causes another one is open, the other one sends nothing.
 *   The message of the parent says how many it covers.
 * - **Resolved.** Only an alert that sent `firing` sends `resolved`.
 * - **Repeat.** With a repeat time, an alert that is still open sends again.
 * - **Mute.** While the mute runs, nothing sends. After it, each alert that is still open and
 *   each one that ended sends.
 * - **Restart.** [open] is all that the engine knows. The caller keeps it in a file, so an alert
 *   that sent before a restart does not send again.
 */
class AlertEngine(private val holdMs: Long, private val repeatMs: Long? = null, initial: Map<String, Tracked> = emptyMap()) {
    /** An open alert: when the engine first saw it, when it sent `firing`, and when it sent last. */
    @Serializable
    data class Tracked(val alert: Alert, val firstSeen: Long, val firedAt: Long? = null, val lastSentAt: Long? = null)

    /** The messages to send now, and the time of the next call that can send one with no new input. */
    class Result(val events: List<AlertEvent>, val nextDue: Long?)

    /** The alerts that the engine follows, by their key. */
    var open: Map<String, Tracked> = initial
        private set

    /** Takes what is open at [now]. With [muted], the engine follows the alerts and sends nothing. */
    fun update(current: List<Alert>, now: Long, muted: Boolean = false): Result {
        val byKey = current.associateBy { it.key }
        val followed = byKey.mapValues { (key, alert) ->
            open[key]?.copy(alert = alert) ?: Tracked(alert, firstSeen = now)
        }
        if (muted) {
            // An alert that sent and ended stays, so it resolves after the mute.
            open = followed + open.filter { (key, tracked) -> key !in byKey && tracked.firedAt != null }
            return Result(emptyList(), nextDue = null)
        }
        val resolved = open.filter { (key, tracked) -> key !in byKey && tracked.firedAt != null }
            .map { (_, tracked) -> AlertEvent(AlertEvent.RESOLVED, tracked.alert, resolvedAt = now) }
        val events = mutableListOf<AlertEvent>()
        val next = followed.mapValues { (_, tracked) ->
            val event = eventFor(tracked, byKey, now)
            if (event != null) events += event
            when {
                event == null -> tracked
                else -> tracked.copy(firedAt = tracked.firedAt ?: now, lastSentAt = now)
            }
        }
        open = next
        return Result(resolved + events, nextDue(next, byKey))
    }

    /** The message that [tracked] sends at [now], or null. */
    private fun eventFor(tracked: Tracked, byKey: Map<String, Alert>, now: Long): AlertEvent? {
        val alert = tracked.alert
        if (alert.parent != null && alert.parent in byKey) return null
        val covers = byKey.values.count { it.parent == alert.key }
        val last = tracked.lastSentAt
        return when {
            tracked.firedAt == null -> AlertEvent(AlertEvent.FIRING, alert, covers = covers).takeIf { now - tracked.firstSeen >= holdMs }
            repeatMs != null && last != null && now - last >= repeatMs -> AlertEvent(AlertEvent.FIRING, alert, covers = covers, repeat = true)
            else -> null
        }
    }

    /** The earliest time that an alert of [tracked] ends its hold or is due again. */
    private fun nextDue(tracked: Map<String, Tracked>, byKey: Map<String, Alert>): Long? = tracked.values
        .filter { it.alert.parent == null || it.alert.parent !in byKey }
        .mapNotNull { one ->
            when {
                one.firedAt == null -> one.firstSeen + holdMs
                repeatMs != null -> one.lastSentAt?.plus(repeatMs)
                else -> null
            }
        }
        .minOrNull()
}
