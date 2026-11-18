package homegap.presentation.nodes

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import homegap.api.ActionResponse
import homegap.api.Health
import homegap.api.StatusSnapshot
import homegap.api.TrustedNodeDto
import homegap.presentation.data.ActionRunner
import homegap.presentation.data.Confirmations
import homegap.presentation.data.ControllerApi
import homegap.presentation.format.ago
import homegap.presentation.ui.ActionModel
import homegap.presentation.ui.ActionStyle
import homegap.presentation.ui.ConfirmModel
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The trusted nodes on the Nodes screen: each node with its state and its actions, the field for
 * a new one, and the invite that the owner made last.
 */
@Immutable
data class TrustedPanelModel(
    val rows: List<TrustedRowModel>,
    /** The id of a new trusted node, as typed. Null if the config already has its one node. */
    val newId: String?,
    val onNewId: (String) -> Unit,
    val add: ActionModel,
    val invite: TrustedInviteModel?,
    val onDismissInvite: () -> Unit,
    /** Who signs devices in while the homelab is away, in one sentence. Null with no sign-in. */
    val signIn: String? = null,
    /** Why the setting of the sign-in cannot have its full effect. */
    val signInNote: String? = null,
)

@Immutable
data class TrustedRowModel(
    val id: String,
    val status: String,
    val health: Health,
    val detail: String,
    /** The check code of the machine that asks to join. */
    val checkCode: String? = null,
    val certificate: String = "",
    val certificateHealth: Health = Health.UNKNOWN,
    /** The public names that do not answer from outside: "wiki.example.net through na1: timed out". */
    val failing: List<String> = emptyList(),
    val actions: List<ActionModel> = emptyList(),
)

/** An invite: the one line for the machine, and who can read the join on its way. */
@Immutable
data class TrustedInviteModel(val node: String, val command: String, val note: String)

/** The actions of the trusted nodes, with a confirmation where the owner gives something away. */
@SingleIn(AppScope::class)
@Inject
class TrustedNodeActions(
    private val api: ControllerApi,
    private val actions: ActionRunner,
    private val confirmations: Confirmations,
) {
    private val invite = MutableStateFlow<TrustedInviteModel?>(null)
    private val newId = MutableStateFlow("")

    @Composable
    fun panel(status: StatusSnapshot, now: Long): TrustedPanelModel {
        val shown by invite.collectAsState()
        val typed by newId.collectAsState()
        val id = typed.trim()
        return TrustedPanelModel(
            rows = status.trustedNodes.map { row(it, now) },
            newId = typed.takeIf { status.trustedNodes.none { node -> node.configured } },
            onNewId = { newId.value = it },
            add = ActionModel(
                label = "Invite a machine",
                style = ActionStyle.Primary,
                enabled = NODE_ID.matches(id),
                tooltip = "Make the command that the owner of the machine runs",
                onClick = { invite(id) },
            ),
            invite = shown,
            onDismissInvite = { invite.value = null },
            signIn = status.signInMode?.let { mode ->
                val who = when (mode.standIn) {
                    "trusted" -> "The trusted node signs devices in while the homelab is away."
                    "edges" -> "Each node signs devices in while the homelab is away."
                    else -> "Nobody signs devices in while the homelab is away."
                }
                val where = if (mode.passthrough) "The nodes pass the name of the sign-in through." else "Each node ends TLS for the sign-in."
                "$who $where"
            },
            signInNote = status.signInMode?.note,
        )
    }

    private fun row(node: TrustedNodeDto, now: Long): TrustedRowModel {
        val request = node.request
        val certificate = node.certificate
        return TrustedRowModel(
            id = node.id,
            status = statusOf(node),
            health = healthOf(node),
            detail = detailOf(node, now),
            checkCode = request?.checkCode,
            failing = node.checks.filter { !it.ok }.map { "${it.name} through ${it.node}: ${it.error ?: "no answer"}" },
            certificate = when (certificate?.state) {
                // A certificate is a matter of a node that joined.
                null -> if (node.state == JOINED) "no passthrough name" else ""
                "issued" -> if (certificate.installed) "installed" else "ordered, not on the node yet"
                "ordering" -> "order runs"
                "failed" -> "order failed"
                else -> "waits for the node"
            },
            certificateHealth = when (certificate?.state) {
                "issued" -> if (certificate.installed) Health.OK else Health.DEGRADED
                "failed" -> Health.DOWN
                else -> Health.UNKNOWN
            },
            actions = buildList {
                if (request != null) {
                    add(ActionModel("Accept", ActionStyle.Primary, onClick = { accept(node) }))
                    add(ActionModel("Decline", onClick = { perform("Decline") { api.trustedAction(node.id, "decline") } }))
                } else if (node.state != JOINED && node.configured) {
                    add(ActionModel("New invite", onClick = { invite(node.id) }))
                }
                add(ActionModel("Remove", ActionStyle.Danger, onClick = { forget(node.id) }))
            },
        )
    }

    private fun statusOf(node: TrustedNodeDto): String = when {
        !node.configured -> "not in the config"
        node.request != null -> "a machine asks to join"
        node.state == JOINED && node.reachable && node.outOfDate -> "out of date"
        node.state == JOINED && node.reachable -> "answers"
        node.state == JOINED -> "no answer"
        node.state == "invited" -> "invited"
        node.state == "declined" -> "declined"
        else -> "no machine yet"
    }

    private fun healthOf(node: TrustedNodeDto): Health = when {
        node.request != null -> Health.DEGRADED
        node.state != JOINED -> Health.UNKNOWN
        !node.reachable || node.outOfDate -> Health.DEGRADED
        else -> Health.OK
    }

    private fun detailOf(node: TrustedNodeDto, now: Long): String {
        val request = node.request
        val reached = node.reachedAt
        return when {
            request != null -> "from ${request.from}, ${ago(request.at, now)}"
            node.state == JOINED && node.reachable && node.outOfDate && node.updateService -> "its update service runs"
            node.state == JOINED && node.reachable && node.outOfDate -> "its owner runs update.sh on the machine"
            node.state == JOINED && node.reachable -> listOfNotNull(
                node.meshAddress,
                "through ${node.via ?: "no node"}",
                node.checks.takeIf { it.isNotEmpty() }?.let { checks -> "${checks.count { it.ok }} of ${checks.size} names answer from outside" },
            ).joinToString(" · ")
            node.state == JOINED && reached != null -> "last answer ${ago(reached, now)}"
            node.state == JOINED -> "no answer through the tunnel yet"
            node.state == "invited" -> "the invite waits for the machine"
            else -> ""
        }
    }

    private fun invite(id: String) = perform("Invite") {
        val made = api.inviteTrusted(id)
        invite.value = TrustedInviteModel(id, made.command, made.note)
        newId.value = ""
        ActionResponse(true, made.message)
    }

    private fun accept(node: TrustedNodeDto) {
        val request = node.request ?: return
        val model = ConfirmModel(
            title = "Accept this machine as ${node.id}?",
            text = "The machine at ${request.from} printed a check code. Accept it only if the codes are equal.",
            confirmLabel = "Accept",
            consequences = listOf(
                "Check code: ${request.checkCode}",
                "The machine joins the mesh and gets a certificate for the names that the nodes pass through.",
                "Whoever controls the machine holds the key of that certificate.",
            ),
        )
        confirmations.ask(model) { perform("Accept") { api.trustedAction(node.id, "accept") } }
    }

    private fun forget(id: String) {
        val model = ConfirmModel(
            title = "Remove the trusted node $id?",
            text = "HomeGAP forgets its keys and revokes its certificate. The stack on the machine stays until " +
                "its owner runs remove.sh.",
            confirmLabel = "Remove",
            danger = true,
        )
        confirmations.ask(model) { perform("Remove") { api.removeTrusted(id) } }
    }

    private fun perform(label: String, action: suspend () -> ActionResponse) = actions.run(label, action = action)

    private companion object {
        const val JOINED = "joined"
        val NODE_ID = Regex("^[a-z][a-z0-9-]{0,30}$")
    }
}
