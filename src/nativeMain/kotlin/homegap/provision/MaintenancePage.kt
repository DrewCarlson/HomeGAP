package homegap.provision

import homegap.brand.Brand
import homegap.model.NodeDesired
import homegap.model.SniRoute
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The page a node shows while the homelab is unreachable (its internet is down, or it is
 * restarting or updating), instead of an error.
 *
 * The page covers only names for which the node ends TLS: a service in `terminate` mode with the
 * page on, and the shared status and speed-test names. A passthrough name never gets the page,
 * because the node holds no certificate for it.
 *
 * A small `maintenance` service on each node checks every few seconds that the homelab answers
 * over the mesh, at the port of each service on the mesh address of the homelab. When no
 * address answers a few times in a row, it drops [routes] into Traefik's dynamic directory: one
 * HTTP router for the covered names, above every other router, that sends each request to the
 * service. The service answers with the page and a 503. When the homelab answers again, the
 * service removes the file. The service never changes the routing file of HomeGAP, so the
 * override can only add the page.
 *
 * For a passthrough name, the node holds no certificate, so it cannot show the page itself.
 * - With a trusted node that the node reaches, the override sends the stream to the trusted
 *   node over the mesh. The trusted node ends TLS with its own certificate and answers with the
 *   page. The node still reads nothing.
 * - Without one, the override closes the connection at once and does not end TLS. The browser
 *   then shows its error without a wait for a timeout.
 */
object MaintenancePage {
    const val SERVICE = "maintenance"
    const val PORT = 8090

    /** The name of the container of the service, which is its name for Traefik on the network of the stack. */
    const val CONTAINER = "homegap-maintenance"

    /** The directory on the node where HomeGAP writes the files of the service. Traefik does not watch it. */
    const val DIR = "config/maintenance"
    const val ROUTES = "$DIR/routes.yml"

    /** The file that the service adds to the dynamic directory of Traefik, and removes from it. */
    const val ACTIVE_NAME = "homegap-maintenance.yml"

    /** Above every other router of the node. */
    private const val PRIORITY = 1_000_000

    /** The override for the time that the node reaches a trusted node and not the homelab. */
    const val TRUSTED_ROUTES = "$DIR/routes-trusted.yml"
    private const val TRUSTED_ROUTES_NAME = "routes-trusted.yml"

    /** The port of a trusted node where its Traefik ends TLS for the names that the nodes pass through. */
    const val STAND_IN_PORT = 443

    const val PROBES = "$DIR/probe.json"
    private const val CLOSED_PORT = 9

    private const val NOTHING_TO_COVER =
        "# Managed by HomeGAP: nothing for the maintenance page to cover on this node.\n"
    private const val ROUTES_HEADER =
        "Managed by HomeGAP: added to Traefik by the maintenance service only while the homelab is unreachable."

    /**
     * The targets that the service checks: the port of each resource on the mesh address of the
     * homelab, with a name to send as SNI. The list is empty if there is nothing to cover. With
     * a trusted node ([NodeDesired.standIn]), `trusted` has its port, with a name that it serves.
     */
    fun probes(desired: NodeDesired): String = buildJsonObject {
        val covers = covers(desired)
        putJsonArray("targets") {
            if (covers) targets(desired).forEach { add(probeJson(it)) }
        }
        val standIn = standInProbe(desired)
        if (covers && standIn != null) putJsonArray("trusted") { add(probeJson(standIn)) }
    }.toString() + "\n"

    private fun probeJson(probe: Probe) = buildJsonObject {
        put("address", probe.address)
        put("sni", probe.sni)
    }

    /** The check of the trusted node, or null if the node has none or passes no name through. */
    private fun standInProbe(desired: NodeDesired): Probe? {
        val address = desired.standIn ?: return null
        val sni = passthroughProbes(desired).firstOrNull()?.sni ?: return null
        return Probe(sni, "$address:$STAND_IN_PORT")
    }

    /** A resource to check: its port on the mesh, with a name for SNI. */
    private class Probe(val sni: String, val address: String)

    private fun passthroughProbes(desired: NodeDesired): List<Probe> =
        desired.sniRoutes.mapNotNull { route ->
            val sni = route.exactHosts.firstOrNull { it !in route.excludeHosts }
                ?: route.wildcardOf?.let { "homegap-probe.$it" }
            val address = desired.meshTarget(route)?.address
            if (sni != null && address != null) Probe(sni, address) else null
        }

    private fun targets(desired: NodeDesired): List<Probe> {
        val passthrough = passthroughProbes(desired)
        val terminated = desired.httpResources
            .filter { it.ssl && it.fullDomain != null }
            .mapNotNull { resource ->
                val sni = resource.tlsServerName ?: resource.fullDomain!!.replace("*.", "homegap-probe.")
                desired.meshUrl(resource)?.let { Probe(sni, it) }
            }
        return passthrough + terminated
    }

    private fun covers(desired: NodeDesired): Boolean {
        val hasNames = desired.maintenanceHosts.isNotEmpty() || desired.sniRoutes.isNotEmpty()
        return hasNames && targets(desired).isNotEmpty()
    }

    /**
     * The Traefik override, or an empty file if there is nothing to cover. With [standIn], the
     * mesh address of a trusted node, a passthrough name goes there. Without it, the node closes
     * the connection.
     */
    fun routes(desired: NodeDesired, standIn: String? = null): String {
        val hosts = pageHosts(desired)
        if (!covers(desired)) return NOTHING_TO_COVER
        val passthrough = desired.sniRoutes.filter { desired.meshTarget(it) != null }
        // The trusted node has a status page that tells more than the page of the node.
        val status = standIn?.let { address -> desired.statusRedirect?.let { StatusAway(it.toList(), address) } }
        val root = buildJsonObject {
            if (hosts.isNotEmpty()) {
                putJsonObject("http") { putPageRoute(pageRule(desired), status) }
            }
            if (passthrough.isNotEmpty()) {
                // Nothing listens on the closed port, so Traefik closes the connection of the viewer.
                val server = standIn?.let { "$it:$STAND_IN_PORT" } ?: "127.0.0.1:$CLOSED_PORT"
                putJsonObject("tcp") { putAwayRoutes(passthrough, server) }
            }
        }
        return YamlEmitter.emit(root, ROUTES_HEADER)
    }

    /** The override that sends each passthrough name to the trusted node of [desired], or an empty file with none. */
    fun trustedRoutes(desired: NodeDesired): String =
        desired.standIn?.let { routes(desired, it) } ?: NOTHING_TO_COVER

    /** The name of the sign-in, if this node or a trusted node answers for it while the homelab is away. */
    private fun signInAway(desired: NodeDesired): String? = desired.exit?.control?.name ?: desired.signInAway?.name

    /** The names that get the page. The sign-in with a second place does not: the page hides that place. */
    private fun pageHosts(desired: NodeDesired): List<String> = desired.maintenanceHosts - setOfNotNull(signInAway(desired))

    /** The rule for the names that get the page. */
    private fun pageRule(desired: NodeDesired): String {
        val hosts = pageHosts(desired)
        val matches = hosts.map { host ->
            if (host.startsWith("*.")) {
                "HostRegexp(`${NodeTemplates.wildcardRegex(host.removePrefix("*."))}`)"
            } else {
                "Host(`$host`)"
            }
        }
        // The name of the node itself does not need the homelab.
        val own = listOfNotNull(desired.managementHost, signInAway(desired)).filter { it !in hosts }
        return "(${matches.joinToString(" || ")})" + own.joinToString("") { " && !Host(`$it`)" }
    }

    /** The names of the status page on a node, and the mesh address of the trusted node that serves it. */
    private class StatusAway(val hosts: List<String>, val address: String)

    /**
     * The HTTP router that sends the covered names to the page. With [status], the names of the
     * status page go to the trusted node, over the mesh: the node ends TLS for them.
     */
    @Suppress("HttpUrlsUsage") // The page is on the network of the stack of the node, and the mesh encrypts the other hop.
    private fun JsonObjectBuilder.putPageRoute(rule: String, status: StatusAway?) {
        putJsonObject("routers") {
            putJsonObject("homegap-maintenance") {
                putJsonArray("entryPoints") { add("websecure") }
                put("rule", rule)
                put("service", "homegap-maintenance")
                put("priority", PRIORITY)
                putJsonObject("tls") {}
            }
            if (status != null) {
                putJsonObject("homegap-status-away") {
                    putJsonArray("entryPoints") { add("websecure") }
                    put("rule", status.hosts.joinToString(" || ") { "Host(`$it`)" })
                    put("service", "homegap-status-away")
                    put("priority", PRIORITY + 1)
                    putJsonObject("tls") {}
                }
            }
        }
        putJsonObject("services") {
            putJsonObject("homegap-maintenance") { putLoadBalancer("url", "http://$CONTAINER:$PORT") }
            status?.let { putJsonObject("homegap-status-away") { putLoadBalancer("url", "http://${it.address}:${Trust.STATUS_PORT}") } }
        }
    }

    /** The TCP routers that send each passthrough name to [server] while the homelab is away. */
    private fun JsonObjectBuilder.putAwayRoutes(passthrough: List<SniRoute>, server: String) {
        putJsonObject("routers") {
            for (route in passthrough) {
                putJsonObject("${route.name}-unreachable") {
                    putJsonArray("entryPoints") { add("websecure") }
                    put("rule", NodeTemplates.sniRule(route))
                    put("service", "homegap-unreachable")
                    put("priority", route.priority + PRIORITY)
                    // The node does not end TLS here: it holds no certificate for these names.
                    putJsonObject("tls") { put("passthrough", true) }
                }
            }
        }
        putJsonObject("services") {
            putJsonObject("homegap-unreachable") { putLoadBalancer("address", server) }
        }
    }

    /** A load balancer with one server. [key] is `url` for HTTP and `address` for TCP. */
    private fun JsonObjectBuilder.putLoadBalancer(key: String, server: String) {
        putJsonObject("loadBalancer") {
            putJsonArray("servers") { add(buildJsonObject { put(key, server) }) }
        }
    }

    /** The service: a probe loop and a small HTTP server. It uses only the standard library. */
    val SCRIPT = $$"""
        |# Managed by HomeGAP: shows the maintenance page while the homelab is unreachable.
        |import concurrent.futures, http.server, json, os, shutil, socket, socketserver, ssl, threading, time
        |
        |DIR = "/maintenance"
        |DYNAMIC = "/dynamic"
        |ACTIVE = os.path.join(DYNAMIC, "$$ACTIVE_NAME")
        |INTERVAL, DOWN_AFTER, UP_AFTER = 2.0, 3, 2
        |
        |def log(msg):
        |    print(time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()), msg, flush=True)
        |
        |def load(name, default):
        |    try:
        |        with open(os.path.join(DIR, name)) as f:
        |            return json.load(f)
        |    except Exception:
        |        return default
        |
        |def handshake(address, sni):
        |    # A TCP service has host:port and carries TLS. An HTTP service has a URL.
        |    scheme, _, rest = address.rpartition("://")
        |    host, _, port = rest.rstrip("/").rpartition(":")
        |    try:
        |        with socket.create_connection((host.strip("[]"), int(port)), timeout=3) as raw:
        |            if scheme == "http":
        |                return True
        |            ctx = ssl.create_default_context()
        |            ctx.check_hostname = False
        |            ctx.verify_mode = ssl.CERT_NONE
        |            with ctx.wrap_socket(raw, server_hostname=sni):
        |                return True
        |    except Exception:
        |        return False
        |
        |def homelab_up(targets):
        |    # Up when any service reaches the homelab (a TLS handshake, or a connection for http).
        |    # The checks run side by side, so an unreachable homelab is noticed in one timeout.
        |    checks = [(t["address"], t["sni"]) for t in targets]
        |    if not checks:
        |        return False
        |    with concurrent.futures.ThreadPoolExecutor(len(checks)) as pool:
        |        return any(pool.map(lambda c: handshake(*c), checks))
        |
        |def activate(source):
        |    tmp = ACTIVE + ".tmp"
        |    shutil.copyfile(os.path.join(DIR, source), tmp)
        |    os.replace(tmp, ACTIVE)
        |
        |def current(source):
        |    # True if Traefik has the routes of the source file that HomeGAP wrote last.
        |    try:
        |        with open(ACTIVE, "rb") as a, open(os.path.join(DIR, source), "rb") as b:
        |            return a.read() == b.read()
        |    except OSError:
        |        return False
        |
        |def deactivate():
        |    try:
        |        os.remove(ACTIVE)
        |    except FileNotFoundError:
        |        pass
        |
        |def watch():
        |    down = os.path.exists(ACTIVE)
        |    fails = oks = 0
        |    # The trusted node shows the page for the names that this node passes through.
        |    stand_in = current("$$TRUSTED_ROUTES_NAME")
        |    stand_fails = stand_oks = 0
        |    while True:
        |        try:
        |            probe = load("probe.json", {})
        |            targets = probe.get("targets", [])
        |            trusted = probe.get("trusted", [])
        |            up = homelab_up(targets) if targets else True
        |            # The trusted node matters only while the homelab does not answer.
        |            if trusted and (down or not up):
        |                answers = homelab_up(trusted)
        |                stand_fails, stand_oks = (0, stand_oks + 1) if answers else (stand_fails + 1, 0)
        |                if not stand_in and stand_oks >= UP_AFTER:
        |                    stand_in = True
        |                elif stand_in and stand_fails >= DOWN_AFTER:
        |                    stand_in = False
        |            elif not trusted:
        |                stand_in = False
        |        except Exception as e:
        |            # A probe file that this version cannot read must not stop the watch.
        |            log(f"could not check the homelab: {e}")
        |            time.sleep(INTERVAL)
        |            continue
        |        fails, oks = (0, oks + 1) if up else (fails + 1, 0)
        |        source = "$$TRUSTED_ROUTES_NAME" if stand_in else "routes.yml"
        |        where = "the trusted node shows the page for the passthrough names" if stand_in else "passthrough names are closed"
        |        try:
        |            if not down and fails >= DOWN_AFTER:
        |                activate(source); down = True
        |                log(f"homelab unreachable: showing the maintenance page ({where})")
        |            elif down and oks >= UP_AFTER:
        |                deactivate(); down = False
        |                log("homelab reachable again: maintenance page removed")
        |            elif down and not current(source):
        |                activate(source)
        |                log(f"homelab still unreachable: {where}")
        |        except OSError as e:
        |            log(f"could not update {ACTIVE}: {e}")
        |        time.sleep(INTERVAL)
        |
        |class Page(http.server.BaseHTTPRequestHandler):
        |    protocol_version = "HTTP/1.1"
        |    server_version = "homegap"
        |    sys_version = ""
        |
        |    def answer(self, body):
        |        self.send_response(503)
        |        self.send_header("Content-Type", "text/html; charset=utf-8")
        |        self.send_header("Content-Length", str(len(body)))
        |        self.send_header("Cache-Control", "no-store")
        |        self.send_header("Retry-After", "30")
        |        self.send_header("Connection", "close")
        |        self.end_headers()
        |        return body
        |
        |    def do_GET(self):
        |        with open(os.path.join(DIR, "index.html"), "rb") as f:
        |            self.wfile.write(self.answer(f.read()))
        |
        |    def do_HEAD(self):
        |        with open(os.path.join(DIR, "index.html"), "rb") as f:
        |            self.answer(f.read())
        |
        |    do_POST = do_PUT = do_PATCH = do_DELETE = do_OPTIONS = do_GET
        |
        |    def log_message(self, *args):
        |        pass
        |
        |class Server(socketserver.ThreadingMixIn, http.server.HTTPServer):
        |    daemon_threads = True
        |    allow_reuse_address = True
        |
        |threading.Thread(target=watch, daemon=True).start()
        |log("maintenance page ready on :$$PORT")
        |Server(("0.0.0.0", $$PORT), Page).serve_forever()
        |""".trimMargin()

    /**
     * The page itself: static HTML and CSS, no scripts. It loads again every 30 seconds. The
     * HomeGAP emblem is only a small mark in the footer, and the page has no favicon, because
     * the visitor sees this page under the name of the site.
     */
    fun page(domain: String, node: String): String = $$"""
        |<!doctype html>
        |<html lang="en">
        |<head>
        |<meta charset="utf-8">
        |<meta name="viewport" content="width=device-width, initial-scale=1">
        |<meta http-equiv="refresh" content="30">
        |<meta name="robots" content="noindex">
        |<meta name="color-scheme" content="dark">
        |<meta name="darkreader-lock">
        |<title>Back shortly</title>
        |<style>
        |:root {
        |  --bg: #070A1F; --surface: #0A0E2A; --text: #E6E8F5; --text-2: #C3C8E6; --muted: #A9AFD6;
        |  --border: #1E2452; --warn: #FFC46B; --warn-soft: rgba(255, 196, 107, .12);
        |  --shadow: 0 24px 64px rgba(0, 0, 0, .5);
        |  --sans: ui-sans-serif, system-ui, -apple-system, "Segoe UI", Roboto, sans-serif;
        |  color-scheme: dark;
        |}
        |* { box-sizing: border-box; }
        |body {
        |  margin: 0; min-height: 100vh; display: grid; place-items: center; padding: 24px 16px;
        |  background-color: var(--bg); color: var(--text); font: 15px/1.6 var(--sans); -webkit-font-smoothing: antialiased;
        |  background-image: linear-gradient(#0C1131 1px, transparent 1px), linear-gradient(90deg, #0C1131 1px, transparent 1px); background-size: 32px 32px;
        |}
        |main {
        |  width: 100%; max-width: 440px; padding: 32px; border-radius: 14px;
        |  background: var(--surface); border: 1px solid var(--border); box-shadow: var(--shadow);
        |}
        |.status {
        |  display: inline-flex; align-items: center; gap: 8px; padding: 3px 10px; border-radius: 999px;
        |  background: var(--warn-soft); color: var(--warn); font-size: 12.5px; font-weight: 600;
        |}
        |.dot { width: 8px; height: 8px; border-radius: 50%; background: currentColor; animation: pulse 1.6s ease-in-out infinite; }
        |@keyframes pulse { 50% { opacity: .35; } }
        |@media (prefers-reduced-motion: reduce) { .dot { animation: none; } }
        |h1 { margin: 18px 0 8px; font-size: 24px; line-height: 1.25; letter-spacing: -.02em; }
        |p { margin: 0 0 12px; color: var(--text-2); }
        |footer {
        |  margin-top: 22px; padding-top: 14px; border-top: 1px solid var(--border);
        |  display: flex; justify-content: space-between; gap: 12px; flex-wrap: wrap; color: var(--muted); font-size: 12.5px;
        |}
        |.by { display: inline-flex; align-items: center; gap: 6px; }
        |.hg-mark { width: 14px; height: 14px; flex: none; }
        |</style>
        |</head>
        |<body>
        |<main>
        |  <span class="status"><span class="dot"></span>Temporarily unavailable</span>
        |  <h1>Back shortly</h1>
        |  <p>$${escape(domain)} can't be reached right now. It is most likely restarting or being updated, and should be back in a few minutes.</p>
        |  <p>This page checks again every 30 seconds and shows the site as soon as it returns.</p>
        |  <footer><span>$${escape(domain)}</span><span class="by">$${Brand.MARK_SVG}Served by $${escape(node)}</span></footer>
        |</main>
        |</body>
        |</html>
        |""".trimMargin()

    private fun escape(text: String) =
        text.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
}
