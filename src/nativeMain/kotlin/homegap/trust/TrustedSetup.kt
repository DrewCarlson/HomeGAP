package homegap.trust

import homegap.clients.SshPool
import homegap.clients.SshSession.Companion.shQuote
import homegap.config.NodeConfig
import homegap.config.TrustedNodeConfig
import homegap.platform.nowMillis
import homegap.platform.runCatchingCancellable
import homegap.reconcile.NodeReconciler
import homegap.reconcile.ReconcileLog
import homegap.state.StateStore
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.minutes

/**
 * Sets a trusted node up over SSH, for a machine of the owner (`host` in its config entry). The
 * setup makes an invite and runs its one command on the machine, so the machine joins in the
 * same way as the machine of a friend. It then reads the check code on the machine, and the
 * homelab accepts the request with that code with no question to the owner.
 *
 * SSH is only for this setup. After the join, the homelab reaches the node through the tunnel.
 */
class TrustedSetup(
    private val nodes: TrustedNodes,
    private val state: StateStore,
    private val ssh: SshPool,
    private val log: ReconcileLog,
) {
    /** The node whose setup runs now, or null. */
    @Volatile
    private var running: String? = null

    /**
     * The first trusted node of the config that needs its setup now: it has a host, no machine
     * joined yet, and no setup waits for its join or failed a short time ago.
     */
    fun due(configured: List<TrustedNodeConfig>): TrustedNodeConfig? {
        if (running != null) return null
        return configured.firstOrNull { node ->
            val known = state.trusted(node.id)
            val waits = known?.setupCode != null && known.invite?.let { it.expiresAt > nowMillis() } == true
            val failed = known?.setupError != null && nowMillis() < (known.setupAt ?: 0) + RETRY.inWholeMilliseconds
            node.host != null && known?.keys == null && known?.request == null && !waits && !failed
        }
    }

    /** Runs the setup of [node] to its end. An error does not leave this function: the state and the log hold it. */
    suspend fun run(ctx: TrustedNodes.Context, node: TrustedNodeConfig, address: TrustedNodes.JoinAddress) {
        running = node.id
        try {
            val result = runCatchingCancellable { install(ctx, node, address) }
            val error = result.exceptionOrNull()?.let { it.message ?: it.toString() }
            nodes.setupDone(node.id, result.getOrNull(), error)
            if (error == null) {
                log.change(DOMAIN, "set the machine up over SSH; it asks to join now", node.id)
                // The machine asks as soon as its agent starts, which can be before this point.
                nodes.takeRequests(ctx)
            } else {
                val minutes = RETRY.inWholeMinutes
                log.error(DOMAIN, "the setup over SSH failed: $error. The next try is in $minutes minutes.", node.id)
            }
        } finally {
            running = null
        }
    }

    /** Returns the check code that the machine printed. */
    private suspend fun install(ctx: TrustedNodes.Context, node: TrustedNodeConfig, address: TrustedNodes.JoinAddress): String {
        val invited = nodes.invite(ctx, node.id, address)
        val session = ssh.session(sshNode(node))
        session.runScriptOrThrow("docker", NodeReconciler.DOCKER_SCRIPT, DOCKER_TIMEOUT_SECONDS)
        val script = script(TrustedStack.command(invited.invite, invited.token))
        val output = session.runScriptOrThrow("trusted node", script, INSTALL_TIMEOUT_SECONDS)
        return output.lines().firstOrNull { it.startsWith(CODE) }?.removePrefix(CODE)?.trim()?.ifEmpty { null }
            ?: error("the machine printed no check code")
    }

    /** The trusted node as a target of SSH. Only the fields of the connection matter. */
    private fun sshNode(node: TrustedNodeConfig) = NodeConfig(
        id = node.id,
        host = node.host.orEmpty(),
        sshUser = node.sshUser,
        sshPort = node.sshPort,
        sshKeyFile = node.sshKeyFile.orEmpty(),
    )

    companion object {
        private const val DOMAIN = "trusted"

        /** The folder of the stack on a machine of the owner. A machine of a friend uses the home of its user. */
        const val DIR = "/opt/homegap-trusted"
        private const val CODE = "CODE="
        private const val DOCKER_TIMEOUT_SECONDS = 1200
        private const val INSTALL_TIMEOUT_SECONDS = 600
        private val RETRY = 15.minutes

        /**
         * Runs [command], the one line of an invite, with the folder of the stack at [DIR] and
         * with the update service. A setup that stopped half way starts from nothing. The last
         * line of the output is the check code.
         */
        internal fun script(command: String): String {
            val dir = shQuote(DIR)
            val uninstall = "$dir/remove.sh"
            return listOf(
                "export HOMEGAP_TRUSTED_DIR=$dir HOMEGAP_UPDATE_SERVICE=yes",
                "if [ -x $uninstall ]; then $uninstall >/dev/null 2>&1 || true; fi",
                command,
                $$"echo \"$${CODE}$(cat $$dir/state/$${TrustedStack.CHECK_CODE_FILE})\"",
            ).joinToString("\n")
        }
    }
}
