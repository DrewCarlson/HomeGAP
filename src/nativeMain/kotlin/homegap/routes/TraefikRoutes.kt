package homegap.routes

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import dev.zacsweers.metro.binding
import homegap.dashboard.DashboardAuth
import homegap.model.HomelabServices
import homegap.provision.HomelabTraefik
import homegap.trust.TrustedNodes
import homegap.reconcile.Controller
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.host
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get

/**
 * `/api/traefik/homelab`: dynamic configuration for the homelab Traefik's HTTP provider (see
 * [HomelabTraefik]). It is outside the dashboard token, because the homelab Traefik polls it
 * without one. [allowed] decides who can read it.
 */
@SingleIn(AppScope::class)
@ContributesIntoSet(scope = AppScope::class, binding = binding<OpenRoutingController>())
@Inject
class TraefikRoutes(private val controller: Controller) : OpenRoutingController {
    override fun init(parent: Route, auth: DashboardAuth) {
        parent.get(PATH) { homelab(auth) }
    }

    // The listener of the pages is plain HTTP on the network that Traefik shares with the orchestrator.
    @Suppress("HttpUrlsUsage")
    private suspend fun RoutingContext.homelab(auth: DashboardAuth) {
        val request = call.request
        val headers = request.headers
        val ok = allowed(
            auth = auth,
            authorization = headers[HttpHeaders.Authorization],
            peer = request.local.remoteAddress,
            forwarded = headers[HttpHeaders.XForwardedFor] != null || headers[HttpHeaders.Forwarded] != null,
            frontDoor = controller.frontDoorAddresses,
        )
        if (!ok) {
            call.respond(HttpStatusCode.Unauthorized)
            return
        }
        controller.providerRead()
        // Before the first plan, an empty configuration (Traefik keeps polling).
        val plan = controller.desired
        val config = controller.config
        // With the sign-in at home, its name is a name of the homelab and not of the nodes only.
        val atHome = controller.signInRouteAtHome
        val pageHosts = HomelabTraefik.pageHosts(config)
        // A name that this configuration sends to the orchestrator is not a name of the nodes only.
        val misdirected = plan
            ?.let { HomelabTraefik.nodeOnlyNames(it, config.signInHost.takeIf { !atHome }, controller.homelabRouters) }
            .orEmpty()
            .filter { it !in pageHosts }
        // Traefik reads this configuration from the orchestrator, so the same host has the pages.
        val origin = "http://${request.host()}:${config.speedtest.port}"
        val pages = HomelabTraefik.Pages(pageHosts, origin, privateStatus())
        val signIn = config.signInHost?.takeIf { atHome }?.let { HomelabTraefik.SignIn(it, SIGN_IN_URL) }
        val own = HomelabTraefik.Own(dashboardRoute(request.host()), joinRoute(), signIn)
        val answer = HomelabTraefik.dynamicConfig(misdirected, pages, own)
        call.respondText(answer.toString(), ContentType.Application.Json)
    }

    /** The route of the status page for VPN devices. The pass finds the private network of the front door. */
    private fun privateStatus(): HomelabTraefik.PrivateStatus? {
        val config = controller.config
        val range = controller.privateSourceRange?.takeIf { config.statusPage.enabled } ?: return null
        return HomelabTraefik.PrivateStatus(config.statusPage.autoHost(config.domain), range)
    }

    /** The route of the join, while the config has a trusted node and the join has a name of its own. */
    private fun joinRoute(): HomelabTraefik.Join? {
        val config = controller.config
        if (config.trustedNodes.isEmpty()) return null
        val host = TrustedNodes.joinHost(config, controller.desired) ?: return null
        return HomelabTraefik.Join(host, SIGN_IN_URL)
    }

    /**
     * The route of the dashboard, if the config gives it a name. A dashboard for VPN devices
     * only has a route after the pass finds the private network of the front door.
     */
    @Suppress("HttpUrlsUsage")
    private fun dashboardRoute(orchestratorHost: String): HomelabTraefik.Dashboard? {
        val config = controller.config
        val host = config.dashboard.publishedHost(config.domain) ?: return null
        val allowFrom = when {
            config.dashboard.publishedPrivately -> controller.privateSourceRange ?: return null
            else -> null
        }
        val url = "http://$orchestratorHost:${config.dashboard.port}"
        return HomelabTraefik.Dashboard(host, url, allowFrom, config.dashboard.sso)
    }

    companion object {
        const val PATH = "/api/traefik/homelab"

        /** The sign-in container, as the Traefik of the homelab reaches it on the network that they share. */
        @Suppress("HttpUrlsUsage")
        private const val SIGN_IN_URL = "http://${HomelabServices.SIGN_IN_CONTAINER}:${HomelabServices.SIGN_IN_PORT}"

        /**
         * The request carries the dashboard token, or it is the homelab Traefik's own poll. That
         * is a request whose sender is the front door container ([peer] in [frontDoor]) and that
         * Traefik did not forward for someone else: Traefik adds `X-Forwarded-For` to every
         * request it forwards (the dashboard itself is published through it), and a client cannot
         * remove it.
         */
        fun allowed(
            auth: DashboardAuth,
            authorization: String?,
            peer: String,
            forwarded: Boolean,
            frontDoor: Set<String>,
        ): Boolean = when {
            auth.matches(authorization?.removePrefix("Bearer ")?.takeIf { authorization.startsWith("Bearer ") }) -> true
            else -> !forwarded && peer in frontDoor
        }
    }
}
