package homegap.trust

import homegap.VERSION
import homegap.api.OutsideCheckDto
import homegap.api.TrustedJoinRequestDto
import homegap.api.TrustedLinkDto
import homegap.api.TrustedNodeDto
import homegap.config.AppConfig
import homegap.config.identityDir
import homegap.config.meshDir
import homegap.config.signInDir
import homegap.discovery.TlsMode
import homegap.identity.IdentityStore
import homegap.identity.Keys
import homegap.identity.Signed
import homegap.model.DesiredState
import homegap.platform.Crypto
import homegap.platform.Files
import homegap.platform.nowMillis
import homegap.provision.Mesh
import homegap.provision.Trust
import homegap.reconcile.ReconcileLog
import homegap.state.StateStore
import homegap.state.TrustedNodeState
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * The trusted nodes, as the orchestrator keeps them: the invites, the machines that ask to
 * join, the decision of the owner, and what the mesh needs for each node that joined.
 *
 * The owner decides each join. A machine that asks gets nothing before that, and after it only
 * what the homelab signed.
 */
class TrustedNodes(
    private val state: StateStore,
    private val identity: IdentityStore,
    private val log: ReconcileLog,
    private val now: () -> Long = ::nowMillis,
) {
    /**
     * What a call needs besides the state: the config, the nodes as peers with their endpoints
     * ([edges]) and the WireGuard key of the homelab for the tunnel ([homelabKey], null before
     * the mesh agent made it).
     */
    class Context(
        val cfg: AppConfig,
        val edges: List<Mesh.Peer>,
        val homelabKey: String?,
        /** The names and the certificate of each trusted node, by its id. */
        val tls: Map<String, Trust.Tls> = emptyMap(),
        /** What a trusted node needs to sign devices in while the homelab is away, or null if it does not. */
        val signIn: Trust.SignIn? = null,
        /** The alert channels for the time that the homelab is away, or null with none. */
        val alerts: Trust.Alerts? = null,
        /** The status page and the checks from outside. */
        val outside: Outside = Outside(),
    )

    /** What a trusted node shows and checks for the public: the status page, and each public name through each node. */
    class Outside(val statusPage: Trust.StatusPage? = null, val probes: List<Trust.Probe> = emptyList())

    /** The address of the join, and true if no node can read what goes through it. */
    class JoinAddress(val base: String, val private: Boolean)

    /** A new invite and its token. The homelab does not keep the token. */
    class Invited(val invite: Invite, val token: String)

    /**
     * Makes an invite for [id], which ends an older one. The node must be in the config and
     * must not have a machine yet.
     */
    suspend fun invite(ctx: Context, id: String, address: JoinAddress): Invited {
        requireNotNull(ctx.cfg.trustedNode(id)) { "there is no trusted node $id in the config" }
        check(state.trusted(id)?.keys == null) { "$id has a machine already. Remove the node to join another machine." }
        val token = Crypto.token(TOKEN_LENGTH)
        val cfg = ctx.cfg
        val invite = Invite(id, Keys.fingerprint(token), now() + LIFETIME.inWholeMilliseconds, address.base, images(cfg))
        state.updateTrusted(id) { current ->
            (current ?: TrustedNodeState(slot = freeSlot())).copy(invite = invite, request = null, declined = null)
        }
        publish(ctx)
        log.change(DOMAIN, "made an invite, valid for ${LIFETIME.inWholeHours} hours and for one machine", id)
        return Invited(invite, token)
    }

    /** The images that the stack of a trusted node runs: the HomeGAP image of the nodes and their Traefik. */
    private fun images(cfg: AppConfig) =
        TrustedStack.Images(cfg.agent.image, cfg.nodeStack.traefikImage, cfg.agent.revision)

    private fun freeSlot(): Int {
        val used = state.snapshot().trusted.values.map { it.slot }.toSet()
        return (0 until MAX_SLOTS).firstOrNull { it !in used } ?: error("no free slot for a trusted node")
    }

    /**
     * Takes each new join request that the sign-in wrote for an open invite. A request with the
     * check code that the setup over SSH read on the machine is accepted at once: the owner set
     * that machine up.
     */
    suspend fun takeRequests(ctx: Context) {
        for ((id, request) in Joins.requests(ctx.cfg.signInDir)) {
            val current = state.trusted(id) ?: continue
            val open = current.invite?.tokenHash == request.tokenHash && current.keys == null
            if (!open || current.declined == request.keys) continue
            val fresh = current.request != request
            if (fresh) state.updateTrusted(id) { it?.copy(request = request) }
            val code = CheckCode.of(request.keys)
            // The request can arrive before the setup read the code, so a known request counts too.
            when {
                current.setupCode == code && ctx.homelabKey != null -> accept(ctx, id)
                fresh -> log.change(DOMAIN, "a machine at ${request.from} asks to join. Its check code: $code", id)
            }
        }
    }

    /** Keeps the check code that the setup over SSH read on the machine of [id], or why the setup failed. */
    suspend fun setupDone(id: String, code: String?, error: String?) {
        state.updateTrusted(id) { it?.copy(setupCode = code, setupError = error, setupAt = now()) }
    }

    /** Accepts the machine that asked to join as [id]. The node gets its place on the networks at once. */
    suspend fun accept(ctx: Context, id: String): String {
        val request = checkNotNull(state.trusted(id)?.request) { "no machine asks to join as $id" }
        checkNotNull(ctx.homelabKey) { "the mesh agent of the homelab has no key for the tunnel yet. Try again in a moment." }
        state.updateTrusted(id) { node ->
            node?.copy(keys = request.keys, request = null, invite = null, joinedAt = now(), declined = null, setupCode = null)
        }
        publish(ctx)
        log.change(DOMAIN, "accepted the machine at ${request.from} as a trusted node", id)
        return "Accepted $id. It joins the mesh in the next pass."
    }

    /** Declines the machine that asked to join as [id]. Its invite ends. */
    suspend fun decline(ctx: Context, id: String): String {
        val request = checkNotNull(state.trusted(id)?.request) { "no machine asks to join as $id" }
        state.updateTrusted(id) { it?.copy(request = null, invite = null, declined = request.keys) }
        publish(ctx)
        log.change(DOMAIN, "declined the machine at ${request.from}", id)
        return "Declined the machine. Make a new invite to join another one."
    }

    /** Forgets [id]: its keys, its invite and its answer. The node leaves the mesh in the next pass. */
    suspend fun forget(ctx: Context, id: String) {
        if (state.trusted(id) == null) return
        state.updateTrusted(id) { null }
        publish(ctx)
        log.change(DOMAIN, "removed the trusted node and its keys", id)
    }

    /**
     * What the mesh needs for the trusted nodes that joined and that the config has. The call
     * also ends each invite that is too old, and brings the answers of the join up to date.
     */
    suspend fun plan(ctx: Context): Trust.Plan {
        for ((id, node) in state.snapshot().trusted) {
            val expired = node.invite?.let { it.expiresAt <= now() } == true && node.request == null
            if (expired) state.updateTrusted(id) { it?.copy(invite = null) }
        }
        publish(ctx)
        rememberAnswers(ctx.cfg)
        val mesh = ctx.cfg.mesh
        val joined = state.snapshot().trusted.filter { (id, node) -> node.keys != null && ctx.cfg.trustedNode(id) != null }
        if (joined.isEmpty()) return Trust.Plan()
        val peers = joined.mapNotNull { (id, node) ->
            node.keys?.let { Mesh.Peer(id, it.mesh, Trust.meshAddress(mesh, node.slot), endpoint = null) }
        }
        val home = joined.mapNotNull { (id, node) ->
            val network = network(ctx, id, node) ?: return@mapNotNull null
            val state = Trust.State(
                network = network,
                version = VERSION,
                images = images(ctx.cfg),
                tls = ctx.tls[id],
                signIn = ctx.signIn?.copy(node = id),
                alerts = ctx.alerts,
                statusPage = ctx.outside.statusPage,
                probes = ctx.outside.probes,
            )
            val text = Signed.JSON.encodeToString(state)
            node.keys?.let { Trust.HomePeer(id, it.trust, network.trustAddress, text) }
        }
        return Trust.Plan(
            peers = peers.sortedBy { it.id },
            relays = peers.map { Mesh.Relay(it.address, mesh.trustPort) },
            home = Trust.HomeSpec(mesh.trustSubnet, mesh.trustPort, Trust.homelabAddress(mesh), home.sortedBy { it.id }),
        )
    }

    /** Where the node [id] is on the networks, or null while the homelab has no key for the tunnel. */
    private fun network(ctx: Context, id: String, node: TrustedNodeState): Trust.Network? {
        val mesh = ctx.cfg.mesh
        return Trust.Network(
            node = id,
            meshSubnet = mesh.subnet,
            meshPort = mesh.port,
            meshAddress = Trust.meshAddress(mesh, node.slot),
            edges = ctx.edges.sortedBy { it.id },
            trustSubnet = mesh.trustSubnet,
            trustPort = mesh.trustPort,
            trustAddress = Trust.nodeAddress(mesh, node.slot),
            homelabTrust = Trust.homelabAddress(mesh),
            homelabKey = ctx.homelabKey ?: return null,
        )
    }

    /**
     * Writes the invites and the answers for the sign-in. The network of a node that joined gets
     * a new signature only after a change, so the file does not change in each pass.
     */
    private suspend fun publish(ctx: Context) {
        for ((id, node) in state.snapshot().trusted) {
            if (node.keys == null) continue
            val payload = network(ctx, id, node)?.let { Signed.JSON.encodeToString(it) } ?: continue
            if (node.network?.let { Signed.parse(it)?.payload } == payload) continue
            state.updateTrusted(id) { it?.copy(network = identity.seal(payload).render()) }
        }
        val nodes = state.snapshot().trusted
        val answers = nodes.mapNotNull { (id, node) ->
            val accepted = node.keys?.let { keys -> node.network?.let { JoinAnswer(keys, accepted = true, network = it) } }
            (accepted ?: node.declined?.let { JoinAnswer(it, accepted = false) })?.let { id to it }
        }
        Joins.writeBook(ctx.cfg.identityDir, JoinBook(nodes.values.mapNotNull { it.invite }, answers.toMap()))
    }

    /** The trusted nodes that joined and that the config has. */
    fun joined(cfg: AppConfig): List<String> =
        state.snapshot().trusted.filter { (id, node) -> node.keys != null && cfg.trustedNode(id) != null }.keys.sorted()

    /**
     * The mesh address of the trusted node that the nodes send their passthrough names to while
     * the homelab is away: the first node that serves a certificate. Null with none.
     */
    fun standIn(cfg: AppConfig): String? {
        val stored = state.snapshot().trusted
        val ready = joined(cfg).firstOrNull { stored[it]?.certificateEnds != null } ?: return null
        return stored[ready]?.let { Trust.meshAddress(cfg.mesh, it.slot) }
    }

    /** The mesh address of the first trusted node that joined, or null with none. */
    fun address(cfg: AppConfig): String? {
        val stored = state.snapshot().trusted
        return joined(cfg).firstNotNullOfOrNull { id -> stored[id]?.let { Trust.meshAddress(cfg.mesh, it.slot) } }
    }

    /** Keeps what each node that joined said about its certificate at its last answer. */
    private suspend fun rememberAnswers(cfg: AppConfig) {
        val reached = reached(cfg)
        for ((id, node) in state.snapshot().trusted) {
            val ends = reached[id]?.status?.certificateEnds ?: continue
            if (node.keys != null && node.certificateEnds != ends) state.updateTrusted(id) { it?.copy(certificateEnds = ends) }
        }
    }

    /** The request of the node [id] for its certificate, from its last answer. */
    fun request(cfg: AppConfig, id: String): Trust.Request? = reached(cfg)[id]?.status?.request

    /** The end of the certificate that the node [id] served at its last answer (epoch s). */
    fun certificateEnds(id: String): Long? = state.trusted(id)?.certificateEnds

    /** Each trusted node of the config, and each one that only the state has, for the dashboard. */
    fun status(cfg: AppConfig): List<TrustedNodeDto> {
        val stored = state.snapshot().trusted
        val reached = reached(cfg)
        val ids = (cfg.trustedNodes.map { it.id } + stored.keys).distinct()
        return ids.map { id -> status(cfg, id, stored[id], reached[id]) }
    }

    private fun status(cfg: AppConfig, id: String, node: TrustedNodeState?, reached: Trust.Reached?): TrustedNodeDto {
        val answered = reached?.at?.takeIf { it > 0 }
        val joined = node?.keys != null
        return TrustedNodeDto(
            id = id,
            state = stateOf(node),
            configured = cfg.trustedNode(id) != null,
            meshAddress = node?.takeIf { joined }?.let { Trust.meshAddress(cfg.mesh, it.slot) },
            inviteExpiresAt = node?.invite?.expiresAt,
            request = node?.request?.let { TrustedJoinRequestDto(it.at, it.from, CheckCode.of(it.keys)) },
            joinedAt = node?.joinedAt,
            reachedAt = answered,
            reachable = joined && answered != null && now() - answered < REACHED_WITHIN.inWholeMilliseconds,
            error = reached?.error?.takeIf { joined },
            via = reached?.status?.via,
            version = reached?.status?.version,
            signIn = reached?.status?.signIn == true,
            checks = reached?.status?.checks.orEmpty().map { OutsideCheckDto(it.name, it.node, it.ok, it.status, it.millis, it.error) },
            checkedAt = reached?.status?.checkedAt?.takeIf { it > 0 },
            outOfDate = joined && reached?.status?.images?.let { it != images(cfg) } == true,
            updateService = reached?.status?.updateService == true,
            links = reached?.status?.links.orEmpty().map { link ->
                TrustedLinkDto(link.id, link.handshakeAt.takeIf { it > 0 }?.let { it * MILLIS })
            },
        )
    }

    private fun stateOf(node: TrustedNodeState?): String = when {
        node == null -> NEW
        node.keys != null -> JOINED
        node.request != null -> ASKED
        node.invite != null && node.invite.expiresAt > now() -> INVITED
        node.declined != null -> DECLINED
        else -> NEW
    }

    private fun reached(cfg: AppConfig): Map<String, Trust.Reached> {
        val text = Files.readTextOrNull("${cfg.meshDir}/${Trust.STATUS_FILE}") ?: return emptyMap()
        return runCatching { Signed.JSON.decodeFromString<Map<String, Trust.Reached>>(text) }.getOrDefault(emptyMap())
    }

    companion object {
        const val NEW = "new"
        const val INVITED = "invited"
        const val ASKED = "asked"
        const val DECLINED = "declined"
        const val JOINED = "joined"

        private const val DOMAIN = "trusted"
        private const val TOKEN_LENGTH = 40
        private const val MAX_SLOTS = 8
        private const val MILLIS = 1000L
        private const val JOIN_LABEL = "vpn-join"
        private const val JOIN_PATH = "/join"
        private val LIFETIME = 24.hours

        /** The mesh agent sends the state four times a minute. Without an answer for this long, the node is away. */
        private val REACHED_WITHIN = 60.seconds

        /**
         * The address of the join for [cfg] and [plan], or null if the homelab has no public name
         * for it.
         * - `sign_in.join_host`, or `vpn-join.<domain>` behind a front door that the nodes pass
         *   through: the Traefik of the homelab ends TLS, so no node reads the join.
         * - In each other case, the name of the sign-in, where a node ends TLS.
         */
        fun joinAddress(cfg: AppConfig, plan: DesiredState?): JoinAddress? {
            val door = plan?.frontDoor
            val passedThrough = door != null && door.wildcard && door.tls == TlsMode.PASSTHROUGH
            val host = cfg.signIn.joinHost ?: "$JOIN_LABEL.${cfg.domain}".takeIf { passedThrough }
            if (host != null) return JoinAddress("https://$host", private = passedThrough)
            return cfg.signIn.url?.let { JoinAddress(it.trimEnd('/') + JOIN_PATH, private = false) }
        }

        /** The name of the join that the Traefik of the homelab routes, or null if the sign-in name carries the join. */
        fun joinHost(cfg: AppConfig, plan: DesiredState?): String? =
            joinAddress(cfg, plan)?.base?.removePrefix("https://")?.takeIf { '/' !in it }
    }
}
