package homegap.trust

import homegap.config.AppConfig
import homegap.discovery.TlsMode
import homegap.model.DesiredState

/**
 * Who signs devices in while the homelab is away, and who ends TLS for the name of the sign-in
 * (`sign_in.stand_in`).
 *
 * - With [EDGES], each node ends TLS for the name and signs devices in for its own exit during
 *   an outage. A node then sees the session tokens and the WireGuard key of a device.
 * - With [TRUSTED], the nodes pass the name through. The Traefik of the homelab ends TLS, and
 *   the trusted node does during an outage. No node reads the sign-in. Where the nodes cannot
 *   pass the name through, a node still ends TLS, and it sends the requests of an outage to the
 *   trusted node.
 * - With [NONE], nobody signs a device in during an outage. A connected device keeps what it has.
 */
object StandIn {
    const val AUTO = "auto"
    const val TRUSTED = "trusted"
    const val EDGES = "edges"
    const val NONE = "none"
    val VALUES = setOf(AUTO, TRUSTED, EDGES, NONE)

    /**
     * What is in effect. [authority] is [TRUSTED], [EDGES] or [NONE]. With [passthrough], the
     * nodes pass the name of the sign-in through. [note] says why the setting cannot have its
     * full effect, or null.
     */
    data class Mode(val authority: String, val passthrough: Boolean, val note: String? = null)

    /** What the homelab knows when it decides. */
    class Facts(
        /** A trusted node of the config joined. */
        val joined: Boolean,
        /** A trusted node serves a certificate, so it can end TLS. */
        val ready: Boolean,
        /** The Traefik of the homelab reads its routes from the orchestrator. */
        val provider: Boolean,
    )

    /**
     * The mode for [cfg] and [plan]. The nodes can pass the name of the sign-in through only if
     * a wildcard front door in passthrough mode covers it and the Traefik of the homelab gets the
     * route of the sign-in from the orchestrator.
     */
    fun resolve(cfg: AppConfig, plan: DesiredState?, facts: Facts): Mode {
        val wanted = cfg.signIn.standIn
        if (cfg.signInHost == null || wanted == EDGES) return Mode(EDGES, passthrough = false)
        val obstacle = obstacle(cfg, plan, facts)
        return when (wanted) {
            TRUSTED -> when {
                // The node ends TLS as before, and only the part for an outage goes to the trusted node.
                obstacle != null && facts.joined -> Mode(TRUSTED, passthrough = false, note = "a node still ends TLS for the sign-in: $obstacle")
                obstacle != null -> Mode(EDGES, passthrough = false, note = "sign_in.stand_in is trusted, but no trusted node joined")
                !facts.ready -> Mode(NONE, passthrough = true, note = "no trusted node serves a certificate yet")
                else -> Mode(TRUSTED, passthrough = true)
            }
            NONE -> Mode(NONE, passthrough = obstacle == null)
            // A trusted node that is not ready yet changes nothing: the nodes stand in, as before.
            else -> if (obstacle == null && facts.ready) Mode(TRUSTED, passthrough = true) else Mode(EDGES, passthrough = false)
        }
    }

    /** Why the nodes cannot pass the name of the sign-in through, or null if they can. */
    private fun obstacle(cfg: AppConfig, plan: DesiredState?, facts: Facts): String? {
        val host = cfg.signInHost ?: return "the sign-in has no public name"
        val door = plan?.frontDoor
        val covered = door != null && door.wildcard && door.tls == TlsMode.PASSTHROUGH &&
            host.endsWith(".${door.hostname}") && '.' !in host.removeSuffix(".${door.hostname}")
        return when {
            !covered -> "no wildcard front door in passthrough mode covers $host"
            !facts.provider -> "the Traefik of the homelab does not read its routes from the orchestrator"
            else -> null
        }
    }
}
