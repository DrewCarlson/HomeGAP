package homegap.alerts

import homegap.platform.Crypto
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.time.Instant

/**
 * The words of a message, for each channel. A message holds one event or more: the events that
 * were ready at the same time go together. It names nodes and services. It holds no token, no
 * key and no address of a visitor.
 */
object AlertMessages {
    private const val MINUTE_MS = 60_000L
    private const val HOUR_MINUTES = 60
    private const val DAY_MINUTES = 24 * HOUR_MINUTES
    private const val WEBHOOK_VERSION = 1

    /** Discord takes 2000 characters, and the other services take more. */
    private const val CHAT_LIMIT = 1900
    private val JSON = Json { encodeDefaults = true }

    /** The first line of [event]: what a person reads in a list of messages. */
    fun title(event: AlertEvent): String {
        val alert = event.alert
        return when {
            !event.firing -> "Resolved: ${alert.title} (${duration((event.resolvedAt ?: alert.since) - alert.since)})"
            event.repeat -> "Still open: ${alert.title}"
            else -> alert.title
        }
    }

    /** "14 min", "3 h 5 min" or "2 d 4 h". */
    fun duration(millis: Long): String {
        val minutes = (millis / MINUTE_MS).coerceAtLeast(1)
        return when {
            minutes < HOUR_MINUTES -> "$minutes min"
            minutes < DAY_MINUTES -> "${minutes / HOUR_MINUTES} h ${minutes % HOUR_MINUTES} min"
            else -> "${minutes / DAY_MINUTES} d ${minutes % DAY_MINUTES / HOUR_MINUTES} h"
        }
    }

    /** The subject of a message with [events]. */
    fun subject(events: List<AlertEvent>): String = when (events.size) {
        1 -> title(events.single())
        else -> "${events.size} alerts: ${title(events.first())}, and ${events.size - 1} more"
    }

    /** The text of a message with [events]: for each one its title, its detail, its start and its link. */
    fun body(events: List<AlertEvent>): String = events.joinToString("\n\n") { event ->
        val alert = event.alert
        buildString {
            appendLine(title(event))
            if (alert.text.isNotBlank()) appendLine(alert.text)
            if (event.covers > 0) appendLine("It covers ${event.covers} more that it causes.")
            appendLine("Since ${Instant.fromEpochMilliseconds(alert.since)}, seen by ${alert.sender}.")
            alert.url?.let { appendLine(it) }
        }.trimEnd()
    }

    /** What a webhook gets: the body, its content type and the headers of the format. */
    class Request(val body: String, val contentType: String, val headers: Map<String, String> = emptyMap())

    /** The request of [events] in the format of [channel]. */
    fun webhook(channel: AlertChannel, events: List<AlertEvent>): Request {
        val subject = subject(events)
        val text = body(events)
        val worst = events.maxOf { it.alert.severity }
        val open = events.any { it.firing }
        return when (channel.format) {
            "ntfy" -> Request(
                body = text,
                contentType = "text/plain; charset=utf-8",
                headers = buildMap {
                    put("Title", ascii(subject))
                    put("Priority", if (!open) "default" else if (worst == Severity.CRITICAL) "urgent" else "high")
                    put("Tags", if (open) "warning" else "white_check_mark")
                    events.firstNotNullOfOrNull { it.alert.url }?.let { put("Click", it) }
                },
            )
            "discord" -> json(buildJsonObject { put("content", "**$subject**\n$text".take(CHAT_LIMIT)) })
            "slack" -> json(buildJsonObject { put("text", "*$subject*\n$text") })
            "gotify" -> json(
                buildJsonObject {
                    put("title", subject)
                    put("message", text)
                    put("priority", if (!open) GOTIFY_LOW else if (worst == Severity.CRITICAL) GOTIFY_HIGH else GOTIFY_NORMAL)
                },
            )
            else -> json(homegap(events))
        }
    }

    private const val GOTIFY_LOW = 2
    private const val GOTIFY_NORMAL = 5
    private const val GOTIFY_HIGH = 8

    private fun json(body: JsonObject) = Request(body.toString(), "application/json")

    /** The format of HomeGAP: one alert as an object, and several in a list. */
    private fun homegap(events: List<AlertEvent>): JsonObject {
        val alerts = events.map(::homegapAlert)
        alerts.singleOrNull()?.let { return it }
        return buildJsonObject {
            put("version", WEBHOOK_VERSION)
            put("alerts", buildJsonArray { alerts.forEach(::add) })
        }
    }

    private fun homegapAlert(event: AlertEvent): JsonObject = buildJsonObject {
        val alert = event.alert
        put("version", WEBHOOK_VERSION)
        put("status", event.status)
        put("severity", JSON.encodeToJsonElement(alert.severity))
        put("kind", alert.kind)
        put("key", alert.key)
        put("title", alert.title)
        put("text", alert.text)
        put("since", Instant.fromEpochMilliseconds(alert.since).toString())
        put("resolvedAt", event.resolvedAt?.let { Instant.fromEpochMilliseconds(it).toString() })
        put("sender", alert.sender)
        put("url", alert.url)
        put("covers", event.covers)
        put("repeat", event.repeat)
    }

    /** A header of HTTP takes ASCII only. */
    private fun ascii(text: String): String = text.map { if (it.code in ASCII_PRINTABLE) it else '?' }.joinToString("")

    private val ASCII_PRINTABLE = 0x20..0x7e

    // ------------------------------------------------------------------ mail

    /**
     * The mail of [events] from [channel] at [now] (epoch ms), with its headers. The mail of a
     * `resolved` answers the mail of its `firing`, so a mail program shows the two together.
     */
    fun mail(channel: AlertChannel, events: List<AlertEvent>, now: Long): String = buildString {
        val first = events.first()
        val domain = address(channel.from).substringAfter('@', "homegap")
        append("From: ${channel.from}\r\n")
        append("To: ${channel.to.joinToString(", ")}\r\n")
        append("Subject: ${encodedWord("[HomeGAP] ${subject(events)}")}\r\n")
        append("Date: ${date(now)}\r\n")
        val firing = "<${Crypto.fnv64(first.alert.key + first.alert.since)}@$domain>"
        when {
            first.firing && !first.repeat -> append("Message-ID: $firing\r\n")
            else -> {
                append("Message-ID: <${Crypto.fnv64(first.alert.key + now)}@$domain>\r\n")
                append("In-Reply-To: $firing\r\nReferences: $firing\r\n")
            }
        }
        append("MIME-Version: 1.0\r\n")
        append("Content-Type: text/plain; charset=utf-8\r\n")
        append("Content-Transfer-Encoding: 8bit\r\n")
        append("Auto-Submitted: auto-generated\r\n")
        append("\r\n")
        // A line with one dot ends the mail for the server.
        body(events).lines().forEach { line -> append(if (line.startsWith(".")) ".$line" else line).append("\r\n") }
    }

    /** The address in `Name <address>`, or the text itself. */
    fun address(from: String): String = from.substringAfter('<', from).substringBefore('>').trim()

    /** A subject with a character outside ASCII goes as an encoded word. */
    private fun encodedWord(text: String): String =
        if (text.all { it.code in ASCII_PRINTABLE }) text else "=?UTF-8?B?${Base64.encode(text.encodeToByteArray())}?="

    private val DAYS = listOf("Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed")
    private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
    private const val DAY_SECONDS = 86_400L
    private const val HOUR_SECONDS = 3600L
    private const val MINUTE_SECONDS = 60L

    /** The date of a mail header: `Tue, 17 Nov 2026 04:30:45 +0000`. */
    fun date(epochMillis: Long): String {
        val seconds = epochMillis / 1000
        val days = seconds / DAY_SECONDS
        val (year, month, day) = civil(days)
        val rest = seconds % DAY_SECONDS
        fun two(value: Long) = value.toString().padStart(2, '0')
        val time = "${two(rest / HOUR_SECONDS)}:${two(rest % HOUR_SECONDS / MINUTE_SECONDS)}:${two(rest % MINUTE_SECONDS)}"
        return "${DAYS[(days % DAYS.size).toInt()]}, $day ${MONTHS[month - 1]} $year $time +0000"
    }

    /** The year, the month and the day of the day number [days] since 1970-01-01 (the Gregorian calendar). */
    private fun civil(days: Long): Triple<Int, Int, Int> {
        val shifted = days + 719_468
        val era = shifted / 146_097
        val dayOfEra = shifted - era * 146_097
        val yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
        val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
        val monthIndex = (5 * dayOfYear + 2) / 153
        val day = (dayOfYear - (153 * monthIndex + 2) / 5 + 1).toInt()
        val month = (if (monthIndex < 10) monthIndex + 3 else monthIndex - 9).toInt()
        val year = (yearOfEra + era * 400 + if (month <= 2) 1 else 0).toInt()
        return Triple(year, month, day)
    }
}
