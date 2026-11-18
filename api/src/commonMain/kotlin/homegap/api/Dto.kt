package homegap.api

import kotlinx.serialization.Serializable

/**
 * Wire types shared by the orchestrator REST API and the dashboard SPA.
 * Never carry secret values: secrets are only ever described by [SecretRefDto].
 */

@Serializable
enum class Health { UNKNOWN, OK, DEGRADED, DOWN }

@Serializable
data class StatusSnapshot(
    val generatedAt: Long,
    val version: String,
    val dryRun: Boolean,
    val project: String,
    val domain: String,
    val paused: Boolean,
    /** Each domain that services can use: the domain of the platform first. */
    val domains: List<DomainStatusDto> = emptyList(),
    val lastReconcile: ReconcileSummaryDto? = null,
    val reconciling: Boolean = false,
    val nodes: List<NodeStatusDto> = emptyList(),
    val services: List<ServiceStatusDto> = emptyList(),
    val dns: List<DnsRecordStatusDto> = emptyList(),
    val labelErrors: List<LabelErrorDto> = emptyList(),
    val pauses: PausesDto = PausesDto(),
    /** The mesh between the homelab and the nodes. Null before the first pass that reads it. */
    val mesh: MeshStatusDto? = null,
    /** Where the homelab is (`homelab.location`). Null when not set. */
    val homelab: PlaceDto? = null,
    /** The last time the homelab could reach none of the nodes. Null if it hasn't happened. */
    val homelabIsolation: IsolationDto? = null,
    /** What needs attention, worst first. */
    val attention: List<AttentionItemDto> = emptyList(),
    /** The "test all nodes" run, while it runs and after it finished. Null before the first. */
    val speedRun: SpeedRunDto? = null,
    /** Running homelab containers with `homegap.expose`, from the last discovery. */
    val homelabContainers: Int? = null,
    /** The certificate of the nodes and what visitors get. Null before the first pass. */
    val certificates: CertificatesDto? = null,
    /** The trusted nodes of the config, and each one that the state still has. */
    val trustedNodes: List<TrustedNodeDto> = emptyList(),
    /** The mode of the sign-in during an outage. Null with no sign-in. */
    val signInMode: SignInModeDto? = null,
)

/**
 * A trusted node: a machine with no public name that stands in for the homelab. [state] is
 * `new` (no invite yet), `invited`, `asked` (a machine waits for the owner), `declined` or
 * `joined`.
 */
@Serializable
data class TrustedNodeDto(
    val id: String,
    val state: String,
    /** False for a node that left the config and that the state still has. */
    val configured: Boolean = true,
    val meshAddress: String? = null,
    /** When the open invite ends (epoch ms). */
    val inviteExpiresAt: Long? = null,
    /** The machine that asked to join. */
    val request: TrustedJoinRequestDto? = null,
    val joinedAt: Long? = null,
    /** The last answer of the node through the tunnel (epoch ms), or null before the first one. */
    val reachedAt: Long? = null,
    val reachable: Boolean = false,
    val error: String? = null,
    /** The node that carries the tunnel between the homelab and this trusted node. */
    val via: String? = null,
    val version: String? = null,
    val links: List<TrustedLinkDto> = emptyList(),
    /** True if the stack of the node runs other images than the homelab asks for. */
    val outOfDate: Boolean = false,
    /** True if the machine brings the stack up to date by itself. If not, its owner runs `update.sh`. */
    val updateService: Boolean = false,
    /** The certificate of the node for the names that the nodes pass through. Null with no such name. */
    val certificate: TrustedCertificateDto? = null,
    /** True if the node can sign devices in while the homelab is away. */
    val signIn: Boolean = false,
    /** What the node saw when it opened each public name through each node, and the time of that round (epoch ms). */
    val checks: List<OutsideCheckDto> = emptyList(),
    val checkedAt: Long? = null,
)

/** One check from outside: the trusted node opened [name] through [node], as a visitor does. */
@Serializable
data class OutsideCheckDto(
    val name: String,
    val node: String,
    val ok: Boolean,
    val status: Int = 0,
    val millis: Long = 0,
    val error: String? = null,
)

/**
 * Who signs devices in while the homelab is away ([standIn] is `trusted`, `edges` or `none`),
 * and whether the nodes pass the name of the sign-in through. [note] says why the setting
 * cannot have its full effect.
 */
@Serializable
data class SignInModeDto(val standIn: String, val passthrough: Boolean, val note: String? = null)

/**
 * The certificate of a trusted node. [state] is `waiting` (the node made no request yet),
 * `ordering`, `issued`, `failed` or `due`. The key is on the trusted node only.
 */
@Serializable
data class TrustedCertificateDto(
    val state: String,
    val names: List<String> = emptyList(),
    /** The end of the certificate that the homelab ordered (epoch s). */
    val notAfter: Long? = null,
    /** True if the node serves that certificate. */
    val installed: Boolean = false,
    val error: String? = null,
)

/** A machine that asked to join as a trusted node: the time, its address and the check code of its keys. */
@Serializable
data class TrustedJoinRequestDto(val at: Long, val from: String, val checkCode: String)

/** The link of a trusted node to one node. [lastHandshakeAt] is epoch ms, or null before the first handshake. */
@Serializable
data class TrustedLinkDto(val node: String, val lastHandshakeAt: Long? = null)

/** A new invite for a trusted node. [command] is the one line that the owner of the machine runs. */
@Serializable
data class TrustedInviteResponse(
    val message: String,
    val command: String,
    val expiresAt: Long,
    /** Who can read the join on its way: nobody but the homelab, or a node. */
    val note: String,
)

/** Homelab ↔ node speed tests of every node, one at a time, run by the orchestrator. */
@Serializable
data class SpeedRunDto(
    val streams: Int,
    val nodes: List<String>,
    /** The node under test now. Null after the run. */
    val current: String? = null,
    val done: List<String> = emptyList(),
    val failed: List<String> = emptyList(),
    val startedAt: Long,
    val finishedAt: Long? = null,
    val cancelled: Boolean = false,
)

/**
 * Something that needs attention: a node down, a failing service, a record out of sync. [route]
 * is the dashboard page that shows it (`nodes`) and [selection] the item there (`sg1`).
 */
@Serializable
data class AttentionItemDto(
    val id: String,
    /** [Health.DOWN] or [Health.DEGRADED]. */
    val severity: Health,
    val title: String,
    val detail: String = "",
    /** When it was first seen (epoch ms). */
    val since: Long,
    val route: String,
    val selection: String? = null,
    /** The id of the item that causes this one. The dashboard folds this item under it. */
    val parent: String? = null,
)

/** One measurement series of one edge, for graphs. */
@Serializable
data class MetricSeriesDto(
    val edge: String,
    /** `api` (Pangolin API probe), `mesh` (mesh round trip), `in` and `out` (tunnel throughput). */
    val series: String,
    /** `ms` or `Mb/s`. */
    val unit: String,
    /** Epoch seconds of each sample. */
    val times: List<Long> = emptyList(),
    /** Null where a measurement failed. */
    val values: List<Double?> = emptyList(),
)

@Serializable
data class MetricsResponse(val series: List<MetricSeriesDto>)

/** One new sample, pushed on the event stream. */
@Serializable
data class MetricPointDto(
    val edge: String,
    val series: String,
    val value: Double?,
)

/** The homelab lost contact with every node from [startedAt] until [endedAt] (null while it lasts). */
@Serializable
data class IsolationDto(val startedAt: Long, val endedAt: Long? = null)

/**
 * A point on the map, with the name that the map shows for it (`Dallas, Texas`). [estimated] is
 * true when only a region code placed it.
 */
@Serializable
data class PlaceDto(
    val latitude: Double,
    val longitude: Double,
    val name: String? = null,
    val estimated: Boolean = false,
)

/**
 * A known location (a data-center city): shipped with HomeGAP ([builtIn]) or added in the
 * dashboard. [edited] marks a shipped one changed locally.
 */
@Serializable
data class LocationDto(
    val id: String,
    /** `Dallas, Texas` */
    val name: String,
    val country: String,
    /** ISO 3166-1 alpha-2, e.g. `US`. */
    val countryCode: String = "",
    /** HomeGAP's region code (NA, SA, EU, AF, ME, AS, OC). */
    val region: String = "",
    val latitude: Double,
    val longitude: Double,
    val providers: List<String> = emptyList(),
    val builtIn: Boolean = false,
    val edited: Boolean = false,
)

@Serializable
data class LocationsResponse(val locations: List<LocationDto>, val homelab: PlaceDto? = null)

@Serializable
data class SetHomelabLocationRequest(val location: PlaceDto?)

/** Where a node is, for geo DNS steering and the maps. */
@Serializable
data class SetNodeLocationRequest(val location: PlaceDto)

@Serializable
data class ReconcileSummaryDto(
    val startedAt: Long,
    val finishedAt: Long,
    val trigger: String,
    val ok: Boolean,
    val changes: Int,
    val errors: Int,
)

/**
 * One check of a node. Measured checks also carry their [value] and the [threshold] above which
 * the check is degraded, in [unit] (412 ms against 300 ms).
 */
@Serializable
data class CheckDto(
    val name: String,
    val health: Health,
    val detail: String = "",
    val value: Double? = null,
    val threshold: Double? = null,
    val unit: String? = null,
)

@Serializable
data class NodeStatusDto(
    val id: String,
    val region: String,
    val provider: String,
    val host: String,
    val managementHost: String,
    val health: Health,
    val reachable: Boolean,
    val checks: List<CheckDto> = emptyList(),
    val certificate: CertificateDto? = null,
    val tunnelUp: Boolean = false,
    val lastProvisionAt: Long? = null,
    val lastProvisionOk: Boolean? = null,
    val lastProvisionError: String? = null,
    val drift: List<String> = emptyList(),
    val paused: Boolean = false,
    val pendingDecommission: Boolean = false,
    /** The teardown of the removed node started and did not finish. Its stack can still run. */
    val teardownError: String? = null,
    val facts: Map<String, String> = emptyMap(),
    /** Background work in progress: `provisioning` (new or repair) or `updating` (rolling update). */
    val job: String? = null,
    /** Why a pending stack update is waiting (rollout held, another node updating, retry backoff). */
    val updateWaiting: String? = null,
    val update: NodeUpdateDto? = null,
    /** Where the node is: its configured location, or its region's centre ([PlaceDto.estimated]). */
    val location: PlaceDto? = null,
    /** The stack it runs (a short hash of its rendered files), and the one an update brings. */
    val stack: String? = null,
    val targetStack: String? = null,
    /** What a running [job] is doing now: "writing the stack (4 of 7)". */
    val jobStep: String? = null,
    /** The last provisioning and update runs, newest first. */
    val runs: List<NodeRunDto> = emptyList(),
    /**
     * The node is new and its management name is not on the certificate yet. Its tunnel connects
     * once an order with that name completes, so it is not down.
     */
    val waitingForCertificate: Boolean = false,
)

/** One provisioning or update run of a node. */
@Serializable
data class NodeRunDto(
    /** `provision` or `update`. */
    val kind: String,
    val startedAt: Long,
    val finishedAt: Long,
    val ok: Boolean,
    val error: String? = null,
    val stack: String? = null,
    val rolledBack: Boolean = false,
)

/** A stack update that failed (and was rolled back) or that the user skipped on this node. */
@Serializable
data class NodeUpdateDto(
    /** `failed` (holds the rollout) or `skipped`. */
    val status: String,
    val error: String? = null,
    val at: Long,
    val rolledBack: Boolean = false,
)

@Serializable
data class CertificateDto(
    val subject: String,
    val notAfter: String? = null,
    val daysRemaining: Int? = null,
    val source: String = "",
    val health: Health = Health.UNKNOWN,
)

@Serializable
data class ServiceStatusDto(
    val key: String,
    val container: String,
    val hostname: String,
    val wildcard: Boolean,
    val protocol: String,
    val tls: String,
    val access: String,
    val regions: List<String>,
    val kind: String,
    val paused: Boolean,
    val perNode: List<ServiceNodeHealthDto> = emptyList(),
    /** Its name under `homegap.services.<name>`, or null for a container's top-level service. */
    val name: String? = null,
    /** Raw services: each published port, e.g. `7881/tcp`, `2222:22/tcp`, `3478/tcp+udp`. */
    val ports: List<String> = emptyList(),
    /** The `homegap.*` labels on the container that publish it. */
    val labels: Map<String, String> = emptyMap(),
)

/**
 * A service as one edge serves it. [ms] and [code] come from a request to the service through
 * that edge's proxy (null before the first one, or for services it can't request, such as raw TCP).
 */
@Serializable
data class ServiceNodeHealthDto(
    val nodeId: String,
    val health: Health,
    val detail: String = "",
    val ms: Double? = null,
    val code: Int? = null,
)

@Serializable
data class DnsRecordStatusDto(
    val name: String,
    val type: String,
    val value: String,
    val nodeId: String?,
    val geo: String? = null,
    val monitor: String,
    val monitorStatus: String,
    val inSync: Boolean,
    val diff: String? = null,
    /**
     * The last time HomeGAP created or changed this record (epoch ms). Null when HomeGAP made no
     * change after it started the log.
     */
    val changedAt: Long? = null,
)

@Serializable
data class LabelErrorDto(val container: String, val message: String)

@Serializable
data class PausesDto(
    val global: Boolean = false,
    val nodes: List<String> = emptyList(),
    val services: List<String> = emptyList(),
)

@Serializable
enum class LogLevel { INFO, CHANGE, WARN, ERROR }

@Serializable
data class LogEntryDto(
    val time: Long,
    val domain: String,
    val level: LogLevel,
    val message: String,
    val target: String? = null,
    /** Increasing sequence number (lets streaming clients resume after the last entry seen). */
    val seq: Long = 0,
    /** The reconcile pass it was written in. Null outside a pass. */
    val pass: Long? = null,
    /** Structured details, such as a pass's `duration_ms`, `changes` and `trigger`. */
    val fields: Map<String, String> = emptyMap(),
)

@Serializable
data class LogResponse(val entries: List<LogEntryDto>)

@Serializable
data class DiffItemDto(
    val domain: String,
    val target: String,
    val key: String,
    val action: String,
    val desired: String? = null,
    val actual: String? = null,
)

@Serializable
data class DiffResponse(
    val computedAt: Long,
    val items: List<DiffItemDto>,
    val desiredState: String,
)

@Serializable
data class SecretRefDto(
    val name: String,
    val usedBy: String,
    val source: String,
    val present: Boolean,
)

@Serializable
data class SecretsResponse(val secrets: List<SecretRefDto>)

@Serializable
data class PauseRequest(val scope: String, val id: String? = null, val paused: Boolean)

/** The outcome of an action. [undo] is set when it can be undone for a while (`POST /api/undo/{undo}`). */
@Serializable
data class ActionResponse(
    val ok: Boolean,
    val message: String,
    val undo: String? = null,
)

@Serializable
data class NodeConfigDto(
    val id: String,
    val region: String = "",
    val provider: String = "",
    val host: String,
    val os: String = "",
    val sshUser: String = "root",
    val sshPort: Int = 22,
    val sshKeyFile: String,
    val latitude: Double? = null,
    val longitude: Double? = null,
    /** Shown on maps, e.g. `Dallas, Texas`. */
    val locationName: String? = null,
    val managementHost: String? = null,
    /** The sources that can reach SSH through the node firewall. Empty means each source. */
    val sshAllowFrom: List<String> = emptyList(),
)

@Serializable
data class ConfigResponse(
    val path: String,
    val writable: Boolean,
    val yaml: String,
    val nodes: List<NodeConfigDto>,
)

/** One speed test measurement. Rates in megabits per second, times in milliseconds. */
@Serializable
data class SpeedTestResultDto(
    val id: String,
    val at: Long,
    /** `tunnel` (node -> homelab over the mesh) or `device` (browser -> node -> homelab). */
    val kind: String,
    val nodeId: String? = null,
    /** Device test entered through the auto (geo DNS) hostname. */
    val auto: Boolean = false,
    val pingMs: Double? = null,
    val jitterMs: Double? = null,
    val downMbps: Double? = null,
    val upMbps: Double? = null,
    val pingSamples: Int = 0,
    val error: String? = null,
    val client: String? = null,
    /** A device test of a VPN device, which got the test page with no link from the dashboard. */
    val vpn: Boolean = false,
    /** Parallel TCP streams (tunnel tests). Rates are the sum over all streams. */
    val streams: Int? = null,
    /** Per-stream rates, in stream order. */
    val downStreamsMbps: List<Double> = emptyList(),
    val upStreamsMbps: List<Double> = emptyList(),
    /** The CPU of the node in the download and the upload phase (tunnel tests). */
    val downCpu: NodeCpuDto? = null,
    val upCpu: NodeCpuDto? = null,
    /** The CPU of the homelab host in the same two phases. */
    val homelabDownCpu: NodeCpuDto? = null,
    val homelabUpCpu: NodeCpuDto? = null,
)

/**
 * How busy the CPU of a node was in one phase of a test, in percent of all its cores. [kernelPct]
 * is the part in the kernel, which holds the network stack and WireGuard. [stealPct] is the time
 * that the host of the server gave to other machines. [maxCorePct] is the busiest core: a value
 * near 100 with a low [busyPct] shows a step that uses one core only.
 */
@Serializable
data class NodeCpuDto(
    val cores: Int,
    val busyPct: Double,
    val kernelPct: Double,
    val stealPct: Double,
    val maxCorePct: Double? = null,
)

@Serializable
data class SpeedTestOverview(
    val enabled: Boolean,
    val autoUrl: String? = null,
    val nodes: List<String> = emptyList(),
    val results: List<SpeedTestResultDto> = emptyList(),
    /** Default stream count for homelab <-> node tests. */
    val streams: Int = 4,
)

/**
 * A homelab ↔ node test while it runs, as the speed test origin sees it: the pings that arrive one
 * after another (each gap is about one round trip) and the bytes it sends and receives.
 */
@Serializable
data class SpeedTestLiveDto(
    val nodeId: String,
    /** ping, download, upload */
    val phase: String,
    /** Each ping's round trip so far (ms). */
    val pingSamples: List<Double> = emptyList(),
    val pingMs: Double? = null,
    val jitterMs: Double? = null,
    /** The current phase's rate (Mbps), over the last second. */
    val mbps: Double? = null,
    /** The current phase's rate, four samples a second. */
    val mbpsSamples: List<Double> = emptyList(),
    val downMbps: Double? = null,
)

@Serializable
data class SpeedTestLinkDto(
    /** Plain-HTTP entry link: the node DNS picks redirects to its own hostname. */
    val autoUrl: String,
    val nodeUrls: Map<String, String>,
    val expiresAt: Long,
)

/** Posted by the device test page. */
@Serializable
data class DeviceResultRequest(
    val pingMs: Double? = null,
    val jitterMs: Double? = null,
    val downMbps: Double? = null,
    val upMbps: Double? = null,
    val pingSamples: Int = 0,
    val auto: Boolean = false,
    val error: String? = null,
)

/** The WireGuard mesh between the homelab and the nodes, as each member sees it. */
@Serializable
data class MeshStatusDto(
    val subnet: String,
    val members: List<MeshMemberDto> = emptyList(),
)

@Serializable
data class MeshMemberDto(
    /** `homelab` or a node id. */
    val id: String,
    val address: String,
    /** Why this member's mesh could not be configured or read. */
    val error: String? = null,
    val peers: List<MeshPeerDto> = emptyList(),
)

@Serializable
data class MeshPeerDto(
    /** The peer's member id (`homelab` or a node id), or `unknown` for a key HomeGAP does not know. */
    val id: String,
    /** Where this member last heard the peer from (null before the first handshake). */
    val endpoint: String? = null,
    /** Epoch milliseconds of the latest WireGuard handshake. Null if there has been none. */
    val lastHandshakeAt: Long? = null,
    val rxBytes: Long = 0,
    val txBytes: Long = 0,
)

/** A text report from a node: its logs or the diagnostics bundle. */
@Serializable
data class NodeTextDto(val node: String, val title: String, val text: String, val at: Long)

/** The containers whose logs the dashboard can show, by the id the logs API takes. */
object NodeLogServices {
    /** Id to label, in display order. */
    val ALL: List<Pair<String, String>> = listOf(
        "traefik" to "Traefik",
        "homegap-agent" to "HomeGAP agent",
        "maintenance" to "Maintenance page",
        "crowdsec" to "CrowdSec",
    )
}

/**
 * The users, machines and devices of HomeGAP's own sign-in. [available] is false while the sign-in
 * has no public address. [note] says why.
 */
@Serializable
data class AccessOverviewDto(
    val available: Boolean,
    val note: String? = null,
    /** What to put into the apps: the address of the sign-in. */
    val clientAddress: String? = null,
    val roles: List<AccessRoleDto> = emptyList(),
    val users: List<AccessUserDto> = emptyList(),
    val devices: List<AccessDeviceDto> = emptyList(),
)

@Serializable
data class AccessRoleDto(val id: Int, val name: String, val admin: Boolean = false)

@Serializable
data class AccessUserDto(
    val id: String,
    val email: String? = null,
    val username: String,
    val name: String? = null,
    val roleIds: List<Int> = emptyList(),
    val roles: List<String> = emptyList(),
    /** The only admin who is not blocked. HomeGAP keeps this user and its admin role. */
    val owner: Boolean = false,
    /** `internal`, or the name of the sign-in provider whose groups give the roles of the user. */
    val type: String? = null,
    /** A blocked user cannot sign in, and each device of the user is disconnected. */
    val blocked: Boolean = false,
)

@Serializable
data class AccessDeviceDto(
    val id: Int,
    val name: String,
    /** `user` (a person's app) or `machine` (a client with its own credentials). */
    val kind: String,
    /** The owning user's email (user devices). */
    val user: String? = null,
    /** App and version, e.g. `Olm CLI 1.10.1`. */
    val agent: String? = null,
    val online: Boolean = false,
    val blocked: Boolean = false,
    /** The node the device relays through (online devices). */
    val viaNode: String? = null,
    /** When the device last checked in (epoch ms). */
    val lastSeen: Long? = null,
)

/**
 * A new user. With [password] HomeGAP completes the invite and the user can sign in at once.
 * Without it, the response has an invite link for the person, who sets their own password.
 */
@Serializable
data class CreateAccessUserRequest(val email: String, val roleIds: List<Int>, val password: String? = null)

@Serializable
data class CreateAccessUserResponse(
    val ok: Boolean,
    val message: String,
    /** The password that HomeGAP made for the user. It shows once: HomeGAP keeps only its hash. */
    val password: String? = null,
)

@Serializable
data class SetAccessRolesRequest(val roleIds: List<Int>)

/** A new machine: a device with no user, such as a server. */
@Serializable
data class CreateAccessMachineRequest(val name: String, val roleIds: List<Int>)

/** The id and the secret of a new machine. The secret shows once: HomeGAP keeps only its hash. */
@Serializable
data class CreateAccessMachineResponse(val ok: Boolean, val message: String, val id: String, val secret: String)

/** A user of HomeGAP's own sign-in. The password hash never leaves the homelab through this type. */
@Serializable
data class IdentityUserDto(
    val id: String,
    val email: String,
    val name: String = "",
    val roles: List<String> = emptyList(),
    val blocked: Boolean = false,
    val hasPassword: Boolean = false,
    val createdAt: Long = 0,
    /** The name of the sign-in provider whose groups give the roles. With null, HomeGAP sets the roles. */
    val provider: String? = null,
)

@Serializable
data class CreateIdentityUserRequest(val email: String, val name: String = "", val roles: List<String> = emptyList())

@Serializable
data class SetIdentityRolesRequest(val roles: List<String>)

/** The answer to a new user or a new password. [password] shows once: HomeGAP keeps only its hash. */
@Serializable
data class IdentityPasswordResponse(val message: String, val user: IdentityUserDto, val password: String)

/** A device with no user that signs in with an id and a secret. */
@Serializable
data class IdentityMachineDto(
    val id: String,
    val name: String,
    val roles: List<String> = emptyList(),
    val blocked: Boolean = false,
    val createdAt: Long = 0,
)

@Serializable
data class CreateIdentityMachineRequest(val name: String, val roles: List<String> = emptyList())

/** The answer to a new machine. [secret] shows once: HomeGAP keeps only its hash. */
@Serializable
data class IdentityMachineSecretResponse(val message: String, val machine: IdentityMachineDto, val secret: String)

/** A search result the server finds: config keys, secrets and older log entries. */
@Serializable
data class SearchHitDto(
    /** `setting` or `log`. */
    val kind: String,
    val title: String,
    val subtitle: String = "",
    val route: String,
    val selection: String? = null,
)

@Serializable
data class SearchResponse(val hits: List<SearchHitDto>)

/**
 * The certificate of the nodes, its orders, its delivery and what a visitor gets on each name.
 * It never holds a key, a certificate file, the ACME account key or a challenge value.
 */
@Serializable
data class CertificatesDto(
    /** The names that the config and the service labels put on the certificate, with the reason. */
    val names: List<CertNameDto> = emptyList(),
    /** The certificate that the homelab holds now. Null when there is none. */
    val issued: IssuedCertificateDto? = null,
    /** Names in the config that the certificate lacks, and names on it that left the config. */
    val pendingAdd: List<String> = emptyList(),
    val pendingRemove: List<String> = emptyList(),
    val directory: String,
    /** The directory is the Let's Encrypt staging one: browsers do not trust the certificate. */
    val staging: Boolean = false,
    val contact: String = "",
    val order: CertOrderDto = CertOrderDto(),
    /** Past orders and revocations, newest first, at most 20. */
    val history: List<CertOrderRecordDto> = emptyList(),
    val delivery: List<CertDeliveryDto> = emptyList(),
    /** One row for each public name, a cell for each node. */
    val probes: List<CertProbeRowDto> = emptyList(),
    val caa: CaaStatusDto = CaaStatusDto(),
    /** At most this many names fit on one certificate. */
    val maxNames: Int = 100,
)

/**
 * A name on the certificate. [reason] is `management`, `client`, `status`, `speedtest`, `service`
 * or `frontdoor`. [subject] is the node id or the service key it belongs to.
 */
@Serializable
data class CertNameDto(
    val name: String,
    val reason: String,
    val subject: String? = null,
)

/** The public facts of the certificate. Times are epoch seconds. */
@Serializable
data class IssuedCertificateDto(
    val names: List<String>,
    val issuer: String,
    val notBefore: Long,
    val notAfter: Long,
    /** When HomeGAP orders the next one: one third of the lifetime before [notAfter]. */
    val renewAt: Long,
    val keyType: String,
    val serial: String,
    /** The SHA-256 fingerprint of the certificate, never of its key. */
    val fingerprint: String,
    /** A short id of the certificate, to compare the homelab with a node. */
    val version: String,
)

/**
 * The order of the certificate. [state] is `idle`, `running` or `failed`. While it runs, [step] is
 * `records`, `dns`, `validated` or `issued`. [due] says why an order is due, when one is.
 */
@Serializable
data class CertOrderDto(
    val state: String = "idle",
    val step: String? = null,
    val startedAt: Long? = null,
    val reason: String? = null,
    val names: Int = 0,
    val cause: String? = null,
    val causeText: String? = null,
    val failedNames: List<String> = emptyList(),
    val failedAt: Long? = null,
    val retryAt: Long? = null,
    /** Failed orders in the last hour. The limit of Let's Encrypt is 5 for each name. */
    val failuresLastHour: Int = 0,
    val due: String? = null,
)

/** A past order (`order`) or revocation (`revoke`). Times are epoch ms. */
@Serializable
data class CertOrderRecordDto(
    val id: String,
    val kind: String,
    val at: Long,
    val reason: String,
    val names: List<String> = emptyList(),
    val ok: Boolean,
    val durationMs: Long? = null,
    val cause: String? = null,
    val causeText: String? = null,
    /** The version of the certificate the order made. */
    val version: String? = null,
)

/**
 * The certificate on one node. [state] is `ok`, `behind`, `none`, `default`, `waiting` (a new
 * node whose name is not on the certificate yet) or `unknown` (the node did not answer).
 */
@Serializable
data class CertDeliveryDto(
    val node: String,
    val state: String,
    val installed: String? = null,
    /** The issue time (epoch seconds) of the certificate the node has, when HomeGAP knows it. */
    val installedIssuedAt: Long? = null,
    val installedAt: Long? = null,
    /** Names of the current certificate that the node's certificate lacks. */
    val missing: List<String> = emptyList(),
    /** What the node serves on its own management name. */
    val management: CertProbeDto? = null,
)

/**
 * A public name and the result of a TLS probe through each node. [kind] is `node` (the nodes end
 * TLS) or `homelab` (passthrough). [group] is `management`, `shared`, `service` or `homelab`.
 */
@Serializable
data class CertProbeRowDto(
    val name: String,
    val kind: String,
    val group: String,
    val cells: List<CertProbeDto> = emptyList(),
)

/**
 * A TLS probe of a name through a node. [state] is `ok`, `soon` (fewer than 14 days), `expiring`
 * (fewer than 7), `none` (no certificate served), `default` (the self-signed default), `mismatch`
 * (does not cover the name) or `unknown` (no answer yet). [stale] marks a value from an earlier
 * probe, kept while the node does not answer. Times are epoch seconds.
 */
@Serializable
data class CertProbeDto(
    val node: String,
    val state: String,
    val daysRemaining: Int? = null,
    val subject: String? = null,
    val issuer: String? = null,
    val notAfter: Long? = null,
    val probedAt: Long? = null,
    val stale: Boolean = false,
)

/** A domain that services can use, with its Bunny zone and its front door. */
@Serializable
data class DomainStatusDto(
    val domain: String,
    val zone: String,
    /** The container that is the front door of the domain. Null without a front door. */
    val frontDoor: String? = null,
    /** The reason why the last sync of the zone failed. Null after a sync that had no error. */
    val zoneError: String? = null,
)

/**
 * The CAA records of the domains: what HomeGAP publishes, and what DNS has now. With extra
 * domains, each record starts with its domain.
 */
@Serializable
data class CaaStatusDto(
    val enabled: Boolean = true,
    val desired: List<String> = emptyList(),
    val live: List<String> = emptyList(),
    val missing: List<String> = emptyList(),
    /** CAA records that HomeGAP did not write. */
    val foreign: List<String> = emptyList(),
    /** False until a DNS pass has read the zone. */
    val known: Boolean = false,
)

/** Who owns a record of a DNS zone. Only an [OWN] record can change. */
@Serializable
enum class ZoneRecordKind { OWN, MANAGED, CHALLENGE }

/**
 * One record of a DNS zone. [name] is relative to the zone, and `@` is the root. For MX, [value]
 * is the mail server and [priority] its priority. For CAA, [value] is the authority, with [flags]
 * and [tag].
 */
@Serializable
data class ZoneRecordDto(
    val id: String,
    val name: String,
    val type: String,
    val value: String,
    val kind: ZoneRecordKind,
    val ttlSeconds: Int? = null,
    val priority: Int? = null,
    val flags: Int? = null,
    val tag: String? = null,
    /** What a managed record is for ("front door", "service", "CAA"). */
    val purpose: String? = null,
    /** The node that a managed record points to. */
    val nodeId: String? = null,
)

@Serializable
data class DnsZoneDto(val name: String, val records: List<ZoneRecordDto>)

/** Every zone with its records. [canEdit] is false for a user who can only look. */
@Serializable
data class ZoneRecordsResponse(val canEdit: Boolean, val zones: List<DnsZoneDto>)

/** The fields of a record that the user adds or edits. */
@Serializable
data class ZoneRecordRequest(
    val type: String,
    val name: String,
    val value: String,
    val ttlSeconds: Int,
    val priority: Int? = null,
    val flags: Int? = null,
    val tag: String? = null,
)

/** The alerts: the channels, what is open, the mute and the last messages. It holds no address and no secret. */
@Serializable
data class AlertsDto(
    val channels: List<AlertChannelDto> = emptyList(),
    val open: List<AlertDto> = emptyList(),
    /** The end of the mute (epoch ms), or null with none. */
    val muteUntil: Long? = null,
    /** The last messages, newest first. */
    val history: List<AlertSentDto> = emptyList(),
    /** The number of messages that wait for a new try. */
    val waiting: Int = 0,
)

/** A channel: [target] is the host that it sends to. [ready] is false while a secret of it is not set. */
@Serializable
data class AlertChannelDto(
    val name: String,
    val type: String,
    val target: String,
    val ready: Boolean = true,
    /** True after three messages in a row that did not go out. */
    val failing: Boolean = false,
    val lastAt: Long? = null,
    val lastOk: Boolean? = null,
    val lastError: String? = null,
)

/** An alert that HomeGAP follows. [firedAt] is null while its hold runs or a mute holds it back. */
@Serializable
data class AlertDto(
    val key: String,
    val severity: String,
    val title: String,
    val text: String = "",
    val since: Long,
    val firedAt: Long? = null,
)

/** One try to send a message to a channel. */
@Serializable
data class AlertSentDto(
    val channel: String,
    val at: Long,
    val ok: Boolean,
    val titles: List<String> = emptyList(),
    val error: String? = null,
)

/** The result of a test message for one channel. */
@Serializable
data class AlertTestResultDto(val channel: String, val ok: Boolean, val error: String? = null)

/** Mutes the alerts for [minutes]. With 0, the mute ends. */
@Serializable
data class AlertMuteRequest(val minutes: Int)
