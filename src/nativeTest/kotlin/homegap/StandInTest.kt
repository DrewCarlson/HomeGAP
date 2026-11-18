package homegap

import homegap.acme.CertNames
import homegap.config.AppConfig
import homegap.config.ConfigLoader
import homegap.model.HomelabServices
import homegap.model.Planner
import homegap.model.SignInAway
import homegap.provision.NodeTemplates
import homegap.provision.Trust
import homegap.provision.HomelabTraefik
import homegap.provision.MaintenancePage
import homegap.provision.Mesh
import homegap.trust.StandIn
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

/** Who signs devices in while the homelab is away, and who ends TLS for the name of the sign-in. */
class StandInTest {
    private fun config(standIn: String? = null) = ConfigLoader.parse(
        "$TEST_CONFIG\nsign_in:\n  url: https://vpn.test.example.net\n" + standIn?.let { "  stand_in: $it\n" }.orEmpty(),
    )

    private fun plan(config: AppConfig) = Planner.plan(config, listOf(TRAEFIK) + HomelabServices.containers(config, null))

    private val ready = StandIn.Facts(joined = true, ready = true, provider = true)

    @Test
    fun withNoTrustedNodeTheNodesStandInAsBefore() {
        val cfg = config()
        val none = StandIn.Facts(joined = false, ready = false, provider = true)
        assertEquals(StandIn.Mode(StandIn.EDGES, passthrough = false), StandIn.resolve(cfg, plan(cfg), none))
        // A trusted node that serves no certificate yet changes nothing.
        val joined = StandIn.Facts(joined = true, ready = false, provider = true)
        assertEquals(StandIn.Mode(StandIn.EDGES, passthrough = false), StandIn.resolve(cfg, plan(cfg), joined))
    }

    @Test
    fun aTrustedNodeThatIsReadyTakesTheSignInFromTheNodes() {
        val cfg = config()
        assertEquals(StandIn.Mode(StandIn.TRUSTED, passthrough = true), StandIn.resolve(cfg, plan(cfg), ready))
        // The owner can keep the sign-in on the nodes.
        val edges = config("edges")
        assertEquals(StandIn.Mode(StandIn.EDGES, passthrough = false), StandIn.resolve(edges, plan(edges), ready))
    }

    @Test
    fun theNodesPassTheSignInThroughOnlyIfTheHomelabCanEndItsTls() {
        val cfg = config("trusted")
        val unread = StandIn.Facts(joined = true, ready = true, provider = false)
        // A node still ends TLS, and only the part for an outage goes to the trusted node.
        val blocked = StandIn.resolve(cfg, plan(cfg), unread)
        assertEquals(StandIn.TRUSTED, blocked.authority)
        assertFalse(blocked.passthrough)
        assertContains(blocked.note.orEmpty(), "does not read its routes")
        val nobody = StandIn.Facts(joined = false, ready = false, provider = false)
        assertEquals(StandIn.EDGES, StandIn.resolve(cfg, plan(cfg), nobody).authority)

        // A front door that the nodes terminate gives no way to pass a name through.
        val door = container("traefik", "homegap.expose" to "test.example.net", "homegap.wildcard" to "true", "homegap.port" to "80")
        val terminated = Planner.plan(cfg, listOf(door) + HomelabServices.containers(cfg, null))
        val mode = StandIn.resolve(cfg, terminated, ready)
        assertEquals(StandIn.Mode(StandIn.TRUSTED, passthrough = false, note = mode.note), mode)
        assertContains(mode.note.orEmpty(), "no wildcard front door in passthrough mode")
        // The automatic mode says nothing: it keeps what worked before.
        val auto = config()
        assertNull(StandIn.resolve(auto, Planner.plan(auto, listOf(door) + HomelabServices.containers(auto, null)), ready).note)
    }

    @Test
    fun withNoneNobodySignsADeviceInDuringAnOutage() {
        val cfg = config("none")
        assertEquals(StandIn.Mode(StandIn.NONE, passthrough = true), StandIn.resolve(cfg, plan(cfg), ready))
        val unread = StandIn.Facts(joined = false, ready = false, provider = false)
        assertEquals(StandIn.Mode(StandIn.NONE, passthrough = false), StandIn.resolve(cfg, plan(cfg), unread))
        assertFailsWith<IllegalArgumentException> { config("sometimes") }
    }

    @Test
    fun withTheSignInAtHomeANodeHoldsNoCertificateForItsName() {
        val cfg = config()
        val before = plan(cfg)
        assertContains(CertNames.of(cfg, before), "vpn.test.example.net")
        val atHome = Planner.plan(cfg, listOf(TRAEFIK))
        assertFalse("vpn.test.example.net" in CertNames.of(cfg, atHome))
        // The wildcard of the front door takes the name, as an encrypted stream.
        val route = atHome.nodes.getValue("na1").sniRoutes.single { it.wildcardOf == "test.example.net" }
        assertFalse("vpn.test.example.net" in route.excludeHosts)
        assertTrue(HomelabServices.containers(cfg, null).isNotEmpty())
    }

    @Test
    fun onTheWayBackToTheNodesTheirCertificateGetsTheNameFirst() {
        val cfg = config()
        val atHome = Planner.plan(cfg, listOf(TRAEFIK))
        assertFalse("vpn.test.example.net" in CertNames.of(cfg, atHome))
        val pending = atHome.copy(pendingCertNames = listOf("vpn.test.example.net"))
        assertContains(CertNames.of(cfg, pending), "vpn.test.example.net")
        assertEquals("sign-in", CertNames.entries(cfg, pending).single { it.name == "vpn.test.example.net" }.reason)
        // The nodes still pass the name through: they have no route that ends TLS for it.
        assertTrue(pending.nodes.getValue("na1").httpResources.none { it.fullDomain == "vpn.test.example.net" })
    }

    @Test
    fun theTraefikOfTheHomelabRoutesTheSignInWhileTheNodesPassItThrough() {
        val signIn = HomelabTraefik.SignIn("vpn.test.example.net", "http://homegap-sign-in:8090")
        val http = HomelabTraefik.dynamicConfig(emptyList(), HomelabTraefik.Pages(emptyList(), ""), HomelabTraefik.Own(signIn = signIn))
        val router = assertNotNull(http["http"]?.jsonObject?.get("routers")?.jsonObject?.get(HomelabTraefik.SIGN_IN)).jsonObject
        assertContains(router.toString(), "Host(`vpn.test.example.net`)")
        assertContains(http.toString(), "http://homegap-sign-in:8090")
        // The name is then no name of the nodes only: no 421 for it.
        val cfg = config()
        val names = HomelabTraefik.nodeOnlyNames(Planner.plan(cfg, listOf(TRAEFIK)), clientHost = null, homelabRouters = null)
        assertFalse("vpn.test.example.net" in names)
    }

    @Test
    fun aNodeThatEndsTlsForTheSignInSendsItToTheTrustedNodeDuringAnOutage() {
        val cfg = config()
        val desired = plan(cfg).nodes.getValue("na1")
        assertFalse("failover" in NodeTemplates.dynamicRoutes(desired))
        val away = desired.copy(signInAway = SignInAway("vpn.test.example.net", "http://10.77.0.2:8095"))
        val services = yamlToJson(NodeTemplates.dynamicRoutes(away)).jsonObject["http"]!!.jsonObject["services"]!!.jsonObject
        assertContains(services.toString(), "failover")
        assertContains(services["homegap-node-control"].toString(), "http://10.77.0.2:8095")
        // The maintenance page of the node leaves the name to that second place.
        val covered = away.copy(maintenanceHosts = away.maintenanceHosts + listOf("vpn.test.example.net", "wiki.test.example.net"))
        val page = yamlToJson(MaintenancePage.routes(covered)).jsonObject["http"]!!.jsonObject["routers"]!!.jsonObject
        val rule = page["homegap-maintenance"]!!.jsonObject["rule"]!!.jsonPrimitive.content
        assertContains(rule, "!Host(`vpn.test.example.net`)")
        assertFalse("|| Host(`vpn.test.example.net`)" in rule || "(Host(`vpn.test.example.net`)" in rule)
        // The trusted node takes the sign-in from the mesh address of each node.
        val network = Trust.Network("guard", "10.77.0.0/24", 51821, "10.77.0.2", listOf(Mesh.Peer("na1", "k", "10.77.0.10", "203.0.113.10")), "10.78.0.0/24", 51822, "10.78.0.2", "10.78.0.1", "k")
        assertContains(Trust.firewall(network), "-A HG-IN -i hg-mesh -s 10.77.0.10 -p tcp --dport 8095 -j ACCEPT")
    }

    @Test
    fun theExitOfANodeTakesDevicesFromTheTrustedNodeThatStandsIn() {
        val exit = Mesh.NodeExit("100.90.0.0/16", "100.90.255.10", 51840, "10.77.0.10:8091", "10.77.0.1")
        val accept = "-A HG-EXIT-IN -i hg-mesh -s 10.77.0.2 -p tcp --dport 8091 -j ACCEPT"
        assertFalse(accept in Mesh.exitFirewall(exit))
        val rules = Mesh.exitFirewall(exit.copy(standIn = "10.77.0.2"))
        assertContains(rules, accept)
        // The rule is before the rule that drops each other source.
        assertTrue(rules.indexOf(accept) < rules.indexOf("-A HG-EXIT-IN -p tcp --dport 8091 -j DROP"))
    }
}
