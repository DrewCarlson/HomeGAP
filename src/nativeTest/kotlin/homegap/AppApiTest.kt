package homegap

import homegap.identity.IdentityStore
import homegap.identity.Keys
import homegap.identity.Signed
import homegap.identity.VpnAccess
import homegap.platform.Crypto
import homegap.platform.Files
import homegap.signin.Devices
import homegap.signin.SignIn
import homegap.signin.SignInServer
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppApiTest {
    /** A sign-in with one user. With [tunnel], it has the gateway of the homelab, with no VPN peer behind it. */
    private class Fixture(role: String = "Admin", tunnel: Boolean = false) {
        val root = "/tmp/homegap-appapi-test-${Keys.encode(Crypto.randomBytes(6))}"
        val store = IdentityStore("$root/authority", "$root/identity")
        val server: SignInServer
        val userId: String
        val password: String

        init {
            if (tunnel) Files.mkdirs("$root/vpn")
            val setup = SignInServer.Setup(tunnel = ("$root/vpn" to "vpn.example.net").takeIf { tunnel })
            server = SignInServer("$root/sign-in", "$root/identity", setup)
            val (user, secret) = store.create("ada@example.net", "Ada", listOf(role))
            userId = user.id
            password = secret
            store.setIssuer(SignIn.ISSUER, Files.readText("$root/sign-in/${SignIn.PUBLIC_KEY_FILE}").trim())
            server.reload()
        }
    }

    private fun app(fixture: Fixture, block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application { with(fixture.server) { module() } }
        block()
    }

    /** A call of the user of [session] about the organisation. */
    private suspend fun ApplicationTestBuilder.org(session: String, path: String): HttpResponse =
        client.get("/api/v1/org/homegap$path") { cookie("p_session_token", session) }

    private fun JsonObject.text(name: String): String? = this[name]?.jsonPrimitive?.content

    private suspend fun HttpResponse.data(): JsonObject =
        Signed.JSON.decodeFromString<JsonObject>(bodyAsText())["data"]!!.jsonObject

    /** Signs in with the password and returns the session. */
    private suspend fun ApplicationTestBuilder.session(fixture: Fixture): String {
        val code = client.post("/api/v1/auth/device-web-auth/start") { setBody("""{"deviceName":"Pixel"}""") }
            .data()["code"]!!.jsonPrimitive.content
        val page = client.get("/auth/login/device?code=$code").bodyAsText()
        val form = Regex("name=\"form\" value=\"([^\"]+)\"").find(page)!!.groupValues[1]
        val body = "code=$code&form=$form&email=ada%40example.net&password=${fixture.password}"
        val posted = client.post("/auth/login/device") {
            setBody(body)
            headers.append("Content-Type", "application/x-www-form-urlencoded")
        }
        assertEquals(HttpStatusCode.OK, posted.status)
        return client.get("/api/v1/auth/device-web-auth/poll/$code").data()["token"]!!.jsonPrimitive.content
    }

    @Test
    fun theAppGetsItsOrganisationItsDeviceAndItsToken() {
        val fixture = Fixture()
        app(fixture) {
            val session = session(fixture)
            val user = fixture.userId
            suspend fun get(path: String) = client.get("/api/v1$path") { cookie("p_session_token", session) }

            val orgs = get("/user/$user/orgs").data()["orgs"]!!.jsonArray
            assertEquals("homegap", orgs.single().jsonObject["orgId"]!!.jsonPrimitive.content)
            assertEquals("true", get("/org/homegap/user/$user/check").data()["allowed"]!!.jsonPrimitive.content)
            assertEquals(HttpStatusCode.OK, get("/server-info").status)
            val exits = get("/org/homegap/site-resources?mode=gateway").data()
            assertEquals(0, exits["siteResources"]!!.jsonArray.size)
            assertEquals("""{"total":0,"page":1,"pageSize":100}""", exits["pagination"].toString())
            assertEquals(HttpStatusCode.Forbidden, get("/user/other/orgs").status)
            assertEquals(HttpStatusCode.NotFound, get("/org/other").status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/user/$user/orgs").status)

            val device = client.put("/api/v1/user/$user/olm") {
                cookie("p_session_token", session)
                setBody("""{"name":"Pixel"}""")
            }.data()
            val id = device["olmId"]!!.jsonPrimitive.content
            val secret = device["secret"]!!.jsonPrimitive.content
            assertEquals("Pixel", get("/user/$user/olm/$id").data()["name"]!!.jsonPrimitive.content)

            suspend fun token(body: String) = client.post("/api/v1/auth/olm/get-token") { setBody(body) }
            val granted = token("""{"olmId":"$id","secret":"$secret","userToken":"$session","orgId":"homegap"}""")
            assertEquals(HttpStatusCode.OK, granted.status)
            assertTrue(granted.data()["token"]!!.jsonPrimitive.content.startsWith("hg1."))
            // The secret alone is not enough for a device of a user, and a wrong secret is not either.
            assertEquals(HttpStatusCode.Unauthorized, token("""{"olmId":"$id","secret":"$secret"}""").status)
            val wrongSecret = token("""{"olmId":"$id","secret":"x","userToken":"$session"}""")
            assertEquals(HttpStatusCode.Unauthorized, wrongSecret.status)
        }
    }

    /** A member with two private names of its role, one name of a different role, and the exit of the homelab. */
    private fun withResources(): Fixture {
        val fixture = Fixture(role = "Member", tunnel = true)
        val names = mapOf("nas.example.net" to "Member", "git.example.net" to "Member", "vault.example.net" to "Ops")
        fixture.store.setResources(names.mapValues { listOf(it.value) }, "100.96.128.0/24")
        fixture.store.setVpnAccess(VpnAccess(exitRoles = listOf("Member")))
        fixture.server.reload()
        return fixture
    }

    @Test
    fun theAppListsThePrivateNamesAndTheExitsOfItsUser() {
        val fixture = withResources()
        app(fixture) {
            val session = session(fixture)
            suspend fun get(path: String) = org(session, path)

            val list = get("/launcher/resources?groupBy=none&groupKey=__all__&sort_by=name&order=asc&resourceType=site")
            val rows = list.data()["resources"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf("Exit via homelab", "git.example.net", "nas.example.net"), rows.map { it.text("name") })
            assertEquals("""{"total":3,"page":1,"pageSize":20}""", list.data()["pagination"].toString())

            val name = rows[1]
            val id = name["siteResourceId"]!!.jsonPrimitive.int
            assertTrue(id > 1000, "the id of a name is above the ids of the exits")
            val site = """{"siteId":1,"name":"homelab","niceId":"homelab","online":false,"type":"newt"}"""
            val expected = mapOf(
                "launcherResourceKey" to "\"site:$id\"",
                "resourceType" to "\"site\"",
                "resourceId" to "$id",
                "niceId" to "\"git.example.net\"",
                "accessDisplay" to "\"git.example.net\"",
                "accessCopyValue" to "\"git.example.net\"",
                "alias" to "\"git.example.net\"",
                "accessUrl" to "null",
                "iconUrl" to "null",
                "pamMode" to "null",
                "enabled" to "true",
                "mode" to "\"host\"",
                "labels" to "[]",
                "sites" to "[$site]",
                "site" to site,
            )
            expected.forEach { (key, value) -> assertEquals(value, name[key].toString(), key) }

            // The apps find the exit in use by the id that the list of the exits gives.
            val exit = get("/site-resources?mode=gateway").data()["siteResources"]!!.jsonArray.single().jsonObject
            assertEquals("[true]", exit["siteOnlines"].toString())
            assertEquals(exit["siteResourceId"], rows[0]["siteResourceId"])
            assertEquals("gateway", rows[0].text("mode"))
            assertEquals("", rows[0].text("accessDisplay"))
            assertEquals("null", rows[0]["alias"].toString())
            assertEquals(0, get("/site-resources?mode=host").data()["siteResources"]!!.jsonArray.size)
        }
    }

    @Test
    fun theResourceListHasPagesAndFilters() {
        val fixture = withResources()
        app(fixture) {
            val session = session(fixture)
            suspend fun names(query: String): Pair<List<String?>, String> {
                val data = org(session, "/launcher/resources?$query").data()
                return data["resources"]!!.jsonArray.map { it.jsonObject.text("name") } to data["pagination"].toString()
            }

            val second = names("page=2&pageSize=2")
            assertEquals(listOf<String?>("nas.example.net"), second.first)
            assertEquals("""{"total":3,"page":2,"pageSize":2}""", second.second)
            assertEquals(emptyList(), names("page=9&pageSize=2").first)
            assertEquals(3, names("pageSize=1000").first.size, "the command line client reads one page of 1000")
            assertEquals(listOf<String?>("git.example.net"), names("query=GIT").first)
            val reversed = listOf<String?>("nas.example.net", "git.example.net", "Exit via homelab")
            assertEquals(reversed, names("order=desc").first)
            // HomeGAP has no AI gateway and lists no public resource.
            val none = emptyList<String?>() to """{"total":0,"page":1,"pageSize":20}"""
            assertEquals(none, names("groupKey=ai-gateway"))
            assertEquals(emptyList(), names("resourceType=public").first)
        }
    }

    @Test
    fun theCommandLineClientListsThePrivateNamesOfItsUser() {
        val fixture = withResources()
        app(fixture) {
            val session = session(fixture)
            suspend fun get(query: String) = org(session, "/user-resource-aliases?$query").data()

            val probe = get("page=1&pageSize=1&status=approved")
            assertEquals("""["git.example.net"]""", probe["aliases"].toString())
            assertEquals("""{"total":2,"page":1,"pageSize":1}""", probe["pagination"].toString())
            assertNull(probe["items"])
            val all = get("page=1&pageSize=1000&includeLabels=true")
            assertEquals("""["git.example.net","nas.example.net"]""", all["aliases"].toString())
            val item = all["items"]!!.jsonArray.first().toString()
            assertEquals("""{"alias":"git.example.net","labels":[]}""", item)
            assertEquals("[]", get("labels=media")["aliases"].toString())
            assertEquals("[]", get("status=pending")["aliases"].toString())
        }
    }

    @Test
    fun theAppsGetNoManagedSettingsAndAnAnswerForEachCall() {
        val fixture = withResources()
        val (machine, secret) = fixture.store.createMachine("backup server", listOf("Member"))
        fixture.server.reload()
        app(fixture) {
            val session = session(fixture)
            assertEquals("""{"settings":null}""", org(session, "/my-client-settings").data().toString())
            suspend fun machineSettings(text: String) = client.post("/api/v1/auth/olm/client-settings") {
                setBody("""{"olmId":"${machine.id}","secret":"$text"}""")
            }
            assertEquals("""{"settings":null}""", machineSettings(secret).data().toString())
            assertEquals(HttpStatusCode.Unauthorized, machineSettings("wrong").status)

            val refresh = client.post("/api/v1/org/homegap/launcher/invalidate-cache") {
                cookie("p_session_token", session)
            }
            assertEquals(HttpStatusCode.OK, refresh.status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/org/homegap/launcher/resources").status)

            // A call that HomeGAP does not have gets an answer with a body. The command line client needs one.
            val unknown = listOf(
                org(session, "/blueprint"),
                client.put("/api/v1/server-info"),
                client.post("/api/v1/org/homegap/ssh/sign-key") { setBody("{}") },
            )
            unknown.forEach { answer ->
                assertEquals(HttpStatusCode.NotFound, answer.status)
                val body = Signed.JSON.decodeFromString<JsonObject>(answer.bodyAsText())
                assertEquals("true", body["error"].toString())
                assertEquals("404", body["status"].toString())
            }
            assertEquals(HttpStatusCode.OK, client.get("/api/v1").status)
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/").status)
        }
    }

    @Test
    fun aServerWithNoDirectoryDoesNotEndTheSessionOfAnApp() {
        val root = "/tmp/homegap-appapi-test-${Keys.encode(Crypto.randomBytes(6))}"
        val server = SignInServer("$root/sign-in", "$root/identity")
        testApplication {
            application { with(server) { module() } }
            val answer = client.get("/api/v1/org/homegap/launcher/resources") { cookie("p_session_token", "hg1.any") }
            assertEquals(HttpStatusCode.ServiceUnavailable, answer.status)
            val user = client.get("/api/v1/user") { cookie("p_session_token", "hg1.any") }
            assertEquals(HttpStatusCode.ServiceUnavailable, user.status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/user").status)
            // An app that gets this answer from the check keeps its account and shows that the server is away.
            assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/api/v1/").status)
        }
    }

    @Test
    fun aMachineGetsATokenWithItsSecretUntilItIsRemoved() {
        val fixture = Fixture()
        val (machine, secret) = fixture.store.createMachine("backup server", listOf("Member"))
        fixture.server.reload()
        app(fixture) {
            suspend fun token(text: String) =
                client.post("/api/v1/auth/olm/get-token") { setBody("""{"olmId":"${machine.id}","secret":"$text"}""") }
            assertEquals(HttpStatusCode.OK, token(secret).status)
            assertEquals(HttpStatusCode.Unauthorized, token("wrong").status)
            fixture.store.removeMachine(machine.id)
            fixture.server.reload()
            assertEquals(HttpStatusCode.Unauthorized, token(secret).status)
        }
    }

    @Test
    fun aTunnelTokenIsNotASessionAndASessionIsNotATunnelToken() {
        val fixture = Fixture()
        val directory = { Signed.directory(fixture.store.directory().render(), fixture.store.publicKey) }
        val signIn = SignIn("${fixture.root}/sign-in", directory)
        val devices = Devices("${fixture.root}/sign-in", "100.90.0.0/24")
        val (device, _) = devices.create(fixture.userId, "Pixel")
        val tunnel = signIn.tunnelToken(device)
        assertNull(signIn.user(tunnel))
        assertEquals(device.id, signIn.tunnelClaims(tunnel)?.device)
        val code = signIn.start("Pixel", "Pangolin")!!
        signIn.signIn(code, "ada@example.net", fixture.password, "203.0.113.7")
        val session = signIn.collect(code)!!
        assertNull(signIn.tunnelClaims(session))
        assertNotNull(signIn.user(session))
        fixture.store.setBlocked(fixture.userId, true)
        assertNull(signIn.tunnelClaims(tunnel), "a block ends the token of the device")
    }

    @Test
    fun theDevicesOfARemovedUserOrMachineGo() {
        val fixture = Fixture()
        val (machine, _) = fixture.store.createMachine("server", emptyList())
        val devices = Devices("${fixture.root}/prune", "100.90.0.0/24")
        val (phone, _) = devices.create(fixture.userId, "phone")
        devices.machine(machine.id, machine.name)
        val directory = { Signed.directory(fixture.store.directory().render(), fixture.store.publicKey)!! }
        assertTrue(devices.prune(directory()).isEmpty())

        fixture.store.removeMachine(machine.id)
        assertEquals(listOf(machine.id), devices.prune(directory()).map { it.id })
        assertNotNull(devices.get(phone.id), "a blocked or other user keeps the devices")
        fixture.store.remove(fixture.userId)
        assertEquals(listOf(phone.id), devices.prune(directory()).map { it.id })
        assertEquals("100.90.0.2", devices.create("other", "new").first.address, "the address is free again")
    }

    @Test
    fun aBlockedDeviceLosesItsTokenAndARemovedDeviceGoes() {
        val fixture = Fixture()
        val directory = { Signed.directory(fixture.store.directory().render(), fixture.store.publicKey) }
        val signIn = SignIn("${fixture.root}/sign-in", directory)
        val devices = Devices("${fixture.root}/blocks", "100.90.0.0/24")
        val (phone, _) = devices.create(fixture.userId, "phone")
        val (laptop, _) = devices.create(fixture.userId, "laptop")
        val token = signIn.tunnelToken(phone)
        assertNotNull(signIn.tunnelClaims(token))

        fixture.store.setDeviceBlocked(phone.id, true)
        assertNull(signIn.tunnelClaims(token), "the block ends the token of this device")
        assertNotNull(signIn.tunnelClaims(signIn.tunnelToken(laptop)), "the other device of the user stays")
        fixture.store.setDeviceBlocked(phone.id, false)
        assertNotNull(signIn.tunnelClaims(token))

        fixture.store.removeDevice(phone.id)
        assertNull(signIn.tunnelClaims(token))
        assertEquals(listOf(phone.id), devices.prune(directory()!!).map { it.id })
        // The lists forget a device that no server has any more.
        fixture.store.forgetDevices(setOf(laptop.id))
        assertTrue(directory()!!.removedDevices.isEmpty())
    }

    @Test
    fun eachDeviceKeepsItsOwnAddress() {
        val dir = "/tmp/homegap-devices-test-${Keys.encode(Crypto.randomBytes(6))}"
        val devices = Devices(dir, "100.90.0.0/29")
        val (first, secret) = devices.create("u1", "phone")
        val (second, _) = devices.create("u1", "laptop")
        assertEquals("100.90.0.2", first.address)
        assertEquals("100.90.0.3", second.address)
        assertEquals("100.90.0.1", Devices.serverAddress("100.90.0.0/29"))
        assertEquals(first, devices.verify(first.id, secret))
        assertNull(devices.verify(first.id, "wrong"))
        assertNotEquals(first.id, second.id)

        devices.remove(first.id)
        val restarted = Devices(dir, "100.90.0.0/29")
        val machine = restarted.machine("m1", "server")
        assertEquals("100.90.0.2", machine.address, "a free address is used again, also after a restart")
        assertEquals(machine, restarted.machine("m1", "server"))
        // 8 addresses: the network, the homelab and the last one are not for devices.
        repeat(3) { restarted.create("u2", "d$it") }
        assertFailsWith<IllegalStateException> { restarted.create("u2", "one more") }
    }
}
