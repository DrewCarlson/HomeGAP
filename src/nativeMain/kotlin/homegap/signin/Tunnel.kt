package homegap.signin

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The JSON of the messages to the apps: each field is there, also one with its default value. */
val WIRE = Json { encodeDefaults = true }

/** A WireGuard peer that the app connects to, in the form that the app expects. */
@Serializable
data class Site(
    val siteId: Int,
    val name: String,
    /** `address:port` of the peer, as the device reaches it. */
    val endpoint: String,
    val publicKey: String,
    /** The address of the peer in the tunnel. The app sends its liveness probe to it. */
    val serverIP: String,
    val serverPort: Int,
    /** The ranges that the app sends to this peer. */
    val remoteSubnets: List<String> = emptyList(),
    val aliases: List<Alias> = emptyList(),
)

/** A private name and the address that the app gives for it. */
@Serializable
data class Alias(val alias: String, val aliasAddress: String)

/** The DNS settings that the server gives the app. They replace the settings of the app. */
@Serializable
data class DnsConfig(
    val upstreamDns: List<String> = emptyList(),
    val overrideDns: Boolean = false,
    val tunnelDns: Boolean = false,
)

/** The ranges and the names that a device has on the peer [siteId]. */
data class SiteData(val siteId: Int, val remoteSubnets: List<String>, val aliases: List<Alias>) {
    /** What a device that has [before] must remove and add to have this. A name with a new address is in both. */
    fun changeFrom(before: SiteData): Pair<SiteData, SiteData> {
        val removed = SiteData(siteId, before.remoteSubnets - remoteSubnets.toSet(), before.aliases - aliases.toSet())
        val added = SiteData(siteId, remoteSubnets - before.remoteSubnets.toSet(), aliases - before.aliases.toSet())
        return removed to added
    }

    val isEmpty: Boolean get() = remoteSubnets.isEmpty() && aliases.isEmpty()
}

/**
 * What the device needs to start its tunnel. [exits] has the ids of the [sites] that are the exit
 * of a node. Such a peer can go and return while the device is connected.
 */
class Connection(val sites: List<Site>, val dns: DnsConfig? = null, val exits: Set<Int> = emptySet())

/** A node that the app measures before it connects. */
@Serializable
data class ExitNode(
    val exitNodeId: Int,
    val exitNodeName: String,
    val endpoint: String,
    val weight: Int = 1,
    val wasPreviouslyConnected: Boolean = false,
)

/** An exit that the app shows in its picker. The device sends all its traffic to one of the [siteIds]. */
@Serializable
data class ExitResource(
    val siteResourceId: Int,
    val niceId: String,
    val name: String,
    val siteIds: List<Int>,
    val siteNames: List<String>,
    val mode: String = "gateway",
    val enabled: Boolean = true,
    /** HomeGAP does not know the state of an exit, so each one counts as online. */
    val siteOnlines: List<Boolean> = siteIds.map { true },
)

/**
 * The WireGuard side of the control server. The control connection of a device calls it when the
 * device starts its tunnel, and the gateway makes the peers ready for the key of the device.
 */
interface TunnelGateway {
    /** The nodes for the latency test of the app. The app needs one entry or more. */
    fun exitNodes(): List<ExitNode>

    /** The exits for a device with [roles]. */
    fun exits(roles: List<String>): List<ExitResource> = emptyList()

    /**
     * The private names for a device with [roles], as rows of the resource list of the apps. A
     * gateway without the peer of the homelab gives none, because its tunnel carries none.
     */
    fun resources(roles: List<String>): List<LauncherResource> = emptyList()

    /**
     * Admits [publicKey] as the key of [device] and returns the peers for it. [node] is the id of
     * the node that the control connection came through, or null.
     */
    suspend fun admit(device: Device, publicKey: String, node: String? = null): Connection

    /** Removes the key [publicKey] of [device]: its control connection ended, or it lost its access. */
    suspend fun remove(device: Device, publicKey: String) {}

    /** The directory of the homelab changed. */
    fun refresh() {}

    /**
     * True if this gateway has the peer of the homelab. Its server keeps the tunnel of a device
     * across a new control connection. A different server gives the connection back.
     */
    val home: Boolean get() = false

    /** Takes the tunnels that [running] had before this server started. Each has its key. */
    fun restore(running: List<Device>) {}

    /** Emits after each change of what a connected device can have on a peer. */
    val changes: Flow<Unit> get() = emptyFlow()

    /**
     * The ranges and the names that [device] has now on the peer of the homelab, or null if this
     * gateway gives none. [node] is the id of the node of the control connection.
     */
    fun siteData(device: Device, node: String?): SiteData? = null

    /**
     * The id of the node that the tunnel with [publicKey] comes through, or null if this gateway
     * does not know. It stands in for the header of a node when the nodes pass the name of the
     * sign-in through.
     */
    fun cameThrough(publicKey: String): String? = null

    /**
     * True while the homelab is away, for a gateway that knows it. A server that stands in then
     * keeps a connection that starts no tunnel, and ends it when the homelab answers again. With
     * null, the server ends such a connection after a short time, and the app tries again.
     */
    val away: StateFlow<Boolean>? get() = null

    /** The peers of the node exits that hold [publicKey] of [device] now. */
    fun exitSites(device: Device, publicKey: String): List<Site> = emptyList()

    /**
     * False while this gateway cannot read which exits run. The server then keeps the peers of a
     * connected device as they are.
     */
    val exitsKnown: Boolean get() = true

    /**
     * The exits of [exits] that a device with [roles] can no longer select. With null, the exits
     * that this gateway knows. An exit that only does not run now is not one of them, because the
     * app must return to it when it runs again.
     */
    fun deniedExits(roles: List<String>, exits: Set<Int>? = null): Set<Int> = emptySet()

    /** The DNS settings that [device] has now, or null if this gateway gives it none. */
    fun dns(device: Device): DnsConfig? = null

    /** Runs for the life of the server and makes [changes] emit when an exit changes. */
    suspend fun watch() {}
}

/** A gateway with no peer yet. The app connects to the control server and gets an empty tunnel. */
class NoTunnels(private val host: String) : TunnelGateway {
    override fun exitNodes(): List<ExitNode> = listOf(ExitNode(1, "homelab", host))

    override suspend fun admit(device: Device, publicKey: String, node: String?): Connection =
        Connection(emptyList())
}
