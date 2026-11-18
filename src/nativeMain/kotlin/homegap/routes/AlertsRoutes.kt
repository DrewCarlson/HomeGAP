package homegap.routes

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import dev.zacsweers.metro.binding
import homegap.api.ActionResponse
import homegap.api.AlertMuteRequest
import homegap.reconcile.Controller
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

/** The alerts: what is open, the channels with their last result, a test message and the mute. */
@Suppress("unused") // The dependency graph creates this class.
@SingleIn(AppScope::class)
@ContributesIntoSet(scope = AppScope::class, binding = binding<RoutingController>())
@Inject
class AlertsRoutes(private val controller: Controller) : RoutingController {
    override fun init(parent: Route) {
        parent.route("/alerts") {
            get { call.respond(controller.alerts.overview(controller.config.alerts)) }
            post("/test") {
                call.respond(controller.alerts.test(controller.config.alerts, call.request.queryParameters["channel"]))
            }
            post("/mute") {
                val minutes = call.receive<AlertMuteRequest>().minutes
                require(minutes in 0..MAX_MUTE_MINUTES) { "the mute is 0 to $MAX_MUTE_MINUTES minutes" }
                call.respond(ActionResponse(true, controller.muteAlerts(minutes)))
            }
        }
    }

    private companion object {
        /** One day. A longer mute hides a real outage. */
        const val MAX_MUTE_MINUTES = 24 * 60
    }
}
