package homegap.provision

import homegap.alerts.AlertChannel
import homegap.config.MeshConfig
import homegap.trust.TrustedStack
import kotlinx.serialization.Serializable

/**
 * The trusted nodes on the networks of HomeGAP.
 *
 * - A trusted node is a member of the mesh with no endpoint: it connects out to each node, as
 *   the homelab does. Its mesh address is host `2 + slot` of the mesh subnet.
 * - The homelab and a trusted node cannot reach each other directly. A second WireGuard tunnel
 *   between the two ([INTERFACE]) goes through a node: the trusted node sends the packets of
 *   the tunnel to the mesh address of a node, and that node sends them on to the homelab. The
 *   node cannot read them. The trusted node selects the node, and the homelab answers through
 *   the node that the last packet came through.
 * - Each trusted node makes its own keys. The private keys stay on it.
 */
object Trust {
    const val INTERFACE = "hg-trust"

    /** The number of trusted nodes that this version takes. The formats hold a list. */
    const val MAX_NODES = 1

    /** The TCP port of the tunnel address of a trusted node where its agent takes its state. */
    const val AGENT_PORT = 8093
    const val STATE_PATH = "/state"

    /** The TCP port of the mesh address of a trusted node where its agent serves the status page to the nodes. */
    const val STATUS_PORT = 8096

    /** The TCP port of a trusted node where its agent signs devices in while the homelab is away. */
    const val SIGN_IN_PORT = 8095

    /** The tunnel is inside the mesh, so its packets are smaller. */
    const val MTU = 1340

    /** The file that the mesh agent of the homelab writes: what each trusted node answered. */
    const val STATUS_FILE = "trusted.json"

    private const val HOMELAB_HOST = 1
    private const val NODE_HOST_BASE = 2
    private const val KEEPALIVE_SECONDS = 25

    /** The address of the homelab in the tunnel. */
    fun homelabAddress(mesh: MeshConfig): String = Mesh.parseSubnet(mesh.trustSubnet).host(HOMELAB_HOST)

    /** The address of the trusted node with [slot] in the tunnel. */
    fun nodeAddress(mesh: MeshConfig, slot: Int): String = Mesh.parseSubnet(mesh.trustSubnet).host(NODE_HOST_BASE + slot)

    /** The mesh address of the trusted node with [slot]. The nodes start at host 10. */
    fun meshAddress(mesh: MeshConfig, slot: Int): String = Mesh.parseSubnet(mesh.subnet).host(NODE_HOST_BASE + slot)

    /** The public halves of the keys that a trusted node made: two for WireGuard and one for signatures. */
    @Serializable
    data class Keys(val mesh: String, val trust: String, val signing: String)

    /**
     * Where the trusted node [node] is on the mesh and in the tunnel. The homelab signs it for
     * the join, and sends it again in each state.
     */
    @Serializable
    data class Network(
        val node: String,
        val meshSubnet: String,
        val meshPort: Int,
        val meshAddress: String,
        /** The nodes, each with its endpoint. */
        val edges: List<Mesh.Peer>,
        val trustSubnet: String,
        val trustPort: Int,
        val trustAddress: String,
        /** The address and the WireGuard key of the homelab in the tunnel. */
        val homelabTrust: String,
        val homelabKey: String,
    )

    /** What the homelab sends a trusted node through the tunnel, in full each time. */
    @Serializable
    data class State(
        val network: Network,
        /** The version of HomeGAP on the homelab. */
        val version: String = "",
        /** The images that the stack of the node must run. With null, the homelab asks for no change. */
        val images: TrustedStack.Images? = null,
        /** The names that the node ends TLS for while the homelab is away, and its certificate. */
        val tls: Tls? = null,
        /** With this, the node signs devices in while the homelab is away. */
        val signIn: SignIn? = null,
        /** With this, the node tells the owner when the homelab is away. */
        val alerts: Alerts? = null,
        /** With this, the node shows the status page while the homelab is away. */
        val statusPage: StatusPage? = null,
        /** The public names that the node opens through each node, as a visitor does. */
        val probes: List<Probe> = emptyList(),
    )

    /** The heading of the status page and the name of the homelab on it. */
    @Serializable
    data class StatusPage(val title: String, val name: String)

    /** A public name to open through the node [node], at the public [address] of that node. */
    @Serializable
    data class Probe(val name: String, val node: String, val address: String)

    /** What a trusted node saw when it opened [name] through [node] from outside. */
    @Serializable
    data class Check(
        val name: String,
        val node: String,
        val ok: Boolean,
        /** The status of the answer, or 0 with no answer. */
        val status: Int = 0,
        val millis: Long = 0,
        val error: String? = null,
    )

    /**
     * What a trusted node needs to send an alert: the [channels] with their secrets, the hold
     * and the repeat time of the homelab, the end of its mute (epoch ms), and the [name] of the
     * homelab in the text of a message.
     */
    @Serializable
    data class Alerts(
        val channels: List<AlertChannel>,
        val holdMs: Long,
        val repeatMs: Long? = null,
        val muteUntil: Long? = null,
        val name: String = "",
    )

    /**
     * What a trusted node needs to sign devices in while the homelab is away. [name] is the name
     * of the sign-in. [directory] and [devices] are the texts of the files of the homelab: the
     * directory has the signature of [authorityKey]. [exits] are the exits of the nodes, which
     * are all that the node can give a device.
     */
    @Serializable
    data class SignIn(
        val node: String,
        val name: String,
        val clientSubnet: String,
        val utilitySubnet: String,
        val authorityKey: String,
        val directory: String = "",
        val devices: String = "",
        val exits: List<Exit> = emptyList(),
    )

    /**
     * The exit of the node [node]: its public [host] and UDP [port], its [address] in the VPN,
     * its WireGuard key, and where its agent takes devices on the mesh ([listen], `address:port`).
     */
    @Serializable
    data class Exit(
        val node: String,
        val host: String,
        val port: Int,
        val address: String,
        val publicKey: String,
        val listen: String,
    )

    /**
     * The [names] that a trusted node needs a certificate for, and the [certificate] that the
     * homelab ordered for them (PEM, with the chain), or null before the first order.
     */
    @Serializable
    data class Tls(val names: List<String>, val certificate: String? = null)

    /** The request of a trusted node for a certificate with [names] (PEM). The node made it with its own key. */
    @Serializable
    data class Request(val names: List<String>, val pem: String)

    /** The link of a trusted node to one node: the time of the last WireGuard handshake (epoch s, 0 = never). */
    @Serializable
    data class Link(val id: String, val handshakeAt: Long)

    /** What a trusted node answers after it took a state. */
    @Serializable
    data class Status(
        val node: String,
        val version: String,
        val keys: Keys,
        /** The node that carries the tunnel to the homelab now. */
        val via: String? = null,
        val links: List<Link> = emptyList(),
        /** The images that the stack runs, and true if the machine brings the stack up to date by itself. */
        val images: TrustedStack.Images? = null,
        val updateService: Boolean = false,
        /** The request for the certificate that the homelab asked for. */
        val request: Request? = null,
        /** The end of the certificate that the node serves (epoch s), or null with none. */
        val certificateEnds: Long? = null,
        /** True if the node can sign devices in while the homelab is away. */
        val signIn: Boolean = false,
        /** The last round of the checks from outside, and its time (epoch ms). */
        val checks: List<Check> = emptyList(),
        val checkedAt: Long = 0,
    )

    /** A trusted node as the mesh agent of the homelab needs it. [state] is the text to send it. */
    @Serializable
    data class HomePeer(val id: String, val publicKey: String, val address: String, val state: String)

    /** The end of the tunnel on the homelab. */
    @Serializable
    data class HomeSpec(val subnet: String, val port: Int, val address: String, val peers: List<HomePeer>)

    /** The last answer of a trusted node, as the mesh agent of the homelab saw it. Times are epoch ms. */
    @Serializable
    data class Reached(
        val status: Status? = null,
        /** The time of the last answer. */
        val at: Long = 0,
        val error: String? = null,
    )

    /**
     * What the mesh needs for the trusted nodes: each one as a peer of the nodes ([peers]), what
     * each node carries for them ([relays]), and the end of the tunnel on the homelab ([home]).
     */
    data class Plan(
        val peers: List<Mesh.Peer> = emptyList(),
        val relays: List<Mesh.Relay> = emptyList(),
        val home: HomeSpec? = null,
    )

    /**
     * One end of the tunnel as the other end sees it. [endpoint] is the mesh address of the node
     * that carries the tunnel. It is null on the homelab, which answers where a packet came from.
     */
    class Peer(val publicKey: String, val address: String, val endpoint: String? = null)

    /** The config of the tunnel interface in `wg` format, for `wg syncconf`. */
    fun config(privateKey: String, port: Int, peers: List<Peer>): String = buildString {
        appendLine("[Interface]")
        appendLine("PrivateKey = $privateKey")
        appendLine("ListenPort = $port")
        for (peer in peers.sortedBy { it.address }) {
            appendLine()
            appendLine("[Peer]")
            appendLine("PublicKey = ${peer.publicKey}")
            appendLine("AllowedIPs = ${peer.address}/32")
            peer.endpoint?.let {
                appendLine("Endpoint = $it:$port")
                appendLine("PersistentKeepalive = $KEEPALIVE_SECONDS")
            }
        }
    }

    /** The mesh config of a trusted node in `wg` format. Each node is a peer with its endpoint. */
    fun meshConfig(network: Network, privateKey: String): String =
        Mesh.homelabConfig(MeshConfig(network.meshSubnet, network.meshPort), privateKey, network.edges)

    /** The tunnel config of a trusted node. The node [via] carries the tunnel. With null, the tunnel waits. */
    fun nodeConfig(network: Network, privateKey: String, via: String?): String {
        val carrier = network.edges.firstOrNull { it.id == via }?.address
        return config(privateKey, network.trustPort, listOf(Peer(network.homelabKey, network.homelabTrust, carrier)))
    }

    /** The built-in chains of a trusted node that jump to the chains of [firewall]: table, chain, target. */
    val FIREWALL_JUMPS = listOf(
        Triple("filter", "INPUT", "HG-IN"),
        Triple("filter", "FORWARD", "HG-FWD"),
    )

    /**
     * The firewall of the network namespace of a trusted node, as input for
     * `iptables-restore --noflush`. Nothing comes in from the network of the machine. From the
     * mesh come answers, and the streams that a node sends to the Traefik of the stack while the
     * homelab is away. From the tunnel comes only the state of the homelab. The namespace
     * forwards nothing.
     */
    fun firewall(network: Network): String = buildString {
        appendLine("*filter")
        appendLine(":HG-IN - [0:0]")
        appendLine(":HG-FWD - [0:0]")
        appendLine("-A HG-IN -i lo -j ACCEPT")
        appendLine("-A HG-IN -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT")
        appendLine("-A HG-IN -i ${Mesh.INTERFACE} -p icmp -j ACCEPT")
        appendLine("-A HG-IN -i $INTERFACE -p icmp -j ACCEPT")
        appendLine("-A HG-IN -i $INTERFACE -s ${network.homelabTrust} -p tcp --dport $AGENT_PORT -j ACCEPT")
        // A node sends the names that it passes through here while it does not reach the homelab,
        // and the requests that it ends TLS for itself: the status page and the sign-in.
        for (edge in network.edges.sortedBy { it.address }) {
            for (port in listOf(MaintenancePage.STAND_IN_PORT, STATUS_PORT, SIGN_IN_PORT)) {
                appendLine("-A HG-IN -i ${Mesh.INTERFACE} -s ${edge.address} -p tcp --dport $port -j ACCEPT")
            }
        }
        appendLine("-A HG-IN -j DROP")
        appendLine("-A HG-FWD -j DROP")
        appendLine("COMMIT")
    }
}
