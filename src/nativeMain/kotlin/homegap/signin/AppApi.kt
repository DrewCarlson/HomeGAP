package homegap.signin

import homegap.VERSION
import homegap.identity.Directory
import homegap.identity.Keys
import homegap.identity.Signed
import homegap.identity.User
import homegap.platform.Crypto
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The calls of the Pangolin apps after the sign-in, with the paths and the answers that the apps
 * expect. HomeGAP has one organisation, so each answer about organisations is the same for each
 * user. The calls about the device give it its id and secret, and the token for its control
 * connection.
 */
class AppApi(private val signIn: SignIn, private val devices: Devices, private val gateway: TunnelGateway) {
    private val logger = KotlinLogging.logger("sign-in")

    /** Adds the calls to [parent], which is the route `/api/v1`. */
    fun init(parent: Route) = with(parent) {
        get("/server-info") { call.withUser { serverInfo() } }
        get("/user/{user}/orgs") { call.withUser { organisations() } }
        get("/org/{org}") { call.withUser { answer(buildJsonObject { put("org", organisation()) }) } }
        get("/org/{org}/user/{user}/check") { call.withUser { answer(buildJsonObject { put("allowed", true) }) } }
        get("/org/{org}/site-resources") { call.withUser { exits(it) } }
        get("/org/{org}/launcher/resources") { call.withUser { resources(it) } }
        post("/org/{org}/launcher/invalidate-cache") { call.withUser { answer(JsonNull) } }
        get("/org/{org}/user-resource-aliases") { call.withUser { aliases(it) } }
        get("/org/{org}/my-client-settings") { call.withUser { answer(NO_SETTINGS) } }
        post("/auth/olm/client-settings") { call.deviceSettings() }
        post("/user/{user}/olm/recover") { call.withUser { fail(HttpStatusCode.NotFound, "No device to recover") } }
        put("/user/{user}/olm") { call.withUser { createDevice(it) } }
        get("/user/{user}/olm/{olm}") { call.withUser { showDevice(it) } }
        post("/auth/olm/get-token") { call.token() }
    }

    /** Runs [block] for the user of the session. The id in the path, if there is one, must be that user. */
    private suspend fun ApplicationCall.withUser(block: suspend ApplicationCall.(User) -> Unit) {
        val user = sessionUser(signIn) ?: return
        val named = parameters["user"]
        if (named != null && named != user.id) return fail(HttpStatusCode.Forbidden, "Not your user")
        val org = parameters["org"]
        if (org != null && org != ORG_ID) return fail(HttpStatusCode.NotFound, "No such organisation")
        block(user)
    }

    private suspend fun ApplicationCall.serverInfo() = answer(
        buildJsonObject {
            put("version", "homegap-$VERSION")
            put("build", "enterprise")
            put("supporterStatusValid", true)
            put("enterpriseLicenseValid", true)
            put("enterpriseLicenseType", "homegap")
        },
    )

    private fun organisation(): JsonObject = buildJsonObject {
        put("orgId", ORG_ID)
        put("name", ORG_NAME)
    }

    private suspend fun ApplicationCall.organisations() = answer(
        buildJsonObject {
            put(
                "orgs",
                buildJsonArray {
                    add(JsonObject(organisation() + ("isOwner" to JsonPrimitive(false))))
                },
            )
            putJsonObject("pagination") {
                put("total", 1)
                put("page", 1)
                put("pageSize", PAGE_SIZE)
            }
        },
    )

    /** The exits for the picker of the app. The app asks for the next page while a page is full. */
    private suspend fun ApplicationCall.exits(user: User) {
        val query = request.queryParameters
        val exits = gateway.exits(user.roles).filter { query["mode"] == null || query["mode"] == it.mode }
        val page = Page.from(query, PAGE_SIZE)
        answer(
            buildJsonObject {
                put("siteResources", WIRE.encodeToJsonElement(page.of(exits)))
                put("pagination", page.pagination(exits.size))
            },
        )
    }

    /**
     * The resource list of the apps: the private names of the user and the exits. The command
     * line client asks for the group of the AI gateways, which HomeGAP does not have, and it
     * must get no row for it.
     */
    private suspend fun ApplicationCall.resources(user: User) {
        val query = request.queryParameters
        val listed = (query["groupKey"] ?: ALL_GROUPS) == ALL_GROUPS && query["resourceType"] != PUBLIC
        val exits = gateway.exits(user.roles).map(LauncherResource::exit)
        val rows = if (listed) gateway.resources(user.roles) + exits else emptyList()
        val wanted = query["query"].orEmpty().trim()
        val sorted = rows.filter { it.matches(wanted) }.sortedBy { it.name.lowercase() }
        val ordered = if (query["order"] == DESCENDING) sorted.reversed() else sorted
        val page = Page.from(query, LIST_PAGE_SIZE)
        answer(
            buildJsonObject {
                put("resources", WIRE.encodeToJsonElement(page.of(ordered)))
                put("pagination", page.pagination(ordered.size))
            },
        )
    }

    /** The private names of the user for `pangolin list aliases`. HomeGAP has no labels and no approvals. */
    private suspend fun ApplicationCall.aliases(user: User) {
        val query = request.queryParameters
        val listed = query["labels"].isNullOrBlank() && query["status"] != PENDING
        val names = if (listed) gateway.resources(user.roles).mapNotNull { it.alias }.sorted() else emptyList()
        val page = Page.from(query, LIST_PAGE_SIZE)
        val shown = page.of(names)
        answer(
            buildJsonObject {
                put("aliases", WIRE.encodeToJsonElement(shown))
                if (query["includeLabels"] == "true") {
                    putJsonArray("items") {
                        shown.forEach { name ->
                            addJsonObject {
                                put("alias", name)
                                putJsonArray("labels") {}
                            }
                        }
                    }
                }
                put("pagination", page.pagination(names.size))
            },
        )
    }

    /** A machine asks for the settings that the server manages, with its id and secret. HomeGAP manages none. */
    private suspend fun ApplicationCall.deviceSettings() {
        val body = body()
        val users = signIn.users() ?: return fail(HttpStatusCode.ServiceUnavailable, SignIn.NOT_READY)
        holder(users, body.text("olmId").orEmpty(), body.text("secret").orEmpty())
            ?: return fail(HttpStatusCode.Unauthorized, "Olm ID or secret is incorrect")
        answer(NO_SETTINGS)
    }

    private suspend fun ApplicationCall.createDevice(user: User) {
        val body = body()
        val name = body.text("name").orEmpty()
        val created = runCatching { devices.create(user.id, name) }
            .getOrElse { return fail(HttpStatusCode.TooManyRequests, it.message ?: "Too many devices") }
        val (device, secret) = created
        val detail = "'${device.name}' (${device.id}) with the address ${device.address}"
        logger.info { "${user.email} added the device $detail" }
        answer(
            buildJsonObject {
                put("olmId", device.id)
                put("secret", secret)
                put("name", device.name)
            },
        )
    }

    private suspend fun ApplicationCall.showDevice(user: User) {
        val device = devices.get(parameters["olm"].orEmpty())?.takeIf { it.userId == user.id }
            ?: return fail(HttpStatusCode.NotFound, "Unknown device")
        answer(
            buildJsonObject {
                put("olmId", device.id)
                put("userId", device.userId)
                put("name", device.name)
            },
        )
    }

    /**
     * Gives a device the token for its control connection. A machine proves itself with its
     * secret. A device of a user also needs a session of that user.
     */
    private suspend fun ApplicationCall.token() {
        val body = body()
        val id = body.text("olmId").orEmpty()
        val secret = body.text("secret").orEmpty()
        val users = signIn.users() ?: return fail(HttpStatusCode.ServiceUnavailable, SignIn.NOT_READY)
        val device = holder(users, id, secret)
            ?.takeIf { users.machine(id) != null || hasSession(it, body.text("userToken")) }
        if (device == null) {
            logger.warn { "refused a token for the device '${id.take(MAX_LOGGED)}'" }
            return fail(HttpStatusCode.Unauthorized, "Unauthorized")
        }
        answer(
            buildJsonObject {
                put("token", signIn.tunnelToken(device))
                putJsonArray("exitNodes") {}
                put("serverVersion", "homegap-$VERSION")
            },
        )
    }

    /** The machine or the device of a user that has the id [id] and the secret [secret], or null. */
    private fun holder(users: Directory, id: String, secret: String): Device? {
        val machine = users.machine(id) ?: return devices.verify(id, secret)
        val proven = !machine.blocked && Crypto.constantTimeEquals(machine.secretHash, Keys.fingerprint(secret))
        return if (proven) devices.machine(machine.id, machine.name) else null
    }

    private fun hasSession(device: Device, session: String?): Boolean =
        session?.let { signIn.user(it) }?.id == device.userId

    private suspend fun ApplicationCall.body(): JsonObject {
        val text = receiveText().take(MAX_BODY)
        return runCatching { Signed.JSON.decodeFromString<JsonObject>(text) }.getOrDefault(JsonObject(emptyMap()))
    }

    private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

    companion object {
        /** HomeGAP has one organisation. The apps need an id and a name for it. */
        const val ORG_ID = "homegap"
        const val ORG_NAME = "HomeGAP"
        private const val PAGE_SIZE = 100
        private const val LIST_PAGE_SIZE = 20
        private const val ALL_GROUPS = "__all__"
        private const val PUBLIC = "public"
        private const val DESCENDING = "desc"
        private const val PENDING = "pending"

        /** HomeGAP manages no setting of the apps. The DNS servers go to the app with the start of its tunnel. */
        private val NO_SETTINGS = buildJsonObject { put("settings", JsonNull) }
        private const val MAX_BODY = 8192
        private const val MAX_LOGGED = 40
    }
}
