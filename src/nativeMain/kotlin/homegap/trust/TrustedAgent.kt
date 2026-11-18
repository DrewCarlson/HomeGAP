package homegap.trust

import homegap.VERSION
import homegap.acme.Csr
import homegap.alerts.ChannelSenders
import homegap.acme.X509
import homegap.identity.Keys
import homegap.identity.Signed
import homegap.identity.SigningKey
import homegap.mesh.TunnelCarrier
import homegap.mesh.WireGuard
import homegap.platform.Crypto
import homegap.platform.Files
import homegap.platform.env
import homegap.platform.nowMillis
import homegap.platform.runCatchingCancellable
import homegap.provision.MaintenancePage
import homegap.provision.Mesh
import homegap.provision.Trust
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.engine.curl.Curl
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.server.cio.CIO
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.host
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.seconds

/**
 * `homegap trusted-agent`: the part of HomeGAP that runs on a trusted node, in the network
 * namespace of its stack, with `NET_ADMIN` there.
 *
 * - It makes its keys once in [dir]. The private keys never leave the machine.
 * - It joins with the ticket that the install script wrote: it sends the public keys to the
 *   homelab and waits until the owner accepts them. It accepts only an answer with the
 *   signature of the homelab.
 * - It keeps a WireGuard link to each node, and the tunnel to the homelab through one of them.
 * - It takes its state from the homelab through the tunnel, and keeps it for a start with no
 *   homelab.
 */
class TrustedAgent(private val dir: String, private val updateDir: String, private val traefik: Traefik) {
    /** The folders that the Traefik of the stack reads: its routes ([dynamic]) and its certificate ([certs]). */
    class Traefik(val dynamic: String, val certs: String)

    private val logger = KotlinLogging.logger("trusted")
    private val networkFile = "$dir/network.json"
    private val stateFile = "$dir/state.json"
    private val meshKeyFile = "$dir/${Mesh.INTERFACE}.key"
    private val trustKeyFile = "$dir/${Trust.INTERFACE}.key"
    private val carrier = TunnelCarrier(CARRIER_PATIENCE)
    private val changes = Channel<Unit>(Channel.CONFLATED)

    @Volatile private var network: Trust.Network? = null

    @Volatile private var status: Trust.Status? = null

    /** The time of the last state from the homelab (epoch ms). The homelab sends one four times a minute. */
    @Volatile private var heardAt = 0L

    /** The request for the certificate that the homelab asked for, and the end of the certificate that Traefik has. */
    @Volatile private var request: Trust.Request? = null

    @Volatile private var certificateEnds: Long? = null

    /** The sign-in for the time that the homelab is away. The run of the agent makes it. */
    private var signIn: TrustedSignIn? = null

    /** The status page and the checks from outside, from the last state of the homelab. */
    @Volatile private var outside: Trust.State? = null

    @Volatile private var checks: List<Trust.Check> = emptyList()

    @Volatile private var checkedAt = 0L
    private var links: List<Trust.Link> = emptyList()

    /** The alerts for the time that the homelab is away. A webhook goes out through libcurl, as on the homelab. */
    private val alerts = TrustedAlerts(
        file = "$dir/alerts.json",
        sender = ChannelSenders(
            HttpClient(Curl) {
                engine { env("SSL_CERT_FILE")?.takeIf { it.isNotBlank() }?.let { caInfo = it } }
                install(HttpTimeout)
                expectSuccess = false
            },
            ::nowMillis,
        ),
    )

    suspend fun run(): Unit = coroutineScope {
        Files.mkdirs(dir)
        Files.delete("$dir/${TrustedStack.PROBLEM_FILE}")
        val keys = runCatchingCancellable { keys() }.getOrElse { stop("this machine cannot run the trusted node: ${it.message}") }
        Files.writeAtomic("$dir/${TrustedStack.CHECK_CODE_FILE}", CheckCode.of(keys) + "\n")
        reportRunning()
        runCatching { Files.writeAtomic("${traefik.dynamic}/$PAGE_FILE", PAGE_ROUTES) }
        signIn = TrustedSignIn(dir, this) { network?.meshAddress }
        val before = stored()
        val joined = before?.network ?: join(keys)
        network = joined
        // The last state of the homelab holds for a start while the homelab is away.
        before?.let { state -> runCatching { apply(state) } }
        logger.info { "trusted node ${joined.node}: ${joined.meshAddress} on the mesh, ${joined.edges.size} node(s)" }
        serve(keys)
        var applied: String? = null
        var problem: String? = null
        while (true) {
            val current = network ?: joined
            val links = WireGuard.peers(Mesh.INTERFACE).orEmpty()
            val via = carrierOf(current, links)
            val wanted = Mesh.specHash(JSON.encodeToString(current) + via)
            if (wanted != applied || problem != null) {
                val result = runCatchingCancellable { apply(current, via) }
                val failure = result.exceptionOrNull()?.message
                if (failure != null && failure != problem) logger.error { failure }
                problem = failure
                if (failure == null) applied = wanted
            }
            signIn?.homelabAway?.value = nowMillis() - maxOf(heardAt, startedAt) >= HEARD_WITHIN.inWholeMilliseconds
            runCatchingCancellable { signIn?.refresh() }
            this@TrustedAgent.links = linksOf(current, links)
            runCatchingCancellable { alerts.tick(TrustedAlerts.Seen(current.node, heardAt, this@TrustedAgent.links)) }
                .onFailure { logger.error { "the alerts stopped for a moment: ${it.message}" } }
            checkOutside()
            status = Trust.Status(
                node = current.node,
                version = VERSION,
                keys = keys,
                via = via,
                links = linksOf(current, links),
                images = running(),
                request = request,
                certificateEnds = certificateEnds,
                signIn = signIn?.ready == true,
                checks = checks,
                checkedAt = checkedAt,
                updateService = Files.readTextOrNull("$dir/${TrustedStack.UPDATE_SERVICE_FILE}")?.trim() == "yes",
            )
            withTimeoutOrNull(INTERVAL) { changes.receive() }
        }
    }

    /** Writes [message] for the install script and the log, and waits. A new start does not help. */
    private suspend fun stop(message: String): Nothing {
        logger.error { message }
        runCatching { Files.writeAtomic("$dir/${TrustedStack.PROBLEM_FILE}", message + "\n") }
        awaitCancellation()
    }

    /** The public keys of this node. The first call makes the three key pairs and proves that WireGuard works here. */
    private suspend fun keys(): Trust.Keys {
        val signingFile = "$dir/signing.json"
        if (!Files.exists(signingFile)) {
            Files.writeAtomic(signingFile, JSON.encodeToString(Keys.newSigningKey()), OWNER_ONLY)
        }
        val signing = JSON.decodeFromString<SigningKey>(Files.readText(signingFile))
        val mesh = WireGuard.publicKey(WireGuard.privateKey(meshKeyFile))
        val trust = WireGuard.publicKey(WireGuard.privateKey(trustKeyFile))
        WireGuard.probe()
        return Trust.Keys(mesh, trust, signing.publicKey)
    }

    /** The last state of the homelab, or the network of the join before the first state. */
    private fun stored(): Trust.State? {
        val state = Files.readTextOrNull(stateFile)?.let { runCatching { JSON.decodeFromString<Trust.State>(it) }.getOrNull() }
        val joined = Files.readTextOrNull(networkFile)
            ?.let { runCatching { JSON.decodeFromString<Trust.Network>(it) }.getOrNull() }
        return state ?: joined?.let { Trust.State(it) }
    }

    // ------------------------------------------------------------------ join

    /**
     * Asks the homelab to join with [keys] until the owner answers. The homelab holds each
     * request for some seconds, so this is no loop of short calls.
     */
    private suspend fun join(keys: Trust.Keys): Trust.Network {
        val ticketFile = "$dir/${TrustedStack.TICKET_FILE}"
        val ticket = Files.readTextOrNull(ticketFile)
            ?.let { runCatching { JSON.decodeFromString<TrustedStack.Ticket>(it) }.getOrNull() }
            ?: stop("there is no invite in $ticketFile: run the install script of a new invite")
        logger.info { "asking the homelab to accept ${ticket.node}; check code: ${CheckCode.of(keys)}" }
        val http = HttpClient(Curl) {
            engine { env("SSL_CERT_FILE")?.takeIf { it.isNotBlank() }?.let { caInfo = it } }
            install(HttpTimeout) { requestTimeoutMillis = JOIN_TIMEOUT_MS }
            expectSuccess = false
        }
        var failure: String? = null
        while (true) {
            val reply = runCatchingCancellable { ask(http, ticket, keys) }
            val error = reply.exceptionOrNull()?.message
            if (error != null && error != failure) logger.warn { "the homelab gives no answer to the join: $error" }
            failure = error
            when (val answer = reply.getOrNull()) {
                null -> delay(JOIN_RETRY)
                is Asked.Gone -> stop("the invite is used or older than a day: ask the owner for a new one")
                is Asked.Declined -> stop("the owner declined this machine: ask for a new invite")
                is Asked.Pending -> Unit
                is Asked.Accepted -> {
                    val joined = accepted(ticket, answer.network)
                    if (joined != null) {
                        Files.writeAtomic(networkFile, JSON.encodeToString(joined), OWNER_ONLY)
                        Files.delete(ticketFile)
                        http.close()
                        logger.info { "the owner accepted this machine as ${joined.node}" }
                        return joined
                    }
                    logger.error { "the answer to the join has no valid signature of the homelab: it is ignored" }
                    delay(JOIN_RETRY)
                }
            }
        }
    }

    private sealed interface Asked {
        data object Pending : Asked
        data object Gone : Asked
        data object Declined : Asked
        class Accepted(val network: String) : Asked
    }

    private suspend fun ask(http: HttpClient, ticket: TrustedStack.Ticket, keys: Trust.Keys): Asked {
        val response = http.post("${ticket.url}/join") {
            contentType(ContentType.Application.Json)
            setBody(JSON.encodeToString(keys))
        }
        if (response.status == HttpStatusCode.NotFound) return Asked.Gone
        check(response.status.isSuccess()) { "status ${response.status.value}" }
        val reply = JSON.decodeFromString<JoinReply>(response.bodyAsText())
        return when (reply.status) {
            JoinReply.ACCEPTED -> Asked.Accepted(reply.network.orEmpty())
            JoinReply.DECLINED -> Asked.Declined
            else -> Asked.Pending
        }
    }

    /** The network in [text] if the homelab of the ticket signed it for this node, or null. */
    private fun accepted(ticket: TrustedStack.Ticket, text: String): Trust.Network? {
        val payload = Signed.parse(text)?.open(ticket.authorityKey) ?: return null
        val joined = runCatching { JSON.decodeFromString<Trust.Network>(payload) }.getOrNull()
        return joined?.takeIf { it.node == ticket.node }
    }

    // ------------------------------------------------------------------ network

    /**
     * The node that carries the tunnel to the homelab now, or null with no link to a node. The
     * tunnel works while the homelab sends its state. While the homelab is away, the node tries
     * each node in turn.
     */
    private fun carrierOf(current: Trust.Network, links: List<Mesh.PeerStatus>): String? {
        val alive = TunnelCarrier.alive(links, current.edges.associate { it.publicKey to it.id }, nowMillis() / MILLIS)
        return carrier.choose(alive, linked = nowMillis() - heardAt < HEARD_WITHIN.inWholeMilliseconds)
    }

    private fun linksOf(current: Trust.Network, links: List<Mesh.PeerStatus>): List<Trust.Link> {
        val handshakes = links.associate { it.publicKey to it.latestHandshake }
        return current.edges.map { Trust.Link(it.id, handshakes[it.publicKey] ?: 0) }.sortedBy { it.id }
    }

    /** The firewall goes in first, and the interfaces come up behind it. */
    private suspend fun apply(current: Trust.Network, via: String?) {
        WireGuard.firewall(Trust.firewall(current), Trust.FIREWALL_JUMPS)
        val meshPrefix = current.meshSubnet.substringAfter('/')
        val mesh = WireGuard.Link(Mesh.INTERFACE, "$dir/${Mesh.INTERFACE}.conf", "${current.meshAddress}/$meshPrefix")
        WireGuard.apply(mesh, Trust.meshConfig(current, WireGuard.privateKey(meshKeyFile)))
        val trustPrefix = current.trustSubnet.substringAfter('/')
        val address = "${current.trustAddress}/$trustPrefix"
        val trust = WireGuard.Link(Trust.INTERFACE, "$dir/${Trust.INTERFACE}.conf", address, Trust.MTU)
        WireGuard.apply(trust, Trust.nodeConfig(current, WireGuard.privateKey(trustKeyFile), via))
    }

    // ------------------------------------------------------------------ state

    /** Takes the state of the homelab. Only the homelab reaches this port, through the tunnel. */
    private fun serve(keys: Trust.Keys) {
        embeddedServer(
            CIO,
            configure = {
                reuseAddress = true
                connector {
                    host = "0.0.0.0"
                    port = Trust.AGENT_PORT
                }
            },
        ) {
            routing {
                put(Trust.STATE_PATH) {
                    // The firewall admits only the homelab. This check holds also if the firewall is not there.
                    if (call.request.local.remoteAddress != network?.homelabTrust) {
                        call.respond(HttpStatusCode.Forbidden)
                        return@put
                    }
                    val text = call.receiveText()
                    val state = runCatching { JSON.decodeFromString<Trust.State>(text) }.getOrNull()
                    if (state == null || state.network.node != network?.node) {
                        call.respond(HttpStatusCode.BadRequest)
                        return@put
                    }
                    take(state, text)
                    val answer = status ?: Trust.Status(state.network.node, VERSION, keys)
                    call.respondText(JSON.encodeToString(answer), ContentType.Application.Json)
                }
            }
        }.start(wait = false)
        servePage()
        serveStatus()
    }

    /**
     * The page for each name that a node sends here while the homelab is away. The Traefik of
     * the stack ends TLS and is the only client: the server listens on the loopback address.
     */
    private fun servePage() {
        embeddedServer(
            CIO,
            configure = {
                reuseAddress = true
                connector {
                    host = "127.0.0.1"
                    port = PAGE_PORT
                }
            },
        ) {
            routing { route("{...}") { handle { call.away(network?.node.orEmpty()) } } }
        }.start(wait = false)
    }

    /** Answers 503 with the maintenance page for the name of the request. */
    private suspend fun ApplicationCall.away(node: String) {
        val name = request.host().take(MAX_NAME)
        response.headers.append("Cache-Control", "no-store")
        response.headers.append("Retry-After", RETRY_AFTER)
        respondText(MaintenancePage.page(name, node), ContentType.Text.Html, HttpStatusCode.ServiceUnavailable)
    }

    private fun take(state: Trust.State, text: String) {
        if (nowMillis() - heardAt >= HEARD_WITHIN.inWholeMilliseconds) {
            logger.info { "the homelab answers through ${status?.via ?: "a node"}" }
        }
        heardAt = nowMillis()
        signIn?.homelabAway?.value = false
        runCatching { requestUpdate(state.images) }
        apply(state)
        if (Files.readTextOrNull(stateFile) == text) return
        Files.writeAtomic(stateFile, text, OWNER_ONLY)
        if (state.network != network) {
            network = state.network
            changes.trySend(Unit)
        }
    }

    // ------------------------------------------------------------------ certificate

    /**
     * Keeps the key and the certificate that Traefik serves while the homelab is away. The node
     * makes the key once and a request for the names of [wanted]. The homelab orders with the
     * request, so the key stays here.
     */
    private fun tls(wanted: Trust.Tls?) {
        if (wanted == null || wanted.names.isEmpty()) {
            request = null
            return
        }
        val key = tlsKey()
        val requestFile = "$dir/tls-request.json"
        val made = Files.readTextOrNull(requestFile)
            ?.let { runCatching { JSON.decodeFromString<Trust.Request>(it) }.getOrNull() }
            ?.takeIf { it.names == wanted.names }
        request = made ?: Trust.Request(wanted.names, Csr.create(key, wanted.names)).also {
            Files.writeAtomic(requestFile, JSON.encodeToString(it), OWNER_ONLY)
        }
        val certificate = wanted.certificate ?: return
        val certFile = "${traefik.certs}/$CERT_FILE"
        if (Files.readTextOrNull(certFile) != certificate) {
            Files.writeAtomic(certFile, certificate, OWNER_ONLY)
            // Traefik watches this file and not the certificate, so the hash of the certificate is in it.
            Files.writeAtomic("${traefik.dynamic}/$TLS_FILE", tlsRoutes(Crypto.fnv64(certificate)))
            logger.info { "took a certificate for ${wanted.names.size} name(s) from the homelab" }
        }
        certificateEnds = X509.validity(certificate)?.notAfter
    }

    /** The key of the certificate. The first call makes it, and Traefik gets it as a PEM file. */
    private fun tlsKey(): SigningKey {
        val file = "$dir/tls.json"
        if (!Files.exists(file)) Files.writeAtomic(file, JSON.encodeToString(Keys.newSigningKey()), OWNER_ONLY)
        val key = JSON.decodeFromString<SigningKey>(Files.readText(file))
        val pem = "${traefik.certs}/$KEY_FILE"
        if (Files.readTextOrNull(pem) != key.privateKey) Files.writeAtomic(pem, key.privateKey, OWNER_ONLY)
        return key
    }

    private fun tlsRoutes(hash: String): String = """
        |# Managed by HomeGAP: the certificate of this trusted node ($hash).
        |tls:
        |  certificates:
        |    - certFile: $TRAEFIK_CERTS/$CERT_FILE
        |      keyFile: $TRAEFIK_CERTS/$KEY_FILE
        |""".trimMargin()

    // ------------------------------------------------------------------ update

    /** The images of this stack, from the environment that the stack file gives the agent. */
    private fun running(): TrustedStack.Images? {
        val homegap = env(TrustedStack.HOMEGAP_IMAGE) ?: return null
        val traefik = env(TrustedStack.TRAEFIK_IMAGE) ?: return null
        return TrustedStack.Images(homegap, traefik, env(TrustedStack.HOMEGAP_REVISION)?.ifEmpty { null })
    }

    /**
     * Asks the machine for the images that the homelab wants, if the stack runs others. The
     * agent cannot change its own stack: it writes the request file, and `update.sh` on the
     * machine does the rest.
     */
    private fun requestUpdate(wanted: TrustedStack.Images?) {
        val current = running()
        if (wanted == null || current == null || wanted == current) return
        val file = "$updateDir/${TrustedStack.REQUEST_FILE}"
        if (Files.readTextOrNull(file) == wanted.env()) return
        Files.writeAtomic(file, wanted.env())
        logger.info { "the homelab asks for another version of the stack: wrote $file" }
    }

    /** Brings the certificate and the sign-in of this node to [state]. */
    private fun apply(state: Trust.State) {
        runCatching { tls(state.tls) }.onFailure { logger.error { "cannot keep the certificate: ${it.message}" } }
        runCatching { signIn?.apply(state.signIn) }.onFailure { logger.error { "cannot keep the sign-in: ${it.message}" } }
        runCatching { signInRoutes(state.signIn?.name) }
        alerts.apply(state.alerts)
        outside = state
    }

    /**
     * Opens each public name through each node, one round in a minute. The round runs beside the
     * agent, so a name that does not answer holds nothing back.
     */
    private fun CoroutineScope.checkOutside() {
        val probes = outside?.probes.orEmpty()
        val due = nowMillis() - checkedAt >= CHECK_EVERY.inWholeMilliseconds
        if (probes.isEmpty() || !due || checking) return
        checking = true
        launch {
            try {
                checks = OutsideChecks.run(probes)
                checkedAt = nowMillis()
            } finally {
                checking = false
            }
        }
    }

    @Volatile private var checking = false
    private val startedAt = nowMillis()

    /**
     * The status page for the nodes, which send its name here while they do not reach the
     * homelab. A node ends TLS for that name, so the request comes over the mesh.
     */
    private fun serveStatus() {
        embeddedServer(
            CIO,
            configure = {
                reuseAddress = true
                connector {
                    host = "0.0.0.0"
                    port = Trust.STATUS_PORT
                }
            },
        ) {
            routing {
                route("{...}") {
                    handle {
                        val page = outside?.statusPage ?: return@handle call.respond(HttpStatusCode.NotFound)
                        // After a start, the agent gives the homelab the same time as after a state.
                        val heard = maxOf(heardAt, startedAt)
                        val away = heard.takeIf { nowMillis() - it >= HEARD_WITHIN.inWholeMilliseconds }
                        val view = TrustedStatusPage.View(page, network?.node.orEmpty(), away, heardAt, links)
                        call.response.headers.append("Cache-Control", "no-store")
                        val status = if (away == null) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
                        call.respondText(TrustedStatusPage.render(view), ContentType.Text.Html, status)
                    }
                }
            }
        }.start(wait = false)
    }

    /** Sends the name of the sign-in to the sign-in of this node. Each other name gets the page. */
    private fun signInRoutes(name: String?) {
        val file = "${traefik.dynamic}/$SIGN_IN_FILE"
        if (name == null || !NAME.matches(name)) {
            Files.delete(file)
            return
        }
        val routes = """
            |# Managed by HomeGAP: the sign-in of this trusted node while the homelab is away.
            |http:
            |  routers:
            |    homegap-sign-in:
            |      entryPoints: [websecure]
            |      rule: "Host(`$name`)"
            |      priority: $SIGN_IN_PRIORITY
            |      service: homegap-sign-in
            |      tls: {}
            |  services:
            |    homegap-sign-in:
            |      loadBalancer:
            |        servers:
            |          - url: "http://127.0.0.1:${TrustedSignIn.PORT}"
            |""".trimMargin()
        if (Files.readTextOrNull(file) != routes) Files.writeAtomic(file, routes)
    }

    /** Tells `update.sh` which image runs: it waits for this line after an update. */
    private fun reportRunning() {
        val image = env(TrustedStack.HOMEGAP_IMAGE) ?: return
        val line = "$image ${env(TrustedStack.HOMEGAP_REVISION).orEmpty()}\n"
        runCatching { Files.writeAtomic("$updateDir/${TrustedStack.RUNNING_FILE}", line) }
    }

    private companion object {
        val INTERVAL = 15.seconds
        val JOIN_RETRY = 10.seconds

        /** The homelab holds a request for less than this. */
        const val JOIN_TIMEOUT_MS = 60_000L
        const val MILLIS = 1000L

        /** How long the node keeps a carrier that has a link while the homelab sends nothing. */
        val CARRIER_PATIENCE = 45.seconds

        /** One round of the checks from outside in this time. */
        val CHECK_EVERY = 60.seconds

        /** The homelab sends its state each 15 seconds. Without one for this long, the tunnel does not work. */
        val HEARD_WITHIN = 40.seconds
        val OWNER_ONLY = "600".toInt(8)
        val JSON = Signed.JSON
        const val PAGE_FILE = "homegap-page.yml"
        const val SIGN_IN_FILE = "homegap-sign-in.yml"

        /** Above the route of the page, which takes each name. */
        const val SIGN_IN_PRIORITY = 1000
        val NAME = Regex("^[a-z0-9]([a-z0-9.-]*[a-z0-9])?$")
        const val RETRY_AFTER = "30"
        const val MAX_NAME = 253

        /** The port of the loopback address where the agent serves the page. */
        const val PAGE_PORT = 8094

        /** Each request that the Traefik of the stack ends TLS for goes to the page of the agent. */
        val PAGE_ROUTES = """
            |# Managed by HomeGAP: the page of this trusted node while the homelab is away.
            |http:
            |  routers:
            |    homegap-away:
            |      entryPoints: [websecure]
            |      rule: "PathPrefix(`/`)"
            |      service: homegap-away
            |      tls: {}
            |  services:
            |    homegap-away:
            |      loadBalancer:
            |        servers:
            |          - url: "http://127.0.0.1:$PAGE_PORT"
            |""".trimMargin()
        const val CERT_FILE = "trusted.crt"
        const val KEY_FILE = "trusted.key"
        const val TLS_FILE = "homegap-tls.yml"

        /** The folder of the certificate as the Traefik of the stack sees it. */
        const val TRAEFIK_CERTS = "/etc/traefik/certs"
    }
}
