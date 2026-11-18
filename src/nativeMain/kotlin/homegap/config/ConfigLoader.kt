package homegap.config

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import homegap.platform.Files
import homegap.platform.nowMillis
import homegap.alerts.AlertChannel
import homegap.alerts.Severity
import homegap.provision.Mesh
import homegap.provision.Trust
import homegap.reconcile.NodeSlots
import homegap.setup.SetupScripts
import homegap.speedtest.TunnelSpeedTest
import homegap.trust.StandIn
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

object ConfigLoader {
    val yaml = Yaml(
        configuration = YamlConfiguration(
            strictMode = true,
            encodeDefaults = false,
        )
    )

    fun parse(text: String): AppConfig = yaml.decodeFromString<AppConfig>(text).also { validate(it) }

    fun load(path: String): AppConfig {
        require(Files.exists(path)) { "Config file not found: $path" }
        return parse(Files.readText(path))
    }

    fun encode(config: AppConfig): String = yaml.encodeToString(config)

    /** Writes the config file again after an edit in the dashboard. Keeps a backup with the time in its name. */
    fun save(path: String, config: AppConfig) {
        validate(config)
        if (Files.exists(path)) {
            Files.writeAtomic("$path.bak-${nowMillis()}", Files.readText(path), BACKUP_MODE)
            deleteOldBackups(path)
        }
        Files.writeAtomic(path, SAVED_HEADER + encode(config), CONFIG_MODE)
    }

    private fun deleteOldBackups(path: String) {
        val dir = path.substringBeforeLast('/', ".")
        val prefix = path.substringAfterLast('/') + ".bak-"
        Files.list(dir)
            .filter { it.startsWith(prefix) }
            .sortedByDescending { it.removePrefix(prefix).toLongOrNull() ?: 0 }
            .drop(BACKUPS_KEPT)
            .forEach { Files.delete("$dir/$it") }
    }

    fun validate(config: AppConfig) {
        val errors = buildList {
            addAll(domainErrors(config))
            addAll(acmeErrors(config.acme))
            addAll(allNodeErrors(config))
            addAll(reconcileErrors(config.reconcile))
            addAll(statusPageErrors(config))
            addAll(homelabErrors(config.homelab))
            addAll(publishedDashboardErrors(config))
            addAll(speedtestErrors(config))
            addAll(dashboardErrors(config.dashboard))
            addAll(meshErrors(config.mesh))
            addAll(trustedNodeErrors(config))
            addAll(signInErrors(config.signIn))
            addAll(vpnErrors(config.vpn))
            addAll(alertsErrors(config.alerts))
        }
        require(errors.isEmpty()) {
            "Invalid configuration:\n  - " + errors.joinToString("\n  - ")
        }
    }

    private fun signInErrors(signIn: SignInConfig): List<String> = buildList {
        signIn.url?.let { if (!it.startsWith("https://")) add("sign_in.url must start with https://") }
        if (signIn.standIn !in StandIn.VALUES) add("sign_in.stand_in must be auto|trusted|edges|none")
        val oidc = signIn.oidc
        if (oidc == null) {
            if (!signIn.passwords) add("sign_in.passwords is false and sign_in.oidc is not set: no user can sign in")
            return@buildList
        }
        if (signIn.url == null) add("sign_in.oidc needs sign_in.url: the provider sends the browser back to it")
        if (!oidc.issuer.startsWith("https://")) add("sign_in.oidc.issuer must start with https://")
        if (oidc.clientId.isBlank()) add("sign_in.oidc.client_id must not be empty")
        if ("openid" !in oidc.scopes) add("sign_in.oidc.scopes must have 'openid'")
    }

    private fun domainErrors(config: AppConfig): List<String> = buildList {
        val domain = config.domain
        val zone = config.bunny.zone
        if (domain.isBlank() || domain.startsWith(".") || domain.contains("*")) {
            add("domain must be a plain hostname")
        }
        if (!(domain == zone || domain.endsWith(".$zone"))) {
            add("bunny.zone ($zone) must equal or be a parent of domain ($domain)")
        }
        addAll(extraDomainErrors(config))
        if (config.bunny.routing !in BUNNY_ROUTINGS) {
            add("bunny.routing must be geolocation|latency|none")
        }
        if (config.bunny.monitor !in BUNNY_MONITORS) {
            add("bunny.monitor must be http|ping|none")
        }
    }

    private fun extraDomainErrors(config: AppConfig): List<String> = buildList {
        val seen = mutableListOf(config.domain)
        for (extra in config.extraDomains) {
            val domain = extra.domain
            val zone = extra.zoneName
            if (!PLAIN_HOSTNAME.matches(domain)) {
                add("extra_domains: '$domain' must be a plain hostname in lower case")
            }
            if (!(domain == zone || domain.endsWith(".$zone"))) {
                add("extra_domains: the zone ($zone) must equal or be a parent of the domain ($domain)")
            }
            val overlap = seen.firstOrNull { domain == it || domain.endsWith(".$it") || it.endsWith(".$domain") }
            if (overlap != null) {
                add("extra_domains: '$domain' overlaps the domain '$overlap'")
            }
            seen += domain
        }
    }

    private fun acmeErrors(acme: AcmeConfig): List<String> = buildList {
        if (acme.directory != null && !acme.directory.startsWith("https://")) {
            add("acme.directory must be an https address")
        }
        if (acme.caa && !CAA_ISSUER.matches(acme.caaIssuer)) {
            add("acme.caa_issuer must be a domain name")
        }
    }

    private fun allNodeErrors(config: AppConfig): List<String> = buildList {
        val routing = config.bunny.routing
        val ids = mutableSetOf<String>()
        for (node in config.nodes) {
            if (!NODE_ID.matches(node.id)) {
                add("node id '${node.id}' must match ${NODE_ID.pattern}")
            }
            if (!ids.add(node.id)) {
                add("duplicate node id '${node.id}'")
            }
            addAll(nodeErrors(node))
            if (node.ipv4() == null && node.publicIpv6 == null) {
                add("node ${node.id}: set public_ipv4 (host is not an IPv4 literal)")
            }
            if (routing == "geolocation" && node.effectiveLocation() == null) {
                val regions = REGION_CENTROIDS.keys.joinToString()
                add("node ${node.id}: geolocation routing needs `location` or a known region code ($regions)")
            }
            if (routing == "latency" && node.latencyZone == null) {
                add("node ${node.id}: latency routing needs latency_zone")
            }
        }
    }

    private fun reconcileErrors(reconcile: ReconcileConfig): List<String> = buildList {
        try {
            if (reconcile.resync.inWholeSeconds < 1) {
                add("reconcile.resync_interval must be 1s or more")
            }
            // Each getter throws if its text is not a duration.
            reconcile.debounceDuration
            reconcile.nodeCheck
            reconcile.dnsCheck
            reconcile.removalGraceDuration
        } catch (e: Exception) {
            add(e.message ?: "bad duration")
        }
    }

    private fun dashboardSsoErrors(dashboard: DashboardConfig): List<String> = buildList {
        val sso = dashboard.sso ?: return@buildList
        if (dashboard.hostname == null) {
            add("dashboard.sso needs dashboard.hostname: the sign-in is on the route of the homelab Traefik")
        }
        if (!SSO_MIDDLEWARE.matches(sso.middleware)) {
            add("dashboard.sso.middleware must be a Traefik middleware with its provider, for example authelia@docker")
        }
        if (listOf(sso.userHeader, sso.groupsHeader).any { !HEADER_NAME.matches(it) }) {
            add("dashboard.sso.user_header and groups_header must be header names")
        }
        if ((sso.groups + sso.readOnlyGroups).any { it.isBlank() || ',' in it }) {
            add("dashboard.sso.groups and read_only_groups must be group names with no comma")
        }
    }

    private fun publishedDashboardErrors(config: AppConfig): List<String> = buildList {
        addAll(dashboardSsoErrors(config.dashboard))
        val hostname = config.dashboard.hostname ?: return@buildList
        if (!HOST_LABEL.matches(hostname)) {
            add("dashboard.hostname must be a single lowercase label")
        }
        if (config.dashboard.access !in DASHBOARD_ACCESS) {
            add("dashboard.access must be private|public")
        }
        val taken = listOfNotNull(
            config.speedtest.hostname.takeIf { config.speedtest.enabled },
            config.statusPage.hostname.takeIf { config.statusPage.enabled },
        )
        if (hostname in taken) {
            add("dashboard.hostname '$hostname' is the name of a different page of HomeGAP")
        }
    }

    private fun homelabErrors(homelab: HomelabConfig): List<String> = buildList {
        val ssh = homelab.ssh
        if (!ssh.enabled) {
            return@buildList
        }
        if (!HOST_LABEL.matches(ssh.hostname)) {
            add("homelab.ssh.hostname must be a single lowercase label")
        }
        if (ssh.port !in 1..MAX_PORT) {
            add("homelab.ssh.port must be a port number")
        }
    }

    private fun statusPageErrors(config: AppConfig): List<String> = buildList {
        val statusPage = config.statusPage
        val speedtest = config.speedtest
        if (!statusPage.enabled) {
            return@buildList
        }
        if (!HOST_LABEL.matches(statusPage.hostname)) {
            add("status_page.hostname must be a single lowercase label")
        }
        if (speedtest.enabled && statusPage.hostname == speedtest.hostname) {
            add("status_page.hostname must differ from speedtest.hostname")
        }
        if (statusPage.title.length > STATUS_TITLE_MAX) {
            add("status_page.title must be at most 60 characters")
        }
        try {
            speedtest.port
        } catch (_: Exception) {
            add("speedtest.bind is not host:port (the status page uses it)")
        }
        if (speedtest.bind == config.dashboard.bind) {
            add("speedtest.bind must differ from dashboard.bind (the status page uses it)")
        }
    }

    private fun speedtestErrors(config: AppConfig): List<String> = buildList {
        val speedtest = config.speedtest
        if (!speedtest.enabled) {
            return@buildList
        }
        if (!HOST_LABEL.matches(speedtest.hostname)) {
            add("speedtest.hostname must be a single lowercase label")
        }
        if (speedtest.phaseSeconds !in 2..30) {
            add("speedtest.phase_seconds must be 2..30")
        }
        if (speedtest.linkBudgetGb !in 1..1000) {
            add("speedtest.link_budget_gb must be 1..1000")
        }
        if (speedtest.streams !in 1..TunnelSpeedTest.MAX_STREAMS) {
            add("speedtest.streams must be 1..${TunnelSpeedTest.MAX_STREAMS}")
        }
        try {
            parseDuration(speedtest.linkTtl)
            speedtest.port
        } catch (_: Exception) {
            add("speedtest: bad link_ttl or bind")
        }
        if (speedtest.bind == config.dashboard.bind) {
            add("speedtest.bind must differ from dashboard.bind")
        }
    }

    private fun dashboardErrors(dashboard: DashboardConfig): List<String> = buildList {
        try {
            dashboard.port
        } catch (_: Exception) {
            add("dashboard.bind must be host:port")
        }
    }

    private fun meshErrors(mesh: MeshConfig): List<String> = buildList {
        val subnet = runCatching { Mesh.parseSubnet(mesh.subnet) }
            .onFailure { add("mesh.subnet: ${it.message}") }
            .getOrNull()
        if (subnet != null) {
            if (subnet.overlapsCgnat()) {
                add("mesh.subnet must not overlap 100.64.0.0/10 (the addresses of the VPN)")
            }
            if (!subnet.fits(NodeSlots.MAX)) {
                add("mesh.subnet is too small for ${NodeSlots.MAX} nodes (use /26 or larger)")
            }
        }
        if (mesh.port !in 1..65535) {
            add("mesh.port must be 1-65535")
        }
        val trust = runCatching { Mesh.parseSubnet(mesh.trustSubnet) }
            .onFailure { add("mesh.trust_subnet: ${it.message}") }
            .getOrNull()
        if (trust != null && subnet != null && trust.overlaps(subnet)) {
            add("mesh.trust_subnet must not overlap mesh.subnet")
        }
        if (trust?.overlapsCgnat() == true) {
            add("mesh.trust_subnet must not overlap 100.64.0.0/10 (the addresses of the VPN)")
        }
        if (mesh.trustPort !in 1..65535 || mesh.trustPort == mesh.port) {
            add("mesh.trust_port must be 1-65535 and not mesh.port")
        }
    }

    private fun trustedNodeErrors(config: AppConfig): List<String> = buildList {
        val trusted = config.trustedNodes
        if (trusted.size > Trust.MAX_NODES) {
            add("trusted_nodes: this version takes ${Trust.MAX_NODES} trusted node")
        }
        val edges = config.nodes.map { it.id }.toSet()
        val ids = mutableSetOf<String>()
        for ((id, host, _, sshPort, sshKeyFile) in trusted) {
            if (!NODE_ID.matches(id)) add("trusted node id '$id' must match ${NODE_ID.pattern}")
            if (!ids.add(id) || id in edges) add("duplicate node id '$id'")
            if (host != null && sshKeyFile.isNullOrBlank()) add("trusted node '$id': host needs ssh_key_file")
            if (sshPort !in 1..65535) add("trusted node '$id': ssh_port must be 1-65535")
        }
        config.signIn.joinHost?.let {
            if (!PLAIN_HOSTNAME.matches(it)) add("sign_in.join_host must be a plain hostname in lower case")
        }
    }

    private fun alertsErrors(alerts: AlertsConfig): List<String> = buildList {
        if (runCatching { alerts.holdMs }.isFailure) add("alerts.hold must be a duration, for example 2m")
        if (runCatching { alerts.repeatMs }.isFailure) add("alerts.repeat must be a duration, for example 6h")
        val names = mutableSetOf<String>()
        for (channel in alerts.channels) {
            val name = channel.name
            if (!NODE_ID.matches(name)) add("alerts.channels: the name '$name' must match ${NODE_ID.pattern}")
            if (!names.add(name)) add("alerts.channels: duplicate name '$name'")
            if (channel.type !in AlertChannel.TYPES) add("alerts.channels.$name.type must be webhook|smtp")
            if (Severity.of(channel.minSeverity) == null) add("alerts.channels.$name.min_severity must be info|warning|critical")
            if (channel.type == AlertChannel.WEBHOOK) addAll(webhookErrors(channel))
            if (channel.type == AlertChannel.SMTP) addAll(smtpErrors(channel))
        }
    }

    @Suppress("HttpUrlsUsage") // The check itself names the scheme that it permits only for a private address.
    private fun webhookErrors(channel: AlertChannelConfig): List<String> = buildList {
        val name = channel.name
        if (channel.format !in AlertChannel.FORMATS) add("alerts.channels.$name.format must be homegap|ntfy|discord|slack|gotify")
        val address = channel.url
        if (address == null && channel.urlEnv == null && channel.urlFile == null) {
            add("alerts.channels.$name needs url, url_env or url_file")
        }
        // Plain http is for a service next to HomeGAP: a name with no dot, or a private address.
        val host = address?.substringAfter("://")?.substringBefore('/')?.substringBefore(':').orEmpty()
        val local = '.' !in host || PRIVATE_ADDRESS.containsMatchIn(host)
        val ok = address == null || address.startsWith("https://") || (address.startsWith("http://") && local)
        if (!ok) add("alerts.channels.$name.url must start with https:// (http:// only for a private address)")
    }

    private fun smtpErrors(channel: AlertChannelConfig): List<String> = buildList {
        val name = channel.name
        if (channel.host.isNullOrBlank()) add("alerts.channels.$name needs host")
        if (channel.port !in 1..65535) add("alerts.channels.$name.port must be 1-65535")
        if (channel.security !in AlertChannel.SECURITIES) add("alerts.channels.$name.security must be starttls|tls|none")
        if (channel.from.isNullOrBlank() || '@' !in channel.from) add("alerts.channels.$name.from must be a mail address")
        if (channel.to.isEmpty() || channel.to.any { '@' !in it }) add("alerts.channels.$name.to needs a mail address or more")
        val login = channel.username != null
        if (login && channel.passwordEnv == null && channel.passwordFile == null) {
            add("alerts.channels.$name.username needs password_env or password_file")
        }
    }

    private val PRIVATE_ADDRESS = Regex("^(10\\.|192\\.168\\.|172\\.(1[6-9]|2\\d|3[01])\\.|127\\.)")

    private fun vpnErrors(vpn: VpnConfig): List<String> = buildList {
        vpn.tunnelDns.resolvers.filterNot { SetupScripts.isIpAddress(it) }.forEach {
            add("vpn.tunnel_dns.resolvers: '$it' is not an IP address")
        }
        val ports = listOf(vpn.port, vpn.port + 1, vpn.exitPort, vpn.exitPort + 1)
        if (ports.any { it !in 1..65535 } || ports.distinct().size != ports.size) {
            add("vpn.port and vpn.exit_port must be different ports, and each needs the next port up too")
        }
        // The devices of each node have their own part of the subnet, and the exits have its end.
        if (!vpn.clientSubnet.endsWith("/16")) {
            add("vpn.client_subnet must be a /16")
        }
    }

    /** Returns the errors in the fields of one node that go into scripts, SSH commands and Traefik rules. */
    fun nodeErrors(node: NodeConfig): List<String> = buildList {
        fun bad(what: String) = add("node ${node.id}: $what")
        if (!HOST.matches(node.host)) {
            bad("host '${node.host}' is not a hostname or an IP address")
        }
        if (!UNIX_USER.matches(node.sshUser)) {
            bad("ssh_user '${node.sshUser}' is not a valid user name")
        }
        if (node.sshPort !in 1..65535) {
            bad("ssh_port must be 1-65535")
        }
        if (node.sshKeyFile.isBlank() || node.sshKeyFile.any { it.isISOControl() }) {
            bad("ssh_key_file is not a valid path")
        }
        if (node.managementHost != null && !DNS_NAME.matches(node.managementHost)) {
            bad("management_host '${node.managementHost}' is not a hostname")
        }
        listOfNotNull(node.publicIpv4, node.publicIpv6).filterNot { SetupScripts.isIpAddress(it) }.forEach {
            bad("'$it' is not an IP address")
        }
        node.sshAllowFrom.filterNot { SSH_SOURCE.matches(it) }.forEach {
            bad("ssh_allow_from entry '$it' is not an IP address or CIDR")
        }
    }

    /** A hostname, an IPv4 address or an IPv6 address. */
    val HOST = Regex("^[A-Za-z0-9]([A-Za-z0-9.:-]{0,251}[A-Za-z0-9])?$")

    val DNS_NAME = Regex("^(?i)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$")

    private const val BACKUPS_KEPT = 10
    private const val STATUS_TITLE_MAX = 60
    private const val SAVED_HEADER =
        "# Managed by HomeGAP; edited from the dashboard. Previous version saved alongside as .bak-*\n"
    private val BACKUP_MODE = "600".toInt(8)
    private val CONFIG_MODE = "640".toInt(8)

    private val BUNNY_ROUTINGS = setOf("geolocation", "latency", "none")
    private val BUNNY_MONITORS = setOf("http", "ping", "none")

    /** The first label of the hostname of the speed test and of the status page. */
    private val HOST_LABEL = Regex("^[a-z][a-z0-9]{0,20}$")
    private const val MAX_PORT = 65535
    private val DASHBOARD_ACCESS = setOf("private", "public")
    private val SSO_MIDDLEWARE = Regex("^[A-Za-z0-9_.-]+@[A-Za-z0-9_.-]+$")
    private val HEADER_NAME = Regex("^[A-Za-z][A-Za-z0-9-]*$")
    private val CAA_ISSUER = Regex("^[a-z0-9.-]+$")
    private val PLAIN_HOSTNAME = Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$")

    val NODE_ID = Regex("^[a-z][a-z0-9-]{0,30}$")

    /** An IPv4 or IPv6 address, with or without a prefix length. The check is loose, and `ufw` checks the rest. */
    val SSH_SOURCE = Regex("""^(\d{1,3}(\.\d{1,3}){3}(/\d{1,2})?|[0-9a-fA-F:]*:[0-9a-fA-F:]*(/\d{1,3})?)$""")

    /** Linux user names HomeGAP creates or logs in as. */
    val UNIX_USER = Regex("^[a-z_][a-z0-9_-]{0,31}$")
}
