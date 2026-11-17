package homegap.presentation

import homegap.presentation.data.AlwaysVisible
import homegap.api.AccessDeviceDto
import homegap.api.TrustedCertificateDto
import homegap.api.TrustedJoinRequestDto
import homegap.api.TrustedNodeDto
import homegap.api.AccessOverviewDto
import homegap.api.AccessRoleDto
import homegap.api.AccessUserDto
import homegap.api.AttentionItemDto
import homegap.api.Health
import homegap.api.LogEntryDto
import homegap.api.LogLevel
import homegap.api.ServerEvent
import homegap.api.NodeUpdateDto
import homegap.api.SpeedTestOverview
import homegap.presentation.access.AccessScreenModel
import homegap.presentation.access.AccessScreenPresenter
import homegap.presentation.access.AccessScreenProps
import homegap.presentation.activity.ActivityScreenModel
import homegap.presentation.activity.ActivityScreenPresenter
import homegap.presentation.activity.ActivityScreenProps
import homegap.presentation.activity.foldIdlePasses
import homegap.presentation.app.AppPresenter
import homegap.presentation.app.AppProps
import homegap.presentation.config.ConfigScreenPresenter
import homegap.presentation.config.ConfigScreenProps
import homegap.presentation.data.ActionRunner
import homegap.presentation.data.ControllerSession
import homegap.presentation.dns.DnsScreenPresenter
import homegap.presentation.addnode.*
import homegap.presentation.nodes.NodesScreenModel
import homegap.presentation.nodes.NodesScreenPresenter
import homegap.presentation.nodes.NodesScreenProps
import homegap.presentation.nodes.TrustedNodeActions
import homegap.presentation.overview.OverviewScreenModel
import homegap.presentation.overview.OverviewScreenPresenter
import homegap.presentation.overview.OverviewScreenProps
import homegap.presentation.overview.edgesSentence
import homegap.presentation.routing.Location
import homegap.presentation.services.ServiceActions
import homegap.presentation.nodes.NodeActions
import homegap.presentation.data.Confirmations
import homegap.presentation.routing.Route
import homegap.presentation.routing.Router
import homegap.presentation.services.ServicesScreenPresenter
import homegap.presentation.speedtest.PhaseState
import homegap.presentation.speedtest.SpeedTestScreenModel
import homegap.presentation.speedtest.SpeedTestScreenPresenter
import homegap.presentation.speedtest.SpeedTestScreenProps
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class PresenterTest {
    private class Graph(scope: CoroutineScope, val api: FakeControllerApi = FakeControllerApi()) {
        val session = ControllerSession(api, AlwaysVisible)
        val actions = ActionRunner(session, api, scope)
        val tokens = FakeTokenStore()
        val preferences = FakePreferences()
        val confirmations = Confirmations()
        val pausedGuard = homegap.presentation.data.PausedGuard(session, api, actions, confirmations)
        val relocation = homegap.presentation.nodes.NodeRelocation()
        val terminals = homegap.presentation.terminal.TerminalSessions(api, actions, confirmations, preferences, scope)
        val nodeActions = NodeActions(api, actions, confirmations, pausedGuard, relocation, terminals)
        val serviceActions = ServiceActions(api, actions, confirmations)
        val nodes = NodesScreenPresenter(nodeActions, TrustedNodeActions(api, actions, confirmations))
        val speedTest = SpeedTestScreenPresenter(api, session, actions, FakeTimeFormatter, scope)
        val activity = ActivityScreenPresenter(session, api, FakeTimeFormatter)
        val addNode = AddNodeScreenPresenter(api, session, AddNodeWizardStore(preferences), actions, scope)
        val access = AccessScreenPresenter(api, session, actions, confirmations, scope)
        val overview = OverviewScreenPresenter(preferences, nodeActions, serviceActions, FakeTimeFormatter)
        val app = AppPresenter(
            session = session,
            actions = actions,
            confirmations = confirmations,
            pausedGuard = pausedGuard,
            api = api,
            tokens = tokens,
            clock = FixedClock,
            appScope = scope,
            overview = overview,
            nodes = nodes,
            services = ServicesScreenPresenter(serviceActions),
            dns = DnsScreenPresenter(api, actions),
            certificates = homegap.presentation.certificates.CertificatesScreenPresenter(api, actions, confirmations, FakeTimeFormatter),
            zoneRecords = homegap.presentation.zone.ZoneRecordsScreenPresenter(homegap.presentation.zone.ControllerZoneRecordsApi(api), actions, confirmations),
            speedTest = speedTest,
            access = access,
            activity = activity,
            config = ConfigScreenPresenter(api),
            diagnostics = homegap.presentation.diagnostics.DiagnosticsScreenPresenter(api),
            locations = homegap.presentation.locations.LocationsScreenPresenter(api, actions, confirmations),
            addNode = { AddNodeScreenPresenter(api, session, AddNodeWizardStore(preferences), actions, scope) },
            nodeLocation = homegap.presentation.nodes.NodeLocationPresenter(relocation, api, actions),
            terminal = homegap.presentation.terminal.TerminalPresenter(terminals),
            terminals = terminals,
        )
    }

    private val TestScope.graph get() = Graph(backgroundScope)

    private class RecordingRouter : Router {
        val routes = mutableListOf<Route>()
        override fun open(location: Location) {
            routes += location.route
        }
    }

    @Test
    fun overviewCountsHealthPerArea() = runTest {
        val g = graph
        val status = snapshot(nodes = listOf(node("a1"), node("b1", Health.DOWN)))
        val model = present(g.overview, OverviewScreenProps(status, NOW)).value
        val nodes = model.gauges.first { it.label == "Nodes healthy" }
        assertEquals("1 / 2", nodes.value)
        assertEquals(Health.DEGRADED, nodes.health)
        assertEquals(Health.UNKNOWN, model.gauges.first { it.label == "DNS healthy" }.health, "nothing to count")
        assertEquals(listOf("a1", "b1"), model.edges.map { it.id })
        assertEquals("1 of 2 nodes serves.", model.head.headline)
    }

    @Test
    fun speedBarsScaleToTheNextGigabitOfEachNode() {
        assertEquals(1000.0, homegap.presentation.speedtest.barScaleMbps(200.0, 180.0))
        assertEquals(2000.0, homegap.presentation.speedtest.barScaleMbps(1200.0, 900.0))
        assertEquals(1000.0, homegap.presentation.speedtest.barScaleMbps(null, null))
    }

    @Test
    fun aWarningOnAnEdgeIsNotAnOutageInTheHeadline() {
        val nodes = listOf(node("a1", Health.DEGRADED), node("b1", Health.DEGRADED))
        assertEquals("2 of 2 nodes serve, 2 with a warning.", edgesSentence(nodes))
    }

    @Test
    fun passesThatChangeNothingFoldIntoTheNewest() {
        fun pass(seq: Long, changes: Int) = LogEntryDto(
            time = seq,
            domain = "controller",
            level = LogLevel.INFO,
            message = "pass complete",
            seq = seq,
            fields = mapOf("changes" to changes.toString(), "errors" to "0", "duration_ms" to "10"),
        )
        val warning = LogEntryDto(time = 3, domain = "dns", level = LogLevel.WARN, message = "slow", seq = 3)
        val folded = foldIdlePasses(listOf(pass(6, 0), pass(5, 0), pass(4, 1), warning, pass(2, 0)))
        assertEquals(listOf(6L to 2, 4L to 1, 3L to 1, 2L to 1), folded.map { (entry, passes) -> entry.seq to passes })
    }

    @Test
    fun aPauseAsksFirstAndAResumeDoesNot() = runTest {
        val g = graph
        g.nodeActions.togglePause(id = "a1", paused = false)
        testScheduler.runCurrent()
        assertEquals("Pause a1?", g.confirmations.pending.value?.model?.title)
        assertEquals(emptyList(), g.api.calls)
        g.confirmations.resolve(confirmed = true)
        g.nodeActions.togglePause(id = "a1", paused = true)
        testScheduler.runCurrent()
        assertEquals(2, g.api.calls.size)
    }

    @Test
    fun theOwnerInvitesAMachineAndAcceptsItWithTheCheckCode() = runTest {
        val g = graph
        val empty = present(g.nodes, NodesScreenProps(snapshot(nodes = listOf(node("a1"))), NOW))
        assertTrue(empty.value.trusted.rows.isEmpty())
        assertFalse(empty.value.trusted.add.enabled)
        empty.value.trusted.onNewId("guard")
        val named = empty.first { it.trusted.add.enabled }
        named.trusted.add.onClick!!()
        val invited = empty.first { it.trusted.invite != null }.trusted.invite!!
        assertEquals("guard", invited.node)
        assertTrue(invited.command.endsWith("| sh"))
        assertContains(g.api.calls, "invite-trusted guard")

        val request = TrustedJoinRequestDto(at = NOW - 60_000, from = "203.0.113.50", checkCode = "acid acorn actor agent alarm album")
        val asked = snapshot(nodes = listOf(node("a1"))).copy(trustedNodes = listOf(TrustedNodeDto("guard", "asked", request = request)))
        val panel = present(g.nodes, NodesScreenProps(asked, NOW)).value.trusted
        // The config has its one trusted node, so the field for a new one is gone.
        assertNull(panel.newId)
        val row = panel.rows.single()
        assertEquals("a machine asks to join", row.status)
        assertEquals(request.checkCode, row.checkCode)
        assertEquals(listOf("Accept", "Decline", "Remove"), row.actions.map { it.label })

        row.actions.first().onClick!!()
        val question = assertNotNull(g.confirmations.pending.value).model
        assertTrue(question.consequences.any { request.checkCode in it })
        assertFalse(g.api.calls.contains("trusted guard accept"), "nothing happens before the owner confirms")
        g.confirmations.resolve(true)
        testScheduler.runCurrent()
        assertContains(g.api.calls, "trusted guard accept")
    }

    @Test
    fun aTrustedNodeThatJoinedShowsItsCarrierAndItsCertificate() = runTest {
        val g = graph
        val joined = TrustedNodeDto(
            id = "guard",
            state = "joined",
            meshAddress = "10.77.0.2",
            reachedAt = NOW,
            reachable = true,
            via = "a1",
            certificate = TrustedCertificateDto("issued", listOf("*.x"), installed = true),
        )
        val status = snapshot(nodes = listOf(node("a1"))).copy(trustedNodes = listOf(joined))
        val row = present(g.nodes, NodesScreenProps(status, NOW)).value.trusted.rows.single()
        assertEquals("answers", row.status)
        assertEquals(Health.OK, row.health)
        assertEquals("10.77.0.2 · through a1", row.detail)
        assertEquals("installed", row.certificate)
        assertEquals(listOf("Remove"), row.actions.map { it.label })

        val away = status.copy(trustedNodes = listOf(joined.copy(reachable = false, reachedAt = NOW - 120_000)))
        val silent = present(g.nodes, NodesScreenProps(away, NOW)).value.trusted.rows.single()
        assertEquals("no answer", silent.status)
        assertEquals(Health.DEGRADED, silent.health)
    }

    @Test
    fun overviewSelectsAnEdgeIntoTheInspector() = runTest {
        val g = graph
        val status = snapshot(nodes = listOf(node("a1"), node("b1")))
        val model = present(g.overview, OverviewScreenProps(status, NOW, selection = "b1")).value
        assertEquals("b1", model.inspector?.title)
        assertNull(present(g.overview, OverviewScreenProps(status, NOW, selection = "nowhere")).value.inspector)
    }

    @Test
    fun changeLocationOpensFromTheOverviewInspectorLikeOnNodes() = runTest {
        val g = graph
        g.session.refresh()
        val models = present(g.app, AppProps(Route.Overview, RecordingRouter(), selection = "a1"))
        val model = models.first { it.screen != null }
        val inspector = assertNotNull(model.screen?.inspector)
        val nodesInspector = present(g.nodes, NodesScreenProps(g.session.status.value!!, NOW, selection = "a1")).value.inspector
        assertEquals(nodesInspector?.actions?.map { it.label }, inspector.actions.map { it.label })
        assertNull(model.nodeLocation)

        inspector.actions.single { it.label == "Change location" }.onClick!!()
        val opened = models.first { it.nodeLocation != null }.nodeLocation!!
        assertEquals("a1", opened.nodeId)
        opened.onCancel()
        assertNull(models.first { it.nodeLocation == null }.nodeLocation)
    }

    @Test
    fun appWaitsForTheFirstSnapshotThenRendersTheRoutedScreen() = runTest {
        val g = graph
        val router = RecordingRouter()
        val models = present(g.app, AppProps(Route.Nodes, router))
        val loading = models.value
        assertTrue(loading.isLoading)
        assertNull(loading.header)

        g.session.refresh()
        val ready = models.first { it.screen != null }
        assertIs<NodesScreenModel>(ready.screen)
        assertEquals(Route.Nodes, ready.nav.single { it.selected }.route)
        assertEquals("Synced 12s ago", ready.header?.pass?.text)

        ready.onNavigate(Route.Dns)
        assertEquals(listOf(Route.Dns), router.routes)
    }

    @Test
    fun signOutRemovesTheTokenAndAsksForItAgain() = runTest {
        val g = graph
        g.tokens.token = "s3cret"
        val models = present(g.app, AppProps(Route.Nodes, RecordingRouter()))
        g.session.refresh()
        val ready = models.first { it.header != null }

        ready.header?.onSignOut?.invoke()
        val signedOut = models.first { it.connection?.signInRequired == true }
        assertNull(g.tokens.token)
        assertNull(signedOut.header, "the data of the controller is gone")
        assertEquals("", signedOut.connection?.tokenPrompt?.value)
    }

    @Test
    fun appFlagsTabsAndHoldsRollouts() = runTest {
        val g = graph
        val failed = node("a1", Health.DOWN, update = NodeUpdateDto("failed", "boom", NOW - 60_000, rolledBack = true))
        g.api.statusValue = snapshot(nodes = listOf(failed, node("b1", waiting = "rollout held: a1 failed")), paused = true).copy(
            attention = listOf(AttentionItemDto("node:a1:down", Health.DOWN, "a1 is down", since = NOW, route = "nodes", selection = "a1")),
        )
        g.session.refresh()
        val model = present(g.app, AppProps(Route.Overview, RecordingRouter())).first { it.screen != null }

        assertEquals(setOf(Route.Nodes), model.nav.filter { it.needsAttention }.map { it.route }.toSet())
        assertIs<OverviewScreenModel>(model.screen)
        assertEquals(1, model.banners.size, "global pause banner")
        val rollout = assertNotNull(model.rollout)
        assertEquals(listOf("a1"), rollout.failedNodes)
        assertTrue("rolled back" in rollout.summary && "Waiting: b1." in rollout.summary, rollout.summary)

        rollout.onSkip("a1")
        assertEquals("Skip the update on a1?", g.confirmations.pending.value?.model?.title)
        g.confirmations.resolve(confirmed = true)
        model.header!!.onTogglePause()
        testScheduler.runCurrent()
        assertEquals(listOf("skip a1", "pause global null false"), g.api.calls)
    }

    @Test
    fun wizardWalksFromFreshServerToSetupJob() = runTest {
        val g = graph
        var finished = false
        val models = present(g.addNode, AddNodeScreenProps(existingNodeIds = setOf("a1")) { finished = true })
        fun send(event: WizardEvent) = models.value.onEvent(event)
        suspend fun advanceTo(step: WizardStep) = models.first { it.step == step }

        // Server: invalid input blocks and explains.
        send(WizardEvent.Edit(WizardField.NodeId, "a1"))
        send(WizardEvent.Next)
        val blocked = models.first { it.errors.isNotEmpty() }
        assertTrue(blocked.errors.any { "already exists" in it } && blocked.errors.any { "public IP" in it }, blocked.errors.toString())
        send(WizardEvent.Edit(WizardField.NodeId, "eu1"))
        send(WizardEvent.Edit(WizardField.Host, "203.0.113.30"))
        send(WizardEvent.Edit(WizardField.Region, "EU"))
        send(WizardEvent.Next)
        advanceTo(WizardStep.Login)

        // Login: continuing needs a successful test of exactly these credentials.
        send(WizardEvent.Edit(WizardField.Password, "hunter2"))
        send(WizardEvent.Next)
        assertTrue(models.first { it.errors.isNotEmpty() }.errors.any { "Test the connection" in it })
        send(WizardEvent.TestConnection)
        val tested = models.first { it.connection != null }
        assertEquals("Connected to ubuntu 24.04 (x86_64)", tested.connection?.headline)
        send(WizardEvent.Edit(WizardField.Password, "changed"))
        assertNull(models.first { it[WizardField.Password] == "changed" }.connection, "editing the login invalidates the test")
        send(WizardEvent.TestConnection)
        models.first { it.connection != null }
        send(WizardEvent.Next)
        advanceTo(WizardStep.Access)

        // Access: a key is required; root login can only be disabled for a non-root user.
        send(WizardEvent.Next)
        assertTrue(models.first { it.errors.isNotEmpty() }.errors.any { "SSH key" in it })
        send(WizardEvent.CreateKey)
        assertEquals("SHA256:key", models.first { it.key != null }.key?.fingerprint)
        send(WizardEvent.Next)
        advanceTo(WizardStep.Firewall)

        // Firewall: restricting SSH starts from the address the server saw; an uncovered list warns.
        send(WizardEvent.Toggle(WizardToggle.RestrictSsh, true))
        assertEquals("198.51.100.7", models.first { it.has(WizardToggle.RestrictSsh) }[WizardField.AllowFrom])
        send(WizardEvent.Edit(WizardField.AllowFrom, "10.0.0.0/8"))
        assertTrue(models.first { it[WizardField.AllowFrom] == "10.0.0.0/8" }.notices.any { "not covered" in it.text })
        send(WizardEvent.Edit(WizardField.AllowFrom, "198.51.100.0/24"))
        assertTrue(models.first { it[WizardField.AllowFrom] == "198.51.100.0/24" }.notices.none { "not covered" in it.text })
        send(WizardEvent.Next)
        advanceTo(WizardStep.Review)

        // Run: the request carries everything, and the job is followed (from the event stream) until it finishes.
        send(WizardEvent.Run)
        models.first { it.job?.running == true }
        g.session.onEvent(
            ServerEvent.Job(
                homegap.api.SetupJobDto(
                    id = "job1",
                    nodeId = "eu1",
                    state = "succeeded",
                    startedAt = NOW,
                    steps = listOf(homegap.api.SetupStepDto("connect", "Connect as root", "ok")),
                )
            )
        )
        val done = models.first { it.job?.succeeded == true }
        val request = assertNotNull(g.api.lastSetup)
        assertEquals("homegap", request.createUser)
        assertEquals("homegap", request.node.sshUser)
        assertEquals("/data/ssh/eu1_ed25519", request.keyFile)
        assertEquals("changed", request.login.password)
        assertEquals(listOf("198.51.100.0/24"), request.sshAllowFrom)
        assertTrue(request.disableRootLogin && request.disablePasswordLogin && request.configureFirewall)
        assertEquals("", done[WizardField.Password], "the password is dropped once setup succeeded")

        send(WizardEvent.Finish)
        assertTrue(finished, "finishing leaves the wizard; the next one is a new instance")
    }

    @Test
    fun wizardSendsThePasswordOnlyAfterTheHostKeyIsConfirmed() = runTest {
        val g = graph
        g.api.unrecordedHostKey = "SHA256:new"
        val models = present(g.addNode, AddNodeScreenProps(existingNodeIds = emptySet()) {})
        fun send(event: WizardEvent) = models.value.onEvent(event)

        send(WizardEvent.Edit(WizardField.NodeId, "eu1"))
        send(WizardEvent.Edit(WizardField.Host, "203.0.113.30"))
        send(WizardEvent.Edit(WizardField.Region, "EU"))
        send(WizardEvent.Next)
        models.first { it.step == WizardStep.Login }
        send(WizardEvent.Edit(WizardField.Password, "hunter2"))

        // The first test only fetches the fingerprint, which is not shown as a failure.
        send(WizardEvent.TestConnection)
        val unconfirmed = assertNotNull(models.first { it.connection != null }.connection)
        assertTrue(unconfirmed.hostKeyUnconfirmed && !unconfirmed.ok)
        assertEquals("Check the server's fingerprint", unconfirmed.headline)
        assertNull(unconfirmed.error)
        assertTrue("Compare this fingerprint" in unconfirmed.note.orEmpty())
        assertEquals(listOf(ReviewLine("Host key", "SHA256:new")), unconfirmed.facts)
        assertNull(g.api.logins.single().hostKeyFingerprint)
        send(WizardEvent.Next)
        assertTrue(models.first { it.errors.isNotEmpty() }.errors.any { "Confirm the server's fingerprint" in it })

        // Confirming repeats the test with the same login and the fingerprint.
        send(WizardEvent.ConfirmHostKey)
        val connected = assertNotNull(models.first { it.connection?.ok == true }.connection)
        assertFalse(connected.hostKeyUnconfirmed)
        assertEquals(g.api.logins[0].copy(hostKeyFingerprint = "SHA256:new"), g.api.logins[1])

        // Another port is another server: its key needs its own confirmation.
        send(WizardEvent.Edit(WizardField.Port, "2222"))
        assertNull(models.first { it[WizardField.Port] == "2222" }.connection)
        send(WizardEvent.TestConnection)
        assertTrue(models.first { it.connection != null }.connection?.hostKeyUnconfirmed == true)
        assertNull(g.api.logins.last().hostKeyFingerprint)
        send(WizardEvent.ConfirmHostKey)
        models.first { it.connection?.ok == true }

        // The setup request carries the confirmed fingerprint.
        send(WizardEvent.Next)
        models.first { it.step == WizardStep.Access }
        send(WizardEvent.CreateKey)
        models.first { it.key != null }
        send(WizardEvent.Next)
        send(WizardEvent.Next)
        models.first { it.step == WizardStep.Review }
        send(WizardEvent.Run)
        models.first { it.job != null }
        assertEquals("SHA256:new", g.api.lastSetup?.login?.hostKeyFingerprint)
    }

    @Test
    fun wizardNeedsNoHostKeyConfirmationForAKeyLogin() = runTest {
        val g = graph
        g.api.unrecordedHostKey = "SHA256:new"
        val models = present(g.addNode, AddNodeScreenProps(existingNodeIds = emptySet()) {})
        fun send(event: WizardEvent) = models.value.onEvent(event)

        send(WizardEvent.Edit(WizardField.Host, "203.0.113.30"))
        send(WizardEvent.ChooseAuth(AuthMethod.Key))
        send(WizardEvent.Edit(WizardField.LoginKeyFile, "/data/ssh/provider"))
        send(WizardEvent.TestConnection)
        assertTrue(models.first { it.connection != null }.connection?.ok == true)
    }

    @Test
    fun anUndoToastStaysWhileOtherMessagesArrive() = runTest {
        val g = graph
        fun texts() = g.actions.toasts.value.map { it.text }
        fun removeNode(undo: String) {
            g.actions.run("Remove") { homegap.api.ActionResponse(ok = true, message = "Removed $undo", undo = undo) }
        }

        removeNode("u1")
        g.actions.toasts.first { it.isNotEmpty() }
        g.actions.notify("first")
        g.actions.notify("second")
        assertEquals(listOf("Removed u1", "second"), texts(), "a plain message replaces only the plain one before it")

        // Used: the toast goes away and the undo runs once.
        val used = g.actions.toasts.value.first()
        assertEquals("Undo", used.actionLabel)
        assertNotNull(used.action).invoke()
        g.actions.toasts.first { toasts -> toasts.any { it.text == "ok: undo u1" } }
        assertEquals(listOf("ok: undo u1"), texts())
        assertEquals(1, g.api.calls.count { it == "undo u1" })

        // Dismissed: the toast goes away and nothing is undone.
        removeNode("u2")
        val dismissed = g.actions.toasts.first { toasts -> toasts.any { it.action != null } }.first { it.action != null }
        assertNotNull(dismissed.dismiss).invoke()
        assertTrue(g.actions.toasts.value.none { it.action != null })
        assertFalse("undo u2" in g.api.calls)

        // Timed out: it outlives a plain message, then goes away by itself.
        removeNode("u3")
        g.actions.toasts.first { toasts -> toasts.any { it.action != null } }
        g.actions.notify("later")
        assertEquals(listOf("Removed u3", "later"), texts())
        delay(6.seconds)
        assertEquals(listOf("Removed u3"), texts())
        delay(30.seconds)
        assertEquals(emptyList(), texts())
    }

    @Test
    fun wizardNamesTheFieldOfEachProblem() {
        fun server(vararg values: Pair<WizardField, String>) = AddNodeValidation.problems(
            draft = AddNodeDraft(values = mapOf(WizardField.NodeId to "eu1", WizardField.Port to "22") + values),
            step = WizardStep.Server,
            existingNodeIds = emptySet(),
        )
        assertEquals(listOf(WizardField.Host), server(WizardField.Host to "999.1.1").map { it.field })
        assertEquals(listOf(WizardField.Host), server(WizardField.Host to "300.1.1.1").map { it.field })
        assertEquals(emptyList(), server(WizardField.Host to "203.0.113.30"))
        assertEquals(emptyList(), server(WizardField.Host to "eu1.example.net"))
        val place = server(WizardField.Host to "eu1.example.net", WizardField.Latitude to "abc", WizardField.Longitude to "8.7")
        assertEquals(listOf(WizardField.Latitude), place.map { it.field }, "only the wrong coordinate is named")
    }

    @Test
    fun wizardTakesANewSshPortThatIsNotThePortOfTheLogin() {
        fun access(port: String) = AddNodeValidation.problems(
            draft = AddNodeDraft(values = mapOf(WizardField.Port to "22", WizardField.NewPort to port)),
            step = WizardStep.Access,
            existingNodeIds = emptySet(),
        ).filter { it.field == WizardField.NewPort }
        assertEquals(emptyList(), access(""), "an empty field keeps the port")
        assertEquals(emptyList(), access("2222"))
        assertEquals(1, access("22").size, "the server already uses this port")
        assertEquals(1, access("70000").size)
        assertEquals(1, access("ssh").size)
        assertEquals(2222, AddNodeValidation.newPort(AddNodeDraft(values = mapOf(WizardField.NewPort to " 2222 "))))
        assertEquals(null, AddNodeValidation.newPort(AddNodeDraft()))
    }

    @Test
    fun wizardRefusesToDisableRootLoginForRoot() = runTest {
        val draft = AddNodeDraft(toggles = setOf(WizardToggle.DisableRootLogin), values = mapOf(WizardField.LoginUser to "root"))
        assertTrue(AddNodeValidation.errors(draft, WizardStep.Access, emptySet()).any { "Root login" in it })
        assertTrue(AddNodeValidation.covers(listOf("10.1.0.0/16"), "10.1.2.3"))
        assertFalse(AddNodeValidation.covers(listOf("10.1.0.0/16"), "10.2.0.1"))
    }

    @Test
    fun activityFiltersTheStreamedLogAndStartsOverAfterARestart() = runTest {
        val g = graph
        fun log(vararg entries: LogEntryDto) =
            g.session.onEvent(ServerEvent.Log(entries.toList()))
        log(LogEntryDto(1, "dns", LogLevel.INFO, "a", seq = 1), LogEntryDto(2, "nodes", LogLevel.CHANGE, "b", seq = 2))

        val models = present(g.activity, ActivityScreenProps())
        assertEquals(listOf("b", "a"), models.value.entries.map { it.message }, "newest first")
        models.value.onDomain("dns")
        val filtered: ActivityScreenModel = models.first { it.domain == "dns" }
        assertEquals(listOf("a"), filtered.entries.map { it.message })

        log(LogEntryDto(3, "dns", LogLevel.INFO, "after restart", seq = 1))
        assertEquals(listOf("after restart"), g.session.log.value.map { it.message })
    }

    @Test
    fun diagnosticsFetchesTheChosenNodesLogsAndBundle() = runTest {
        val g = graph
        val status = snapshot(nodes = listOf(node("a1"), node("b1")))
        val models = present(homegap.presentation.diagnostics.DiagnosticsScreenPresenter(g.api), homegap.presentation.diagnostics.DiagnosticsScreenProps(status))
        assertEquals("a1", models.value.node, "the first node until one is chosen")
        models.value.onSelectNode("b1")
        models.first { it.node == "b1" }.onSelectService("haproxy")
        models.first { it.service == "haproxy" }.onSelectSince("6h")
        models.first { it.since == "6h" }.onShowLogs()
        val logs = models.first { it.output != null }
        assertEquals("haproxy logs", logs.output?.title)
        assertTrue("logs b1 haproxy 6h 2000" in g.api.calls)
        logs.onRunDiagnostics()
        models.first { it.output?.title == "Diagnostics" }
        assertTrue("diagnostics b1" in g.api.calls)
    }

    @Test
    fun speedTestRunsWithTheChosenStreamCount() = runTest {
        val g = graph
        val disabled = present(g.speedTest, SpeedTestScreenProps(NOW)).first { it != SpeedTestScreenModel.Loading }
        assertEquals(SpeedTestScreenModel.Disabled, disabled)

        val enabled = graph
        enabled.api.speedtestValue = SpeedTestOverview(enabled = true, nodes = listOf("a1"), streams = 4)
        val models = present(enabled.speedTest, SpeedTestScreenProps(NOW))
        val ready = models.first { it is SpeedTestScreenModel.Ready } as SpeedTestScreenModel.Ready
        assertEquals(4, ready.streams)
        assertNull(ready.nodeTests.single().metrics)
        ready.onSelectStreams(8)
        val eight = models.first { (it as? SpeedTestScreenModel.Ready)?.streams == 8 } as SpeedTestScreenModel.Ready
        eight.onRunTest("a1")
        enabled.actions.toasts.first { it.isNotEmpty() }
        assertEquals(listOf("test a1 8"), enabled.api.calls)
        assertEquals("a1: 250 Mb/s down, 40.0 Mb/s up, 170.0 ms ping", enabled.actions.toasts.value.single().text)
    }

    @Test
    fun speedTestRunsEveryNodeInTurnAndShowsTheRunningTest() = runTest {
        val g = graph
        g.api.speedtestValue = SpeedTestOverview(enabled = true, nodes = listOf("a1", "b1"), streams = 4)
        val models = present(g.speedTest, SpeedTestScreenProps(NOW))
        val ready = models.first { it is SpeedTestScreenModel.Ready } as SpeedTestScreenModel.Ready
        assertEquals("Test all nodes", ready.allButtonText)
        assertNull(ready.live)
        // A test running anywhere shows on the gauge, pushed by the event stream.
        g.session.onEvent(ServerEvent.SpeedTestLive(homegap.api.SpeedTestLiveDto("a1", "download", pingMs = 170.0, mbps = 180.0, mbpsSamples = listOf(90.0, 180.0))))
        assertEquals("180", (models.first { (it as? SpeedTestScreenModel.Ready)?.live != null } as SpeedTestScreenModel.Ready).live?.value)
        ready.onRunAll()
        g.actions.toasts.first { it.isNotEmpty() }
        assertEquals(listOf("speed run 4"), g.api.calls, "the orchestrator runs the nodes one at a time")
    }

    @Test
    fun theLiveGaugeShowsTheCurrentPhase() {
        assertEquals(250.0, homegap.presentation.speedtest.gaugeScale(180.0))
        assertEquals(10.0, homegap.presentation.speedtest.gaugeScale(0.0))
        assertEquals(10000.0, homegap.presentation.speedtest.gaugeScale(1e9))
        val starting = homegap.presentation.speedtest.liveTestModel("a1", null, 1 to 2)
        assertEquals("Testing a1 (1 of 2)", starting.title)
        assertEquals("Starting…", starting.phase)
        assertEquals(0.0, starting.fraction)
        val ping = homegap.presentation.speedtest.liveTestModel("a1", homegap.api.SpeedTestLiveDto("a1", "ping", pingSamples = listOf(20.0, 40.0), pingMs = 30.0, jitterMs = 20.0), null)
        assertEquals("40.0", ping.value)
        assertEquals("ms", ping.unit)
        assertEquals("50 ms", ping.scaleMax)
        assertEquals(listOf(0.4, 0.8), ping.bars, "the bars share the scale of the gauge")
        assertEquals(40 to 0, ping.whole to ping.tenths)
        assertEquals(listOf(PhaseState.Now, PhaseState.Next, PhaseState.Next), ping.phases.map { it.state })
        val down = homegap.presentation.speedtest.liveTestModel("a1", homegap.api.SpeedTestLiveDto("a1", "download", pingMs = 30.0, mbps = 180.0, mbpsSamples = listOf(90.0, 180.0)), null)
        assertEquals("Download", down.phase)
        assertEquals("180", down.value)
        assertEquals(180.0 / 250.0, down.fraction)
        assertEquals(listOf("30.0 ms", "—", "180 Mb/s", "—"), down.metrics.map { it.value })
        assertEquals(homegap.presentation.ui.ChartTone.Cyan, down.tone)
        assertEquals(180 to null, down.whole to down.tenths)
        assertEquals(listOf("30.0 ms", "180 Mb/s", ""), down.phases.map { it.value })
    }

    @Test
    fun accessCreatesUsersWithAChosenOrAGeneratedPassword() = runTest {
        val unavailable = present(graph.access, AccessScreenProps()).first { it != AccessScreenModel.Loading }
        assertEquals("sign_in.url is not set", (unavailable as AccessScreenModel.Unavailable).message)

        val g = graph
        g.api.accessValue = AccessOverviewDto(
            available = true, clientAddress = "https://signin.x",
            roles = listOf(AccessRoleDto(1, "Admin", admin = true), AccessRoleDto(2, "Member")),
            users = listOf(AccessUserDto("u1", "admin@x", "admin@x", roleIds = listOf(1), roles = listOf("Admin"), owner = true)),
            devices = listOf(AccessDeviceDto(7, "phone", "user", user = "p@x", online = true, viaNode = "as1")),
        )
        val models = present(g.access, AccessScreenProps())
        val ready = models.first { it is AccessScreenModel.Ready } as AccessScreenModel.Ready
        assertEquals("https://signin.x", ready.clientAddress)
        assertFalse(ready.users.single().editable, "the only admin stays")
        assertEquals("via as1", ready.devices.single().via)
        // New users default to the least-privileged role, and need a valid email and password.
        assertEquals(listOf("Member"), ready.newUser.roles.filter { it.selected }.map { it.name })
        assertFalse(ready.newUser.canSubmit)

        ready.newUser.onEmail("p@x.org")
        ready.newUser.onPassword("short")
        val short = models.first { (it as? AccessScreenModel.Ready)?.newUser?.password == "short" } as AccessScreenModel.Ready
        assertEquals("The password needs at least 12 characters", short.newUser.error)
        short.newUser.onPassword("long enough now")
        val valid = models.first { (it as? AccessScreenModel.Ready)?.newUser?.canSubmit == true } as AccessScreenModel.Ready
        valid.newUser.onSubmit()
        models.first { (it as? AccessScreenModel.Ready)?.newUser?.email == "" }
        assertEquals("create p@x.org [2] password", g.api.calls.last())

        // Without a password, HomeGAP makes one and shows it to hand over.
        val cleared = models.first { (it as? AccessScreenModel.Ready)?.newUser?.email == "" } as AccessScreenModel.Ready
        cleared.newUser.onSetPassword(false)
        cleared.newUser.onEmail("q@x.org")
        val generated = models.first { (it as? AccessScreenModel.Ready)?.newUser?.let { f -> !f.setPassword && f.canSubmit } == true } as AccessScreenModel.Ready
        assertEquals("Create user", generated.newUser.submitText)
        generated.newUser.onSubmit()
        val created = models.first { (it as? AccessScreenModel.Ready)?.newPassword != null } as AccessScreenModel.Ready
        assertEquals("made-by-homegap", created.newPassword)
        assertEquals("create q@x.org [2] generated", g.api.calls.last())

        created.onDeviceAction(7, "block")
        assertTrue(g.api.calls.none { "device" in it }, "blocking asks first")
        assertEquals("Block phone?", g.confirmations.pending.value?.model?.title)
        g.confirmations.resolve(confirmed = true)
        g.actions.toasts.first { toasts -> toasts.any { it.text == "ok: device 7 block" } }
    }

    @Test
    fun configHidesUnchangedItemsUntilAskedAndShowsMissingSecrets() = runTest {
        val models = present(ConfigScreenPresenter(graph.api), ConfigScreenProps)
        val loaded = models.first { !it.loading }
        assertEquals(listOf("y"), loaded.diff.map { it.target })
        assertEquals("missing", loaded.secrets.single().present.text)
        loaded.onToggleOnlyChanges(false)
        assertEquals(2, models.first { !it.onlyChanges }.diff.size)
    }

    @Test
    fun certificatesShowAFailedOrderAndANodeThatWaitsForItsName() = runTest {
        val g = graph
        val issuedAt = NOW / 1000 - 30 * 86_400
        val certs = homegap.api.CertificatesDto(
            names = listOf(homegap.api.CertNameDto("node-a1.example.net", "management", "a1"), homegap.api.CertNameDto("node-b1.example.net", "management", "b1")),
            issued = homegap.api.IssuedCertificateDto(listOf("node-a1.example.net"), "R11 · Let's Encrypt", issuedAt, issuedAt + 90 * 86_400, issuedAt + 60 * 86_400, "EC P-256", "04:A1", "3F:9A", "3f9a00"),
            pendingAdd = listOf("node-b1.example.net"),
            directory = "https://acme-v02.api.letsencrypt.org/directory",
            order = homegap.api.CertOrderDto(state = "failed", cause = "dns-timeout", causeText = "DNS did not show the challenge record in time", failedAt = NOW - 12 * 60_000, retryAt = NOW + 48 * 60_000, failuresLastHour = 1),
            delivery = listOf(homegap.api.CertDeliveryDto("a1", "ok", installed = "3f9a00"), homegap.api.CertDeliveryDto("b1", "waiting")),
        )
        val status = snapshot(nodes = listOf(node("a1"), node("b1"))).copy(
            certificates = certs,
            attention = listOf(homegap.api.AttentionItemDto("certificates:order", Health.DOWN, "The certificate order failed", since = NOW, route = "certificates")),
        )
        val presenter = homegap.presentation.certificates.CertificatesScreenPresenter(g.api, g.actions, g.confirmations, FakeTimeFormatter)
        val model = present(presenter, homegap.presentation.certificates.CertificatesScreenProps(status, NOW, selection = "certificate")).value
        assertTrue(model.head.headline.startsWith("The last order failed 12m ago."), model.head.headline)
        assertTrue("Next try in 48 min." in model.head.headline, model.head.headline)
        assertEquals(listOf("Records", "Certificates", "Zone records"), model.head.tabs.map { it.label })
        assertEquals(Health.DOWN, model.head.tabs[1].attention)
        assertEquals("Order now", model.head.actions.single().label)
        assertEquals("waiting for its name", model.delivery.first { it.node == "b1" }.state)
        assertEquals(listOf("node-b1.example.net"), model.certificate?.pending?.add?.map { it.name })
        assertTrue(model.failure?.text.orEmpty().contains("b1 waits"), model.failure?.text)
        val facts = (model.inspector?.sections?.first() as homegap.presentation.ui.InspectorSection.Facts).rows
        assertTrue(facts.first { it.label == "SHA-256" }.copy, "a fingerprint can be copied")
        assertFalse(facts.any { "KEY" in it.value.uppercase() && it.label != "key type" })
    }

    @Test
    fun aNodeThatWaitsForItsCertificateIsNotShownDown() = runTest {
        val g = graph
        val status = snapshot(nodes = listOf(node("a1").copy(waitingForCertificate = true, health = Health.DEGRADED)))
        val inspector = present(g.nodes, NodesScreenProps(status, NOW, selection = "a1")).value.inspector
        assertTrue(inspector?.status.orEmpty().startsWith("waiting for certificate"), inspector?.status)
    }
}
