package homegap.signin

import homegap.identity.Signed
import homegap.platform.nowMillis
import homegap.platform.runCatchingCancellable
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.routing.Route
import io.ktor.server.routing.application
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The control connection of a device: a WebSocket with JSON messages `{type, data}`, in the
 * protocol of the Pangolin apps. The device says when it starts its tunnel and gets the peers to
 * connect to. The server can end the connection with a reason that the app shows.
 */
class ControlSocket(
    private val signIn: SignIn,
    private val devices: Devices,
    private val gateway: TunnelGateway,
    private val utilitySubnet: String,
) {
    private val logger = KotlinLogging.logger("control")

    private lateinit var presence: Presence

    /** Adds the WebSocket to [parent], which is the route `/api/v1`. */
    fun init(parent: Route) {
        presence = Presence(parent.application, KEEP) { device, key -> gateway.remove(device, key) }
        if (gateway.home) {
            // A start of this server ends each control connection. The apps keep their tunnels and connect again.
            val running = devices.running()
            gateway.restore(running)
            val now = nowMillis()
            running.forEach { device ->
                val silent = (now - (device.lastSeen ?: now)).coerceAtLeast(0).milliseconds
                device.tunnelKey?.let { presence.depart(device, it, silent) }
            }
        }
        parent.application.launch {
            runCatchingCancellable { gateway.watch() }.onFailure { logger.error { "the watch of the exits stopped: ${it.message}" } }
        }
        parent.webSocket("/ws") { serve() }
    }

    private suspend fun DefaultWebSocketServerSession.serve() {
        val token = call.request.queryParameters["token"].orEmpty()
        val device = signIn.tunnelClaims(token)?.let { devices.get(it.device) }
        if (device == null) {
            send(TERMINATE, reason("UNAUTHORIZED", "Sign in again."))
            return close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "unauthorized"))
        }
        logger.info { "device '${device.name}' (${device.id}) connected" }
        val node = call.request.headers[NODE_HEADER]?.take(MAX_NAME)
        presence.arrive(device.id)
        val live = LiveData()
        // An app that runs its tunnel does not start it again after a new connection. Only the
        // server of the homelab can keep that tunnel. A different server ends a connection that
        // starts no tunnel, so the app goes back to the homelab when the homelab answers again.
        // A change of the directory reaches the app at once: it needs no new connection for a new name.
        // The collection starts first, so no change between the start of the tunnel and now is lost.
        val updates = launch(start = CoroutineStart.UNDISPATCHED) {
            gateway.changes.collect { update(live, device, node) }
        }
        val resumed = if (gateway.home) resume(device, node) else null
        val idle = if (gateway.home) null else launch {
            delay(IDLE)
            // A gateway that knows that the homelab is away keeps the app here until it is back.
            gateway.away?.first { !it }
            close(CloseReason(CloseReason.Codes.NORMAL, "no tunnel"))
        }
        if (resumed != null) {
            started(live, device, node, resumed)
            update(live, device, node)
        }
        try {
            for (frame in incoming) {
                val message = (frame as? Frame.Text)?.let { parse(it.readText()) } ?: continue
                val data = message["data"] as? JsonObject ?: JsonObject(emptyMap())
                val chain = data.text("chainId")
                // A block of the user, or the end of the token, ends the connection at the next message.
                if (signIn.tunnelClaims(token) == null) {
                    send(TERMINATE, reason("UNAUTHORIZED", "Your access ended. Sign in again."))
                    return close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "unauthorized"))
                }
                when (message.text("type")) {
                    "olm/ping/request" -> send(
                        "olm/ping/exitNodes",
                        buildJsonObject {
                            put("exitNodes", WIRE.encodeToJsonElement(gateway.exitNodes()))
                            chain?.let { put("chainId", it) }
                        },
                    )
                    // The app sends this form first, for old servers. The real one comes after the list of nodes.
                    "olm/wg/register" -> if ((data["backwardsCompatible"] as? JsonPrimitive)?.booleanOrNull != true) {
                        val admitted = register(device, data, chain, node)
                        devices.seen(device.id, agentOf(data), node)
                        if (admitted != null) {
                            idle?.cancel()
                            started(live, device, node, admitted)
                            // An exit that got the key between the admission and now.
                            update(live, device, node)
                        }
                    }
                    "olm/disconnecting" -> devices.tunnel(device.id, null)
                    "olm/wg/relay" -> relay(live.lock.withLock { live.sites }, data, chain)
                    "olm/wg/server/peer/add" -> addPeer(live, device, data, chain)
                    // The command line client asks for the peer of one resource before `ssh`.
                    // A device has all its peers from the start.
                    "olm/wg/server/peer/init" -> cancel(chain)
                    "olm/ping" -> send("pong", JsonObject(emptyMap()))
                    else -> Unit
                }
            }
        } finally {
            updates.cancel()
            idle?.cancel()
            val last = presence.leave(device.id)
            live.key?.let { leave(device, it, last) }
            devices.seen(device.id)
            logger.info { "device '${device.name}' (${device.id}) disconnected" }
        }
    }

    /**
     * A control connection of [device] ended. A phone that sleeps ends it and keeps its tunnel, so
     * the server of the homelab keeps the key for [KEEP] after the [last] connection. An app that
     * said that it stops loses the key at once.
     */
    private suspend fun leave(device: Device, key: String, last: Boolean) {
        if (gateway.home && devices.get(device.id)?.tunnelKey == key) {
            if (last) presence.depart(device, key)
        } else {
            withContext(NonCancellable) { runCatchingCancellable { gateway.remove(device, key) } }
        }
    }

    /** Admits the key of the device and sends it its peers. Returns the key and the peers, or null after a failure. */
    private suspend fun DefaultWebSocketServerSession.register(
        device: Device,
        data: JsonObject,
        chain: String?,
        node: String?,
    ): Pair<String, Connection>? {
        val key = data.text("publicKey")?.takeIf { KEY.matches(it) }
        if (key == null) {
            send("olm/error", reason("INVALID_REQUEST", "The device sent no valid key."))
            return null
        }
        val connection = runCatchingCancellable { gateway.admit(device, key, node) }.getOrElse { e ->
            logger.error { "could not admit the device '${device.name}': ${e.message}" }
            send("olm/error", reason("SERVER_ERROR", "HomeGAP could not start the tunnel. Try again."))
            return null
        }
        send(
            "olm/wg/connect",
            buildJsonObject {
                put("sites", WIRE.encodeToJsonElement(connection.sites))
                put("tunnelIP", "${device.address}/${devices.prefix}")
                put("utilitySubnet", utilitySubnet)
                connection.dns?.let { put("dnsConfig", WIRE.encodeToJsonElement(it)) }
                chain?.let { put("chainId", it) }
            },
        )
        devices.tunnel(device.id, key)
        return key to connection
    }

    /**
     * Admits the key of the tunnel that the app of [device] runs, and sends the app the peers that
     * it must have now. The app keeps its tunnel across a new control connection and sends no
     * new start message. Returns the key and the peers, or null if the device runs no tunnel.
     *
     * The message with the peers has no DNS servers and no word about the exits, and the server
     * does not know what changed while the app was away. Thus the app gets its DNS servers again,
     * and the end of each exit that its roles do not permit.
     */
    private suspend fun DefaultWebSocketServerSession.resume(device: Device, node: String?): Pair<String, Connection>? {
        val key = device.tunnelKey ?: return null
        val connection = runCatchingCancellable { gateway.admit(device, key, node) }.getOrElse { e ->
            logger.error { "could not admit the device '${device.name}' again: ${e.message}" }
            return null
        }
        send(
            "olm/sync",
            buildJsonObject {
                put("sites", WIRE.encodeToJsonElement(connection.sites))
                put("exitNodes", JsonArray(emptyList()))
            },
        )
        connection.dns?.let { send(DNS_UPDATE, WIRE.encodeToJsonElement(it).jsonObject) }
        rolesOf(device)?.let { roles -> gateway.deniedExits(roles).forEach { disableExit(it) } }
        logger.info { "device '${device.name}' (${device.id}) keeps its tunnel" }
        return key to connection
    }

    /** The direct path to a peer failed. Each peer has one public endpoint, so the relay is that endpoint. */
    private suspend fun DefaultWebSocketServerSession.relay(sites: List<Site>, data: JsonObject, chain: String?) {
        val wanted = (data["siteId"] as? JsonPrimitive)?.intOrNull
        val site = sites.firstOrNull { it.siteId == wanted } ?: sites.firstOrNull() ?: return
        send(
            "olm/wg/peer/relay",
            buildJsonObject {
                put("siteId", site.siteId)
                put("relayEndpoint", site.endpoint.substringBeforeLast(':'))
                put("relayPort", site.endpoint.substringAfterLast(':').toInt())
                chain?.let { put("chainId", it) }
            },
        )
    }

    /**
     * The app asks for a peer that it does not have. It does that for a peer of [resume] that is
     * new to it, and it tries again until an answer comes.
     */
    private suspend fun DefaultWebSocketServerSession.addPeer(
        live: LiveData,
        device: Device,
        data: JsonObject,
        chain: String?,
    ) {
        val wanted = (data["siteId"] as? JsonPrimitive)?.intOrNull
        val site = live.lock.withLock {
            val key = live.key ?: return@withLock null
            live.sites.firstOrNull { it.siteId == wanted }
                ?: gateway.exitSites(device, key).firstOrNull { it.siteId == wanted }?.also {
                    live.sites += it
                    live.exitSites += it.siteId
                }
        }
        if (site == null) return cancel(chain)
        val peer = WIRE.encodeToJsonElement(site).jsonObject
        send("olm/wg/peer/add", JsonObject(peer + chain?.let { mapOf("chainId" to JsonPrimitive(it)) }.orEmpty()))
    }

    /** Ends the tries of the app for a request that gets no peer. */
    private suspend fun DefaultWebSocketServerSession.cancel(chain: String?) {
        if (!chain.isNullOrBlank()) send("olm/wg/peer/chain/cancel", buildJsonObject { put("chainId", chain) })
    }

    /**
     * What the app of a connection has: the key of its tunnel, its peers, and its ranges and names
     * on the peer of the homelab. Each is null or empty until its tunnel starts.
     */
    private class LiveData(
        var sent: SiteData? = null,
        var key: String? = null,
        var sites: List<Site> = emptyList(),
        /** The exits that the app showed since the start of the connection, by the id of the exit. */
        var exits: Set<Int> = emptySet(),
        /** The peers that are the exit of a node, by the id of the peer. */
        var exitSites: Set<Int> = emptySet(),
        var dns: DnsConfig? = null,
        val lock: Mutex = Mutex(),
    )

    /** Keeps what the app has after the start of its [tunnel]: the key, the peers and the DNS servers. */
    private suspend fun started(live: LiveData, device: Device, node: String?, tunnel: Pair<String, Connection>) {
        val (key, connection) = tunnel
        live.lock.withLock {
            live.key = key
            live.sites = connection.sites
            live.sent = gateway.siteData(device, node)
            live.exits = emptySet()
            live.exitSites = connection.exits
            live.dns = connection.dns
        }
    }

    private fun rolesOf(device: Device): List<String>? = signIn.users()?.rolesOf(device.id, device.userId)

    /** Ends the use of the exit [id] in the app. An app that does not use this exit does nothing. */
    private suspend fun DefaultWebSocketServerSession.disableExit(id: Int) =
        send("olm/wg/gateway/disable", buildJsonObject { put("siteResourceId", id) })

    /**
     * Sends the app what changed since [live]: its exits, its ranges and names, and its DNS
     * servers. The DNS servers go last, because the app reaches them through the new ranges.
     */
    private suspend fun DefaultWebSocketServerSession.update(live: LiveData, device: Device, node: String?) {
        live.lock.withLock {
            val key = live.key ?: return
            updateExits(live, device)
            if (gateway.exitsKnown) updateExitPeers(live, device, key)
            // Without the header of a node, the tunnel itself tells the node, after its first packet.
            updateData(live, device, node ?: gateway.cameThrough(key))
            updateDns(live, device)
        }
    }

    /**
     * Ends the use of each exit that the user can no longer select. An exit of a node that only
     * does not answer stays selected. The app then sends no traffic around the exit, and it uses
     * the exit again when its peer returns. The caller holds the lock of [live].
     */
    private suspend fun DefaultWebSocketServerSession.updateExits(live: LiveData, device: Device) {
        val roles = rolesOf(device) ?: return
        live.exits += gateway.exits(roles).map { it.siteResourceId }
        val denied = gateway.deniedExits(roles, live.exits)
        denied.forEach { disableExit(it) }
        live.exits -= denied
    }

    /**
     * Removes the peer of each node exit that is gone, and sends each node exit that the app does
     * not have yet. The caller holds the lock of [live].
     */
    private suspend fun DefaultWebSocketServerSession.updateExitPeers(live: LiveData, device: Device, key: String) {
        val current = gateway.exitSites(device, key)
        val gone = live.exitSites - current.map { it.siteId }.toSet()
        for (site in live.sites.filter { it.siteId in gone }) {
            send("olm/wg/peer/remove", buildJsonObject { put("siteId", site.siteId) })
            logger.info { "device '${device.name}' (${device.id}) lost the exit of ${site.name}" }
        }
        val known = live.sites.map { it.siteId }.toSet() - gone
        val added = current.filter { it.siteId !in known }
        for (site in added) {
            send("olm/wg/peer/add", WIRE.encodeToJsonElement(site).jsonObject)
            logger.info { "device '${device.name}' (${device.id}) got the exit of ${site.name}" }
        }
        live.sites = live.sites.filter { it.siteId !in gone } + added
        live.exitSites = current.map { it.siteId }.toSet()
    }

    /**
     * Sends the app the ranges and names that changed. The removals go first, so a name with a
     * new address loses the old one before it gets the new one. The caller holds the lock of [live].
     */
    private suspend fun DefaultWebSocketServerSession.updateData(live: LiveData, device: Device, node: String?) {
        val before = live.sent ?: return
        val now = gateway.siteData(device, node) ?: return
        val (removed, added) = now.changeFrom(before)
        if (!removed.isEmpty) send("olm/wg/peer/data/remove", peerData(removed))
        if (!added.isEmpty) send("olm/wg/peer/data/add", peerData(added))
        live.sent = now
        if (!removed.isEmpty || !added.isEmpty) {
            val names = "${added.aliases.size} name(s) added, ${removed.aliases.size} removed"
            logger.info { "device '${device.name}' (${device.id}) updated: $names" }
        }
    }

    /**
     * Sends the app its DNS settings after a change. The app cannot forget its servers, so the
     * end of the servers goes as the end of DNS through the tunnel. The message then leaves the
     * other settings alone, because the app answers the private names with them. The caller holds
     * the lock of [live].
     */
    private suspend fun DefaultWebSocketServerSession.updateDns(live: LiveData, device: Device) {
        val now = gateway.dns(device)
        if (now == live.dns) return
        val ended = buildJsonObject { put("tunnelDns", false) }
        send(DNS_UPDATE, now?.let { WIRE.encodeToJsonElement(it).jsonObject } ?: ended)
        live.dns = now
        logger.info { "device '${device.name}' (${device.id}) got new DNS settings" }
    }

    private fun peerData(data: SiteData): JsonObject = buildJsonObject {
        put("siteId", data.siteId)
        put("remoteSubnets", WIRE.encodeToJsonElement(data.remoteSubnets))
        put("aliases", WIRE.encodeToJsonElement(data.aliases))
    }

    private suspend fun DefaultWebSocketServerSession.send(type: String, data: JsonObject) {
        val message = buildJsonObject {
            put("type", type)
            put("data", data)
        }
        send(Frame.Text(message.toString()))
    }

    /** The app and its version from the start message of a tunnel, for example `Olm CLI 1.11.2`. */
    private fun agentOf(data: JsonObject): String? {
        val parts = listOfNotNull(data.text("olmAgent"), data.text("agentVersion") ?: data.text("olmVersion"))
        return parts.joinToString(" ").take(MAX_NAME).ifBlank { null }
    }

    private fun reason(code: String, message: String): JsonObject = buildJsonObject {
        put("code", code)
        put("message", message)
    }

    private fun parse(text: String): JsonObject? {
        if (text.length > MAX_MESSAGE) return null
        return runCatching { Signed.JSON.decodeFromString<JsonObject>(text) }.getOrNull()
    }

    private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

    private companion object {
        const val TERMINATE = "olm/terminate"
        const val DNS_UPDATE = "olm/wg/dns/update"
        const val MAX_MESSAGE = 64 * 1024
        const val MAX_NAME = 80

        /**
         * How long the server of the homelab keeps the key of a device with no control connection.
         * It is the life of the token for that connection. After it, the app must start again.
         */
        val KEEP = SignIn.TUNNEL_TOKEN_LIFETIME

        /** How long a server that is not the homelab keeps a control connection that starts no tunnel. */
        val IDLE = 15.seconds

        /** The header that the Traefik of a node sets: the id of the node. */
        const val NODE_HEADER = "X-HomeGAP-Node"

        /** A WireGuard public key: 32 bytes in base64. */
        val KEY = Regex("^[A-Za-z0-9+/]{43}=$")
    }
}
