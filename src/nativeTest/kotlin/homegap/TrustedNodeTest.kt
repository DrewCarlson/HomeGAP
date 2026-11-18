package homegap

import homegap.acme.CertNames
import homegap.acme.Csr
import homegap.acme.NodeCertificate
import homegap.acme.TrustedCertificate
import homegap.alerts.Alert
import homegap.alerts.AlertEngine
import homegap.api.OutsideCheckDto
import homegap.api.ServiceStatusDto
import homegap.api.StatusSnapshot
import homegap.api.TrustedNodeDto
import homegap.config.AppConfig
import homegap.config.ConfigLoader
import homegap.identity.IdentityStore
import homegap.identity.Keys
import homegap.identity.Signed
import homegap.mesh.TunnelCarrier
import homegap.model.Planner
import homegap.platform.Crypto
import homegap.platform.Files
import homegap.platform.nowMillis
import homegap.provision.MaintenancePage
import homegap.provision.Mesh
import homegap.provision.Trust
import homegap.reconcile.ReconcileLog
import homegap.reconcile.attentionItems
import homegap.signin.SignInServer
import homegap.state.StateStore
import homegap.trust.CheckCode
import homegap.trust.JoinReply
import homegap.trust.TrustedNodes
import homegap.trust.TrustedSetup
import homegap.trust.TrustedStack
import homegap.trust.TrustedStatusPage
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A trusted node joins with an invite, and the owner decides. */
class TrustedNodeTest {
    private class Fixture {
        val root = "/tmp/homegap-trusted-test-${Keys.encode(Crypto.randomBytes(6))}"
        val cfg: AppConfig = ConfigLoader.parse(
            TEST_CONFIG.replace("/tmp/homegap-test", root) + "\ntrusted_nodes:\n  - id: guard\n",
        )
        val identity = IdentityStore("$root/authority", "$root/identity")
        val start = nowMillis()
        var time = start
        val nodes = TrustedNodes(StateStore("$root/state.json"), identity, ReconcileLog()) { time }
        val server = SignInServer("$root/sign-in", "$root/identity", SignInServer.Setup(joinHold = 50.milliseconds))
        val edges = listOf(Mesh.Peer("na1", KEY_A, "10.77.0.10", "203.0.113.10"))
        val ctx = TrustedNodes.Context(cfg, edges, homelabKey = KEY_B)
        val address = TrustedNodes.JoinAddress("https://vpn-join.test.example.net", private = true)

        init {
            identity.publish()
        }

        suspend fun invite(): String = nodes.invite(ctx, "guard", address).token.also { server.reload() }
    }

    private fun app(fixture: Fixture, block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application { with(fixture.server) { module() } }
        block()
    }

    private suspend fun ApplicationTestBuilder.join(token: String, keys: Trust.Keys): HttpResponse =
        client.post("/join/$token/join") { setBody(Signed.JSON.encodeToString(keys)) }

    private suspend fun HttpResponse.reply(): JoinReply = Signed.JSON.decodeFromString(bodyAsText())

    private fun keys(mesh: String = KEY_C) = Trust.Keys(mesh, KEY_D, Keys.newSigningKey().publicKey)

    @Test
    fun aMachineDownloadsItsFilesWithTheTokenOfTheInvite() {
        val fixture = Fixture()
        app(fixture) {
            val token = fixture.invite()
            val script = client.get("/join/$token/install.sh")
            assertEquals(HttpStatusCode.OK, script.status)
            val text = script.bodyAsText()
            assertContains(text, "BASE='https://vpn-join.test.example.net/$token'")
            assertContains(text, fixture.identity.publicKey)
            assertContains(text, "\"node\":\"guard\"")
            for (file in TrustedStack.FILES) assertEquals(HttpStatusCode.OK, client.get("/join/$token/$file").status)
            assertEquals(HttpStatusCode.NotFound, client.get("/join/$token/other.sh").status)
            assertEquals(HttpStatusCode.NotFound, client.get("/join/wrong-token/install.sh").status)
        }
    }

    @Test
    fun theTokenEndsWhenTheJoinRequestArrives() {
        val fixture = Fixture()
        app(fixture) {
            val token = fixture.invite()
            val machine = keys()
            assertEquals(JoinReply.PENDING, join(token, machine).reply().status)

            for (file in TrustedStack.FILES) assertEquals(HttpStatusCode.NotFound, client.get("/join/$token/$file").status)
            assertEquals(HttpStatusCode.NotFound, join(token, keys(mesh = KEY_A)).status)
            // The machine that asked can ask again with the same keys.
            assertEquals(JoinReply.PENDING, join(token, machine).reply().status)
        }
    }

    @Test
    fun theTokenEndsAfterADay() {
        val fixture = Fixture()
        app(fixture) {
            val token = fixture.invite()
            val end = fixture.start + 24.hours.inWholeMilliseconds
            assertEquals(end, fixture.nodes.status(fixture.cfg).single().inviteExpiresAt)
            // After a day, the next pass ends the invite.
            fixture.time += 25.hours.inWholeMilliseconds
            fixture.nodes.plan(fixture.ctx)
            fixture.server.reload()
            assertEquals(HttpStatusCode.NotFound, client.get("/join/$token/install.sh").status)
            assertEquals(HttpStatusCode.NotFound, join(token, keys()).status)
            assertEquals(TrustedNodes.NEW, fixture.nodes.status(fixture.cfg).single().state)
        }
    }

    @Test
    fun theOwnerAcceptsAndTheMachineGetsASignedNetwork() {
        val fixture = Fixture()
        app(fixture) {
            val token = fixture.invite()
            val machine = keys()
            join(token, machine)
            fixture.nodes.takeRequests(fixture.ctx)
            val asked = fixture.nodes.status(fixture.cfg).single()
            assertEquals(TrustedNodes.ASKED, asked.state)
            assertEquals(CheckCode.of(machine), asked.request?.checkCode)
            assertEquals(6, asked.request?.checkCode?.split(' ')?.size)

            fixture.nodes.accept(fixture.ctx, "guard")
            fixture.server.reload()
            val reply = join(token, machine).reply()
            assertEquals(JoinReply.ACCEPTED, reply.status)
            val payload = assertNotNull(Signed.parse(reply.network.orEmpty())?.open(fixture.identity.publicKey))
            val network = Signed.JSON.decodeFromString<Trust.Network>(payload)
            assertEquals("guard", network.node)
            assertEquals("10.77.0.2", network.meshAddress)
            assertEquals("10.78.0.2", network.trustAddress)
            assertEquals("10.78.0.1", network.homelabTrust)
            assertEquals(KEY_B, network.homelabKey)
            assertEquals(fixture.edges, network.edges)
            assertEquals(TrustedNodes.JOINED, fixture.nodes.status(fixture.cfg).single().state)
            // Another machine gets nothing with the token.
            assertEquals(HttpStatusCode.NotFound, join(token, keys(mesh = KEY_A)).status)
        }
    }

    @Test
    fun aNodeThatJoinedIsAPeerOfEachNodeAndHasATunnelToTheHomelab() {
        val fixture = Fixture()
        app(fixture) {
            val token = fixture.invite()
            val machine = keys()
            assertEquals(Trust.Plan(), fixture.nodes.plan(fixture.ctx))
            join(token, machine)
            fixture.nodes.takeRequests(fixture.ctx)
            fixture.nodes.accept(fixture.ctx, "guard")

            val plan = fixture.nodes.plan(fixture.ctx)
            assertEquals(listOf(Mesh.Peer("guard", machine.mesh, "10.77.0.2", endpoint = null)), plan.peers)
            assertEquals(listOf(Mesh.Relay("10.77.0.2", 51822)), plan.relays)
            val peer = assertNotNull(plan.home).peers.single()
            assertEquals(machine.trust, peer.publicKey)
            assertEquals("10.78.0.2", peer.address)
            assertEquals("guard", Signed.JSON.decodeFromString<Trust.State>(peer.state).network.node)
            // The answer of the join keeps its signature while the network is the same.
            fixture.server.reload()
            val signed = assertNotNull(join(token, machine).reply().network)
            fixture.nodes.plan(fixture.ctx)
            fixture.server.reload()
            assertEquals(signed, join(token, machine).reply().network)
        }
    }

    @Test
    fun theOwnerDeclinesAndTheInviteEnds() {
        val fixture = Fixture()
        app(fixture) {
            val token = fixture.invite()
            val machine = keys()
            join(token, machine)
            fixture.nodes.takeRequests(fixture.ctx)
            fixture.nodes.decline(fixture.ctx, "guard")
            fixture.server.reload()

            assertEquals(JoinReply.DECLINED, join(token, machine).reply().status)
            assertEquals(TrustedNodes.DECLINED, fixture.nodes.status(fixture.cfg).single().state)
            assertEquals(Trust.Plan(), fixture.nodes.plan(fixture.ctx))
            assertFailsWith<IllegalStateException> { fixture.nodes.accept(fixture.ctx, "guard") }
        }
    }

    @Test
    fun aNodeThatJoinedTakesNoNewInvite() {
        val fixture = Fixture()
        app(fixture) {
            val token = fixture.invite()
            join(token, keys())
            fixture.nodes.takeRequests(fixture.ctx)
            fixture.nodes.accept(fixture.ctx, "guard")
            assertFailsWith<IllegalStateException> { fixture.invite() }

            fixture.nodes.forget(fixture.ctx, "guard")
            assertEquals(TrustedNodes.NEW, fixture.nodes.status(fixture.cfg).single().state)
            fixture.invite()
        }
    }

    @Test
    fun aRequestWithTheCheckCodeOfTheSetupOverSshNeedsNoOwner() {
        val fixture = Fixture()
        app(fixture) {
            val token = fixture.invite()
            val machine = keys()
            // The setup read this code on the machine that the owner gave it.
            fixture.nodes.setupDone("guard", CheckCode.of(machine), error = null)
            join(token, machine)
            fixture.nodes.takeRequests(fixture.ctx)
            assertEquals(TrustedNodes.JOINED, fixture.nodes.status(fixture.cfg).single().state)
        }
        val early = Fixture()
        app(early) {
            val token = early.invite()
            val machine = keys()
            // The request arrives before the setup read the code on the machine.
            join(token, machine)
            early.nodes.takeRequests(early.ctx)
            assertEquals(TrustedNodes.ASKED, early.nodes.status(early.cfg).single().state)
            early.nodes.setupDone("guard", CheckCode.of(machine), error = null)
            early.nodes.takeRequests(early.ctx)
            assertEquals(TrustedNodes.JOINED, early.nodes.status(early.cfg).single().state)
        }
        val other = Fixture()
        app(other) {
            val token = other.invite()
            other.nodes.setupDone("guard", CheckCode.of(keys()), error = null)
            // Another machine used the invite first: the owner decides.
            join(token, keys(mesh = KEY_A))
            other.nodes.takeRequests(other.ctx)
            assertEquals(TrustedNodes.ASKED, other.nodes.status(other.cfg).single().state)
        }
    }

    @Test
    fun theSetupOverSshRunsTheCommandOfAnInviteAndReadsTheCheckCode() {
        val script = TrustedSetup.script("curl -fsSL https://vpn-join.test.example.net/token/install.sh | sh")
        assertContains(script, "HOMEGAP_TRUSTED_DIR='/opt/homegap-trusted' HOMEGAP_UPDATE_SERVICE=yes")
        assertContains(script, "curl -fsSL https://vpn-join.test.example.net/token/install.sh | sh")
        assertTrue(script.lines().last().startsWith("echo \"CODE=$(cat '/opt/homegap-trusted'/state/check-code)"))
    }

    @Test
    fun aNodeThatServedACertificateStandsInAlsoWhileItDoesNotAnswer() {
        val fixture = Fixture()
        app(fixture) {
            val token = fixture.invite()
            join(token, keys())
            fixture.nodes.takeRequests(fixture.ctx)
            fixture.nodes.accept(fixture.ctx, "guard")
            assertNull(fixture.nodes.standIn(fixture.cfg))

            val status = Trust.Status("guard", "0.1.0", keys(), certificateEnds = 2_000_000_000)
            val file = "${fixture.root}/mesh/${Trust.STATUS_FILE}"
            Files.writeAtomic(file, Signed.JSON.encodeToString(mapOf("guard" to Trust.Reached(status, fixture.time))))
            fixture.nodes.plan(fixture.ctx)
            assertEquals("10.77.0.2", fixture.nodes.standIn(fixture.cfg))

            // The mesh agent of the homelab starts again and has no answer yet.
            Files.writeAtomic(file, Signed.JSON.encodeToString(mapOf("guard" to Trust.Reached(error = "no answer"))))
            fixture.nodes.plan(fixture.ctx)
            assertEquals("10.77.0.2", fixture.nodes.standIn(fixture.cfg))
        }
    }

    @Test
    fun aRequestWithKeysOfAnotherFormIsRefused() {
        val fixture = Fixture()
        app(fixture) {
            val token = fixture.invite()
            val bad = Trust.Keys("not-a-key", KEY_D, Keys.newSigningKey().publicKey)
            assertEquals(HttpStatusCode.BadRequest, join(token, bad).status)
            // A refused request does not end the token.
            assertEquals(HttpStatusCode.OK, client.get("/join/$token/install.sh").status)
        }
    }

    @Test
    fun theJoinHasANameOfItsOwnOnlyBehindAFrontDoorThatTheNodesPassThrough() {
        val cfg = ConfigLoader.parse("$TEST_CONFIG\nsign_in:\n  url: https://vpn.test.example.net\n")
        val fallback = assertNotNull(TrustedNodes.joinAddress(cfg, plan = null))
        assertEquals("https://vpn.test.example.net/join", fallback.base)
        assertFalse(fallback.private)
        assertNull(TrustedNodes.joinHost(cfg, plan = null))
        assertNull(TrustedNodes.joinAddress(testConfig(), plan = null))

        val named = ConfigLoader.parse("$TEST_CONFIG\nsign_in:\n  join_host: join.test.example.net\n")
        assertEquals("join.test.example.net", TrustedNodes.joinHost(named, plan = null))
    }

    @Test
    fun aNodeCarriesTheTunnelOfATrustedNodeToTheHomelab() {
        val script = Mesh.forwardScript("10.77.0.1", emptyList(), relays = listOf(Mesh.Relay("10.77.0.2", 51822)))
        val rule = "-A HG-RAW -i hg-mesh -s 10.77.0.2 -p udp -m addrtype --dst-type LOCAL --dport 51822"
        assertContains(script, "$rule -j DNAT --to-destination 10.77.0.1:51822")
        assertFalse("10.77.0.2" in Mesh.forwardScript("10.77.0.1", emptyList()))
    }

    @Test
    fun theNamespaceOfATrustedNodeTakesOnlyTheStateOfTheHomelab() {
        val rules = Trust.firewall(network())
        assertContains(rules, "-A HG-IN -i hg-trust -s 10.78.0.1 -p tcp --dport 8093 -j ACCEPT")
        // A node sends the names that it passes through to the Traefik of the stack.
        assertContains(rules, "-A HG-IN -i hg-mesh -s 10.77.0.10 -p tcp --dport 443 -j ACCEPT")
        assertContains(rules, "-A HG-IN -j DROP")
        assertContains(rules, "-A HG-FWD -j DROP")
        // And the requests for the status page, which the node ends TLS for.
        assertContains(rules, "-A HG-IN -i hg-mesh -s 10.77.0.10 -p tcp --dport 8096 -j ACCEPT")
        assertEquals(4, rules.lines().count { "--dport" in it })
    }

    @Test
    fun aNodeSendsItsPassthroughNamesToTheTrustedNodeWhileTheHomelabIsAway() {
        val git = container("git", "homegap.expose" to "git.test.example.net", "homegap.protocol" to "https")
        val wiki = container("wiki", "homegap.expose" to "wiki.test.example.net", "homegap.port" to "80")
        val plan = Planner.plan(testConfig(), listOf(TRAEFIK, git, wiki))
        val desired = plan.nodes.getValue("na1")
        // The wildcard of the front door covers the name of the git service.
        assertEquals(listOf("test.example.net", "*.test.example.net"), CertNames.trusted(plan))

        // With no trusted node, the node closes each connection for a passthrough name.
        val closed = yamlToJson(MaintenancePage.routes(desired)).jsonObject["tcp"]!!.jsonObject
        assertContains(closed["services"].toString(), "127.0.0.1:9")
        assertFalse("trusted" in MaintenancePage.probes(desired))
        assertFalse("tcp" in MaintenancePage.trustedRoutes(desired))

        val standIn = desired.copy(standIn = "10.77.0.2")
        val tcp = yamlToJson(MaintenancePage.trustedRoutes(standIn)).jsonObject["tcp"]!!.jsonObject
        assertContains(tcp["services"].toString(), "10.77.0.2:443")
        val routers = tcp["routers"]!!.jsonObject
        assertTrue(routers.values.all { "\"passthrough\":true" in it.toString() }, "the node ends no TLS")
        // The page of the node for the names that it terminates is the same in both files.
        val own = yamlToJson(MaintenancePage.routes(desired)).jsonObject["http"]
        assertEquals(own, yamlToJson(MaintenancePage.trustedRoutes(standIn)).jsonObject["http"])
        val probe = Json.parseToJsonElement(MaintenancePage.probes(standIn)).jsonObject["trusted"]!!.jsonArray.single()
        assertEquals("10.77.0.2:443", probe.jsonObject["address"]!!.jsonPrimitive.content)
    }

    @Test
    fun aNodeSendsTheStatusPageToTheTrustedNodeWhileTheHomelabIsAway() {
        val cfg = ConfigLoader.parse("$TEST_CONFIG\nstatus_page:\n  enabled: true\n")
        val desired = Planner.plan(cfg, listOf(TRAEFIK)).nodes.getValue("na1")
        val own = yamlToJson(MaintenancePage.routes(desired)).jsonObject["http"]!!.jsonObject
        assertFalse("homegap-status-away" in own["routers"]!!.jsonObject)

        val http = yamlToJson(MaintenancePage.trustedRoutes(desired.copy(standIn = "10.77.0.2"))).jsonObject["http"]!!.jsonObject
        val router = http["routers"]!!.jsonObject["homegap-status-away"]!!.jsonObject
        val rule = router["rule"]!!.jsonPrimitive.content
        assertEquals("Host(`status.test.example.net`) || Host(`status-na1.test.example.net`)", rule)
        // The node ends TLS for the name, and the request goes over the mesh.
        assertTrue(router["tls"]!!.jsonObject.isEmpty())
        assertContains(http["services"]!!.jsonObject["homegap-status-away"].toString(), "http://10.77.0.2:8096")
        assertContains(Trust.firewall(network()), "-A HG-IN -i hg-mesh -s 10.77.0.10 -p tcp --dport 8096 -j ACCEPT")
    }

    @Test
    fun theStatusPageOfTheTrustedNodeSaysSinceWhenTheHomelabIsAway() {
        val page = Trust.StatusPage("Status <of> home", "test.example.net")
        val links = listOf(Trust.Link("na1", handshakeAt = 1_794_889_900), Trust.Link("as1", handshakeAt = 0))
        val away = TrustedStatusPage.View(page, "guard", awaySince = 1_794_889_845_000, heardAt = 1_794_889_845_000, links = links)
        val html = TrustedStatusPage.render(away, now = 1_794_889_960_000)
        assertContains(html, "test.example.net does not answer")
        assertContains(html, "away since 2026-11-17 04:30 UTC")
        assertContains(html, "<b>na1</b><span class=\"ok\">answers</span>")
        assertContains(html, "<b>as1</b><span class=\"down\">no answer</span>")
        assertContains(html, "Status &lt;of&gt; home")
        assertContains(html, "Served by guard")
        assertFalse("<script" in html)
        val back = TrustedStatusPage.View(page, "guard", awaySince = null, heardAt = 1_794_889_950_000, links = links)
        assertContains(TrustedStatusPage.render(back, now = 1_794_889_960_000), "test.example.net answers")
    }

    @Test
    fun aNameThatFailsFromOutsideIsAnAttentionItem() {
        fun check(name: String, node: String, ok: Boolean) = OutsideCheckDto(name, node, ok, error = "timed out".takeIf { !ok })
        val joined = TrustedNodeDto("guard", "joined", reachable = true, reachedAt = 1000, checkedAt = 1000)
        fun items(checks: List<OutsideCheckDto>, at: Long = 2000): List<String> {
            val snapshot = StatusSnapshot(at, "0.1.0", dryRun = false, project = "p", domain = "d", paused = false)
                .copy(trustedNodes = listOf(joined.copy(checks = checks)))
            return attentionItems(snapshot, emptyMap()).map { it.id }
        }
        val one = listOf(check("wiki.d", "na1", ok = false), check("git.d", "na1", ok = true), check("wiki.d", "as1", ok = true))
        assertEquals(listOf("outside:wiki.d:na1"), items(one))
        // No name answers through the node: one item for the node.
        val all = listOf(check("wiki.d", "na1", ok = false), check("git.d", "na1", ok = false), check("wiki.d", "as1", ok = true))
        assertEquals(listOf("outside:na1"), items(all))
        assertTrue(items(one.map { it.copy(ok = true) }).isEmpty())
        // The homelab sees the same service fail from inside: the item from outside folds under it.
        val wiki = Json.decodeFromString<ServiceStatusDto>(
            """{"key":"wiki","container":"wiki","hostname":"wiki.d","wildcard":false,"protocol":"http","tls":"terminate",""" +
                """"access":"public","regions":[],"kind":"http","paused":false,""" +
                """"perNode":[{"nodeId":"na1","health":"DOWN"},{"nodeId":"as1","health":"DOWN"}]}""",
        )
        val both = StatusSnapshot(2000, "0.1.0", dryRun = false, project = "p", domain = "d", paused = false)
            .copy(services = listOf(wiki), trustedNodes = listOf(joined.copy(checks = one)))
        val folded = attentionItems(both, emptyMap())
        val inside = folded.single { it.id.startsWith("service:wiki:") }
        assertEquals(inside.id, folded.single { it.id == "outside:wiki.d:na1" }.parent)
        // One message goes out, and it covers the other item.
        val alerts = folded.map { Alert.of(it, null) }
        val engine = AlertEngine(holdMs = 0)
        val sent = engine.update(alerts, now = 1).events
        assertEquals(listOf(inside.id), sent.map { it.alert.key })
        assertEquals(1, sent.single().covers)
        // A round that is ten minutes old says nothing.
        assertTrue(items(one, at = 1000 + 10 * 60_000).isEmpty())
    }

    @Test
    fun theHomelabOrdersACertificateForTheRequestOfTheTrustedNode() {
        val certificate = TrustedCertificate(tmpPath("trusted-cert"), NodeCertificate(tmpPath("node-cert")))
        val names = listOf("test.example.net", "*.test.example.net")
        val request = Trust.Request(names, Csr.create(Keys.newSigningKey(), names))
        val directory = "https://acme.example/dir"
        assertEquals("there is no certificate", certificate.due(null, request, directory, nowSeconds = 0))
        val hash = TrustedCertificate.hashOf(request)
        val record = TrustedCertificate.Record(names, directory, "cert", notBefore = 0, notAfter = 900, request = hash)
        assertNull(certificate.due(record, request, directory, nowSeconds = 599))
        assertEquals("it expires soon", certificate.due(record, request, directory, nowSeconds = 600))
        val other = Trust.Request(names, Csr.create(Keys.newSigningKey(), names))
        assertEquals("the trusted node has a new key", certificate.due(record, other, directory, nowSeconds = 0))
        val more = request.copy(names = names + "git.test.example.net")
        assertEquals("the names changed", certificate.due(record, more, directory, nowSeconds = 0))
        // The homelab has no certificate for a request that it did not order for.
        assertNull(certificate.certificate("guard", request))
    }

    @Test
    fun theTunnelOfATrustedNodeGoesToTheMeshAddressOfANode() {
        val config = Trust.nodeConfig(network(), "private", via = "na1")
        assertContains(config, "Endpoint = 10.77.0.10:51822")
        assertContains(config, "AllowedIPs = 10.78.0.1/32")
        assertFalse("Endpoint" in Trust.nodeConfig(network(), "private", via = null))
        // The homelab names no endpoint: it answers where a packet came from.
        assertFalse("Endpoint" in Trust.config("private", 51822, listOf(Trust.Peer(KEY_C, "10.78.0.2"))))
    }

    @Test
    fun theHomelabTakesTheTunnelFromTheMeshAndOpensConnectionsIntoIt() {
        val trust = Trust.HomeSpec("10.78.0.0/24", 51822, "10.78.0.1", emptyList())
        val spec = Mesh.AgentSpec("10.77.0.0/24", 51821, "10.77.0.1", emptyList(), emptyList(), trust = trust)
        val rules = Mesh.firewallRules(spec)
        assertContains(rules, "-A HG-IN -i hg-mesh -p udp --dport 51822 -j ACCEPT")
        assertContains(rules, "-A HG-OUT -o hg-trust -j ACCEPT")
        assertFalse("hg-trust" in Mesh.firewallRules(spec.copy(trust = null)))
    }

    @Test
    fun theTrustedNodeKeepsItsCarrierWhileTheTunnelWorks() {
        var time = 0L
        val carrier = TunnelCarrier(45.seconds) { time }
        assertNull(carrier.choose(emptyList(), linked = false))
        assertEquals("as1", carrier.choose(listOf("as1", "na1"), linked = false))
        time += 30_000
        assertEquals("as1", carrier.choose(listOf("as1", "na1"), linked = false))
        // The homelab does not reach as1: after the patience, the next node.
        time += 20_000
        assertEquals("na1", carrier.choose(listOf("as1", "na1"), linked = false))
        time += 120_000
        assertEquals("na1", carrier.choose(listOf("as1", "na1"), linked = true))
        // The carrier lost its link: the other node at once.
        assertEquals("as1", carrier.choose(listOf("as1"), linked = true))
        // With one node, there is nothing to change to.
        time += 120_000
        assertEquals("as1", carrier.choose(listOf("as1"), linked = false))
    }

    @Test
    fun aLinkIsAliveWhileItsHandshakeIsYoung() {
        val peers = listOf(
            Mesh.PeerStatus(KEY_A, null, latestHandshake = 1000, rxBytes = 0, txBytes = 0),
            Mesh.PeerStatus(KEY_B, null, latestHandshake = 700, rxBytes = 0, txBytes = 0),
            Mesh.PeerStatus(KEY_C, null, latestHandshake = 0, rxBytes = 0, txBytes = 0),
        )
        val ids = mapOf(KEY_A to "na1", KEY_B to "as1", KEY_C to "eu1")
        assertEquals(listOf("na1"), TunnelCarrier.alive(peers, ids, nowSeconds = 1100))
    }

    @Test
    fun anUpdateCanOnlyNameTheRepositoriesOfTheInstall() {
        assertEquals("ghcr.io/drewcarlson/homegap", TrustedStack.repository("ghcr.io/drewcarlson/homegap:0.1.0"))
        assertEquals("localhost:5000/homegap", TrustedStack.repository("localhost:5000/homegap"))
        assertEquals("docker.io/traefik", TrustedStack.repository("docker.io/traefik@sha256:abc"))
        val images = TrustedStack.Images("homegap:e2e", "docker.io/traefik:v3.7.16", revision = "abc")
        assertEquals("HOMEGAP_IMAGE=homegap\nTRAEFIK_IMAGE=docker.io/traefik\n", images.repositories())
        assertContains(images.env(), "HOMEGAP_REVISION=abc")
    }

    @Test
    fun theConfigTakesOneTrustedNodeWithAnIdOfItsOwn() {
        val two = "$TEST_CONFIG\ntrusted_nodes:\n  - id: guard\n  - id: other\n"
        assertContains(assertFailsWith<IllegalArgumentException> { ConfigLoader.parse(two) }.message.orEmpty(), "1 trusted node")
        val same = "$TEST_CONFIG\ntrusted_nodes:\n  - id: na1\n"
        assertContains(assertFailsWith<IllegalArgumentException> { ConfigLoader.parse(same) }.message.orEmpty(), "duplicate")
        val overlap = "$TEST_CONFIG\nmesh:\n  trust_subnet: 10.77.0.0/26\n"
        assertContains(assertFailsWith<IllegalArgumentException> { ConfigLoader.parse(overlap) }.message.orEmpty(), "overlap")
        assertTrue(ConfigLoader.parse("$TEST_CONFIG\ntrusted_nodes:\n  - id: guard\n").trustedNode("guard") != null)
    }

    private fun network() = Trust.Network(
        node = "guard",
        meshSubnet = "10.77.0.0/24",
        meshPort = 51821,
        meshAddress = "10.77.0.2",
        edges = listOf(Mesh.Peer("na1", KEY_A, "10.77.0.10", "203.0.113.10")),
        trustSubnet = "10.78.0.0/24",
        trustPort = 51822,
        trustAddress = "10.78.0.2",
        homelabTrust = "10.78.0.1",
        homelabKey = KEY_B,
    )

    private companion object {
        const val KEY_A = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        const val KEY_B = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB="
        const val KEY_C = "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC="
        const val KEY_D = "DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD="
    }
}
