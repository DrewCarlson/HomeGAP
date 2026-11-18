package homegap

import homegap.alerts.Alert
import homegap.alerts.AlertChannel
import homegap.alerts.AlertDelivery
import homegap.alerts.AlertEngine
import homegap.alerts.AlertEvent
import homegap.alerts.AlertMessages
import homegap.alerts.AlertSender
import homegap.alerts.Severity
import homegap.api.AttentionItemDto
import homegap.api.Health
import homegap.config.ConfigLoader
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One message when a problem starts, one when it ends, and none for a blip. */
class AlertsTest {
    private val minute = 60_000L
    private val hold = 2 * minute

    private fun alert(key: String, parent: String? = null, severity: Severity = Severity.WARNING) =
        Alert(key, Alert.kindOf(key), severity, "Title of $key", "Detail.", since = 0, parent = parent)

    private fun statuses(result: AlertEngine.Result) = result.events.map { "${it.status} ${it.alert.key}" }

    @Test
    fun anAlertSendsAfterItsHoldAndResolvesWhenItEnds() {
        val engine = AlertEngine(hold)
        val down = alert("node:na1:down")
        val first = engine.update(listOf(down), now = 0)
        assertTrue(first.events.isEmpty())
        assertEquals(hold, first.nextDue)
        assertTrue(engine.update(listOf(down), now = hold - 1).events.isEmpty())
        assertEquals(listOf("firing node:na1:down"), statuses(engine.update(listOf(down), now = hold)))
        // It sends one time.
        val later = engine.update(listOf(down), now = 10 * minute)
        assertTrue(later.events.isEmpty())
        assertNull(later.nextDue)
        val end = engine.update(emptyList(), now = 16 * minute)
        assertEquals(listOf("resolved node:na1:down"), statuses(end))
        assertEquals(16 * minute, end.events.single().resolvedAt)
        assertTrue(engine.open.isEmpty())
    }

    @Test
    fun aBlipSendsNothing() {
        val engine = AlertEngine(hold)
        engine.update(listOf(alert("service:wiki:failing")), now = 0)
        assertTrue(engine.update(emptyList(), now = minute).events.isEmpty())
        assertTrue(engine.update(emptyList(), now = 10 * minute).events.isEmpty())
    }

    @Test
    fun aParentCoversTheAlertsThatItCauses() {
        val engine = AlertEngine(hold)
        val node = alert("node:na1:down", severity = Severity.CRITICAL)
        val services = listOf(alert("service:wiki:failing", parent = node.key), alert("service:git:failing", parent = node.key))
        engine.update(listOf(node) + services, now = 0)
        val fired = engine.update(listOf(node) + services, now = hold)
        assertEquals(listOf("firing node:na1:down"), statuses(fired))
        assertEquals(2, fired.events.single().covers)
        // The node is back and one service still fails: that one sends now, because its hold is over.
        val after = engine.update(listOf(services.first()), now = 5 * minute)
        assertEquals(listOf("resolved node:na1:down", "firing service:wiki:failing"), statuses(after))
    }

    @Test
    fun aRepeatSendsAnOpenAlertAgain() {
        val engine = AlertEngine(hold, repeatMs = 60 * minute)
        val down = alert("node:na1:down")
        engine.update(listOf(down), now = 0)
        assertEquals(hold + 60 * minute, engine.update(listOf(down), now = hold).nextDue)
        assertTrue(engine.update(listOf(down), now = 30 * minute).events.isEmpty())
        val again = engine.update(listOf(down), now = hold + 60 * minute).events.single()
        assertTrue(again.firing && again.repeat)
    }

    @Test
    fun aMuteHoldsEachMessageUntilItEnds() {
        val engine = AlertEngine(hold)
        val before = alert("node:na1:down")
        engine.update(listOf(before), now = 0)
        engine.update(listOf(before), now = hold)
        // During the mute, one alert ends and one starts.
        val during = alert("node:as1:down")
        assertTrue(engine.update(listOf(during), now = 10 * minute, muted = true).events.isEmpty())
        assertTrue(engine.update(listOf(during), now = 20 * minute, muted = true).events.isEmpty())
        val after = engine.update(listOf(during), now = 30 * minute)
        assertEquals(listOf("resolved node:na1:down", "firing node:as1:down"), statuses(after))
    }

    @Test
    fun anAlertThatSentBeforeARestartDoesNotSendAgain() {
        val engine = AlertEngine(hold)
        val down = alert("node:na1:down")
        engine.update(listOf(down), now = 0)
        engine.update(listOf(down), now = hold)
        val restarted = AlertEngine(hold, initial = engine.open)
        assertTrue(restarted.update(listOf(down), now = 5 * minute).events.isEmpty())
        // It ended while the orchestrator was down: it resolves.
        val other = AlertEngine(hold, initial = engine.open)
        assertEquals(listOf("resolved node:na1:down"), statuses(other.update(emptyList(), now = 5 * minute)))
    }

    @Test
    fun anAttentionItemIsAnAlertWithALinkToTheDashboard() {
        val item = AttentionItemDto("node:na1:down", Health.DOWN, "Node na1 is down", "no answer", since = 5, route = "nodes", selection = "na1")
        val alert = Alert.of(item, "https://orc.example.net")
        assertEquals("node.down", alert.kind)
        assertEquals(Severity.CRITICAL, alert.severity)
        assertEquals("https://orc.example.net/#nodes/na1", alert.url)
        assertNull(Alert.of(item.copy(severity = Health.DEGRADED), null).url)
        assertEquals("certificates.expiry", Alert.kindOf("certificates:expiry"))
    }

    @Test
    fun aChannelTakesWhatItsRulesPermit() {
        val channel = AlertChannel("mail", AlertChannel.SMTP, only = listOf("node.*", "homelab.*"), except = listOf("node.update"))
        val firing = AlertEvent(AlertEvent.FIRING, alert("node:na1:down"))
        assertTrue(channel.takes(firing))
        assertFalse(channel.takes(AlertEvent(AlertEvent.FIRING, alert("service:wiki:failing"))))
        assertFalse(channel.takes(AlertEvent(AlertEvent.FIRING, alert("node:na1:update"))))
        assertFalse(channel.copy(minSeverity = Severity.CRITICAL).takes(firing))
        assertFalse(channel.copy(sendResolved = false).takes(firing.copy(status = AlertEvent.RESOLVED)))
        // An alert about the channel itself goes to the other channels only.
        val own = AlertEvent(AlertEvent.FIRING, alert(AlertChannel.failingKey("mail")))
        assertFalse(AlertChannel("mail", AlertChannel.SMTP).takes(own))
        assertTrue(AlertChannel("hook", AlertChannel.WEBHOOK).takes(own))
    }

    @Test
    fun aMessageThatFailsGoesAgainAndGivesUpAfterADay() = runTest {
        var time = 0L
        var works = false
        val sent = mutableListOf<String>()
        val sender = AlertSender { channel, events ->
            check(works) { "connection refused" }
            sent += "${channel.name}: ${events.joinToString { it.status }}"
        }
        val delivery = AlertDelivery(sender) { time }
        val channels = listOf(AlertChannel("hook", AlertChannel.WEBHOOK))
        delivery.deliver(channels, listOf(AlertEvent(AlertEvent.FIRING, alert("node:na1:down"))))
        assertEquals(1, delivery.tries)
        assertEquals(minute, delivery.nextRetry())
        assertFalse(delivery.history.first().ok)
        time = minute
        delivery.retry(channels)
        assertEquals(6 * minute, delivery.nextRetry())
        time = 6 * minute
        delivery.retry(channels)
        // Three failures in a row: the channel fails.
        assertEquals(setOf("hook"), delivery.failing())
        works = true
        time = delivery.nextRetry()!!
        delivery.retry(channels)
        assertEquals(listOf("hook: firing"), sent)
        assertNull(delivery.nextRetry())
        assertTrue(delivery.failing().isEmpty())

        works = false
        delivery.deliver(channels, listOf(AlertEvent(AlertEvent.FIRING, alert("node:as1:down"))))
        time += AlertDelivery.GIVE_UP_MS
        delivery.retry(channels)
        assertNull(delivery.nextRetry())
        assertContains(delivery.history.first().error.orEmpty(), "gave up after one day")
    }

    @Test
    fun anErrorOfAChannelNeverShowsItsSecrets() = runTest {
        val channel = AlertChannel(
            name = "hook",
            type = AlertChannel.WEBHOOK,
            url = "https://hooks.example.net/services/T0KEN/secret-path",
            headers = mapOf("Authorization" to "Bearer abcdefgh12345678"),
            password = "smtp-password",
        )
        val sender = AlertSender { target, _ ->
            error("Failed to connect to ${target.url} with Bearer abcdefgh12345678 and smtp-password")
        }
        val delivery = AlertDelivery(sender) { 0 }
        delivery.deliver(listOf(channel), listOf(AlertEvent(AlertEvent.FIRING, alert("node:na1:down"))))
        val error = delivery.history.first().error.orEmpty()
        assertEquals("Failed to connect to hooks.example.net with hooks.example.net and hooks.example.net", error)
        assertEquals("hooks.example.net", channel.target)
    }

    @Test
    fun aResolvedTakesAwayAFiringThatStillWaits() = runTest {
        val sender = AlertSender { _, _ -> error("down") }
        val delivery = AlertDelivery(sender) { 0 }
        val channels = listOf(AlertChannel("hook", AlertChannel.WEBHOOK))
        val down = alert("node:na1:down")
        delivery.deliver(channels, listOf(AlertEvent(AlertEvent.FIRING, down)))
        assertEquals(1, delivery.queue.size)
        delivery.deliver(channels, listOf(AlertEvent(AlertEvent.RESOLVED, down, resolvedAt = 5)))
        // The channel heard nothing of the alert, so it hears nothing of its end.
        assertTrue(delivery.queue.isEmpty())
    }

    @Test
    fun eachWebhookFormatGetsTheBodyThatItsServiceExpects() {
        val event = AlertEvent(AlertEvent.FIRING, alert("node:na1:down", severity = Severity.CRITICAL).copy(url = "https://orc.x/#nodes/na1"), covers = 2)
        val homegap = Json.parseToJsonElement(AlertMessages.webhook(AlertChannel("a", AlertChannel.WEBHOOK), listOf(event)).body).jsonObject
        assertEquals("firing", homegap["status"]!!.jsonPrimitive.content)
        assertEquals("critical", homegap["severity"]!!.jsonPrimitive.content)
        assertEquals("node.down", homegap["kind"]!!.jsonPrimitive.content)
        assertEquals("1970-01-01T00:00:00Z", homegap["since"]!!.jsonPrimitive.content)
        assertEquals(2, homegap["covers"]!!.jsonPrimitive.content.toInt())

        val resolved = event.copy(status = AlertEvent.RESOLVED, resolvedAt = 14 * minute)
        val group = AlertMessages.webhook(AlertChannel("a", AlertChannel.WEBHOOK), listOf(event, resolved))
        assertEquals(2, Json.parseToJsonElement(group.body).jsonObject["alerts"]!!.jsonArray.size)

        val ntfy = AlertMessages.webhook(AlertChannel("a", AlertChannel.WEBHOOK, format = "ntfy"), listOf(event))
        assertEquals("Title of node:na1:down", ntfy.headers["Title"])
        assertEquals("urgent", ntfy.headers["Priority"])
        assertEquals("https://orc.x/#nodes/na1", ntfy.headers["Click"])
        assertContains(ntfy.body, "It covers 2 more")
        val done = AlertMessages.webhook(AlertChannel("a", AlertChannel.WEBHOOK, format = "ntfy"), listOf(resolved))
        assertEquals("Resolved: Title of node:na1:down (14 min)", done.headers["Title"])
        assertEquals("default", done.headers["Priority"])

        val discord = AlertMessages.webhook(AlertChannel("a", AlertChannel.WEBHOOK, format = "discord"), listOf(event))
        assertContains(Json.parseToJsonElement(discord.body).jsonObject["content"]!!.jsonPrimitive.content, "**Title of node:na1:down**")
        val gotify = AlertMessages.webhook(AlertChannel("a", AlertChannel.WEBHOOK, format = "gotify"), listOf(event))
        assertEquals(8, Json.parseToJsonElement(gotify.body).jsonObject["priority"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun theMailOfAResolvedAnswersTheMailOfItsFiring() {
        val channel = AlertChannel(
            name = "mail",
            type = AlertChannel.SMTP,
            host = "smtp.example.net",
            port = 587,
            from = "HomeGAP <homegap@example.net>",
            to = listOf("drew@example.net"),
        )
        val down = alert("node:na1:down").copy(since = 1_794_889_845_000)
        val firing = AlertMessages.mail(channel, listOf(AlertEvent(AlertEvent.FIRING, down)), now = 1_794_889_965_000)
        val id = Regex("Message-ID: (<[^>]+@example.net>)").find(firing)!!.groupValues[1]
        assertContains(firing, "Subject: [HomeGAP] Title of node:na1:down\r\n")
        assertContains(firing, "From: HomeGAP <homegap@example.net>\r\nTo: drew@example.net\r\n")
        assertContains(firing, "Date: Tue, 17 Nov 2026 04:32:45 +0000\r\n")
        val resolved = AlertEvent(AlertEvent.RESOLVED, down, resolvedAt = down.since + 14 * minute)
        val answer = AlertMessages.mail(channel, listOf(resolved), now = down.since + 14 * minute)
        assertContains(answer, "In-Reply-To: $id\r\n")
        assertContains(answer, "Subject: [HomeGAP] Resolved: Title of node:na1:down (14 min)\r\n")
        assertFalse("Message-ID: $id" in answer)
        assertEquals("homegap@example.net", AlertMessages.address(channel.from))
        assertEquals("Thu, 1 Jan 1970 00:00:00 +0000", AlertMessages.date(0))
        assertEquals("Thu, 29 Feb 2024 23:59:59 +0000", AlertMessages.date(1_709_251_199_000))
    }

    @Test
    @Suppress("HttpUrlsUsage")
    fun theConfigChecksEachChannel() {
        val good = "$TEST_CONFIG\nalerts:\n  hold: 5m\n  channels:\n" +
            "    - name: ntfy\n      type: webhook\n      url: https://ntfy.example.net/homegap\n      format: ntfy\n" +
            "    - name: sink\n      type: webhook\n      url: http://alert-sink:8080/hook\n" +
            "    - name: mail\n      type: smtp\n      host: smtp.example.net\n      from: homegap@example.net\n      to: [drew@example.net]\n"
        val config = ConfigLoader.parse(good)
        assertEquals(5 * minute, config.alerts.holdMs)
        assertEquals("ntfy.example.net", config.alerts.channels.first().resolve()?.target)
        assertEquals("smtp.example.net:587", config.alerts.channels.last().resolve()?.target)

        fun errorOf(channel: String) = assertFailsWith<IllegalArgumentException> {
            ConfigLoader.parse("$TEST_CONFIG\nalerts:\n  channels:\n$channel")
        }.message.orEmpty()
        assertContains(errorOf("    - name: a\n      type: webhook\n      url: http://hooks.example.net/x\n"), "must start with https://")
        assertContains(errorOf("    - name: a\n      type: pager\n"), "type must be webhook|smtp")
        assertContains(errorOf("    - name: a\n      type: webhook\n"), "needs url, url_env or url_file")
        assertContains(errorOf("    - name: a\n      type: smtp\n      host: h\n      from: a@b\n"), "to needs a mail address")
        assertContains(errorOf("    - name: a\n      type: smtp\n      host: h\n      from: a@b\n      to: [c@d]\n      username: u\n"), "password_env")
        // A channel whose secret is not set sends nothing, and the config is still valid.
        val secret = ConfigLoader.parse("$TEST_CONFIG\nalerts:\n  channels:\n    - name: a\n      type: webhook\n      url_env: HOMEGAP_TEST_NO_SUCH_VARIABLE\n")
        assertNull(secret.alerts.channels.single().resolve())
    }
}
