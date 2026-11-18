package homegap.alerts

import homegap.api.AttentionItemDto
import homegap.api.Health
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** How bad an alert is. A channel takes each alert from its own level up. */
@Serializable
enum class Severity {
    @SerialName("info") INFO,

    @SerialName("warning") WARNING,

    @SerialName("critical") CRITICAL;

    val wire: String get() = name.lowercase()

    companion object {
        fun of(text: String): Severity? = entries.firstOrNull { it.wire == text.lowercase() }
    }
}

/**
 * Something that needs the owner: one attention item of the dashboard, or what a trusted node
 * sees while the homelab is away. [key] is stable for the life of the problem, and [kind] is the
 * key with no names in it (`node.down`), for the filters of a channel.
 */
@Serializable
data class Alert(
    val key: String,
    val kind: String,
    val severity: Severity,
    val title: String,
    val text: String = "",
    /** When the problem started (epoch ms). */
    val since: Long,
    /** The key of the alert that causes this one. While that one is open, this one sends nothing. */
    val parent: String? = null,
    /** The page of the dashboard for it, if the dashboard has a public address. */
    val url: String? = null,
    /** Who saw it: `homelab`, or the id of a trusted node. */
    val sender: String = HOMELAB,
) {
    companion object {
        const val HOMELAB = "homelab"

        /** The kind of [key]: its first and its last part, so `node:in-mumbai:down` is `node.down`. */
        fun kindOf(key: String): String {
            val parts = key.split(':')
            return if (parts.size == 1) parts.first() else "${parts.first()}.${parts.last()}"
        }

        /** The alert for [item]. [dashboard] is the public address of the dashboard, or null. */
        fun of(item: AttentionItemDto, dashboard: String?): Alert = Alert(
            key = item.id,
            kind = kindOf(item.id),
            severity = if (item.severity == Health.DOWN) Severity.CRITICAL else Severity.WARNING,
            title = item.title,
            text = item.detail,
            since = item.since,
            parent = item.parent,
            url = dashboard?.let { base -> "$base/#${item.route}" + item.selection?.let { "/$it" }.orEmpty() },
        )
    }
}

/** A message about [alert]: it started ([FIRING]) or it ended ([RESOLVED], at [resolvedAt]). */
@Serializable
data class AlertEvent(
    val status: String,
    val alert: Alert,
    val resolvedAt: Long? = null,
    /** The number of open alerts that this one causes and that sent nothing. */
    val covers: Int = 0,
    /** True for a message that says again that the alert is still open. */
    val repeat: Boolean = false,
) {
    val firing: Boolean get() = status == FIRING

    companion object {
        const val FIRING = "firing"
        const val RESOLVED = "resolved"
    }
}

/**
 * A channel with its secrets in place: an address that takes a POST ([type] `webhook`), or a
 * mail server ([type] `smtp`). The homelab makes it from the config, and gives it to a trusted
 * node. No log and no API answer has [url], [headers] or [password].
 */
@Serializable
data class AlertChannel(
    val name: String,
    val type: String,
    val url: String = "",
    val format: String = FORMAT_HOMEGAP,
    val headers: Map<String, String> = emptyMap(),
    val host: String = "",
    val port: Int = 0,
    val security: String = STARTTLS,
    val username: String = "",
    val password: String = "",
    val from: String = "",
    val to: List<String> = emptyList(),
    val minSeverity: Severity = Severity.WARNING,
    val sendResolved: Boolean = true,
    val only: List<String> = emptyList(),
    val except: List<String> = emptyList(),
) {
    /** Where the channel sends, with no secret: the host of the address or of the mail server. */
    val target: String
        get() = if (type == SMTP) "$host:$port" else url.substringAfter("://").substringBefore('/').substringBefore('?')

    /**
     * [text] with no secret of this channel in it: the address, the values of the headers and the
     * password. An error of a client can name the address that it called.
     */
    fun scrub(text: String): String {
        val secrets = buildList {
            if (url.isNotEmpty()) {
                add(url)
                add(url.substringAfter("://"))
            }
            addAll(headers.values.filter { it.length >= MIN_SECRET_LENGTH })
            if (password.isNotEmpty()) add(password)
        }
        return secrets.fold(text) { clean, secret -> clean.replace(secret, target) }
    }

    /** Returns true if this channel takes [event]. An alert about the channel itself never goes to it. */
    fun takes(event: AlertEvent): Boolean {
        val alert = event.alert
        return when {
            alert.key == failingKey(name) -> false
            !event.firing && !sendResolved -> false
            alert.severity < minSeverity -> false
            only.isNotEmpty() && only.none { matches(it, alert.kind) } -> false
            else -> except.none { matches(it, alert.kind) }
        }
    }

    companion object {
        const val WEBHOOK = "webhook"
        const val SMTP = "smtp"
        const val FORMAT_HOMEGAP = "homegap"
        const val STARTTLS = "starttls"
        val TYPES = setOf(WEBHOOK, SMTP)
        val FORMATS = setOf(FORMAT_HOMEGAP, "ntfy", "discord", "slack", "gotify")
        val SECURITIES = setOf(STARTTLS, "tls", "none")

        /** A shorter header value is no secret, and its text is in many messages. */
        private const val MIN_SECRET_LENGTH = 8

        /** The key of the alert that says that the channel [name] fails. */
        fun failingKey(name: String) = "alerts:$name:failing"

        /** A pattern is a kind, or the start of one with `*` at the end. */
        fun matches(pattern: String, kind: String): Boolean =
            if (pattern.endsWith("*")) kind.startsWith(pattern.removeSuffix("*")) else kind == pattern
    }
}
