package homegap

import homegap.identity.IdentityStore
import homegap.identity.Keys
import homegap.identity.Signed
import homegap.platform.Crypto
import homegap.platform.Files
import homegap.signin.Connection
import homegap.signin.Device
import homegap.signin.DnsConfig
import homegap.signin.ExitNode
import homegap.signin.ExitResource
import homegap.signin.SignIn
import homegap.signin.SignInServer
import homegap.signin.Site
import homegap.signin.TunnelGateway
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

class ControlSocketTest {
    private val root = "/tmp/homegap-control-test-${Keys.encode(Crypto.randomBytes(6))}"
    private val key = "prC0ViSqZD8cjD3aVDH34ZtyhCdYCCqb7pZb1jPNcTM="
    private val homeSite = site(1, "homelab", host = "vpn.example.net", address = "100.90.0.1")
    private val exitSite = site(11, "us-virginia", host = "203.0.113.11", address = "100.90.255.11")

    private fun site(id: Int, name: String, host: String, address: String) = Site(
        siteId = id,
        name = name,
        endpoint = "$host:$PORT",
        publicKey = key,
        serverIP = address,
        serverPort = PORT,
    )

    /** A gateway that starts the tunnel with the peer of the homelab. The exit gets the key later. */
    private inner class Gateway(override val home: Boolean = false) : TunnelGateway {
        val changed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var exitSites = listOf(exitSite)
        var resolvers = listOf("9.9.9.10:53")
        var known = true
        var denied = emptySet<Int>()

        /** Gets an element each time the server reads the DNS settings, which is the last step of an update. */
        val reads = Channel<Unit>(Channel.UNLIMITED)

        override val changes: Flow<Unit> get() = changed

        override val exitsKnown: Boolean get() = known

        override fun deniedExits(roles: List<String>, exits: Set<Int>?): Set<Int> = exits?.intersect(denied) ?: denied

        /** Tells the server of a change and waits until the server sent what follows from it. */
        suspend fun change() {
            generateSequence { reads.tryReceive().getOrNull() }.count()
            changed.emit(Unit)
            withTimeout(10.seconds) { reads.receive() }
        }

        override fun exitNodes(): List<ExitNode> = listOf(ExitNode(1, "homelab", "vpn.example.net"))

        override fun exits(roles: List<String>): List<ExitResource> = exitSites.filter { it.siteId !in denied }.map {
            ExitResource(it.siteId, "exit-${it.name}", "Exit via ${it.name}", listOf(it.siteId), listOf(it.name))
        }

        override suspend fun admit(device: Device, publicKey: String, node: String?): Connection =
            Connection(listOf(homeSite), settings())

        override fun exitSites(device: Device, publicKey: String): List<Site> = exitSites

        override fun dns(device: Device): DnsConfig? = settings().also { reads.trySend(Unit) }

        private fun settings(): DnsConfig? =
            DnsConfig(resolvers, overrideDns = true, tunnelDns = true).takeIf { resolvers.isNotEmpty() }
    }

    /** Proves that the server sent no message: the answer to a ping is the next one. */
    private suspend fun DefaultClientWebSocketSession.nothingCame() {
        say("olm/ping", "{}")
        assertEquals("pong", next().first)
    }

    /** Starts a sign-in with [gateway] and one machine, and runs [block] with the address of its control socket. */
    private fun served(gateway: Gateway, block: suspend HttpClient.(String) -> Unit) {
        val store = IdentityStore("$root/authority", "$root/identity")
        val (machine, secret) = store.createMachine("backup server", listOf("Member"))
        val server = SignInServer("$root/sign-in", "$root/identity", role = SignInServer.Role(gateway = { gateway }))
        store.setIssuer(SignIn.ISSUER, Files.readText("$root/sign-in/${SignIn.PUBLIC_KEY_FILE}").trim())
        server.reload()
        // The test host of Ktor has no WebSocket on this platform, so the server listens on a port.
        val engine = embeddedServer(CIO, port = 0, host = LOOPBACK) { with(server) { module() } }
        val client = HttpClient(io.ktor.client.engine.cio.CIO) { install(WebSockets) }
        runBlocking {
            engine.startSuspend()
            val port = engine.engine.resolvedConnectors().first().port
            val granted = client.post("http://$LOOPBACK:$port/api/v1/auth/olm/get-token") {
                setBody("""{"olmId":"${machine.id}","secret":"$secret"}""")
            }
            val token = Signed.JSON.decodeFromString<JsonObject>(granted.bodyAsText())["data"]!!
                .jsonObject["token"]!!.jsonPrimitive.content
            client.block("ws://$LOOPBACK:$port/api/v1/ws?token=$token")
            client.close()
            engine.stopSuspend(gracePeriodMillis = 0, timeoutMillis = STOP_TIMEOUT)
        }
    }

    /** Starts the tunnel of the app and reads the messages of the start. */
    private suspend fun DefaultClientWebSocketSession.startTunnel() {
        say("olm/wg/register", """{"publicKey":"$key","olmVersion":"1.11.2","agentVersion":"0.24.3"}""")
        val (started, connect) = next()
        assertEquals("olm/wg/connect", started)
        assertEquals(1, connect["sites"]!!.jsonArray.single().jsonObject["siteId"]!!.jsonPrimitive.int)
        assertEquals("""["9.9.9.10:53"]""", connect["dnsConfig"]!!.jsonObject["upstreamDns"].toString())
        // The exit has the key only after the admission.
        val (added, late) = next()
        assertEquals("olm/wg/peer/add" to 11, added to late["siteId"]!!.jsonPrimitive.int)
        nothingCame()
    }

    /** Runs [block] on the control connection of a machine, after the start of its tunnel. */
    private fun connected(gateway: Gateway, block: suspend DefaultClientWebSocketSession.() -> Unit) =
        served(gateway) { address ->
            webSocket(address) {
                startTunnel()
                block()
            }
        }

    private suspend fun DefaultClientWebSocketSession.say(type: String, data: String) =
        send(Frame.Text("""{"type":"$type","data":$data}"""))

    /** The next message of the server: its type and its data. */
    private suspend fun DefaultClientWebSocketSession.next(): Pair<String, JsonObject> = withTimeout(10.seconds) {
        val message = Signed.JSON.decodeFromString<JsonObject>((incoming.receive() as Frame.Text).readText())
        message["type"]!!.jsonPrimitive.content to message["data"]!!.jsonObject
    }

    private suspend fun DefaultClientWebSocketSession.nextText(): Pair<String, String> =
        next().let { it.first to it.second.toString() }

    @Test
    fun theAppGetsThePeerThatItAsksForAndACancelForOneThatItCannotHave() = connected(Gateway()) {
        say("olm/wg/server/peer/add", """{"siteId":11,"chainId":"c1"}""")
        val (type, peer) = next()
        assertEquals("olm/wg/peer/add", type)
        assertEquals("c1", peer["chainId"]!!.jsonPrimitive.content)
        assertEquals("203.0.113.11:$PORT", peer["endpoint"]!!.jsonPrimitive.content)
        assertEquals(PEER_FIELDS, peer.keys)

        say("olm/wg/server/peer/add", """{"siteId":99,"chainId":"c2"}""")
        assertEquals("olm/wg/peer/chain/cancel" to """{"chainId":"c2"}""", nextText())
        say("olm/wg/server/peer/init", """{"resourceId":"nas","chainId":"c3"}""")
        assertEquals("olm/wg/peer/chain/cancel" to """{"chainId":"c3"}""", nextText())
    }

    @Test
    fun theAppLosesThePeerOfAnExitThatIsGoneAndGetsItAgainWhenItReturns() {
        val gateway = Gateway()
        connected(gateway) {
            // A server that cannot read the exits keeps them as they are.
            gateway.known = false
            gateway.exitSites = emptyList()
            gateway.change()
            nothingCame()

            // The exit stays selected in the app, so the app uses it again when the peer returns.
            gateway.known = true
            gateway.change()
            assertEquals("olm/wg/peer/remove" to """{"siteId":11}""", nextText())
            nothingCame()

            gateway.exitSites = listOf(exitSite)
            gateway.change()
            val (type, peer) = next()
            assertEquals("olm/wg/peer/add" to 11, type to peer["siteId"]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun theAppStopsTheUseOfAnExitThatItsUserCanNoLongerSelect() {
        val gateway = Gateway()
        connected(gateway) {
            gateway.denied = setOf(11)
            gateway.change()
            assertEquals("olm/wg/gateway/disable" to """{"siteResourceId":11}""", nextText())
            gateway.change()
            nothingCame()
        }
    }

    @Test
    fun theAppGetsNewDnsServersWithoutANewTunnel() {
        val gateway = Gateway()
        connected(gateway) {
            gateway.change()
            nothingCame()

            gateway.resolvers = listOf("1.1.1.1:53")
            gateway.change()
            val changed = """{"upstreamDns":["1.1.1.1:53"],"overrideDns":true,"tunnelDns":true}"""
            assertEquals("olm/wg/dns/update" to changed, nextText())

            // The app keeps the settings that answer the private names.
            gateway.resolvers = emptyList()
            gateway.change()
            assertEquals("olm/wg/dns/update" to """{"tunnelDns":false}""", nextText())
        }
    }

    @Test
    fun anAppThatKeepsItsTunnelGetsWhatChangedWhileItWasAway() {
        val gateway = Gateway(home = true)
        served(gateway) { address ->
            webSocket(address) { startTunnel() }
            gateway.resolvers = listOf("1.1.1.1:53")
            gateway.denied = setOf(11)
            webSocket(address) {
                val (type, sync) = next()
                assertEquals("olm/sync", type)
                assertEquals(1, sync["sites"]!!.jsonArray.single().jsonObject["siteId"]!!.jsonPrimitive.int)
                val servers = """{"upstreamDns":["1.1.1.1:53"],"overrideDns":true,"tunnelDns":true}"""
                assertEquals("olm/wg/dns/update" to servers, nextText())
                assertEquals("olm/wg/gateway/disable" to """{"siteResourceId":11}""", nextText())
            }
        }
    }

    private companion object {
        const val PORT = 51840
        const val LOOPBACK = "127.0.0.1"
        const val STOP_TIMEOUT = 1000L
        val PEER_FIELDS = setOf(
            "siteId",
            "name",
            "endpoint",
            "publicKey",
            "serverIP",
            "serverPort",
            "remoteSubnets",
            "aliases",
            "chainId",
        )
    }
}
