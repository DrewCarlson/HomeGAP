package homegap.trust

import homegap.config.VpnConfig
import homegap.identity.Directory
import homegap.identity.IdentityStore
import homegap.identity.Signed
import homegap.platform.Files
import homegap.platform.runCatchingCancellable
import homegap.provision.Mesh
import homegap.provision.Trust
import homegap.signin.Connection
import homegap.signin.Device
import homegap.signin.Devices
import homegap.signin.ExitNode
import homegap.signin.ExitResource
import homegap.signin.SignInServer
import homegap.signin.Site
import homegap.signin.TunnelGateway
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile

/**
 * The sign-in of a trusted node: the same server as the sign-in of the homelab, for the time
 * that the homelab is away. A node then sends the name of the sign-in here, as an encrypted
 * stream, and the Traefik of the stack ends TLS. No node reads a session token.
 *
 * The trusted node has the directory of users with the signature of the homelab, and it accepts
 * no other. It signs its sessions with its own key, which the directory does not name. Such a
 * session gives the exits of the nodes and nothing at home. A trusted node cannot make a user, a
 * role or a session that the homelab accepts.
 *
 * For a device that it signs in, it sends the WireGuard key to the exit of each node.
 */
internal class TrustedSignIn(
    private val dir: String,
    private val scope: CoroutineScope,
    /** The mesh address of this node. Its last part is the number of its address pool. */
    private val meshAddress: () -> String?,
) {
    private val logger = KotlinLogging.logger("sign-in")
    private val identityDir = "$dir/identity"
    private val directoryFile = "$identityDir/${IdentityStore.DIRECTORY_FILE}"
    private val devicesFile = "$identityDir/${Mesh.VPN_DEVICES_FILE}"
    private val http = HttpClient(CIO) {
        install(HttpTimeout) { requestTimeoutMillis = PUSH_TIMEOUT_MS }
        expectSuccess = false
    }
    private val lock = Mutex()

    /** The devices that this node signed in: the key and the roles of each, by its address. */
    private var admitted = emptyMap<String, Mesh.VpnPeer>()

    @Volatile private var spec: Trust.SignIn? = null
    private var started = false
    private var knownText: String? = null
    private var known: List<Device> = emptyList()

    /** True while the homelab sends this node nothing. The agent sets it. */
    val homelabAway = MutableStateFlow(false)

    /** True if this node has what it needs to sign a device in. */
    val ready: Boolean get() = spec != null && started

    /**
     * Takes what the homelab sent for an outage: the directory, if the homelab signed it and it
     * is not older than the one that the node has, and the devices of the homelab. The first
     * call starts the server. With null, the node keeps what it has and signs nobody in.
     */
    fun apply(wanted: Trust.SignIn?) {
        spec = wanted
        if (wanted == null) return
        Files.mkdirs(identityDir)
        Files.writeAtomic("$identityDir/${IdentityStore.PUBLIC_KEY_FILE}", wanted.authorityKey + "\n")
        val sent = Signed.directory(wanted.directory, wanted.authorityKey)
        if (wanted.directory.isNotEmpty() && sent == null) {
            logger.error { "the directory from the homelab has no valid signature: the node keeps its own" }
        }
        val kept = Files.readTextOrNull(directoryFile)?.let { Signed.directory(it, wanted.authorityKey) }
        val newer = sent != null && sent.version >= (kept?.version ?: 0)
        if (newer && Files.readTextOrNull(directoryFile) != wanted.directory) Files.writeAtomic(directoryFile, wanted.directory)
        val readable = wanted.devices.isNotEmpty() && parse(wanted.devices) != null
        if (readable && Files.readTextOrNull(devicesFile) != wanted.devices) {
            Files.writeAtomic(devicesFile, wanted.devices, OWNER_ONLY)
        }
        start(wanted)
    }

    private fun start(wanted: Trust.SignIn) {
        val pool = meshAddress()?.substringAfterLast('.')?.toIntOrNull()
        if (started || pool == null) return
        started = true
        val server = SignInServer(
            dir = "$dir/control",
            identityDir = identityDir,
            setup = SignInServer.Setup(vpn = VpnConfig(wanted.clientSubnet, wanted.utilitySubnet)),
            role = SignInServer.Role(
                issuer = "trusted:${wanted.node}",
                ownSessions = true,
                pool = Devices.Pool(node = pool, known = ::knownDevices),
                gateway = { directory -> Gateway(directory) },
            ),
        )
        scope.launch {
            // The Traefik of the stack comes from the loopback address, and a node that ends TLS itself from the mesh.
            val failure = runCatchingCancellable { server.run(ALL_ADDRESSES, PORT) }
            logger.error { "the sign-in of the trusted node stopped: ${failure.exceptionOrNull()?.message}" }
            started = false
        }
    }

    /**
     * Sends the devices of this node to the exit of each node again. The agent of a node keeps
     * them in memory only.
     */
    suspend fun refresh() {
        if (lock.withLock { admitted.isEmpty() }) return
        push()
    }

    /** Sends the devices to each exit, and returns the ids of the nodes that took them. */
    private suspend fun push(): Set<String> {
        val exits = spec?.exits.orEmpty()
        val body = JSON.encodeToString(lock.withLock { admitted.values.toList() })
        return coroutineScope {
            exits.map { exit ->
                async {
                    runCatchingCancellable {
                        @Suppress("HttpUrlsUsage") // WireGuard of the mesh encrypts the call.
                        val response = http.put("http://${exit.listen}${Mesh.STAND_IN_PATH}") { setBody(body) }
                        check(response.status.isSuccess()) { "status ${response.status.value}" }
                        JSON.decodeFromString<Mesh.ExitStatus>(response.bodyAsText())
                        exit.node
                    }.getOrNull()
                }
            }.awaitAll().filterNotNull().toSet()
        }
    }

    /** The devices that the homelab created. The node accepts them with their own secrets and addresses. */
    private fun knownDevices(): List<Device> {
        val text = Files.readTextOrNull(devicesFile) ?: return emptyList()
        if (text != knownText) {
            known = parse(text).orEmpty()
            knownText = text
        }
        return known
    }

    private fun parse(text: String): List<Device>? = runCatching { JSON.decodeFromString<List<Device>>(text) }.getOrNull()

    /** The site of an exit: the last part of its address, as on the homelab. */
    private fun siteOf(exit: Trust.Exit): Int = exit.address.substringAfterLast('.').toInt()

    /** The tunnels that the trusted node gives: the exit of each node, for a device with a role of the exits. */
    private inner class Gateway(private val directory: () -> Directory?) : TunnelGateway {
        override val away: StateFlow<Boolean> get() = homelabAway

        override fun exitNodes(): List<ExitNode> {
            val exits = spec?.exits.orEmpty().map { ExitNode(siteOf(it), it.node, it.host) }
            // The app needs one entry. With no exit, it measures the name of the sign-in.
            return exits.ifEmpty { listOf(ExitNode(1, spec?.node.orEmpty(), spec?.name.orEmpty())) }
        }

        override fun exits(roles: List<String>): List<ExitResource> {
            if (directory()?.vpn?.nodeExitFor(roles) != true) return emptyList()
            return spec?.exits.orEmpty().map { exit ->
                val site = siteOf(exit)
                ExitResource(site, "exit-${exit.node}", "Exit via ${exit.node}", listOf(site), listOf(exit.node))
            }
        }

        override suspend fun admit(device: Device, publicKey: String, node: String?): Connection {
            val users = directory() ?: error("the node has no directory")
            val roles = users.rolesOf(device.id, device.userId) ?: error("the device has no access")
            check(users.vpn.nodeExitFor(roles)) { "the device has no role of the exits" }
            lock.withLock { admitted = admitted + (device.address to Mesh.VpnPeer(publicKey, device.address, roles)) }
            val took = push()
            val sites = spec?.exits.orEmpty().filter { it.node in took }.map { exit ->
                Site(siteOf(exit), exit.node, "${exit.host}:${exit.port}", exit.publicKey, exit.address, exit.port)
            }
            check(sites.isNotEmpty()) { "no exit of a node took the device" }
            return Connection(sites)
        }

        override suspend fun remove(device: Device, publicKey: String) {
            val gone = lock.withLock {
                val held = admitted[device.address]?.publicKey == publicKey
                if (held) admitted = admitted - device.address
                held
            }
            if (gone) push()
        }
    }

    companion object {
        /** The port of the loopback address where the Traefik of the stack reaches the sign-in. */
        const val PORT = Trust.SIGN_IN_PORT
        private const val ALL_ADDRESSES = "0.0.0.0"
        private const val PUSH_TIMEOUT_MS = 3000L
        private val OWNER_ONLY = "600".toInt(8)
        private val JSON = Signed.JSON
    }
}
