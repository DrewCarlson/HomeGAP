package homegap.acme

import homegap.clients.BunnyClient
import homegap.clients.BunnyZones
import homegap.config.AppConfig
import homegap.platform.Crypto
import homegap.platform.Files
import homegap.platform.Subprocess
import homegap.platform.nowMillis
import homegap.platform.runCatchingCancellable
import homegap.provision.Trust
import homegap.reconcile.ReconcileContext
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.minutes

/**
 * The certificate of a trusted node, for the names that the nodes pass through. The trusted node
 * makes the key and a request, and the homelab orders with that request and the DNS challenge.
 * The key is never on the homelab.
 *
 * The homelab orders again when the names change, when the trusted node has a new key, when the
 * ACME directory changes, and when one third of the lifetime remains. It uses the ACME account
 * of [nodes], so the two never order at the same time.
 */
class TrustedCertificate(private val dir: String, private val nodes: NodeCertificate) {
    /** The certificate of one trusted node, or the last order that failed. Times are epoch seconds, [failedAt] is epoch ms. */
    @Serializable
    data class Record(
        val names: List<String> = emptyList(),
        val directory: String = "",
        val certName: String? = null,
        val notBefore: Long = 0,
        val notAfter: Long = 0,
        /** The hash of the request that the certificate answers. */
        val request: String? = null,
        val failedAt: Long? = null,
        val failedRequest: String? = null,
        val error: String? = null,
    )

    /** What one order needs. */
    private class Order(
        val ctx: ReconcileContext,
        val id: String,
        val request: Trust.Request,
        val bunny: BunnyClient?,
        val reason: String,
    )

    private val domain = "certificates"

    /** The trusted node whose order runs outside the pass, or null. */
    @Volatile
    private var ordering: String? = null

    fun record(id: String): Record? =
        Files.readTextOrNull(recordFile(id))?.let { runCatching { Json.decodeFromString<Record>(it) }.getOrNull() }

    fun running(id: String): Boolean = ordering == id

    private fun recordFile(id: String) = "$dir/trusted-$id.json"

    private fun certFile(id: String) = "$dir/trusted-$id.crt"

    /** The certificate of [id] in PEM if it answers [request], or null. */
    fun certificate(id: String, request: Trust.Request?): String? {
        val record = record(id) ?: return null
        if (request == null || record.request != hashOf(request) || record.names != request.names) return null
        return Files.readTextOrNull(certFile(id))
    }

    /** Why a new order for [request] is due, or null. */
    fun due(record: Record?, request: Trust.Request, directory: String, nowSeconds: Long): String? = when {
        record?.certName == null -> "there is no certificate"
        record.names != request.names -> "the names changed"
        record.request != hashOf(request) -> "the trusted node has a new key"
        record.directory != directory -> "the ACME directory changed"
        nowSeconds >= record.notAfter - (record.notAfter - record.notBefore) / RENEW_FRACTION -> "it expires soon"
        else -> null
    }

    /**
     * Returns the certificate of the trusted node [id] for the names of [wanted], and starts an
     * order if one is due. Before the node made its request, there is nothing to order. An
     * order runs in [background], outside the pass.
     */
    suspend fun ensure(
        ctx: ReconcileContext,
        id: String,
        wanted: Wanted,
        background: ((suspend () -> Unit) -> Unit)?,
    ): String? {
        val request = wanted.request?.takeIf { it.names == wanted.names } ?: return null
        val current = certificate(id, request)
        val record = record(id)
        val reason = due(record, request, ctx.config.acme.directoryUrl(), nowMillis() / MILLIS) ?: return current
        if (ctx.dryRun || ctx.pauses().global || ordering != null || nodes.running) return current
        val failedNow = record?.failedRequest == hashOf(request) && nowMillis() < (record.failedAt ?: 0) + RETRY_MS
        if (failedNow) return current
        val order = Order(ctx, id, request, wanted.bunny, reason)
        ordering = id
        ctx.log.info(domain, "ordering the certificate of the trusted node for ${request.names.size} names ($reason)", id)
        val run: suspend () -> Unit = { runOrder(order) }
        if (background == null) run() else background(run)
        return certificate(id, request)
    }

    /** The names that the trusted node [request]s a certificate for, and the DNS client for the challenge. */
    class Wanted(val names: List<String>, val request: Trust.Request?, val bunny: BunnyClient?)

    private suspend fun runOrder(order: Order) {
        try {
            issue(order)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val cause = OrderCause.of(e.message.orEmpty())
            val failed = (record(order.id) ?: Record()).copy(
                failedAt = nowMillis(),
                failedRequest = hashOf(order.request),
                error = cause.text,
            )
            write(order.id, failed)
            order.ctx.log.error(
                domain,
                "The certificate order of the trusted node failed: ${cause.text}. " +
                    "The next try is in ${RETRY_MS / MINUTE_MS} minutes.",
                order.id,
                fields = mapOf("cause" to cause.code, "detail" to OrderCause.redact(e.message.orEmpty()).take(DETAIL_LENGTH)),
            )
        } finally {
            ordering = null
            nodes.onChange()
        }
    }

    private suspend fun issue(order: Order) {
        val config = order.ctx.config
        val names = order.request.names
        val bunny = order.bunny ?: error("the Bunny API key ${config.bunny.apiKey.describe()} is not set")
        check(names.size <= CertNames.MAX) { "${names.size} names do not fit on one certificate" }
        val zoneIds = BunnyZones(order.ctx.state, config.bunny.zone)
        val dns = DnsChallenge(
            bunny = bunny,
            zones = names.map { config.zoneOf(it) }.distinct().associateWith { zoneIds.id(bunny, it) },
            names = names,
        )
        dns.sweep()
        Files.mkdirs(dir)
        Files.chmodPath(dir, OWNER_DIR)
        val directory = config.acme.directoryUrl()
        val certName = "homegap-trusted-${order.id}-${nowMillis() / MILLIS}"
        val requestFile = "$dir/trusted-${order.id}.csr"
        Files.writeAtomic(requestFile, order.request.pem, OWNER_ONLY)
        val server = ChallengeServer(dns)
        val result = server.use { endpoint ->
            val argv = buildList {
                addAll(nodes.lego(config, directory, "run"))
                addAll(listOf("--accept-tos", "--dns", "httpreq", "--dns.propagation.disable-rns"))
                addAll(listOf("--cert.name", certName, "--csr", requestFile))
            }
            Subprocess.run(
                argv,
                timeout = ORDER_TIMEOUT,
                env = mapOf(
                    "HTTPREQ_ENDPOINT" to endpoint,
                    "HTTPREQ_USERNAME" to server.user,
                    "HTTPREQ_PASSWORD" to server.password,
                    "HTTPREQ_PROPAGATION_TIMEOUT" to "300",
                    "LEGO_LOG_FORMAT" to "text",
                ),
            )
        }
        check(result.ok) { "lego exit ${result.exitCode}: ${nodes.failure(result.stderr.ifBlank { result.stdout })}" }
        val cert = Files.readText("${nodes.store}/certificates/$certName.crt")
        val validity = X509.validity(cert) ?: error("cannot read the new certificate")
        val old = record(order.id)
        Files.writeAtomic(certFile(order.id), cert, OWNER_ONLY)
        write(order.id, Record(names, directory, certName, validity.notBefore, validity.notAfter, hashOf(order.request)))
        val days = (validity.notAfter - nowMillis() / MILLIS) / SECONDS_IN_DAY
        val text = "ordered the certificate of the trusted node for ${names.size} names (${order.reason}); valid for $days days"
        order.ctx.log.change(domain, text, order.id)
        // A name that left the list: the trusted node still holds the key of the old certificate.
        if (old?.certName != null && old.directory == directory) {
            retire(config, old, revoke = old.names.any { it !in names })
        }
    }

    /**
     * Revokes the certificate of [id] and forgets it. The owner removed the trusted node, and the
     * machine can still hold the key. Returns false if the ACME server did not revoke it.
     */
    suspend fun remove(config: AppConfig, id: String): Boolean {
        val record = record(id)
        val revoked = record?.certName == null || retire(config, record, revoke = true)
        listOf(recordFile(id), certFile(id), "$dir/trusted-$id.csr").forEach(Files::delete)
        return revoked
    }

    private suspend fun retire(config: AppConfig, old: Record, revoke: Boolean): Boolean {
        val name = old.certName ?: return true
        val revoked = !revoke || runCatchingCancellable {
            Subprocess.run(
                nodes.lego(config, old.directory, "certificates", "revoke") +
                    listOf("--cert.name", name, "--keep", "--reason", SUPERSEDED),
                timeout = REVOKE_TIMEOUT,
                env = mapOf("LEGO_LOG_FORMAT" to "text"),
            ).ok
        }.getOrDefault(false)
        for (extension in listOf("crt", "issuer.crt", "key", "json")) {
            Files.delete("${nodes.store}/certificates/$name.$extension")
        }
        return revoked
    }

    private fun write(id: String, record: Record) {
        Files.mkdirs(dir)
        Files.writeAtomic(recordFile(id), Json.encodeToString(record), OWNER_ONLY)
    }

    companion object {
        fun hashOf(request: Trust.Request): String = Crypto.fnv64(request.pem)

        const val RETRY_MS = 60 * 60_000L
        private const val MINUTE_MS = 60_000L
        private const val MILLIS = 1000L
        private const val SECONDS_IN_DAY = 86400
        private const val RENEW_FRACTION = 3
        private const val DETAIL_LENGTH = 800

        /** RFC 5280 reason code. */
        private const val SUPERSEDED = "4"
        private val ORDER_TIMEOUT = 20.minutes
        private val REVOKE_TIMEOUT = 2.minutes
        private val OWNER_ONLY = "600".toInt(8)
        private val OWNER_DIR = "700".toInt(8)
    }
}
