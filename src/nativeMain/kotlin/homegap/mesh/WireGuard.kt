package homegap.mesh

import homegap.platform.Files
import homegap.platform.ProcessResult
import homegap.platform.Subprocess
import homegap.platform.runCatchingCancellable
import homegap.provision.Mesh
import kotlin.time.Duration.Companion.seconds

/**
 * The WireGuard interfaces of a network namespace, through `ip` and `wg`. The caller has
 * `NET_ADMIN` there. A private key is in a file that only the owner reads.
 */
internal object WireGuard {
    private val COMMAND_TIMEOUT = 15.seconds
    private val OWNER_ONLY = "600".toInt(8)

    /** The exit code of a shell for a command that it does not find. */
    private const val NOT_FOUND_EXIT = 127
    private const val PROBE = "hg-probe"

    /** The private key in [file]. The first call makes it. */
    suspend fun privateKey(file: String): String {
        if (Files.readTextOrNull(file).isNullOrBlank()) {
            Files.writeAtomic(file, wg("genkey").stdout.trim() + "\n", OWNER_ONLY)
        }
        return Files.readText(file).trim()
    }

    suspend fun publicKey(privateKey: String): String = wg("pubkey", stdin = privateKey + "\n").stdout.trim()

    /** An interface: its name, the file of its config, its address (`address/prefix`) and its MTU (null for the default). */
    class Link(val name: String, val file: String, val address: String, val mtu: Int? = null)

    /** Brings [link] to [config] (`wg` format). Peer changes apply in place. */
    suspend fun apply(link: Link, config: String) {
        val name = link.name
        if (!run("ip", "link", "show", name).ok) {
            val added = run("ip", "link", "add", name, "type", "wireguard")
            check(added.ok) { explain(added) }
            link.mtu?.let { run("ip", "link", "set", name, "mtu", it.toString()) }
        }
        Files.writeAtomic(link.file, config, OWNER_ONLY)
        wg("syncconf", name, link.file)
        if ("inet ${link.address} " !in run("ip", "-4", "addr", "show", "dev", name).stdout) {
            run("ip", "-4", "addr", "flush", "dev", name)
            val added = run("ip", "addr", "add", link.address, "dev", name)
            check(added.ok) { "could not set the address ${link.address} of $name" }
        }
        check(run("ip", "link", "set", name, "up").ok) { "could not bring $name up" }
    }

    /** Proves that this namespace can make a WireGuard interface. Throws with the reason if it cannot. */
    suspend fun probe() {
        val added = run("ip", "link", "add", PROBE, "type", "wireguard")
        check(added.ok || "File exists" in added.stderr) { explain(added) }
        run("ip", "link", "del", PROBE)
    }

    suspend fun remove(name: String) {
        if (run("ip", "link", "show", name).ok) run("ip", "link", "del", name)
    }

    /** The peers of [name], or null if the interface is not there. */
    suspend fun peers(name: String): List<Mesh.PeerStatus>? {
        val dump = run("wg", "show", name, "dump")
        return if (dump.ok) Mesh.parseDump(dump.stdout) else null
    }

    /**
     * Loads [rules] into the chains that they name, in one step, and makes each built-in chain of
     * [jumps] (table, chain, target) pass through its target.
     */
    suspend fun firewall(rules: String, jumps: List<Triple<String, String, String>>) {
        val restored = run("iptables-restore", "--noflush", stdin = rules)
        check(restored.ok) {
            "could not set the firewall: " + restored.stderr.trim().ifEmpty { "exit ${restored.exitCode}" }
        }
        for ((table, chain, target) in jumps) {
            if (run("iptables", "-t", table, "-C", chain, "-j", target).ok) continue
            val added = run("iptables", "-t", table, "-I", chain, "1", "-j", target)
            check(added.ok) { "could not set the firewall ($chain -> $target): ${added.stderr.trim()}" }
        }
    }

    private suspend fun wg(vararg args: String, stdin: String = ""): ProcessResult {
        val result = run("wg", *args, stdin = stdin)
        check(result.ok) { "wg ${args.first()}: ${result.stderr.trim().ifEmpty { "exit ${result.exitCode}" }}" }
        return result
    }

    private suspend fun run(vararg argv: String, stdin: String = ""): ProcessResult =
        runCatchingCancellable { Subprocess.run(argv.toList(), stdin, COMMAND_TIMEOUT) }.getOrElse { e ->
            // Subprocess reports a missing binary this way.
            if (e !is IllegalStateException) throw e
            ProcessResult(NOT_FOUND_EXIT, "", e.message ?: "not found")
        }

    private fun explain(result: ProcessResult): String {
        val stderr = result.stderr
        return when {
            "Operation not permitted" in stderr -> "the agent needs NET_ADMIN to make a WireGuard interface"
            "Unknown device type" in stderr || "not supported" in stderr ->
                "the kernel of this machine has no WireGuard support"
            result.exitCode == NOT_FOUND_EXIT -> "iproute2 and wireguard-tools are not installed ($stderr)"
            else -> stderr.trim().ifEmpty { "ip link add failed (exit ${result.exitCode})" }
        }
    }
}
