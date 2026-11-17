package homegap

import homegap.identity.Keys
import homegap.platform.Crypto
import homegap.platform.Files
import homegap.provision.Mesh
import homegap.reconcile.HomelabMesh
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class HomelabMeshTest {
    private val dir = "/tmp/homegap-homelab-mesh-test-${Keys.encode(Crypto.randomBytes(6))}"
    private val now = 1_000_000L
    private val mesh = HomelabMesh(dir) { now }
    private val peer = Mesh.PeerStatus("node-key", "203.0.113.5:51821", latestHandshake = 990, rxBytes = 1, txBytes = 2)

    private fun write(spec: String, status: Mesh.AgentStatus) {
        Files.mkdirs(dir)
        Files.writeAtomic("$dir/${Mesh.SPEC_FILE}", spec)
        Files.writeAtomic("$dir/${Mesh.STATUS_FILE}", Json.encodeToString(status))
    }

    @Test
    fun aNewSpecKeepsTheLastPeersUntilTheAgentAppliesIt() {
        write("""{"new":true}""", Mesh.AgentStatus(publicKey = "home", applied = Mesh.specHash("""{"old":true}"""), peers = listOf(peer), at = now))
        assertEquals(listOf(peer), mesh.peers())
    }

    @Test
    fun noPeersBeforeTheFirstMesh() {
        write("{}", Mesh.AgentStatus(publicKey = "home", applied = null, peers = null, at = now))
        assertNull(mesh.peers())
    }
}
