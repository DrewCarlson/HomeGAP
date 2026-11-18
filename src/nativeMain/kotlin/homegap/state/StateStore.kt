package homegap.state

import homegap.platform.Files
import homegap.provision.Trust
import homegap.trust.Invite
import homegap.trust.JoinRequest
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNames

private const val RUN_HISTORY_SIZE = 10

/** The mode of the state files: only the owner can read and write them. */
private val OWNER_ONLY = "600".toInt(8)

/** What the orchestrator knows about one node: its slot, its mesh key and its last runs. */
@Serializable
data class NodeState(
    val lastProvisionAt: Long? = null,
    val lastProvisionOk: Boolean? = null,
    val lastProvisionError: String? = null,
    val lastCheckAt: Long? = null,
    val stackHash: String? = null,
    val facts: Map<String, String> = emptyMap(),
    val drift: List<String> = emptyList(),
    val pendingDecommission: Boolean = false,
    /** Why the teardown of a removed node did not finish. */
    val teardownError: String? = null,
    /** Outcome of the last stack update that did not go through (rolled back or skipped). */
    val update: UpdateState? = null,
    /**
     * The permanent slot of the node, which gives its mesh address. See NodeSlots. A state file
     * from before the mesh carried every route has the slot as `tunnelSlot`.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @JsonNames("tunnelSlot")
    val slot: Int? = null,
    /** The node's mesh public key, learned from the node (its private key never leaves it). */
    val meshPublicKey: String? = null,
    /** The last provisioning and update runs, newest first. */
    val runs: List<RunRecord> = emptyList(),
)

/** One provisioning or update run of a node. */
@Serializable
data class RunRecord(
    /** `provision` or `update`. */
    val kind: String,
    val startedAt: Long,
    val finishedAt: Long,
    val ok: Boolean,
    val error: String? = null,
    /** The stack hash the run applied. */
    val stack: String? = null,
    val rolledBack: Boolean = false,
)

/** These runs with [run] added first. The list keeps the last ten. */
fun List<RunRecord>.withRun(run: RunRecord): List<RunRecord> = (listOf(run) + this).take(RUN_HISTORY_SIZE)

/**
 * A stack update that failed on this node. While [status] is `failed`, the rollout to every other
 * node waits. `skipped` releases the hold, but this node stays on its previous stack. That ends
 * when its desired stack changes again or when an update runs again.
 */
@Serializable
data class UpdateState(
    /** Stack hash the update tried to apply. */
    val targetHash: String,
    /** `failed` or `skipped`. */
    val status: String,
    val error: String? = null,
    val at: Long,
    /** The rollback restored the previous stack, and that stack is healthy again. */
    val rolledBack: Boolean = false,
)

/**
 * What the orchestrator knows about one trusted node. [invite] is the open invite, [request] the
 * machine that asked to join with it, and [keys] the keys of the machine that the owner accepted.
 */
@Serializable
data class TrustedNodeState(
    /** The permanent slot, which gives the node its addresses. See Trust. */
    val slot: Int = 0,
    val invite: Invite? = null,
    val request: JoinRequest? = null,
    val keys: Trust.Keys? = null,
    val joinedAt: Long? = null,
    /** The keys of the machine that the owner declined last. */
    val declined: Trust.Keys? = null,
    /** Where the node is on the networks, with the signature of the homelab, for its join. */
    val network: String? = null,
    /** The check code that the setup over SSH read on the machine. A request with this code needs no owner. */
    val setupCode: String? = null,
    /** Why the last setup over SSH failed, and its time (epoch ms). */
    val setupError: String? = null,
    val setupAt: Long? = null,
    /**
     * The end of the certificate that the node served at its last answer (epoch s). With it, the
     * node can stand in. The value stays while the node does not answer: a start of the homelab
     * must not change who stands in.
     */
    val certificateEnds: Long? = null,
)

@Serializable
data class Pauses(
    val global: Boolean = false,
    val nodes: Set<String> = emptySet(),
    val services: Set<String> = emptySet(),
)

@Serializable
data class ControllerState(
    val version: Int = 1,
    val nodes: Map<String, NodeState> = emptyMap(),
    val pauses: Pauses = Pauses(),
    /** The id of the Bunny zone of the platform domain. */
    val bunnyZoneId: Long? = null,
    /** The name of the zone that [bunnyZoneId] belongs to. Null in a state from before this field. */
    val bunnyZoneName: String? = null,
    /** The id of the Bunny zone of each extra domain, by the name of the zone. */
    val bunnyZoneIds: Map<String, Long> = emptyMap(),
    val trusted: Map<String, TrustedNodeState> = emptyMap(),
    /** True while the nodes pass the name of the sign-in through to the front door of the homelab. */
    val signInAtHome: Boolean = false,
    /** Who signs devices in while the homelab is away, as of the last pass: `trusted`, `edges` or `none`. */
    val signInStandIn: String? = null,
)

class StateStore(private val path: String) {
    private val logger = KotlinLogging.logger {}
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = false
    }
    private val mutex = Mutex()
    private var state: ControllerState = load()

    /**
     * No file means a first start or a deliberate reset, so the cache starts empty. A file that
     * is there but that the store cannot read or parse is a different case. An empty cache drops
     * every pause, hold and node slot, and the next pass acts on that. The store uses the last
     * good copy instead. If there is no good copy, the orchestrator does not start.
     */
    private fun load(): ControllerState {
        if (!Files.exists(path)) return ControllerState()
        val loaded = runCatching { Files.readText(path) }
            .mapCatching { it to json.decodeFromString<ControllerState>(it) }
        loaded.getOrNull()?.let { (text, parsed) ->
            // The copy to fall back on, as of this start.
            runCatching { Files.writeAtomic(backupPath, text, OWNER_ONLY) }
                .onFailure { logger.warn { "could not keep a copy of $path at $backupPath: ${it.message}" } }
            return parsed
        }
        val reason = loaded.exceptionOrNull()?.message ?: "unreadable"
        runCatching { Files.readText(path) }.onSuccess { Files.writeAtomic("$path.corrupt", it, OWNER_ONLY) }
        val backup = readBackup()
        if (backup != null) {
            logger.error { "State file $path is unreadable ($reason); using the last good copy $backupPath" }
            return backup
        }
        error(
            "The state file $path is there but cannot be read ($reason), and there is no good copy at $backupPath. " +
                "HomeGAP does not start from an empty state by itself: that drops every pause and every node's " +
                "slot. Restore the file, or delete it to start from an empty state on purpose.",
        )
    }

    private fun readBackup(): ControllerState? {
        if (!Files.exists(backupPath)) return null
        return runCatching { json.decodeFromString<ControllerState>(Files.readText(backupPath)) }.getOrNull()
    }

    private val backupPath get() = "$path.bak"

    fun snapshot(): ControllerState = state

    /** Increases by one with each change that the store saves. */
    val revision = MutableStateFlow(0L)

    fun node(id: String): NodeState = state.nodes[id] ?: NodeState()

    suspend fun update(block: (ControllerState) -> ControllerState): ControllerState = mutex.withLock {
        val next = block(state)
        if (next != state) {
            state = next
            Files.writeAtomic(path, json.encodeToString(next), OWNER_ONLY)
            revision.value++
        }
        state
    }

    suspend fun updateNode(id: String, block: (NodeState) -> NodeState): NodeState {
        val updated = update { current ->
            val node = block(current.nodes[id] ?: NodeState())
            current.copy(nodes = current.nodes + (id to node))
        }
        return updated.nodes.getValue(id)
    }

    fun trusted(id: String): TrustedNodeState? = state.trusted[id]

    /** Changes the trusted node [id]. With null from [block], the store forgets it. */
    suspend fun updateTrusted(id: String, block: (TrustedNodeState?) -> TrustedNodeState?) = update { current ->
        when (val next = block(current.trusted[id])) {
            null -> current.copy(trusted = current.trusted - id)
            else -> current.copy(trusted = current.trusted + (id to next))
        }
    }

    suspend fun removeNode(id: String) = update { current -> current.copy(nodes = current.nodes - id) }
}
