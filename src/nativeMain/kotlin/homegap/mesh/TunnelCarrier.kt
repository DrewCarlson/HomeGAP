package homegap.mesh

import homegap.platform.nowMillis
import homegap.provision.Mesh
import kotlin.time.Duration

/**
 * Selects the node that carries the tunnel from a trusted node to the homelab. The trusted node
 * sees only its own links to the nodes.
 *
 * It keeps its node while the tunnel works. If the node has no link, it takes the next node at
 * once. If the node has a link and the tunnel does not work for [patience], the homelab does not
 * reach that node, so the trusted node takes the next one.
 */
internal class TunnelCarrier(private val patience: Duration, private val now: () -> Long = ::nowMillis) {
    private var current: String? = null
    private var since = 0L

    /**
     * The node to use. [alive] are the nodes with a link, in a fixed order. [linked] is true if
     * the tunnel works now.
     */
    fun choose(alive: List<String>, linked: Boolean): String? {
        val held = current
        val next = when {
            alive.isEmpty() -> null
            held == null || held !in alive -> alive.first()
            linked || alive.size == 1 || now() - since < patience.inWholeMilliseconds -> held
            else -> alive[(alive.indexOf(held) + 1) % alive.size]
        }
        if (next != held) {
            current = next
            since = now()
        }
        return next
    }

    companion object {
        /** A link is alive if its last handshake is younger than this. WireGuard makes a new one each two minutes. */
        const val ALIVE_SECONDS = 180L

        /** The ids of [peers] (id by public key in [ids]) with a handshake that is young enough, in the order of the ids. */
        fun alive(peers: List<Mesh.PeerStatus>, ids: Map<String, String>, nowSeconds: Long): List<String> =
            peers.filter { nowSeconds - it.latestHandshake < ALIVE_SECONDS }
                .mapNotNull { ids[it.publicKey] }
                .sorted()
    }
}
