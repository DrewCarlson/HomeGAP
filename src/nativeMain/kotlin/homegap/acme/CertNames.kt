package homegap.acme

import homegap.config.AppConfig
import homegap.model.DesiredState

/**
 * The names on the certificate of the nodes: each name for which a node ends TLS itself. A
 * passthrough name is never in the list, so a node holds no certificate for it.
 */
object CertNames {
    /** Let's Encrypt accepts at most this many names on one certificate. */
    const val MAX = 100

    /**
     * A name and why it is on the certificate. [reason] is `management`, `status`,
     * `speedtest`, `service`, `frontdoor` or `sign-in`. [subject] is the node id or the service key.
     */
    data class Entry(val name: String, val reason: String, val subject: String?)

    fun of(config: AppConfig, desired: DesiredState): List<String> = entries(config, desired).map { it.name }

    /** The names in the order of [of], each with the first reason that puts it there. */
    fun entries(config: AppConfig, desired: DesiredState): List<Entry> {
        val found = linkedMapOf<String, Entry>()
        fun add(name: String, reason: String, subject: String?) {
            val key = name.lowercase()
            if (key !in found) found[key] = Entry(key, reason, subject)
        }
        for (node in config.nodes) {
            add(node.managementHost(config.domain), "management", node.id)
        }
        for (desiredNode in desired.nodes.values) {
            desiredNode.statusRedirect?.let { add(it.first, "status", null) }
            desiredNode.speedtestRedirect?.let { add(it.first, "speedtest", null) }
            desiredNode.httpResources.forEach { resource ->
                val name = resource.fullDomain
                if (resource.ssl && name != null) {
                    val ofFrontDoor = desired.frontDoors.any { it.key == resource.serviceKey }
                    val reason = if (ofFrontDoor) "frontdoor" else "service"
                    add(name, reason, resource.serviceKey)
                }
            }
        }
        desired.pendingCertNames.forEach { add(it, "sign-in", null) }
        val names = found.keys
        val wildcards = names.filter { it.startsWith("*.") }.map { it.removePrefix("*.") }
        // An ACME server refuses a name that a wildcard in the same order covers.
        val exact = names.filter { name -> !name.startsWith("*.") && wildcards.none { covers(it, name) } }
        return (exact.sorted() + wildcards.sorted().map { "*.$it" }).map { found.getValue(it) }
    }

    /**
     * The names that the nodes forward to the homelab and do not end TLS for. The homelab holds
     * their certificates. A wildcard route is not in the list: no single name stands for it.
     */
    fun passthrough(desired: DesiredState): List<String> =
        desired.nodes.values
            .flatMap { desiredNode -> desiredNode.sniRoutes.flatMap { it.exactHosts } }
            .map { it.lowercase() }
            .distinct()
            .sorted()

    /**
     * The names on the certificate of a trusted node: each name that the nodes pass through,
     * and the wildcard of a front door that takes each name under its domain. The trusted node
     * answers them while the homelab is away.
     */
    fun trusted(desired: DesiredState): List<String> {
        val routes = desired.nodes.values.flatMap { it.sniRoutes }
        val wildcards = routes.mapNotNull { it.wildcardOf?.lowercase() }.distinct()
        val exact = routes.flatMap { it.exactHosts }
            .map { it.lowercase() }
            .distinct()
            .filter { name -> wildcards.none { covers(it, name) } }
        return exact.sorted() + wildcards.sorted().map { "*.$it" }
    }

    /** True if `*.[parent]` matches [name]: exactly one label under [parent]. */
    fun covers(parent: String, name: String): Boolean =
        name.endsWith(".$parent") && '.' !in name.removeSuffix(".$parent")
}
