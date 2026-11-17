package homegap.signin

import homegap.identity.IdentityStore
import homegap.identity.Keys
import homegap.identity.Signed
import homegap.platform.Files
import homegap.platform.nowMillis
import homegap.provision.Trust
import homegap.trust.Invite
import homegap.trust.JoinBook
import homegap.trust.JoinReply
import homegap.trust.JoinRequest
import homegap.trust.Joins
import homegap.trust.TrustedStack
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The join of a trusted node, below `/join/<token>/`. The token of an invite is a part of the
 * path. It permits the download of the files of the node, and it is the secret of the join.
 *
 * - A path with a token that is wrong, used or too old answers 404, for each file.
 * - Before the join, a machine can download the files more than once.
 * - The first join request ends the token: from then on, each file answers 404, and only the
 *   machine with the same keys can ask again.
 *
 * The orchestrator decides. This server writes each request to [dir] and reads the answers
 * from [identityDir].
 */
internal class JoinRoutes(
    private val dir: String,
    private val identityDir: String,
    private val hold: Duration = HOLD,
    private val now: () -> Long = ::nowMillis,
) {
    private val book = MutableStateFlow(JoinBook())
    private val lock = SynchronizedObject()

    /** Reads the invites and the answers of the orchestrator again, and forgets each request that has neither. */
    fun reload() {
        val next = Joins.book(identityDir)
        book.value = next
        synchronized(lock) {
            val requests = Joins.requests(dir)
            val kept = requests.filterValues { request ->
                next.invites.any { it.tokenHash == request.tokenHash } || next.answers[request.node]?.keys == request.keys
            }
            if (kept.size != requests.size) Joins.writeRequests(dir, kept)
        }
    }

    fun init(parent: Route) {
        parent.get("/join/{token}/{file}") { call.download() }
        parent.post("/join/{token}/join") { call.join() }
    }

    /** The invite of [token] while a machine can still download with it. */
    private fun openInvite(token: String): Invite? {
        val invite = book.value.invite(token)?.takeIf { now() < it.expiresAt } ?: return null
        return invite.takeIf { Joins.requests(dir).values.none { request -> request.tokenHash == it.tokenHash } }
    }

    private suspend fun ApplicationCall.download() {
        val token = parameters["token"].orEmpty()
        val authority = Files.readTextOrNull("$identityDir/${IdentityStore.PUBLIC_KEY_FILE}")?.trim()
        val text = openInvite(token)?.let { invite ->
            authority?.let { TrustedStack.file(parameters["file"].orEmpty(), invite, token, it) }
        }
        if (text == null) return respond(HttpStatusCode.NotFound)
        response.headers.append("Cache-Control", "no-store")
        respondText(text, ContentType.Text.Plain)
    }

    private suspend fun ApplicationCall.join() {
        val hash = Keys.fingerprint(parameters["token"].orEmpty())
        val body = receiveText().take(MAX_BODY)
        val keys = runCatching { Signed.JSON.decodeFromString<Trust.Keys>(body) }.getOrNull()
        if (keys == null || !wellFormed(keys)) return respond(HttpStatusCode.BadRequest)
        val request = synchronized(lock) { admit(hash, keys, address()) } ?: return respond(HttpStatusCode.NotFound)
        // The answer of the owner can take hours. The machine asks again after each wait.
        val answered = withTimeoutOrNull(hold) { book.first { it.answers[request.node]?.keys == keys } }
        val answer = answered?.answers?.get(request.node)
        val reply = when {
            answer == null -> JoinReply(JoinReply.PENDING)
            answer.accepted -> JoinReply(JoinReply.ACCEPTED, answer.network)
            else -> JoinReply(JoinReply.DECLINED)
        }
        response.headers.append("Cache-Control", "no-store")
        respondText(Signed.JSON.encodeToString(reply), ContentType.Application.Json)
    }

    /**
     * The request of the machine with [keys] for the token with [hash], or null if the token
     * gives no join: it is unknown or too old, or another machine used it first.
     */
    private fun admit(hash: String, keys: Trust.Keys, from: String): JoinRequest? {
        val requests = Joins.requests(dir)
        val existing = requests.values.firstOrNull { it.tokenHash == hash }
        if (existing != null) return existing.takeIf { it.keys == keys }
        val invite = book.value.invites.firstOrNull { it.tokenHash == hash && now() < it.expiresAt } ?: return null
        val request = JoinRequest(invite.node, keys, hash, now(), from)
        Joins.writeRequests(dir, requests + (invite.node to request))
        return request
    }

    private fun wellFormed(keys: Trust.Keys): Boolean =
        WIREGUARD_KEY.matches(keys.mesh) && WIREGUARD_KEY.matches(keys.trust) &&
            Keys.decode(keys.signing)?.size == SIGNING_KEY_BYTES

    /** The address of the machine. The proxy in front adds it to the header as the last entry. */
    private fun ApplicationCall.address(): String =
        request.headers["X-Forwarded-For"]?.substringAfterLast(',')?.trim()?.takeIf { it.isNotEmpty() }
            ?: request.origin.remoteHost

    companion object {
        /** A machine waits this long for the answer of the owner, then asks again. */
        val HOLD = 25.seconds
        private const val MAX_BODY = 2048
        private val WIREGUARD_KEY = Regex("^[A-Za-z0-9+/]{43}=$")

        /** A point of the curve P-256 that is not compressed. */
        private const val SIGNING_KEY_BYTES = 65
    }
}
