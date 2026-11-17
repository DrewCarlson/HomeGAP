package homegap

import homegap.acme.Csr
import homegap.identity.Keys
import homegap.platform.Crypto
import homegap.platform.Files
import homegap.platform.Subprocess
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The request that a trusted node makes for its certificate. */
class CsrTest {
    private val names = listOf("test.example.net", "*.test.example.net", "git.other.example.org")

    @Test
    fun opensslAcceptsTheRequestAndItsSignature() = runBlocking {
        val file = "/tmp/homegap-csr-test-${Keys.encode(Crypto.randomBytes(6))}.csr"
        Files.writeAtomic(file, Csr.create(Keys.newSigningKey(), names))
        val result = Subprocess.run(listOf("openssl", "req", "-in", file, "-noout", "-verify", "-text"))
        Files.delete(file)
        val output = result.stdout + result.stderr
        assertTrue(result.ok, output)
        assertContains(output, "verify OK", ignoreCase = true)
        assertContains(output, "DNS:test.example.net")
        assertContains(output, "DNS:*.test.example.net")
        assertContains(output, "DNS:git.other.example.org")
        assertContains(output, "CN=test.example.net".let { if ("CN = " in output) "CN = test.example.net" else it })
    }

    @Test
    fun aRequestIsPemAndNeedsAName() {
        val pem = Csr.create(Keys.newSigningKey(), names)
        assertTrue(pem.startsWith("-----BEGIN CERTIFICATE REQUEST-----\n"))
        assertTrue(pem.trimEnd().endsWith("-----END CERTIFICATE REQUEST-----"))
        assertTrue(pem.lines().all { it.length <= 64 })
        assertFailsWith<IllegalArgumentException> { Csr.create(Keys.newSigningKey(), emptyList()) }
    }
}
