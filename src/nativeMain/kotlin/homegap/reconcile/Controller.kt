package homegap.reconcile

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import homegap.VERSION
import homegap.acme.CertMaterial
import homegap.acme.CertNames
import homegap.acme.CertProbes
import homegap.acme.CertificateStatus
import homegap.acme.NodeCertificate
import homegap.acme.TrustedCertificate
import homegap.acme.renewalIsLate
import homegap.alerts.AlertService
import homegap.alerts.ChannelSenders
import homegap.api.*
import homegap.clients.*
import homegap.clients.SshSession.Companion.shQuote
import homegap.config.AppConfig
import homegap.config.ConfigLoader
import homegap.config.GeoLocation
import homegap.config.NodeConfig
import homegap.config.TrustedNodeConfig
import homegap.config.meshDir
import homegap.config.vpnDir
import homegap.config.parseDuration
import homegap.config.sharedDirProblems
import homegap.di.ExternalHttp
import homegap.di.LocalHttp
import homegap.di.RunOptions
import homegap.discovery.Access
import homegap.discovery.DiscoveryMemory
import homegap.discovery.DockerClient
import homegap.discovery.DockerContainerSummary
import homegap.discovery.ServiceSpec
import homegap.discovery.TraefikApi
import homegap.discovery.TraefikRouter
import homegap.discovery.clientAddressIssue
import homegap.discovery.concernsHomegap
import homegap.discovery.declaresService
import homegap.discovery.traefikApiUrl
import homegap.discovery.traefikApiUrls
import homegap.identity.IdentityStore
import homegap.provision.Mesh
import homegap.identity.NodeNames
import homegap.identity.Signed
import homegap.identity.VpnAccess
import homegap.model.DesiredState
import homegap.model.LabelIssue
import homegap.model.HomelabServices
import homegap.model.Planner
import homegap.model.SignInAway
import homegap.model.isHttpLike
import homegap.platform.Crypto
import homegap.platform.Files
import homegap.platform.nowMillis
import homegap.platform.queryNameserver
import homegap.platform.runCatchingCancellable
import homegap.provision.NodeTemplates
import homegap.provision.Trust
import homegap.speedtest.SpeedTestStore
import homegap.speedtest.SpeedTestTokens
import homegap.speedtest.TunnelSpeedTest
import homegap.speedtest.newResultId
import homegap.state.ControllerState
import homegap.state.NodeState
import homegap.state.StateStore
import homegap.trust.StandIn
import homegap.trust.TrustedNodes
import homegap.trust.TrustedSetup
import homegap.trust.TrustedStack
import io.ktor.client.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import kotlin.concurrent.Volatile
import kotlin.coroutines.ContinuationInterceptor
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

/**
 * The reconciler: moves the actual state to the desired state (labels and config) in six
 * independent domains. A pass starts on a Docker event (debounced), after each resync interval
 * and on a request from the dashboard. A failure in one domain never blocks the others.
 */
@Inject
@SingleIn(AppScope::class)
class Controller(
    options: RunOptions,
    initialConfig: AppConfig,
    private val docker: DockerClient,
    @LocalHttp private val localHttp: HttpClient,
    @ExternalHttp private val externalHttp: HttpClient,
    val log: ReconcileLog,
    val state: StateStore,
    private val ssh: SshPool,
    val speedTokens: SpeedTestTokens,
    val speedStore: SpeedTestStore,
    private val identity: IdentityStore,
) {
    private val configPath = options.configPath
    private val dryRunOverride = options.dryRun

    @Volatile var config: AppConfig = initialConfig
        private set
    private val passMutex = Mutex()
    private val sshPortMove = SshPortMove(state, ssh, log)
    private val passTimes = PassTimes()

    /**
     * The event loop that owns the state of the controller. The maps and lists below are plain,
     * and only code on this loop reads or changes them. The HTTP server has its own threads:
     *
     * - A request that reads gets a finished value: [status], [config], [desired], [lastDiff].
     *   It never waits for the loop.
     * - A request that changes something goes to the loop through [onLoop].
     */
    @Volatile private var loop: CoroutineDispatcher? = null

    private val published = MutableStateFlow<StatusSnapshot?>(null)

    /** The newest status of the system. The loop builds it, and each reader gets the same value. */
    val status: StateFlow<StatusSnapshot?> = published

    /** Runs [action] on the loop, then publishes the status, so the caller reads its own change. */
    private suspend fun <T> onLoop(action: suspend () -> T): T {
        val run: suspend () -> T = { action().also { publishStatus() } }
        return loop?.let { withContext(it) { run() } } ?: run()
    }

    /** Builds the status on the loop and publishes it. */
    suspend fun refreshStatus(): StatusSnapshot = loop?.let { withContext(it) { publishStatus() } } ?: publishStatus()

    private fun publishStatus(): StatusSnapshot = snapshot().also { published.value = it }

    /**
     * Keeps [status] current: after each change, and every few seconds while a dashboard listens,
     * because the tunnel status comes from files with no change signal.
     */
    private suspend fun keepStatusCurrent(scope: CoroutineScope) {
        val wake = changes.conflate().produceIn(scope)
        while (true) {
            publishStatus()
            val listening = published.subscriptionCount.value > 0
            withTimeoutOrNull(if (listening) STATUS_RECHECK else STATUS_IDLE) { wake.receive() }
            // Changes come in groups (a pass writes many log entries): one build for the group.
            delay(STATUS_SETTLE)
        }
    }

    /** Increases at each change of the status in memory (a pass, a background job). */
    private val revision = MutableStateFlow(0L)

    /** Emits after each change that the dashboard can show. */
    val changes: Flow<Long>
        get() = merge(revision, state.revision, log.revision)
    private val triggers = Channel<String>(Channel.UNLIMITED)
    private val forceProvision = mutableSetOf<String>()

    /** Background provisioning per node: the kind of work and its job. */
    private val jobs = mutableMapOf<String, Pair<NodeReconciler.Kind, Job>>()

    /** Why the pending provisioning of a node does not run yet. The dashboard shows it. */
    private val waiting = mutableMapOf<String, String>()
    private var jobScope: CoroutineScope? = null
    private val speedRunning = mutableSetOf<String>()

    val dryRun: Boolean get() = dryRunOverride || config.reconcile.dryRun

    // The latest results. The dashboard reads them.
    @Volatile var desired: DesiredState? = null
        private set

    @Volatile var lastDiff: List<DiffItemDto> = emptyList()
        private set

    @Volatile var lastSummary: ReconcileSummaryDto? = null
        private set

    @Volatile var reconciling: Boolean = false
        private set

    @Volatile private var nodeObs: Map<String, NodeObservation> = emptyMap()

    @Volatile private var serviceHealth: Map<String, Map<String, ServiceNodeHealthDto>> = emptyMap()

    @Volatile private var dnsObs: List<DnsReconciler.Observed> = emptyList()

    /** The forwards of the last pass that had the container list. A pass with no list keeps them. */
    private var meshForwards = MeshForwards.Result()

    /** The names with an A record of each node in [plan], with the address of the node. */
    private fun nodeNames(plan: DesiredState): Map<String, NodeNames> =
        plan.dns.filter { it.type == "A" }.groupBy { it.nodeId }.mapValues { (_, records) ->
            NodeNames(records.first().value, records.map { it.fqdn }.distinct().sorted())
        }

    /** The exit at the homelab and the DNS servers of the tunnel, from the config. The tunnel has no IPv6. */
    private fun vpnAccess(cfg: AppConfig): VpnAccess {
        val exits = cfg.vpn.exitNodes
        val dns = cfg.vpn.tunnelDns
        return VpnAccess(
            exitRoles = exits.roles.takeIf { exits.homelab },
            resolvers = dns.resolvers.filter { IPV4.matches(it) },
            resolverRoles = dns.roles,
            nodeExitRoles = exits.roles.takeIf { exits.nodes },
        )
    }

    /** The exit of the node [id], or null if the nodes are no exits or the node has no slot yet. */
    private fun nodeExit(cfg: AppConfig, id: String): Mesh.NodeExit? {
        if (!cfg.vpn.exitNodes.nodes) return null
        val slot = knownNodeSlots()[id] ?: return null
        val meshAddress = Mesh.nodeAddress(cfg.mesh, slot)
        return Mesh.NodeExit(
            subnet = cfg.vpn.clientSubnet,
            address = Mesh.exitAddress(cfg.vpn.clientSubnet, meshAddress),
            port = cfg.vpn.exitPort,
            listen = "$meshAddress:${Mesh.AGENT_PORT}",
            homelab = Mesh.homelabAddress(cfg.mesh),
            control = nodeControl(cfg, id, meshAddress),
            standIn = trusted.address(cfg).takeIf { signInMode.authority == StandIn.TRUSTED },
        )
    }

    /** The control side of the node [id], or null if the sign-in has no public name. */
    private fun nodeControl(cfg: AppConfig, id: String, meshAddress: String): Mesh.NodeControl? {
        // A node signs devices in only if the config gives it that part.
        if (signInMode.authority != StandIn.EDGES) return null
        val name = cfg.signIn.url?.removePrefix("https://")?.substringBefore('/') ?: return null
        val node = cfg.node(id) ?: return null
        return Mesh.NodeControl(
            name = name,
            listen = "$meshAddress:${Mesh.CONTROL_PORT}",
            authorityKey = identity.publicKey,
            node = id,
            host = node.ipv4() ?: node.host,
            utilitySubnet = cfg.vpn.utilitySubnet,
        )
    }
    private val homelabMesh by lazy { HomelabMesh(config.meshDir) }
    private val meshRec by lazy { MeshReconciler(homelabMesh) }

    /** The trusted nodes: their invites, their joins and their place in the mesh. */
    private val trusted = TrustedNodes(state, identity, log)

    /** What a call for the trusted nodes needs: the nodes as peers, and the key of the homelab for the tunnel. */
    private fun trustContext(cfg: AppConfig): TrustedNodes.Context {
        val edges = activeNodes(cfg).mapNotNull { node ->
            val known = state.node(node.id)
            val key = known.meshPublicKey ?: return@mapNotNull null
            val slot = known.slot ?: return@mapNotNull null
            Mesh.Peer(node.id, key, Mesh.nodeAddress(cfg.mesh, slot), node.meshEndpoint())
        }
        val key = homelabMesh.status()?.trustKey
        return TrustedNodes.Context(cfg, edges, key, trustTls, standInSpec(cfg), trustedAlerts(cfg), outside(cfg))
    }

    /**
     * The status page for the time that the homelab is away, and each public name through each
     * node that serves it, for the checks of the trusted node from outside.
     */
    private fun outside(cfg: AppConfig): TrustedNodes.Outside {
        val page = Trust.StatusPage(cfg.statusPage.title, cfg.domain).takeIf { cfg.statusPage.enabled }
        val services = desired?.services.orEmpty()
            .filter { it.isHttpLike() && !it.hostname.startsWith("*") && it.access == Access.PUBLIC && !it.paused }
        val probes = cfg.nodes.flatMap { node ->
            val address = node.ipv4() ?: node.publicIpv6
            services.filter { it.servesNode(node.id) }.mapNotNull { service ->
                address?.let { Trust.Probe(service.hostname, node.id, it) }
            }
        }
        return TrustedNodes.Outside(page, probes.distinct().sortedWith(compareBy({ it.name }, { it.node })))
    }

    /** The alerts of the homelab. */
    val alerts by lazy { AlertService("${config.dataDir}/alerts.json", ChannelSenders(externalHttp, ::nowMillis), log) }

    private fun alertInput(): AlertService.Input {
        val cfg = config
        val dashboard = cfg.dashboard.publishedHost(cfg.domain)?.let { "https://$it" }
        return AlertService.Input(cfg.alerts, status.value, dashboard)
    }

    /** Mutes the alerts for [minutes], or ends the mute with 0. A trusted node gets the mute in the next pass. */
    suspend fun muteAlerts(minutes: Int): String {
        val message = alerts.mute(if (minutes > 0) nowMillis() + minutes * MINUTE_MS else null)
        trigger("alerts")
        return message
    }

    /** What a trusted node needs to send an alert while the homelab is away. Null with no channel. */
    private fun trustedAlerts(cfg: AppConfig): Trust.Alerts? {
        val channels = alerts.channels(cfg.alerts).takeIf { it.isNotEmpty() } ?: return null
        return Trust.Alerts(channels, cfg.alerts.holdMs, cfg.alerts.repeatMs, alerts.muteUntil.value, cfg.domain)
    }

    /**
     * What the trusted node needs to sign devices in while the homelab is away: the directory
     * and the devices of the sign-in, and the exit of each node that the homelab reaches. Null
     * if the trusted node does not stand in.
     */
    private fun standInSpec(cfg: AppConfig): Trust.SignIn? {
        if (signInMode.authority != StandIn.TRUSTED) return null
        val name = cfg.signInHost ?: return null
        val vpn = Files.readTextOrNull("${cfg.vpnDir}/${Mesh.VPN_STATUS_FILE}")
            ?.let { runCatching { Signed.JSON.decodeFromString<Mesh.VpnStatus>(it) }.getOrNull() }
        val slots = knownNodeSlots()
        val exits = vpn?.exits.orEmpty().mapNotNull { exit ->
            val listen = slots[exit.node]?.let { "${Mesh.nodeAddress(cfg.mesh, it)}:${Mesh.AGENT_PORT}" }
            listen?.let { Trust.Exit(exit.node, exit.host, exit.port, exit.address, exit.publicKey, it) }
        }
        return Trust.SignIn(
            node = "",
            name = name,
            clientSubnet = cfg.vpn.clientSubnet,
            utilitySubnet = cfg.vpn.utilitySubnet,
            authorityKey = identity.publicKey,
            directory = Files.readTextOrNull("${cfg.vpnDir}/${Mesh.VPN_DIRECTORY_FILE}").orEmpty(),
            devices = Files.readTextOrNull("${cfg.vpnDir}/${Mesh.VPN_DEVICES_FILE}").orEmpty(),
            exits = exits.sortedBy { it.node },
        )
    }

    private val trustedCert by lazy { TrustedCertificate("${config.dataDir}/acme", nodeCert) }

    /** The names that the nodes pass through, from the last discovery that worked. */
    private var trustedNames: List<String> = emptyList()

    /** The names and the certificate of each trusted node, from the last pass. */
    private var trustTls: Map<String, Trust.Tls> = emptyMap()

    /**
     * The names that each trusted node ends TLS for, with its certificate. A node that has no
     * certificate for its request gets an order, which runs outside the pass.
     */
    private suspend fun trustedTls(ctx: ReconcileContext): Map<String, Trust.Tls> {
        val cfg = ctx.config
        val names = trustedNames
        if (names.isEmpty()) return emptyMap()
        val bunny = cfg.bunny.apiKey.resolve()?.let { BunnyClient(externalHttp, cfg.bunny.apiUrl, it) }
        val background = jobScope?.let { scope ->
            { order: suspend () -> Unit ->
                scope.launch {
                    order()
                    trigger("certificate")
                }
                Unit
            }
        }
        return trusted.joined(cfg).associateWith { id ->
            val wanted = TrustedCertificate.Wanted(names, trusted.request(cfg, id), bunny)
            Trust.Tls(names, trustedCert.ensure(ctx, id, wanted, background))
        }
    }

    private fun trustedCertificateStatus(cfg: AppConfig, id: String): TrustedCertificateDto? {
        val names = trustTls[id]?.names ?: return null
        val request = trusted.request(cfg, id)
        val record = trustedCert.record(id)
        val issued = trustedCert.certificate(id, request) != null
        val failed = record?.error != null && request != null && record.failedRequest == TrustedCertificate.hashOf(request)
        return TrustedCertificateDto(
            state = when {
                trustedCert.running(id) -> "ordering"
                issued -> "issued"
                request == null -> "waiting"
                failed -> "failed"
                else -> "due"
            },
            names = names,
            notAfter = record?.notAfter?.takeIf { issued },
            installed = issued && trusted.certificateEnds(id) == record?.notAfter,
            error = record?.error?.takeIf { failed && !issued },
        )
    }

    /**
     * Makes an invite for the trusted node [id]. A node that the config does not have yet goes
     * into the config first.
     */
    suspend fun inviteTrusted(id: String): TrustedInviteResponse = onLoop {
        val address = checkNotNull(TrustedNodes.joinAddress(config, desired)) {
            "the join needs a public name: set sign_in.url or sign_in.join_host"
        }
        if (config.trustedNode(id) == null) {
            editConfig { it.copy(trustedNodes = it.trustedNodes + TrustedNodeConfig(id)) }
        }
        val invited = trusted.invite(trustContext(config), id, address)
        val note = when {
            address.private -> "The nodes pass the join through to the homelab. No node can read it."
            else -> "A node ends TLS for the join, so it can read the request. Compare the check code before you accept."
        }
        val message = "Invite for $id made. Run the command on the machine in the next 24 hours."
        TrustedInviteResponse(message, TrustedStack.command(invited.invite, invited.token), invited.invite.expiresAt, note)
    }

    suspend fun acceptTrusted(id: String): String = onLoop {
        trusted.accept(trustContext(config), id).also { trigger("trusted") }
    }

    suspend fun declineTrusted(id: String): String = onLoop { trusted.decline(trustContext(config), id) }

    /** Removes the trusted node [id] from the config and forgets its keys. */
    suspend fun removeTrusted(id: String): String = onLoop {
        if (config.trustedNode(id) != null) {
            editConfig { current -> current.copy(trustedNodes = current.trustedNodes.filter { it.id != id }) }
        }
        trusted.forget(trustContext(config), id)
        // The machine can still hold the key, so its certificate ends now.
        val cfg = config
        jobScope?.launch {
            val revoked = runCatchingCancellable { trustedCert.remove(cfg, id) }.getOrDefault(false)
            if (revoked) {
                log.change("certificates", "revoked the certificate of the trusted node", id)
            } else {
                log.warn("certificates", "cannot revoke the certificate of the trusted node: it ends by itself", id)
            }
        }
        trigger("trusted")
        "Removed the trusted node $id. On the machine, run ~/${TrustedStack.FOLDER}/remove.sh."
    }

    /** Takes the join requests that the sign-in wrote. */
    suspend fun takeJoinRequests() = onLoop {
        trusted.takeRequests(trustContext(config))
        trigger("trusted")
    }

    /** Who signs devices in while the homelab is away, and who ends TLS for the name of the sign-in. */
    @Volatile var signInMode: StandIn.Mode =
        state.snapshot().let { StandIn.Mode(it.signInStandIn ?: StandIn.EDGES, it.signInAtHome) }
        private set

    /** The time of the last read of the routes by the Traefik of the homelab (epoch ms). */
    @Volatile private var providerReadAt = 0L

    /** The time that the mode first asked the nodes to pass the name of the sign-in through. */
    private var signInAtHomeSince: Long? = null

    /**
     * True while the sign-in goes back to the nodes and their certificate does not have its name
     * yet. The nodes pass the name through until they can end TLS for it.
     */
    private var signInCertPending = false

    /** True while the Traefik of the homelab must have the route of the sign-in. */
    @Volatile var signInRouteAtHome: Boolean = state.snapshot().signInAtHome
        private set
    private val startedAt = nowMillis()

    /** The Traefik of the homelab read its routes from the orchestrator. */
    fun providerRead() {
        providerReadAt = nowMillis()
    }

    /**
     * Decides the mode of the sign-in for [plan], and returns true if the nodes pass its name
     * through in this pass.
     *
     * The Traefik of the homelab gets the route of the sign-in first, and the nodes change in a
     * later pass. Without that order, the name has no route at home for a moment.
     */
    private suspend fun signInAtHome(cfg: AppConfig, plan: DesiredState): Boolean {
        val now = nowMillis()
        val was = state.snapshot().signInAtHome
        // After a start, the Traefik of the homelab has not read its routes yet: the last mode holds.
        val read = now - providerReadAt < PROVIDER_WINDOW_MS || (was && now - startedAt < PROVIDER_WINDOW_MS)
        val facts = StandIn.Facts(trusted.joined(cfg).isNotEmpty(), trusted.standIn(cfg) != null, read)
        val mode = StandIn.resolve(cfg, plan, facts)
        if (mode != signInMode) {
            val who = when (mode.authority) {
                StandIn.TRUSTED -> "the trusted node signs devices in while the homelab is away"
                StandIn.EDGES -> "each node signs devices in while the homelab is away"
                else -> "nobody signs devices in while the homelab is away"
            }
            val where = if (mode.passthrough) "the nodes pass the name of the sign-in through" else "each node ends TLS for the sign-in"
            log.change("sign-in", "$who; $where")
            mode.note?.let { log.warn("sign-in", it) }
        }
        signInMode = mode
        if (mode.authority != state.snapshot().signInStandIn && !dryRun) {
            state.update { it.copy(signInStandIn = mode.authority) }
        }
        if (!mode.passthrough) signInAtHomeSince = null
        val since = signInAtHomeSince ?: now.also { if (mode.passthrough) signInAtHomeSince = it }
        // On the way back to the nodes, their certificate gets the name first.
        val named = cfg.signInHost?.let { host -> nodeCert.current()?.names?.contains(host) } == true
        val pending = !mode.passthrough && was && !named
        if (pending && !signInCertPending) {
            log.info("sign-in", "the nodes pass the name of the sign-in through until their certificate has it")
        }
        signInCertPending = pending
        val atHome = pending || (mode.passthrough && (was || now - since >= ROUTE_LEAD_MS))
        signInRouteAtHome = mode.passthrough || atHome
        if (atHome != was && !dryRun) state.update { it.copy(signInAtHome = atHome) }
        return atHome
    }

    private val trustedSetup by lazy { TrustedSetup(trusted, state, ssh, log) }

    /** Starts the setup over SSH of a trusted node that needs it, outside the pass. */
    private fun setUpTrusted(cfg: AppConfig) {
        val scope = jobScope ?: return
        val node = trustedSetup.due(cfg.trustedNodes) ?: return
        val address = TrustedNodes.joinAddress(cfg, desired) ?: return
        log.info("trusted", "setting the machine up over SSH", node.id)
        scope.launch {
            trustedSetup.run(trustContext(cfg), node, address)
            revision.value++
        }
    }

    @Volatile private var meshStatus: MeshStatusDto? = null
    private val nodeCert by lazy {
        NodeCertificate("${config.dataDir}/acme").also { it.onChange = { revision.value++ } }
    }

    /** The last TLS probes of each node. A node that does not answer keeps its last ones. */
    @Volatile private var certProbes: Map<String, CertificateStatus.NodeProbes> = emptyMap()

    /** The CAA records of the domain from the last zone read. Null before one. */
    @Volatile private var caaLive: Map<String, List<String>>? = null

    /** The error of each Bunny zone that the last DNS sync did not reach. */
    @Volatile private var dnsZoneErrors: Map<String, String> = emptyMap()
    private val discoveryMemory by lazy { DiscoveryMemory("${config.dataDir}/discovery.json") }
    private val heldContainers = mutableSetOf<String>()

    /** The last pass had no address for the services of the homelab host. The log shows it once. */
    private var hostAddressMissing = false

    /** The last routers each front door's Traefik API reported (kept while it doesn't answer). */
    private val routerCache = mutableMapOf<String, List<TraefikRouter>>()

    /**
     * The homelab Traefik's routes as last read from its API, or null when HomeGAP does not read it
     * (no container sets the private-middleware label) or has not read it yet.
     */
    @Volatile var homelabRouters: List<TraefikRouter>? = null
        private set

    /** The front door container's addresses on its Docker networks, as last discovered. */
    @Volatile var frontDoorAddresses: Set<String> = emptySet()
        private set

    /** The source range of the private path of the front door. Null if the front door has none. */
    @Volatile var privateSourceRange: String? = null
        private set
    private val routerFailing = mutableSetOf<String>()
    private val traefikApi by lazy { TraefikApi(localHttp) }

    /**
     * Reads the routers of every Traefik API that a service names (`homegap.private_middleware`).
     * Null when one has never answered: its private paths are unknown, so discovery counts as
     * failed and does not delete them.
     */
    private suspend fun traefikRouters(containers: List<DockerContainerSummary>): Map<String, List<TraefikRouter>>? {
        val urls = containers.flatMap { traefikApiUrls(it.name, it.labels) }.distinct()
        var complete = true
        for (url in urls) {
            runCatchingCancellable {
                routerCache[url] = traefikApi.routers(url)
                if (routerFailing.remove(url)) {
                    log.info("discovery", "the Traefik API at $url answers again")
                }
            }.onFailure { e ->
                if (routerFailing.add(url)) {
                    val consequence = when (url) {
                        in routerCache -> " (keeping the routers it last reported)"
                        else -> " (services and private paths are left as they are until it answers)"
                    }
                    log.warn("discovery", "cannot read the Traefik API at $url: ${e.message}$consequence")
                }
                if (url !in routerCache) complete = false
            }
        }
        if (urls.isNotEmpty()) {
            val allAnswered = urls.all { it in routerCache }
            homelabRouters = urls.mapNotNull { routerCache[it] }.flatten().takeIf { allAnswered }
        }
        return if (complete) routerCache.filterKeys { it in urls } else null
    }

    /** Why a front door does not get the address of the client. The status shows each as a label error. */
    @Volatile private var clientAddressIssues: List<LabelIssue> = emptyList()
    private val newLabelErrors = NewIssues()
    private val newLabelWarnings = NewIssues()

    /**
     * Asks each front door that is a Traefik if its entry point trusts the mesh container for the
     * address of the client. A front door whose API gives no answer has no finding.
     */
    private suspend fun clientAddressIssues(
        plan: DesiredState,
        containers: List<DockerContainerSummary>,
    ): List<LabelIssue> {
        val addresses = MeshForwards.addresses(plan, containers)
        val issues = plan.frontDoors.mapNotNull { door ->
            val target = addresses[door.targetHost] ?: door.targetHost
            val source = MeshForwards.source(containers, target) ?: return@mapNotNull null
            val entryPoints = runCatchingCancellable {
                traefikApi.entryPoints(traefikApiUrl(door.containerName, door.labels))
            }.getOrNull() ?: return@mapNotNull null
            clientAddressIssue(door, entryPoints, source)?.let { LabelIssue(door.containerName, it) }
        }
        (issues - clientAddressIssues.toSet()).forEach { log.warn("discovery", it.message, it.container) }
        return issues
    }

    /** Desired-records hash and time of the last successful DNS sync (see the DNS step). */
    private var dnsKey: String? = null
    private var dnsSyncedAt = 0L

    /** Whether each zone nameserver serves the records yet. It remembers matches across passes. */
    private val nameserverCheck = NameserverCheck({ nameserver, name, type -> queryNameserver(nameserver, name, type) })

    data class NodeObservation(
        val reachable: Boolean,
        val checks: List<CheckDto>,
        val certificate: CertificateDto?,
        /** Each service hostname requested through this node's proxy: status code and time. */
        val serviceProbes: Map<String, ServiceProbe> = emptyMap(),
        /** Traefik's request and response-byte counters, summed over entry points. Null without metrics. */
        val traffic: Pair<Double, Double>? = null,
        /** The TLS probe of each public name through this node, and its installed certificate. */
        val certProbes: CertificateStatus.NodeProbes? = null,
    )

    /** One request to a service through a node's proxy. [code] is 0 when it got no answer. */
    data class ServiceProbe(val code: Int, val ms: Double)

    /** Recent measurements per edge, for the dashboard's graphs. */
    val metrics = EdgeMetrics()

    /** When each attention item was first seen, kept across passes. */
    @Volatile private var attentionSeen: Map<String, Long> = emptyMap()

    /** Labeled homelab containers at the last discovery. */
    @Volatile private var homelabContainers: Int? = null

    /** What each running provisioning or update job is doing now. */
    private val jobSteps = mutableMapOf<String, String>()

    /** The stack that a pending update or an update in progress brings to each node. */
    private val targetStacks = mutableMapOf<String, String>()

    /** The byte counters of the mesh link of each node at the previous sample: node id to (time, in, out). */
    private val meshBytes = mutableMapOf<String, Triple<Long, Long, Long>>()

    /** Traefik counters at the previous sample: node id to (time, requests, response bytes). */
    private val trafficCounters = mutableMapOf<String, Triple<Long, Double, Double>>()

    fun trigger(reason: String) {
        triggers.trySend(reason)
    }

    suspend fun requestProvision(nodeId: String) = onLoop { requestProvisionOnLoop(nodeId) }

    private fun requestProvisionOnLoop(nodeId: String) {
        forceProvision += nodeId
        trigger("provision:$nodeId")
    }

    /** Clears a failed or skipped update and applies it to [nodeId] now, with rollback. */
    suspend fun retryUpdate(nodeId: String): String = onLoop { retryUpdateOnLoop(nodeId) }

    private suspend fun retryUpdateOnLoop(nodeId: String): String {
        requireNotNull(config.node(nodeId)) { "unknown node $nodeId" }
        check(jobs[nodeId]?.second?.isActive != true) { "$nodeId is already being provisioned" }
        state.updateNode(nodeId) { it.copy(update = null) }
        log.change("nodes", "update retry requested", nodeId)
        requestProvision(nodeId)
        return "Retrying the update on $nodeId"
    }

    /** Releases the rollout hold caused by [nodeId]: it stays on its current stack. */
    suspend fun skipUpdate(nodeId: String): String = onLoop { skipUpdateOnLoop(nodeId) }

    private suspend fun skipUpdateOnLoop(nodeId: String): String {
        val update = checkNotNull(state.node(nodeId).update) { "$nodeId has no failed update" }
        state.updateNode(nodeId) { it.copy(update = update.copy(status = "skipped")) }
        log.change("nodes", "update skipped; the rollout continues without this node", nodeId)
        trigger("skip:$nodeId")
        return "Skipped the update on $nodeId; other nodes continue"
    }

    suspend fun run(scope: CoroutineScope, once: Boolean) {
        loop = currentCoroutineContext()[ContinuationInterceptor] as? CoroutineDispatcher
        config.sharedDirProblems().forEach { log.error("controller", it) }
        if (once) {
            reconcileOnce("startup")
            return
        }
        jobScope = scope
        scope.launch { keepStatusCurrent(scope) }
        scope.launch { alerts.run(status) { alertInput() } }
        scope.launch { watchDocker() }
        scope.launch {
            while (isActive) {
                delay(config.reconcile.resync)
                trigger("periodic")
            }
        }
        trigger("startup")
        for (reason in triggers) {
            // A burst of triggers gives one pass.
            val reasons = mutableSetOf(reason)
            while (true) {
                reasons += triggers.tryReceive().getOrNull() ?: break
            }
            runCatchingCancellable { reconcileOnce(reasons.joinToString(",")) }
                .onFailure { log.error("controller", "reconcile pass crashed: ${it.message}") }
        }
    }

    @OptIn(FlowPreview::class)
    private suspend fun watchDocker() {
        val filters = mapOf(
            "type" to listOf("container"),
            "event" to listOf("start", "stop", "die", "destroy", "update", "rename"),
        )
        while (true) {
            runCatchingCancellable {
                docker.streamEvents(filters)
                    .filter { it.concernsHomegap() }
                    .debounce(config.reconcile.debounceDuration)
                    .collect { event -> trigger("docker:${event.action}") }
            }.onFailure {
                log.warn("discovery", "Docker event stream disconnected (${it.message}); reconnecting in 5s")
            }
            delay(DOCKER_RECONNECT_DELAY)
        }
    }

    private fun reloadConfig() {
        try {
            val next = ConfigLoader.load(configPath)
            if (next != config) log.info("controller", "configuration reloaded")
            config = next
        } catch (e: Exception) {
            log.error("controller", "config reload failed, keeping last good config: ${e.message}")
        }
    }

    suspend fun reconcileOnce(trigger: String) = passMutex.withLock {
        reconciling = true
        revision.value++
        val started = nowMillis()
        log.pass = log.nextPass()
        log.drainCounters()
        passTimes.drain()
        try {
            reloadConfig()
            val diff = DiffCollector()
            val applyOnce = APPLY_ONCE in trigger.split(',')
            // Each node at the port where its SSH server listens. A changed ssh_port moves the server first.
            val cfg = sshPortMove.settle(config) { nodeId -> sshPortHold(nodeId, applyOnce) }
            val ctx = ReconcileContext(
                config = cfg,
                state = state,
                log = log,
                ssh = ssh,
                dryRun = dryRun,
                diff = diff,
                applyOnce = applyOnce,
                times = passTimes,
            )
            val pauses = ctx.pauses()
            if (pauses.global) log.info("controller", "global pause active: observing only")
            if (applyOnce && state.snapshot().pauses.global) {
                log.change("controller", "applying waiting changes once while paused")
            }

            if (!dryRun) rememberNodeAccess(cfg)
            flagRemovedNodes(cfg)

            // 1. Service discovery. If it fails, the destructive domains do not run: an empty view must
            // never delete everything.
            val listed: List<DockerContainerSummary>? = runCatchingCancellable {
                // Docker has no filter for a label prefix, and a container can have only named services.
                passTimes.measure("discovery") {
                    // The sign-in and the mesh container have no label. The pass needs the address of
                    // the sign-in, and the networks of the mesh namespace.
                    docker.listContainers(mapOf("status" to listOf("running")))
                        .filter { declaresService(it.labels) || HomelabServices.isOwn(it) }
                }
            }.onFailure {
                log.error("discovery", "cannot list containers: ${it.message}")
            }.getOrNull()
            listed?.let { homelabContainers = it.size }
            // A container that is gone stays for a grace period, and a failed discovery plans from
            // the last one. See [DiscoveryMemory].
            val remembered = discoveryMemory.merge(
                listed,
                nowMillis(),
                cfg.reconcile.removalGraceDuration.inWholeMilliseconds,
                save = !dryRun,
            )
            remembered?.held?.forEach { (name, left) ->
                if (heldContainers.add(name)) {
                    val minutes = (left + 59_999) / 60_000
                    log.warn(
                        "discovery",
                        "the container is gone: HomeGAP keeps its services for $minutes min, in case it starts again",
                        name,
                    )
                }
            }
            remembered?.dropped?.forEach {
                log.info("discovery", "the container did not come back: its services go away", it)
            }
            heldContainers.retainAll(remembered?.held?.keys.orEmpty())
            val known = remembered?.containers
            val containers = known.takeIf { listed != null }
            val routers = containers?.let { passTimes.measure("discovery") { traefikRouters(it) } }
            val hostServices = HomelabServices.containers(cfg)
            if (cfg.homelab.ssh.enabled && hostServices.isEmpty() && !hostAddressMissing) {
                log.warn("discovery", "homelab.ssh waits for the address of the host from the mesh agent")
            }
            hostAddressMissing = cfg.homelab.ssh.enabled && hostServices.isEmpty()
            val planned = known.orEmpty() + hostServices
            val withSignIn = Planner.plan(cfg, planned, pauses.services, traefikRouters = routers.orEmpty())
            // With the sign-in at home, it is no service of its own: the front door takes its name.
            val plan = when {
                signInAtHome(cfg, withSignIn) -> {
                    val atHome = known.orEmpty() + HomelabServices.containers(cfg, signInAtHome = true)
                    Planner.plan(cfg, atHome, pauses.services, traefikRouters = routers.orEmpty())
                        .copy(pendingCertNames = listOfNotNull(cfg.signInHost).filter { signInCertPending })
                }
                else -> withSignIn
            }
            if (containers != null && routers != null) {
                desired = plan
                val (privateTargets, unreachable) = MeshForwards.privateTargets(plan, containers)
                val names = privateTargets.associate { it.name to it.roles }
                val resources = identity.setResources(names, cfg.vpn.utilitySubnet)
                val access = vpnAccess(cfg)
                identity.setVpnAccess(access)
                identity.setNodeNames(nodeNames(plan))
                meshForwards = MeshForwards.of(plan, containers)
                    .withVpn(cfg.vpn, privateTargets, resources, access)
                    .copy(trust = meshForwards.trust)
                meshForwards.unknown.forEach { log.warn("mesh", "no address for the target $it: its ports are closed") }
                clientAddressIssues = clientAddressIssues(plan, containers)
                unreachable.forEach {
                    log.warn("mesh", "no address for the private target $it: the VPN does not serve it")
                }
                privateSourceRange = privateRangeOf(plan, containers)
                val doorContainers = plan.frontDoors.map { it.containerName }.toSet()
                frontDoorAddresses = containers.asSequence()
                    .filter { it.name in doorContainers }
                    .flatMap { it.networkSettings.networks.values }
                    .map { it.ipAddress }
                    .filter { it.isNotBlank() }
                    .toSet()
                newLabelErrors.of(plan.labelErrors).forEach { log.error("discovery", it.message, it.container) }
                newLabelWarnings.of(plan.labelWarnings).forEach { log.warn("discovery", it.message, it.container) }
                if (dryRun) logDesired(plan)
            }
            val discoveryOk = containers != null && routers != null
            val effective = if (discoveryOk) plan else desired ?: plan
            val pausedKeys = effective.services.filter { it.paused }.map { it.key }.toSet() + pauses.services
            val servicesKnown = discoveryOk || desired != null || known != null

            // A failed discovery gives a plan without services: keep the certificate as it is.
            val certs: CertMaterial? = if (!discoveryOk) {
                nodeCert.current()
            } else {
                runDomain("certificates", null) {
                    val bunny = cfg.bunny.apiKey.resolve()?.let { BunnyClient(externalHttp, cfg.bunny.apiUrl, it) }
                    // An order waits for DNS, sometimes for minutes. The pass does not wait for it.
                    val background = jobScope?.let { scope ->
                        { order: suspend () -> Unit ->
                            scope.launch {
                                order()
                                trigger("certificate")
                            }
                            Unit
                        }
                    }
                    nodeCert.ensure(ctx, CertNames.of(cfg, effective), bunny, background)
                } ?: nodeCert.current()
            }

            val onCertificate = CertNames.of(cfg, effective)
            val certProbeNames = onCertificate + CertNames.passthrough(effective).filter { it !in onCertificate }

            // 2-4. The lifecycle of each node and the files that change with the services, per node in parallel.
            val nodeRec = NodeReconciler(ctx)
            val nodeRoutes = NodeRoutes(ctx, certs)
            val health = mutableMapOf<String, Map<String, ServiceNodeHealthDto>>()
            val obs = mutableMapOf<String, NodeObservation>()
            // Permanent slots, which give each node its mesh address. The list position never gives a slot.
            val slots = NodeSlots.assign(cfg.nodes.map { it.id }, state.snapshot().nodes)
            if (!dryRun) {
                for ((id, slot) in slots) {
                    if (state.node(id).slot != slot) state.updateNode(id) { it.copy(slot = slot) }
                }
            }
            val standIn = trusted.standIn(cfg)
            // A node that ends TLS for the sign-in sends it to the trusted node during an outage.
            val awayAtTrusted = signInMode.authority == StandIn.TRUSTED && !signInMode.passthrough
            @Suppress("HttpUrlsUsage") // The mesh encrypts the call.
            val signInAway = trusted.address(cfg)?.takeIf { awayAtTrusted }?.let { address ->
                cfg.signInHost?.let { SignInAway(it, "http://$address:${Trust.SIGN_IN_PORT}") }
            }
            coroutineScope {
                cfg.nodes.map { node ->
                    val nodeStarted = nowMillis()
                    async {
                        val nodePlan = effective.nodes.getValue(node.id)
                            .copy(exit = nodeExit(cfg, node.id), standIn = standIn, signInAway = signInAway)
                        // A node being provisioned in the background keeps its last observation.
                        fun carryOver() {
                            nodeObs[node.id]?.let { synchronizedPut(obs, node.id, it) }
                            serviceHealth[node.id]?.let { synchronizedPut(health, node.id, it) }
                        }
                        if (jobs[node.id]?.second?.isActive == true) {
                            carryOver()
                            return@async
                        }
                        val force = forceProvision.remove(node.id)
                        val assessment = runDomain("nodes", node.id) { nodeRec.assess(nodePlan, force) }
                        // True if the node runs a stack, so this pass can write its files.
                        var serving = false
                        if (assessment != null) {
                            if (assessment.kind == NodeReconciler.Kind.UPDATE) {
                                targetStacks[node.id] = assessment.hash
                            } else {
                                targetStacks.remove(node.id)
                            }
                            val decision = rolloutDecision(node.id, assessment, force, servicesKnown)
                            when {
                                decision is RolloutPolicy.Decision.Wait -> {
                                    if (waiting.put(node.id, decision.reason) != decision.reason) {
                                        log.info("nodes", "${assessment.reason}: ${decision.reason}", node.id)
                                    }
                                    // A node waiting for its update keeps serving on its current stack.
                                    serving = assessment.kind != NodeReconciler.Kind.FRESH
                                }
                                assessment.paused || assessment.kind == NodeReconciler.Kind.NONE -> {
                                    waiting.remove(node.id)
                                    // The desired stack is back to what the node runs: nothing left to retry.
                                    val pendingUpdate = if (assessment.paused) null else state.node(node.id).update
                                    if (pendingUpdate != null && pendingUpdate.targetHash != assessment.hash) {
                                        state.updateNode(node.id) { it.copy(update = null) }
                                        log.change(
                                            "nodes",
                                            "pending update no longer needed (desired stack matches the running one)",
                                            node.id,
                                        )
                                    }
                                    serving = !assessment.paused
                                }
                                else -> {
                                    waiting.remove(node.id)
                                    val scope = jobScope
                                    if (scope == null) {
                                        // One-shot mode: provision inline.
                                        serving = nodeRec.provisionJob(assessment)
                                    } else {
                                        jobs[node.id] = assessment.kind to scope.launch {
                                            try {
                                                nodeRec.provisionJob(assessment) { step ->
                                                    jobSteps[node.id] = step
                                                    revision.value++
                                                }
                                            } finally {
                                                jobSteps.remove(node.id)
                                                jobs.remove(node.id)
                                                revision.value++
                                                trigger("provisioned:${node.id}")
                                            }
                                        }
                                        revision.value++
                                        carryOver()
                                        return@async
                                    }
                                }
                            }
                        }
                        if (serving && discoveryOk) {
                            runDomain("routes", node.id) { nodeRoutes.write(node, nodePlan) }
                        } else if (dryRun) {
                            nodePlan.resources.forEach {
                                val address = it.fullDomain ?: ":${it.proxyPort}"
                                diff.add(
                                    "routes",
                                    node.id,
                                    it.niceId,
                                    "unknown",
                                    "${it.mode.wire} $address -> ${it.target.host}:${it.target.port}",
                                )
                            }
                        }
                        val probeHosts = effective.services
                            .filter { it.isHttpLike() && !it.hostname.startsWith("*") }
                            // A node serves no private name, so a request through it has no answer.
                            .filter { it.access == Access.PUBLIC && it.servesNode(node.id) }
                            .map { it.hostname }
                        val observation = runDomain("observe", node.id) {
                            observeNode(ctx, node, ProbeTargets(probeHosts, certProbeNames))
                        }
                        val unobserved = NodeObservation(reachable = false, checks = emptyList(), certificate = null)
                        synchronizedPut(obs, node.id, observation ?: unobserved)
                    }.also { work ->
                        work.invokeOnCompletion { passTimes.add("node:${node.id}", nowMillis() - nodeStarted) }
                    }
                }.awaitAll()
            }

            // The mesh (host-level, independent of the stack of each node).
            meshStatus = if (dryRun) {
                null
            } else {
                // A discovery replaces the forwards. The trusted nodes come from the state, in each pass.
                if (discoveryOk) trustedNames = CertNames.trusted(effective)
                if (discoveryOk && !pauses.global) setUpTrusted(cfg)
                trustTls = runDomain("certificates", "trusted") { trustedTls(ctx) } ?: trustTls
                runDomain("trusted", null) { trusted.plan(trustContext(cfg)) }?.let {
                    meshForwards = meshForwards.copy(trust = it)
                }
                runDomain("mesh", null) {
                    meshRec.reconcile(ctx, activeNodes(cfg), knownNodeSlots(), meshForwards)
                } ?: meshStatus
            }
            // The health of a service through a node needs the mesh of this pass.
            for (node in cfg.nodes) {
                if (node.id in obs && node.id !in health) health[node.id] = serviceHealthFor(effective, node.id)
            }

            // 5. DNS
            if (discoveryOk) {
                val bunny = cfg.bunny.apiKey.resolve()?.let { BunnyClient(externalHttp, cfg.bunny.apiUrl, it) }
                // A node that has no stack yet answers nothing: DNS sends no viewer to it.
                // A record of the domain itself, such as CAA, belongs to no node and stays.
                val waiting = cfg.nodes.map { it.id }.filter { state.node(it).stackHash == null }.toSet()
                val records = effective.dns.filter { it.nodeId !in waiting }
                // The zone download is the only external API call of the pass. Skip it while the desired
                // records are unchanged and the last sync succeeded recently.
                val key = Crypto.fnv64(records.toString() + pausedKeys.sorted() + state.snapshot().pauses + cfg.bunny)
                // A record a nameserver does not serve yet is checked again every pass until it does.
                val waitingForNameservers = dnsObs.any {
                    it.diff?.startsWith(DnsReconciler.NOT_ON_EVERY_NAMESERVER) == true
                }
                val syncedRecently = nowMillis() - dnsSyncedAt < cfg.reconcile.dnsCheck.inWholeMilliseconds
                val fresh = key == dnsKey && !waitingForNameservers && syncedRecently
                if (!fresh || trigger.contains("dashboard")) {
                    val dnsRec = DnsReconciler(ctx, bunny, nameserverCheck)
                    val observed = runDomain("dns", null) { dnsRec.reconcile(records, pausedKeys) }
                    // A zone that failed keeps the CAA records of its last read.
                    caaLive = caaLive.orEmpty() + dnsRec.lastCaa
                    dnsZoneErrors = dnsRec.lastZoneErrors
                    if (observed != null) {
                        dnsObs = observed
                        if (bunny != null) {
                            dnsKey = key
                            dnsSyncedAt = nowMillis()
                        }
                    } else {
                        dnsKey = null
                    }
                }
            }

            nodeObs = obs
            certProbes = (certProbes + obs.mapNotNull { (id, seen) -> seen.certProbes?.let { id to it } })
                .filterKeys { id -> cfg.nodes.any { it.id == id } }
            if (!dryRun) {
                val active = cfg.nodes.filter { !state.node(it.id).pendingDecommission }
                trackIsolation(active.mapNotNull { obs[it.id]?.reachable }, nowMillis())
            }
            serviceHealth = health
            lastDiff = diff.all()
            if (!dryRun) {
                val current = snapshot()
                recordMetrics(cfg, current)
                attentionSeen = attentionSince(current.attention, attentionSeen)
            }
        } finally {
            val (changes, errors) = log.drainCounters()
            lastSummary = ReconcileSummaryDto(
                startedAt = started,
                finishedAt = nowMillis(),
                trigger = trigger,
                ok = errors == 0,
                changes = changes,
                errors = errors,
            )
            reconciling = false
            revision.value++
            val duration = nowMillis() - started
            log.info(
                domain = "controller",
                message = "pass complete in ${duration}ms ($changes changes, $errors errors) trigger=$trigger",
                fields = mapOf(
                    "duration_ms" to duration.toString(),
                    "changes" to changes.toString(),
                    "errors" to errors.toString(),
                    "trigger" to trigger,
                ) + passTimes.drain(),
            )
            log.pass = null
            log.save()
        }
    }

    /** Why the SSH port of [nodeId] cannot move in this pass, or null if it can. */
    private fun sshPortHold(nodeId: String, applyOnce: Boolean): String? {
        val pauses = state.snapshot().pauses
        return when {
            dryRun -> "the dry run"
            pauses.global && !applyOnce -> "the pause"
            nodeId in pauses.nodes -> "the pause of the node"
            else -> null
        }
    }

    /** Stores how to reach each node, so that a teardown is possible after its removal from the config. */
    private suspend fun rememberNodeAccess(cfg: AppConfig) {
        for (node in cfg.nodes) {
            state.updateNode(node.id) {
                it.copy(facts = it.facts + nodeFacts(node), pendingDecommission = false, teardownError = null)
            }
        }
    }

    /** Marks each node that left the config. A decommission needs an explicit confirmation. */
    private suspend fun flagRemovedNodes(cfg: AppConfig) {
        val configured = cfg.nodes.map { it.id }.toSet()
        for (id in state.snapshot().nodes.keys - configured) {
            if (!state.node(id).pendingDecommission) {
                state.updateNode(id) { it.copy(pendingDecommission = true) }
                log.warn("nodes", "removed from config; confirm decommission in the dashboard to tear it down", id)
            }
        }
    }

    /** Whether the provisioning that [assessment] asks for starts in this pass, or why it waits. */
    private fun rolloutDecision(
        nodeId: String,
        assessment: NodeReconciler.Assessment,
        force: Boolean,
        servicesKnown: Boolean,
    ): RolloutPolicy.Decision {
        val isUpdate = assessment.kind == NodeReconciler.Kind.UPDATE
        return when {
            assessment.paused || assessment.kind == NodeReconciler.Kind.NONE -> RolloutPolicy.Decision.Start
            // Without one discovery, the plan has no services, and the stack loses their ports.
            isUpdate && !servicesKnown -> RolloutPolicy.Decision.Wait("waiting for the first service discovery")
            else -> RolloutPolicy.decide(
                nodeId = nodeId,
                kind = assessment.kind,
                hash = assessment.hash,
                force = force,
                states = state.snapshot().nodes,
                updating = jobs
                    .filter { (_, job) -> job.first == NodeReconciler.Kind.UPDATE && job.second.isActive }
                    .keys,
                now = nowMillis(),
            )
        }
    }

    /** The slot of each node that has one. */
    private fun knownNodeSlots(): Map<String, Int> =
        state.snapshot().nodes
            .mapNotNull { (id, nodeState) -> nodeState.slot?.let { id to it } }
            .toMap()

    /** When the homelab last lost contact with every node: (start, end or null while it lasts). */
    @Volatile private var isolation: Pair<Long, Long?>? = null

    /**
     * With two or more nodes, none reachable over SSH in a pass means the homelab itself lost its
     * way to them (two providers rarely fail at the same moment). The log has the start and the
     * end, and the dashboard shows the isolation.
     */
    private fun trackIsolation(reachable: List<Boolean>, now: Long) {
        val current = isolation
        val next = isolationAfter(current, reachable, now)
        if (next == current) return
        isolation = next
        val start = next?.first
        val end = next?.second
        if (start == null || end == null) {
            log.error(
                "controller",
                "the homelab can't reach any node: check the homelab's internet connection " +
                    "(the nodes show the maintenance page, and the exits keep working)",
            )
        } else {
            val minutes = ((end - start) / 60_000).coerceAtLeast(1)
            log.change("controller", "the homelab reaches the nodes again after $minutes min without any")
        }
    }

    private fun <K, V> synchronizedPut(map: MutableMap<K, V>, key: K, value: V) {
        // The async blocks run on the single runBlocking event loop. A plain put is safe there.
        map[key] = value
    }

    private suspend fun <T> runDomain(domain: String, target: String?, block: suspend () -> T): T? =
        runCatchingCancellable { passTimes.measure(listOfNotNull(domain, target).joinToString(":")) { block() } }
            .onFailure { log.error(domain, it.message ?: it.toString(), target) }
            .getOrNull()

    private fun logDesired(plan: DesiredState) {
        val services = plan.services.joinToString {
            "${it.hostname}(${it.protocol.label}/${it.tls.label}/${it.access.label})"
        }
        log.info("discovery", "[dry-run] ${plan.services.size} labeled service(s): $services")
        plan.frontDoors.forEach {
            val wildcard = if (it.wildcard) " + *.${it.hostname}" else ""
            log.info(
                "discovery",
                "[dry-run] front door: ${it.containerName} claims ${it.hostname}$wildcard (${it.tls.label})",
            )
        }
        for ((id, nodePlan) in plan.nodes) {
            val parts = listOf(
                "public=${nodePlan.publicResources.map { it.niceId }}",
                "private=${nodePlan.privateResources.map { it.niceId }}",
                "sni=${nodePlan.sniRoutes.map { it.name }}",
                "raw=${nodePlan.rawPorts.map { it.entryPoint }}",
            )
            log.info("resources", "[dry-run] ${parts.joinToString(" ")}", id)
        }
        plan.dns.forEach {
            log.info(
                "dns",
                "[dry-run] ${it.type} ${it.fqdn} -> ${it.value} node=${it.nodeId} geo=${it.geo} monitor=${it.monitor}",
            )
        }
    }

    // ------------------------------------------------------------------ observability

    /** The names that the observe script requests through the proxy of the node. */
    private class ProbeTargets(val serviceHosts: List<String>, val certNames: List<String>)

    private suspend fun observeNode(ctx: ReconcileContext, node: NodeConfig, targets: ProbeTargets): NodeObservation {
        if (ctx.dryRun) {
            return NodeObservation(
                reachable = false,
                checks = listOf(CheckDto("mode", Health.UNKNOWN, "dry-run: no remote access")),
                certificate = null,
            )
        }
        val checks = mutableListOf<CheckDto>()
        val serviceProbes = mutableMapOf<String, ServiceProbe>()
        var traffic: Pair<Double, Double>? = null
        val script = observeScript(ctx, node, targets)
        val result = runCatchingCancellable {
            ctx.ssh.session(node).runScript(script, OBSERVE_TIMEOUT_SECONDS)
        }.getOrNull()
        val reachable = result != null && result.ok
        val sshDetail = if (reachable) "" else result?.stderr?.trim()?.take(SSH_ERROR_LENGTH) ?: "unreachable"
        checks += CheckDto("ssh", if (reachable) Health.OK else Health.DOWN, sshDetail)
        var certificate: CertificateDto? = null
        if (reachable) {
            for (line in result.stdout.lines()) {
                val parts = line.split(' ', limit = 3)
                when (parts.firstOrNull()) {
                    "C" -> if (parts.size == 3) {
                        checks += containerCheck(name = parts[1], inspected = parts[2])
                    }
                    "D" -> {
                        val version = parts.getOrNull(1)
                        val health = if (version == "none") Health.DOWN else Health.OK
                        checks += CheckDto("docker", health, version.orEmpty())
                    }
                    "H" -> parseServiceProbe(parts)?.let { (host, probe) -> serviceProbes[host] = probe }
                    "M" -> {
                        val requests = parts.getOrNull(1)?.toDoubleOrNull()
                        val bytes = parts.getOrNull(2)?.toDoubleOrNull()
                        if (requests != null && bytes != null) traffic = requests to bytes
                    }
                    "T" -> if (parts.size == 3) {
                        val (check, served) = tlsCheck(which = parts[1], probe = parts[2])
                        if (parts[1] == "mgmt" && served != null) certificate = served
                        checks += check
                    }
                }
            }
        }
        checks += meshCheck(node.id)
        val certProbes = if (reachable) {
            val lines = result.stdout.lines()
            val installed = CertProbes.installed(lines)
            CertificateStatus.NodeProbes(nowMillis(), installed?.first, installed?.second, CertProbes.parse(lines))
        } else {
            null
        }
        return NodeObservation(
            reachable = reachable,
            checks = checks,
            certificate = certificate,
            serviceProbes = serviceProbes,
            traffic = traffic,
            certProbes = certProbes,
        )
    }

    /** The script that reads the containers, the certificates, the proxy and the traffic of [node]. */
    private fun observeScript(ctx: ReconcileContext, node: NodeConfig, targets: ProbeTargets): String {
        val mgmt = node.managementHost(ctx.config.domain)
        val root = ctx.config.domain
        val base = $$"""
            |for s in $$OBSERVED_CONTAINERS; do echo "C $s $(docker inspect -f '{{.State.Status}} {{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}' $s 2>/dev/null || echo 'missing none')"; done
            |echo "D $(docker version --format '{{.Server.Version}}' 2>/dev/null || echo none)"
            |probe() { c=$(echo | timeout 6 openssl s_client -connect 127.0.0.1:443 -servername "$1" 2>/dev/null | openssl x509 -noout -enddate -subject 2>/dev/null) || { echo "none"; return; }; end=$(echo "$c" | sed -n 's/^notAfter=//p'); sub=$(echo "$c" | sed -n 's/^subject=//p'); echo "$(date -d "$end" +%s 2>/dev/null || echo 0)|$sub"; }
            |echo "T mgmt $(probe $${shQuote(mgmt)})"
            |echo "T root $(probe $${shQuote(root)})"
        """.trimMargin()
        val dynamicTls = "${ctx.config.nodeStack.installDir}/${NodeTemplates.DYNAMIC_TLS}"
        return listOf(
            base + serviceProbeScript(targets.serviceHosts),
            NodeTemplates.TRAFFIC_CMD,
            CertProbes.script(targets.certNames, dynamicTls),
        ).joinToString("\n")
    }

    /** The check of a container from one `C` line: [inspected] has its status and its health check. */
    private fun containerCheck(name: String, inspected: String): CheckDto {
        val fields = inspected.split(' ')
        val status = fields[0]
        val healthCheck = fields.getOrElse(1) { "none" }
        val health = when {
            status != "running" -> Health.DOWN
            healthCheck == "unhealthy" -> Health.DOWN
            healthCheck == "starting" -> Health.DEGRADED
            else -> Health.OK
        }
        return CheckDto(name, health, "$status${if (healthCheck != "none") " ($healthCheck)" else ""}")
    }

    /** The check of one `T` line, and the certificate if the node serves one. */
    private fun tlsCheck(which: String, probe: String): Pair<CheckDto, CertificateDto?> {
        if (probe == "none") {
            return CheckDto("tls-$which", Health.DOWN, "no certificate served") to null
        }
        val epoch = probe.substringBefore('|').toLongOrNull() ?: 0
        val subject = probe.substringAfter('|')
        val days = if (epoch > 0) ((epoch * 1000 - nowMillis()) / DAY_MS).toInt() else null
        // The nodes' own certificate renews on its own: it warns only when that renewal is late.
        val own = nodeCert.meta()?.takeIf { which == "mgmt" && it.notAfter == epoch }
        val late = own?.let { renewalIsLate(notAfter = it.notAfter, renewAt = nodeCert.renewAt(it), nowSeconds = nowMillis() / 1000) }
        val health = when {
            days == null -> Health.UNKNOWN
            days < 0 -> Health.DOWN
            late ?: (days < CERT_EXPIRY_WARNING_DAYS) -> Health.DEGRADED
            else -> Health.OK
        }
        val certificate = CertificateDto(
            subject = subject,
            notAfter = if (epoch > 0) epochToIso(epoch) else null,
            daysRemaining = days,
            source = which,
            health = health,
        )
        val detail = listOfNotNull(subject.ifEmpty { null }, days?.let { "$it days left" }).joinToString(", ")
        return CheckDto("tls-$which", health, detail) to certificate
    }

    /**
     * The check of the mesh link between the node and the homelab, from the last pass that read
     * the mesh: the two ends had a WireGuard handshake a short time ago.
     */
    private fun meshCheck(nodeId: String): CheckDto = when (meshLinkUp(nodeId)) {
        true -> CheckDto(MESH_CHECK, Health.OK, "link to the homelab")
        false -> CheckDto(MESH_CHECK, Health.DOWN, "no handshake with the homelab")
        null -> CheckDto(MESH_CHECK, Health.UNKNOWN, "not read yet")
    }

    /** True if the homelab and the node [nodeId] had a handshake on the mesh a short time ago. Null if not known. */
    private fun meshLinkUp(nodeId: String): Boolean? {
        val homelab = meshStatus?.members?.firstOrNull { it.id == Mesh.HOMELAB } ?: return null
        if (homelab.error != null) return false
        val handshake = homelab.peers.firstOrNull { it.id == nodeId }?.lastHandshakeAt ?: return false
        return nowMillis() - handshake < MESH_LINK_MAX_AGE_MS
    }

    /** The health of each service through the node [nodeId]: each of them reaches the homelab over the mesh. */
    private fun serviceHealthFor(plan: DesiredState, nodeId: String): Map<String, ServiceNodeHealthDto> {
        val nodePlan = plan.nodes[nodeId] ?: return emptyMap()
        val private = nodePlan.privateResources.map { it.serviceKey }
        val served = (nodePlan.resources.map { it.serviceKey } + private).toSet()
        return plan.services
            .filter { it.servesNode(nodeId) && it.key in served }
            .associate { it.key to meshHealth(nodeId) }
    }

    private fun meshHealth(nodeId: String): ServiceNodeHealthDto = when (meshLinkUp(nodeId)) {
        true -> ServiceNodeHealthDto(nodeId, Health.OK, "over the mesh")
        false -> ServiceNodeHealthDto(nodeId, Health.DOWN, "mesh down")
        null -> ServiceNodeHealthDto(nodeId, Health.UNKNOWN, "")
    }

    /** Reads the state of the controller, so only code on the loop calls it. See [status]. */
    private fun snapshot(): StatusSnapshot {
        val cfg = config
        val stored = state.snapshot()
        val plan = desired
        val certificates = certificateStatus(cfg, plan)
        val waitingNodes = certificates.delivery.filter { it.state == "waiting" }.map { it.node }.toSet()
        val nodes = (cfg.nodes.map { it.id } + stored.nodes.keys)
            .distinct()
            .map { id -> nodeStatus(cfg, stored, id, waitingForCertificate = id in waitingNodes) }
        val services = plan?.services?.map { serviceStatus(cfg, stored, plan, it) }.orEmpty()
        val dns = dnsObs.map { dnsRecordStatus(it) }
        return StatusSnapshot(
            generatedAt = nowMillis(),
            version = VERSION,
            dryRun = dryRun,
            project = cfg.project,
            domain = cfg.domain,
            domains = domainStatus(cfg, plan),
            paused = stored.pauses.global,
            lastReconcile = lastSummary,
            reconciling = reconciling,
            nodes = nodes,
            services = services,
            dns = dns,
            labelErrors = (plan?.labelErrors.orEmpty() + clientAddressIssues)
                .map { LabelErrorDto(it.container, it.message) },
            pauses = PausesDto(
                global = stored.pauses.global,
                nodes = stored.pauses.nodes.sorted(),
                services = stored.pauses.services.sorted(),
            ),
            mesh = meshStatus,
            homelab = cfg.homelab.location?.let { PlaceDto(it.latitude, it.longitude, it.name) },
            homelabIsolation = isolation?.let { (start, end) -> IsolationDto(start, end) },
            speedRun = speedRun,
            homelabContainers = homelabContainers,
            certificates = certificates,
            trustedNodes = trusted.status(cfg).map { it.copy(certificate = trustedCertificateStatus(cfg, it.id)) },
            signInMode = cfg.signInHost?.let { signInMode.run { SignInModeDto(authority, passthrough, note) } },
        ).let { snapshot ->
            snapshot.copy(attention = attentionItems(snapshot, attentionSeen))
        }
    }

    private fun nodeStatus(
        cfg: AppConfig,
        stored: ControllerState,
        id: String,
        waitingForCertificate: Boolean,
    ): NodeStatusDto {
        val node = cfg.node(id)
        val nodeState = stored.nodes[id]
        val observation = nodeObs[id]
        val worst = observation?.checks?.map { it.health }?.let { healths ->
            when {
                healths.contains(Health.DOWN) -> Health.DOWN
                healths.contains(Health.DEGRADED) -> Health.DEGRADED
                healths.all { it == Health.OK } -> Health.OK
                else -> Health.UNKNOWN
            }
        } ?: Health.UNKNOWN
        // The stored fact is from before the setup installed Docker.
        val dockerFact = observation?.checks
            ?.firstOrNull { it.name == "docker" && it.health == Health.OK }
            ?.let { mapOf("docker" to it.detail) }
            .orEmpty()
        return NodeStatusDto(
            id = id,
            region = node?.region.orEmpty(),
            provider = node?.provider.orEmpty(),
            host = node?.host.orEmpty(),
            managementHost = node?.managementHost(cfg.domain).orEmpty(),
            health = when {
                nodeState?.lastProvisionOk == false -> Health.DOWN
                // A new node is not down while it waits for an order with its name.
                waitingForCertificate && observation?.reachable == true && worst == Health.DOWN -> Health.DEGRADED
                else -> worst
            },
            reachable = observation?.reachable ?: false,
            checks = observation?.checks.orEmpty(),
            certificate = observation?.certificate,
            tunnelUp = meshLinkUp(id) == true,
            lastProvisionAt = nodeState?.lastProvisionAt,
            lastProvisionOk = nodeState?.lastProvisionOk,
            lastProvisionError = nodeState?.lastProvisionError,
            drift = nodeState?.drift.orEmpty(),
            paused = stored.pauses.global || id in stored.pauses.nodes,
            pendingDecommission = nodeState?.pendingDecommission == true || node == null,
            teardownError = nodeState?.teardownError,
            facts = nodeState?.facts.orEmpty().filterKeys { it in DASHBOARD_FACTS } + dockerFact,
            job = jobs[id]?.takeIf { it.second.isActive }?.let { (kind, _) ->
                if (kind == NodeReconciler.Kind.UPDATE) "updating" else "provisioning"
            },
            updateWaiting = waiting[id],
            update = nodeState?.update?.let { NodeUpdateDto(it.status, it.error, it.at, it.rolledBack) },
            stack = nodeState?.stackHash?.take(STACK_HASH_LENGTH),
            targetStack = targetStacks[id]?.takeIf { it != nodeState?.stackHash }?.take(STACK_HASH_LENGTH),
            jobStep = jobSteps[id],
            runs = nodeState?.runs.orEmpty().map { run ->
                NodeRunDto(
                    kind = run.kind,
                    startedAt = run.startedAt,
                    finishedAt = run.finishedAt,
                    ok = run.ok,
                    error = run.error,
                    stack = run.stack?.take(STACK_HASH_LENGTH),
                    rolledBack = run.rolledBack,
                )
            },
            location = node?.let { configured ->
                configured.location?.let { PlaceDto(it.latitude, it.longitude, it.name) }
                    ?: configured.effectiveLocation()?.let {
                        PlaceDto(it.latitude, it.longitude, name = null, estimated = true)
                    }
            },
            waitingForCertificate = waitingForCertificate,
        )
    }

    private fun serviceStatus(
        cfg: AppConfig,
        stored: ControllerState,
        plan: DesiredState,
        service: ServiceSpec,
    ): ServiceStatusDto = ServiceStatusDto(
        key = service.key,
        container = service.containerName,
        hostname = service.hostname,
        wildcard = service.wildcard,
        protocol = service.protocol.label,
        tls = if (service.isHttpLike()) service.tls.label else "—",
        access = service.access.label,
        regions = service.regions ?: cfg.nodes.map { it.id },
        kind = when {
            service in plan.frontDoors -> "front-door"
            service.access.label == "private" -> "private"
            service.protocol.isRaw -> "raw"
            else -> "dedicated"
        },
        paused = service.paused || service.key in stored.pauses.services,
        name = service.name,
        ports = service.ports.map { it.toString() },
        labels = service.labels,
        perNode = cfg.nodes.filter { service.servesNode(it.id) }.map { node ->
            val health = serviceHealth[node.id]?.get(service.key) ?: ServiceNodeHealthDto(node.id, Health.UNKNOWN)
            health.withProbe(nodeObs[node.id]?.serviceProbes?.get(service.hostname))
        },
    )

    private fun domainStatus(cfg: AppConfig, plan: DesiredState?): List<DomainStatusDto> =
        cfg.serviceDomains.map { domain ->
            val zone = cfg.zoneOf(domain)
            DomainStatusDto(
                domain = domain,
                zone = zone,
                frontDoor = plan?.frontDoors?.firstOrNull { it.hostname == domain }?.containerName,
                zoneError = dnsZoneErrors[zone],
            )
        }

    /**
     * The range of the private network of the front door, as `address/prefix`. VPN devices
     * reach the front door from this network, and public traffic never does.
     */
    private fun privateRangeOf(plan: DesiredState, containers: List<DockerContainerSummary>): String? {
        val frontDoor = plan.frontDoor ?: return null
        val address = frontDoor.privateHost ?: return null
        return containers
            .firstOrNull { it.name == frontDoor.containerName }
            ?.networkSettings
            ?.networks
            ?.values
            ?.firstOrNull { it.ipAddress == address && it.prefixLength > 0 }
            ?.let { "${it.ipAddress}/${it.prefixLength}" }
    }

    private fun dnsRecordStatus(observed: DnsReconciler.Observed): DnsRecordStatusDto {
        val record = observed.record
        return DnsRecordStatusDto(
            name = observed.fqdn,
            type = record.typeName,
            value = record.tag?.takeIf { it.isNotEmpty() }?.let { "$it ${record.value}" } ?: record.value,
            nodeId = observed.desired?.nodeId,
            geo = when (record.smartRoutingType) {
                BunnyRecord.ROUTING_GEO -> "geo ${record.latitude},${record.longitude}"
                BunnyRecord.ROUTING_LATENCY -> "latency ${record.latencyZone}"
                else -> null
            },
            monitor = MONITOR_TYPES.getOrElse(record.monitorType) { "?" },
            monitorStatus = BunnyRecord.MONITOR_STATUS.getOrElse(record.monitorStatus) { "unknown" },
            inSync = observed.inSync,
            diff = observed.diff,
            // The log names a record that nothing wants by its name in the zone.
            changedAt = log.lastRecordChange(observed.desired?.fqdn ?: record.name),
        )
    }

    private fun certificateStatus(cfg: AppConfig, plan: DesiredState?): CertificatesDto {
        val meta = nodeCert.meta()
        val now = nowMillis()
        return CertificateStatus.build(
            CertificateStatus.Inputs(
                config = cfg,
                desired = plan,
                meta = meta,
                info = nodeCert.info(),
                currentHash = nodeCert.current()?.hash,
                renewAt = meta?.let(nodeCert::renewAt),
                order = nodeCert.orders.state(),
                running = nodeCert.running,
                due = plan?.let { nodeCert.due(meta, CertNames.of(cfg, it), cfg.acme.directoryUrl(), now / 1000) },
                history = nodeCert.orders.history(),
                contact = nodeCert.email(cfg),
                probes = certProbes,
                reachable = nodeObs.mapValues { it.value.reachable },
                caaLive = caaLive,
                nowMs = now,
            ),
        )
    }

    /**
     * Orders the certificate in the next pass. With [replaceKey], the order uses a new key, and
     * HomeGAP revokes the old certificate.
     */
    suspend fun orderCertificate(replaceKey: Boolean): String = onLoop { orderCertificateOnLoop(replaceKey) }

    private fun orderCertificateOnLoop(replaceKey: Boolean): String {
        check(!dryRun) { "Dry run: HomeGAP orders no certificate" }
        check(!state.snapshot().pauses.global) { "Reconciliation is paused. Resume it to order a certificate." }
        nodeCert.request(replaceKey)?.let { throw IllegalStateException(it) }
        val request = if (replaceKey) "a new key was asked for" else "an order was asked for"
        log.change("certificates", "$request from the dashboard")
        trigger("certificate order")
        return if (replaceKey) {
            "A new key and certificate are ordered now. The old certificate is revoked once the new one is out."
        } else {
            "The certificate order starts now"
        }
    }

    /** Sends the current certificate to [nodeId] again in the next pass. */
    suspend fun resendCertificate(nodeId: String): String = onLoop { resendCertificateOnLoop(nodeId) }

    private suspend fun resendCertificateOnLoop(nodeId: String): String {
        requireNotNull(config.node(nodeId)) { "unknown node $nodeId" }
        check(!dryRun) { "Dry run: HomeGAP sends nothing to the nodes" }
        check(!state.snapshot().pauses.global && nodeId !in state.snapshot().pauses.nodes) {
            "$nodeId is paused. Resume it to send the certificate."
        }
        checkNotNull(nodeCert.current()) { "There is no certificate to send" }
        state.updateNode(nodeId) { it.copy(facts = it.facts - "routesHash" + (NodeRoutes.CERT_RESEND to "1")) }
        trigger("certificate resend:$nodeId")
        return "The certificate goes to $nodeId in this pass"
    }

    /** Runs the TLS probes again: they run in each pass. */
    fun checkCertificates(): String {
        check(!dryRun) { "Dry run: HomeGAP does not reach the nodes" }
        trigger("certificate check")
        return "The TLS probes run again in this pass"
    }

    /**
     * Takes the sample of this pass of each node for the graphs: the requests and the bytes of its
     * Traefik, and the throughput of its mesh link to the homelab since the last sample.
     */
    private suspend fun recordMetrics(cfg: AppConfig, snapshot: StatusSnapshot) {
        val now = nowMillis()
        val homelab = snapshot.mesh?.members?.firstOrNull { it.id == Mesh.HOMELAB }
        val points = cfg.nodes.flatMap { node ->
            // What the homelab got from the node and sent to it, by the counters of WireGuard.
            val link = homelab?.peers?.firstOrNull { it.id == node.id }
            val previous = meshBytes[node.id]
            val rates = if (previous != null && link != null && now > previous.first) {
                val seconds = (now - previous.first) / 1000.0
                // A new interface starts to count again: no rate for that sample.
                val inRate = (link.rxBytes - previous.second).takeIf { it >= 0 }?.let { it * 8 / 1e6 / seconds }
                val outRate = (link.txBytes - previous.third).takeIf { it >= 0 }?.let { it * 8 / 1e6 / seconds }
                inRate to outRate
            } else {
                null
            }
            if (link != null) {
                meshBytes[node.id] = Triple(now, link.rxBytes, link.txBytes)
            }
            val traffic = nodeObs[node.id]?.traffic
            val previousTraffic = trafficCounters[node.id]
            val trafficRates = if (traffic != null && previousTraffic != null && now > previousTraffic.first) {
                val seconds = (now - previousTraffic.first) / 1000.0
                // Traefik restarted (counters back at zero): no rate for that sample.
                val requests = (traffic.first - previousTraffic.second).takeIf { it >= 0 }?.let { it / seconds }
                val egress = (traffic.second - previousTraffic.third).takeIf { it >= 0 }?.let { it * 8 / 1e6 / seconds }
                requests to egress
            } else {
                null
            }
            if (traffic != null) {
                trafficCounters[node.id] = Triple(now, traffic.first, traffic.second)
            }
            buildList {
                if (trafficRates != null) {
                    add(MetricPointDto(node.id, EdgeMetrics.REQUESTS, trafficRates.first))
                    add(MetricPointDto(node.id, EdgeMetrics.EGRESS, trafficRates.second))
                }
                if (rates != null) {
                    add(MetricPointDto(node.id, EdgeMetrics.TUNNEL_IN, rates.first))
                    add(MetricPointDto(node.id, EdgeMetrics.TUNNEL_OUT, rates.second))
                }
            }
        }
        metrics.record(
            atSeconds = now / 1000,
            points = points,
        )
        metrics.retain(cfg.nodes.map { it.id }.toSet())
    }

    fun desiredStateJson(): String {
        val plan = desired ?: return "{}"
        val json = buildJsonObject {
            put("frontDoor", plan.frontDoor?.hostname)
            putJsonArray("services") {
                plan.services.forEach { service ->
                    addJsonObject {
                        put("key", service.key)
                        put("hostname", service.hostname)
                        put("container", service.containerName)
                        put("target", "${service.targetHost}:${service.port}")
                        put("protocol", service.protocol.label)
                        put("tls", service.tls.label)
                        put("access", service.access.label)
                        put("wildcard", service.wildcard)
                        put("regions", service.regions?.joinToString(",") ?: "all")
                        put("paused", service.paused)
                    }
                }
            }
            putJsonObject("nodes") {
                plan.nodes.forEach { (id, nodePlan) ->
                    putJsonObject(id) {
                        put("managementHost", nodePlan.managementHost)
                        putJsonArray("resources") {
                            nodePlan.resources.forEach { resource ->
                                val address = resource.fullDomain ?: ":${resource.proxyPort}"
                                val target = "${resource.target.host}:${resource.target.port}"
                                add("${resource.mode.wire} $address -> $target")
                            }
                        }
                        putJsonArray("privateNames") { nodePlan.privateResources.forEach { add(it.alias) } }
                        putJsonArray("sniRoutes") { nodePlan.sniRoutes.forEach { add(NodeTemplates.sniRule(it)) } }
                        putJsonArray("rawPorts") { nodePlan.rawPorts.forEach { add(it.entryPoint) } }
                    }
                }
            }
            putJsonArray("dns") {
                plan.dns.forEach { record ->
                    val geo = if (record.geo) " geo" else ""
                    val target = "${record.type} ${record.fqdn} -> ${record.value} [${record.nodeId}]"
                    add("$target ${record.purpose}$geo monitor=${record.monitor}")
                }
            }
        }
        return PRETTY_JSON.encodeToString(json)
    }

    // ------------------------------------------------------------------ speed tests

    fun speedOverview(): SpeedTestOverview {
        val cfg = config
        val speedtest = cfg.speedtest
        return SpeedTestOverview(
            enabled = speedtest.enabled,
            autoUrl = if (speedtest.enabled) "https://${speedtest.autoHost(cfg.domain)}/" else null,
            nodes = cfg.nodes.map { it.id },
            results = speedStore.recent(),
            streams = speedtest.streams,
        )
    }

    /** A device test link valid for `speedtest.link_ttl`. The token travels in the URL fragment. */
    fun createSpeedLink(): SpeedTestLinkDto {
        val cfg = config
        require(cfg.speedtest.enabled) { "speed tests are disabled (speedtest.enabled=false)" }
        val (token, expiresAt) = speedTokens.issue(parseDuration(cfg.speedtest.linkTtl).inWholeMilliseconds)
        return SpeedTestLinkDto(
            autoUrl = "https://${cfg.speedtest.autoHost(cfg.domain)}/#t=$token",
            nodeUrls = cfg.nodes.associate {
                it.id to "https://${cfg.speedtest.nodeHost(cfg.domain, it.id)}/#t=$token"
            },
            expiresAt = expiresAt,
        )
    }

    /** The homelab ↔ node test that runs now, with its progress. Null when none runs. */
    fun speedLive(): SpeedTestLiveDto? = speedTokens.live.snapshot()

    /** Measures homelab ↔ node through the tunnel. The node runs the test over SSH. */
    suspend fun runTunnelSpeedTest(nodeId: String, streams: Int? = null): SpeedTestResultDto =
        onLoop { runTunnelSpeedTestOnLoop(nodeId, streams) }

    private suspend fun runTunnelSpeedTestOnLoop(nodeId: String, streams: Int?): SpeedTestResultDto {
        val cfg = config
        require(cfg.speedtest.enabled) { "speed tests are disabled (speedtest.enabled=false)" }
        val node = requireNotNull(cfg.node(nodeId)) { "unknown node $nodeId" }
        check(!dryRun) { "speed tests need remote access (dry-run is on)" }
        check(speedRunning.add(nodeId)) { "a speed test for $nodeId is already running" }
        val (token, _) = speedTokens.issue(SPEED_TOKEN_TTL_MS, limited = false)
        speedTokens.live.start(token, nodeId)
        // Wakes the event streams, which then send the live gauge a few times a second.
        revision.value++
        try {
            val host = cfg.speedtest.nodeHost(cfg.domain, nodeId)
            val seconds = cfg.speedtest.phaseSeconds
            val streamCount = (streams ?: cfg.speedtest.streams).coerceIn(1, TunnelSpeedTest.MAX_STREAMS)
            val session = ssh.session(node)
            val script = TunnelSpeedTest.script(host, token, seconds, streamCount)
            val run = session.runScript(script, seconds * 2 + SPEED_SCRIPT_MARGIN_SECONDS)
            val parsed = TunnelSpeedTest.parse(run.stdout, host, streamCount)
            val (homelabDown, homelabUp) = speedTokens.live.hostCpu(token)
            val error = parsed.error
                ?: if (!run.ok) run.stderr.trim().take(SPEED_ERROR_LENGTH).ifEmpty { "exit ${run.exitCode}" } else null
            val result = SpeedTestResultDto(
                id = newResultId(),
                at = nowMillis(),
                kind = "tunnel",
                nodeId = nodeId,
                pingMs = parsed.pingMs,
                jitterMs = parsed.jitterMs,
                downMbps = parsed.downMbps,
                upMbps = parsed.upMbps,
                pingSamples = parsed.samples,
                error = error,
                streams = streamCount,
                downStreamsMbps = parsed.downStreams,
                upStreamsMbps = parsed.upStreams,
                downCpu = parsed.downCpu,
                upCpu = parsed.upCpu,
                homelabDownCpu = homelabDown,
                homelabUpCpu = homelabUp,
                client = "node $nodeId (over the mesh)",
            )
            speedStore.add(result)
            val measured = listOf(
                "ping ${oneDecimal(parsed.pingMs)} ms",
                "jitter ${oneDecimal(parsed.jitterMs)} ms",
                "down ${oneDecimal(parsed.downMbps)} Mbps",
                "up ${oneDecimal(parsed.upMbps)} Mbps",
            ).joinToString(", ")
            log.info(
                "speedtest",
                "tunnel: $measured ($streamCount streams)${error?.let { " ($it)" }.orEmpty()}",
                nodeId,
            )
            return result
        } finally {
            speedTokens.live.stop(token)
            speedTokens.revoke(token)
            speedRunning.remove(nodeId)
        }
    }

    /** [value] with one decimal, cut and not rounded, or `-` without a value. */
    private fun oneDecimal(value: Double?): String =
        value?.let { ((it * 10).toLong() / 10.0).toString() } ?: "-"

    @Volatile private var speedRun: SpeedRunDto? = null
    private var speedRunJob: Job? = null

    /**
     * Tests every node, one at a time, on the orchestrator: the run goes on if the dashboard is
     * closed, and its progress is in the snapshot ([StatusSnapshot.speedRun]).
     */
    suspend fun startSpeedRun(streams: Int?): String = onLoop { startSpeedRunOnLoop(streams) }

    private fun startSpeedRunOnLoop(streams: Int?): String {
        val cfg = config
        require(cfg.speedtest.enabled) { "speed tests are disabled (speedtest.enabled=false)" }
        check(speedRunJob?.isActive != true) { "a test of all nodes is already running" }
        val scope = checkNotNull(jobScope) { "the controller is not running" }
        val nodes = cfg.nodes.map { it.id }
        require(nodes.isNotEmpty()) { "there are no nodes to test" }
        val count = (streams ?: cfg.speedtest.streams).coerceIn(1, TunnelSpeedTest.MAX_STREAMS)
        speedRun = SpeedRunDto(streams = count, nodes = nodes, current = nodes.first(), startedAt = nowMillis())
        revision.value++
        speedRunJob = scope.launch {
            try {
                for (id in nodes) {
                    speedRun = speedRun?.copy(current = id)
                    revision.value++
                    val ok = runCatching { runTunnelSpeedTest(id, count).error == null }
                        .onFailure { if (it is CancellationException) throw it }
                        .getOrDefault(false)
                    speedRun = speedRun?.let { run ->
                        if (ok) {
                            run.copy(done = run.done + id)
                        } else {
                            run.copy(done = run.done + id, failed = run.failed + id)
                        }
                    }
                    revision.value++
                }
            } finally {
                speedRun = speedRun?.copy(
                    current = null,
                    finishedAt = nowMillis(),
                    cancelled = speedRun?.done?.size != nodes.size,
                )
                revision.value++
            }
        }
        log.info("speedtest", "testing all ${nodes.size} nodes, one at a time ($count streams)")
        return "Testing all ${nodes.size} nodes, one at a time"
    }

    /** Stops a run after the node being tested now. */
    suspend fun cancelSpeedRun(): String = onLoop { cancelSpeedRunOnLoop() }

    private fun cancelSpeedRunOnLoop(): String {
        val job = speedRunJob?.takeIf { it.isActive } ?: return "No test of all nodes is running"
        job.cancel()
        return "Stopped the test of all nodes"
    }

    // ------------------------------------------------------------------ dashboard actions

    suspend fun setPause(scope: String, id: String?, paused: Boolean): String =
        onLoop { setPauseOnLoop(scope, id, paused) }

    private suspend fun setPauseOnLoop(scope: String, id: String?, paused: Boolean): String {
        when (scope) {
            "global" -> state.update { it.copy(pauses = it.pauses.copy(global = paused)) }
            "node" -> {
                requireNotNull(id) { "node id required" }
                state.update {
                    val nodes = if (paused) it.pauses.nodes + id else it.pauses.nodes - id
                    it.copy(pauses = it.pauses.copy(nodes = nodes))
                }
            }
            "service" -> {
                requireNotNull(id) { "service key required" }
                state.update {
                    val services = if (paused) it.pauses.services + id else it.pauses.services - id
                    it.copy(pauses = it.pauses.copy(services = services))
                }
            }
            else -> throw IllegalArgumentException("scope must be global|node|service")
        }
        val target = "$scope${id?.let { " $it" }.orEmpty()}"
        log.change("controller", "${if (paused) "paused" else "resumed"} $target")
        if (!paused) trigger("resume")
        return "${if (paused) "Paused" else "Resumed"} $target"
    }

    /**
     * Changes the config file. The change starts from the file on disk and not from the copy in
     * memory, so an edit of the file by hand since the last pass stays.
     */
    private fun editConfig(change: (AppConfig) -> AppConfig): AppConfig {
        val current = try {
            ConfigLoader.load(configPath)
        } catch (e: Exception) {
            throw IllegalStateException("The config file has an error, so HomeGAP does not write it: ${e.message}")
        }
        require(current.dashboard.allowConfigEdits) { "config edits are disabled (dashboard.allow_config_edits=false)" }
        val next = change(current)
        ConfigLoader.save(configPath, next)
        config = next
        return next
    }

    suspend fun addNode(node: NodeConfig): String = onLoop { addNodeOnLoop(node) }

    private suspend fun addNodeOnLoop(node: NodeConfig): String {
        editConfig { current ->
            require(current.node(node.id) == null) { "node ${node.id} already exists" }
            current.copy(nodes = current.nodes + node)
        }
        state.updateNode(node.id) { it.copy(pendingDecommission = false, teardownError = null) }
        log.change("controller", "added node ${node.id} to config", node.id)
        trigger("config")
        return "Node ${node.id} added; provisioning will start on the next pass"
    }

    /** Sets (or with null, clears) where the homelab is, for the maps. Rewrites the config file. */
    suspend fun setHomelabLocation(place: PlaceDto?): String = onLoop { setHomelabLocationOnLoop(place) }

    private fun setHomelabLocationOnLoop(place: PlaceDto?): String {
        val location = place?.let {
            require(it.latitude in -90.0..90.0 && it.longitude in -180.0..180.0) { "coordinates are out of range" }
            GeoLocation(it.latitude, it.longitude, it.name?.trim()?.ifBlank { null })
        }
        editConfig { it.copy(homelab = it.homelab.copy(location = location)) }
        revision.value++
        val change = if (location == null) {
            "cleared the homelab's location"
        } else {
            "set the homelab's location${location.name?.let { " to $it" }.orEmpty()}"
        }
        log.change("controller", change)
        return if (location == null) "Homelab location cleared" else "Homelab location saved"
    }

    /**
     * Sets where node [id] is: its coordinates steer geo DNS and place it on the maps. Rewrites
     * its config entry and runs a pass so DNS follows.
     */
    suspend fun setNodeLocation(id: String, place: PlaceDto): String = onLoop { setNodeLocationOnLoop(id, place) }

    private fun setNodeLocationOnLoop(id: String, place: PlaceDto): String {
        require(place.latitude in -90.0..90.0 && place.longitude in -180.0..180.0) { "coordinates are out of range" }
        val location = GeoLocation(place.latitude, place.longitude, place.name?.trim()?.ifBlank { null })
        editConfig { current ->
            requireNotNull(current.node(id)) { "unknown node $id" }
            current.copy(nodes = current.nodes.map { if (it.id == id) it.copy(location = location) else it })
        }
        val destination = location.name ?: "${location.latitude}, ${location.longitude}"
        log.change("controller", "moved $id to $destination", id, fields = mapOf("node" to id))
        trigger("config")
        return "$id is now in ${location.name ?: "the picked place"}; DNS follows on the next pass"
    }

    /** Things that can be undone for a while: an id each, with how to undo it. */
    private class Undoable(val expiresAt: Long, val undo: suspend () -> String)

    private val undoables = mutableMapOf<String, Undoable>()

    /** Keeps [undo] for [ttlMs] and returns the id that runs it ([undo]). */
    suspend fun offerUndo(ttlMs: Long, undo: suspend () -> String): String = onLoop { offerUndoOnLoop(ttlMs, undo) }

    private fun offerUndoOnLoop(ttlMs: Long, undo: suspend () -> String): String {
        val now = nowMillis()
        undoables.entries.removeAll { it.value.expiresAt < now }
        val id = Crypto.token(UNDO_ID_LENGTH)
        undoables[id] = Undoable(now + ttlMs, undo)
        return id
    }

    /** Undoes an earlier action, while it still can be. */
    suspend fun undo(id: String): String = onLoop { undoOnLoop(id) }

    private suspend fun undoOnLoop(id: String): String {
        val undoable = undoables.remove(id)?.takeIf { it.expiresAt >= nowMillis() }
            ?: throw IllegalArgumentException("that can no longer be undone")
        return undoable.undo()
    }

    /**
     * Removes [id] from the config (DNS drains at once). An undo can add it back for a day.
     * Returns the message and the undo id.
     */
    suspend fun removeNode(id: String): Pair<String, String> = onLoop { removeNodeOnLoop(id) }

    private suspend fun removeNodeOnLoop(id: String): Pair<String, String> {
        var removed: NodeConfig? = null
        editConfig { current ->
            val found = requireNotNull(current.node(id)) { "unknown node $id" }
            removed = found
            current.copy(nodes = current.nodes - found)
        }
        val node = removed!!
        state.updateNode(id) { it.copy(pendingDecommission = true, facts = it.facts + nodeFacts(node)) }
        log.change("controller", "removed node $id from config (pending decommission)", id)
        trigger("config")
        val undo = offerUndo(ttlMs = UNDO_NODE_MS) {
            check(state.node(id).pendingDecommission) { "$id was already decommissioned" }
            check(state.node(id).teardownError == null) { "the teardown of $id already started" }
            addNode(node)
            "Added $id back"
        }
        val message = "Node $id removed from config. " +
            "DNS drains on the next pass; confirm decommission to stop its stack."
        return message to undo
    }

    private fun nodeFacts(node: NodeConfig): Map<String, String> {
        val access = mapOf(
            "cfg.host" to node.host,
            "cfg.user" to node.sshUser,
            "cfg.port" to node.sshPort.toString(),
            "cfg.key" to node.sshKeyFile,
        )
        val addresses = listOfNotNull(
            node.ipv4()?.let { "cfg.ipv4" to it },
            node.publicIpv6?.let { "cfg.ipv6" to it },
        )
        return access + addresses
    }

    /** A node that is not in the config, from what the state knows about its SSH access. */
    private fun removedNode(id: String, nodeState: NodeState): NodeConfig? {
        val host = nodeState.facts["cfg.host"] ?: return null
        return NodeConfig(
            id = id,
            host = host,
            sshUser = nodeState.facts["cfg.user"] ?: "root",
            sshPort = nodeState.facts["cfg.port"]?.toIntOrNull() ?: 22,
            sshKeyFile = nodeState.facts["cfg.key"].orEmpty(),
            publicIpv4 = nodeState.facts["cfg.ipv4"] ?: "0.0.0.0",
            publicIpv6 = nodeState.facts["cfg.ipv6"],
        )
    }

    /**
     * The nodes of the mesh: the nodes in the config, and each removed node whose teardown did not
     * start. A removed node stays in the mesh until then, so an undo of the removal needs no new join.
     */
    private fun activeNodes(cfg: AppConfig): List<NodeConfig> {
        val configured = cfg.nodes.map { it.id }.toSet()
        return cfg.nodes + state.snapshot().nodes.mapNotNull { (id, nodeState) ->
            // The pending flag is not a condition: a pass that began before an undo has the old config
            // and the new state, and it must not drop the node.
            if (id in configured || nodeState.teardownError != null) null else removedNode(id, nodeState)
        }
    }

    /**
     * Tears down a node already removed from config. The caller must give the node id to confirm.
     *
     * If the teardown fails, the node stays in the state with the error, because its stack can still
     * run. A second call tries again. With [force], HomeGAP forgets the node without a teardown.
     */
    suspend fun confirmDecommission(id: String, confirm: String, force: Boolean = false): String =
        onLoop { confirmDecommissionOnLoop(id, confirm, force) }

    private suspend fun confirmDecommissionOnLoop(id: String, confirm: String, force: Boolean): String {
        require(confirm == id) { "confirmation must equal the node id" }
        require(config.node(id) == null) { "node $id is still in the config; remove it first" }
        val ctx = ReconcileContext(
            config = config,
            state = state,
            log = log,
            ssh = ssh,
            dryRun = dryRun,
            diff = DiffCollector(),
        )
        val node = removedNode(id, state.node(id))
        if (node != null && !dryRun && !force) {
            state.updateNode(id) { it.copy(pendingDecommission = true, teardownError = TEARDOWN_STARTED) }
            try {
                NodeReconciler(ctx).decommission(node)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val reason = e.message ?: e.toString()
                state.updateNode(id) { it.copy(teardownError = reason) }
                log.error(
                    "nodes",
                    "teardown failed: $reason. " +
                        "The stack of the node can still run. Decommission the node again, or forget it",
                    id,
                )
                trigger("decommission")
                throw IllegalStateException("The teardown of $id failed: $reason")
            }
        }
        state.removeNode(id)
        log.change("nodes", if (force) "forgotten without a teardown" else "decommissioned", id)
        trigger("decommission")
        return if (force) "Node $id forgotten" else "Node $id decommissioned"
    }
}

private fun epochToIso(epochSeconds: Long): String = Instant.fromEpochSeconds(epochSeconds).toString()

private val PRETTY_JSON = Json { prettyPrint = true }

/**
 * The homelab's isolation after a pass that reached [reachable] nodes: it starts when two or more
 * nodes were observed and none answered, and ends at the first pass that reaches one.
 */
internal fun isolationAfter(current: Pair<Long, Long?>?, reachable: List<Boolean>, now: Long): Pair<Long, Long?>? {
    if (reachable.size < 2) return current
    val cut = reachable.none { it }
    val ongoing = current != null && current.second == null
    return when {
        cut && !ongoing -> now to null
        !cut && ongoing -> current.first to now
        else -> current
    }
}

/** Above this, a service request through an edge is slow. */
internal const val SERVICE_SLOW_MS = 1000.0

/**
 * Lines for the node's observe script: one request per hostname through the node's own proxy
 * (`--resolve` to 127.0.0.1), printing `H <host> <code> <seconds>`. Each waits at most 3 s.
 * The request accepts each certificate. The certificate probe checks the certificates.
 */
internal fun serviceProbeScript(hosts: List<String>): String = hosts.joinToString(separator = "") { host ->
    val quoted = shQuote(host)
    $$"\necho \"H $$host $(curl -sk -o /dev/null --max-time 3 --resolve $$quoted:443:127.0.0.1 " +
        "-w '%{http_code} %{time_total}' https://$quoted/ 2>/dev/null || echo '000 0')\""
}

/** Reads one `H <host> <code> <seconds>` line (split in three by the caller). */
internal fun parseServiceProbe(parts: List<String>): Pair<String, Controller.ServiceProbe>? {
    val host = parts.getOrNull(1) ?: return null
    val result = parts.getOrNull(2)?.split(' ') ?: return null
    val code = result.getOrNull(0)?.toIntOrNull() ?: return null
    val seconds = result.getOrNull(1)?.toDoubleOrNull() ?: 0.0
    return host to Controller.ServiceProbe(
        code = code,
        ms = seconds * 1000,
    )
}

/** This edge's health with its request [probe] folded in: no answer or a 5xx fails it, a slow one degrades it. */
internal fun ServiceNodeHealthDto.withProbe(probe: Controller.ServiceProbe?): ServiceNodeHealthDto {
    if (probe == null) return this
    val measured = copy(
        ms = probe.ms.takeIf { probe.code != 0 },
        code = probe.code,
    )
    return when {
        probe.code == 0 -> measured.copy(health = Health.DOWN, detail = "no answer", ms = null)
        probe.code >= 500 -> measured.copy(health = Health.DOWN, detail = "HTTP ${probe.code}")
        probe.ms > SERVICE_SLOW_MS && health == Health.OK -> measured.copy(health = Health.DEGRADED, detail = "slow")
        else -> measured
    }
}

private val STATUS_RECHECK = 5_000.milliseconds
private val STATUS_IDLE = 60_000.milliseconds
private val STATUS_SETTLE = 100.milliseconds
private val DOCKER_RECONNECT_DELAY = 5.seconds
private const val MINUTE_MS = 60_000L

/** The Traefik of the homelab reads its routes each few seconds. Without a read for this long, it does not use them. */
private const val PROVIDER_WINDOW_MS = 10 * 60_000L

/** The Traefik of the homelab has the route of the sign-in for this long before the nodes pass the name through. */
private const val ROUTE_LEAD_MS = 30_000L
private const val TEARDOWN_STARTED = "the teardown did not finish"

private const val OBSERVE_TIMEOUT_SECONDS = 60
private const val SSH_ERROR_LENGTH = 200
private const val DAY_MS = 86_400_000L

/** A certificate with fewer days left degrades the node. */
private const val CERT_EXPIRY_WARNING_DAYS = 14

/** The containers of a node that the observation reads. */
private const val OBSERVED_CONTAINERS = "traefik homegap-maintenance homegap-agent"

/** The name of the check of the mesh link of a node. */
private const val MESH_CHECK = "mesh"

/** WireGuard makes a new handshake every two minutes on a link in use. Older than this, the link is down. */
private const val MESH_LINK_MAX_AGE_MS = 200_000L
private const val STACK_HASH_LENGTH = 8

/** The facts of a node that the dashboard shows. */
private val DASHBOARD_FACTS =
    setOf("os", "arch", "kernel", "docker", "mem_kb", "vcpu", "disk_free_gb", "tcp_cc", "qdisc", "edge_tcp")

/** The names of the monitor types of Bunny, by their number. */
private val MONITOR_TYPES = listOf("none", "ping", "http", "monitor")

private const val SPEED_TOKEN_TTL_MS = 5 * 60_000L
private const val SPEED_SCRIPT_MARGIN_SECONDS = 120
private const val SPEED_ERROR_LENGTH = 300
private const val UNDO_ID_LENGTH = 12

/** How long removing a node can be undone (until it is decommissioned). */
private const val UNDO_NODE_MS = 24 * 3_600_000L

/** The trigger for one pass that applies changes while paused. */
internal const val APPLY_ONCE = "apply-once"
