package homegap.routes

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import dev.zacsweers.metro.binding
import homegap.api.ActionResponse
import homegap.config.ConfigLoader
import homegap.reconcile.Controller
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

/** The trusted nodes: the invite for a machine, the decision of the owner about its join, and the removal. */
@Suppress("unused") // The dependency graph creates this class.
@SingleIn(AppScope::class)
@ContributesIntoSet(scope = AppScope::class, binding = binding<RoutingController>())
@Inject
class TrustedRoutes(private val controller: Controller) : RoutingController {
    override fun init(parent: Route) {
        parent.route("/trusted") {
            get { call.respond(controller.refreshStatus().trustedNodes) }
            route("/{id}") {
                post("/invite") { call.respond(controller.inviteTrusted(nodeId())) }
                post("/accept") { call.respond(ActionResponse(true, controller.acceptTrusted(nodeId()))) }
                post("/decline") { call.respond(ActionResponse(true, controller.declineTrusted(nodeId()))) }
                delete { call.respond(ActionResponse(true, controller.removeTrusted(nodeId()))) }
            }
        }
    }

    private fun RoutingContext.nodeId(): String {
        val id = requireNotNull(call.parameters["id"]) { "id required" }
        require(ConfigLoader.NODE_ID.matches(id)) { "node id must match ${ConfigLoader.NODE_ID.pattern}" }
        return id
    }
}
