package homegap.trust

import homegap.identity.Keys
import homegap.identity.Signed
import homegap.platform.Files
import homegap.provision.Trust
import kotlinx.serialization.Serializable

/**
 * An invite for the trusted node [node]. The token of the invite is a part of the address of the
 * join. The homelab keeps only its hash ([tokenHash]). [base] is the address of the join with no
 * slash at the end, and the files of the node are below `<base>/<token>/`.
 */
@Serializable
data class Invite(
    val node: String,
    val tokenHash: String,
    /** The time that the invite ends (epoch ms). */
    val expiresAt: Long,
    val base: String,
    val images: TrustedStack.Images,
)

/** A machine that asked to join with an invite: the keys that it made, the time and its address. */
@Serializable
data class JoinRequest(val node: String, val keys: Trust.Keys, val tokenHash: String, val at: Long, val from: String)

/**
 * The answer of the homelab to the machine with [keys]. With [accepted], [network] is where the
 * node is on the networks, with the signature of the homelab ([Signed.render]).
 */
@Serializable
data class JoinAnswer(val keys: Trust.Keys, val accepted: Boolean, val network: String? = null)

/** The invites that are open and the answers, by the id of the node. The orchestrator writes it. */
@Serializable
data class JoinBook(val invites: List<Invite> = emptyList(), val answers: Map<String, JoinAnswer> = emptyMap()) {
    fun invite(token: String): Invite? = Keys.fingerprint(token).let { hash -> invites.firstOrNull { it.tokenHash == hash } }

    fun answer(keys: Trust.Keys): JoinAnswer? = answers.values.firstOrNull { it.keys == keys }
}

/** What the machine gets for its request: `pending`, `accepted` with [network], or `declined`. */
@Serializable
data class JoinReply(val status: String, val network: String? = null) {
    companion object {
        const val PENDING = "pending"
        const val ACCEPTED = "accepted"
        const val DECLINED = "declined"
    }
}

/**
 * The files of the join. The orchestrator writes the book to the folder of the identity, which
 * the sign-in reads. The sign-in writes the requests to its own folder, which the orchestrator
 * reads. Neither file holds a secret.
 */
object Joins {
    const val BOOK_FILE = "joins.json"
    const val REQUESTS_FILE = "join-requests.json"

    fun book(identityDir: String): JoinBook {
        val text = Files.readTextOrNull("$identityDir/$BOOK_FILE") ?: return JoinBook()
        return runCatching { Signed.JSON.decodeFromString<JoinBook>(text) }.getOrDefault(JoinBook())
    }

    fun writeBook(identityDir: String, book: JoinBook) {
        val text = Signed.JSON.encodeToString(book) + "\n"
        if (Files.readTextOrNull("$identityDir/$BOOK_FILE") != text) Files.writeAtomic("$identityDir/$BOOK_FILE", text)
    }

    /** The requests by the id of the node. */
    fun requests(signInDir: String): Map<String, JoinRequest> {
        val text = Files.readTextOrNull("$signInDir/$REQUESTS_FILE") ?: return emptyMap()
        return runCatching { Signed.JSON.decodeFromString<Map<String, JoinRequest>>(text) }.getOrDefault(emptyMap())
    }

    fun writeRequests(signInDir: String, requests: Map<String, JoinRequest>) {
        Files.writeAtomic("$signInDir/$REQUESTS_FILE", Signed.JSON.encodeToString(requests) + "\n")
    }
}
