package homegap.acme

import homegap.identity.Keys
import homegap.identity.SigningKey
import kotlin.io.encoding.Base64

/**
 * A certificate signing request (PKCS #10) for DNS names, with a key of the curve P-256. The
 * owner of the key makes the request, and another machine orders the certificate with it, so
 * the private key never leaves its machine.
 */
object Csr {
    private const val PEM_BEGIN = "-----BEGIN CERTIFICATE REQUEST-----"
    private const val PEM_END = "-----END CERTIFICATE REQUEST-----"
    private const val PEM_LINE = 64

    /** A common name has at most this many characters. A longer first name gives a request with no subject. */
    private const val MAX_COMMON_NAME = 64

    // The tags of the DER values in a request.
    private const val INTEGER = 0x02
    private const val BIT_STRING = 0x03
    private const val OCTET_STRING = 0x04
    private const val OID = 0x06
    private const val UTF8_STRING = 0x0C
    private const val SEQUENCE = 0x30
    private const val SET = 0x31
    private const val ATTRIBUTES = 0xA0
    private const val DNS_NAME = 0x82

    // Object identifiers, as the hex of their DER content.
    private const val COMMON_NAME = "550403"
    private const val EC_KEY = "2a8648ce3d0201"
    private const val P256 = "2a8648ce3d030107"
    private const val EXTENSION_REQUEST = "2a864886f70d01090e"
    private const val SUBJECT_ALT_NAME = "551d11"
    private const val ECDSA_SHA256 = "2a8648ce3d040302"

    private const val LONG_FORM = 0x80
    private const val BYTE_MASK = 0xFF
    private const val BYTE_BITS = 8
    private const val HEX = 16
    private const val SIGNATURE_HALF = 32

    /** The request for [names] in PEM, with the signature of [key]. The first name is the subject. */
    fun create(key: SigningKey, names: List<String>): String {
        require(names.isNotEmpty()) { "a request needs a name" }
        val point = requireNotNull(Keys.decode(key.publicKey)) { "the public key is not readable" }
        val info = sequence(
            tlv(INTEGER, byteArrayOf(0)),
            subject(names.first()),
            sequence(sequence(oid(EC_KEY), oid(P256)), bits(point)),
            tlv(ATTRIBUTES, sequence(oid(EXTENSION_REQUEST), tlv(SET, sequence(alternativeNames(names))))),
        )
        val signature = Keys.sign(key.privateKey, info)
        val half = signature.size / 2
        check(half == SIGNATURE_HALF) { "the signature has another form" }
        val encoded = sequence(integer(signature.copyOfRange(0, half)), integer(signature.copyOfRange(half, signature.size)))
        val request = sequence(info, sequence(oid(ECDSA_SHA256)), bits(encoded))
        return buildString {
            appendLine(PEM_BEGIN)
            Base64.encode(request).chunked(PEM_LINE).forEach(::appendLine)
            appendLine(PEM_END)
        }
    }

    private fun subject(name: String): ByteArray {
        if (name.length > MAX_COMMON_NAME) return sequence()
        return sequence(tlv(SET, sequence(oid(COMMON_NAME), tlv(UTF8_STRING, name.encodeToByteArray()))))
    }

    /** The extension with the names of the certificate. */
    private fun alternativeNames(names: List<String>): ByteArray {
        val list = sequence(*names.map { tlv(DNS_NAME, it.encodeToByteArray()) }.toTypedArray())
        return sequence(oid(SUBJECT_ALT_NAME), tlv(OCTET_STRING, list))
    }

    private fun sequence(vararg parts: ByteArray): ByteArray = tlv(SEQUENCE, parts.fold(ByteArray(0)) { all, part -> all + part })

    private fun oid(hex: String): ByteArray = tlv(OID, hex.chunked(2).map { it.toInt(HEX).toByte() }.toByteArray())

    /** A bit string with no unused bits. */
    private fun bits(content: ByteArray): ByteArray = tlv(BIT_STRING, byteArrayOf(0) + content)

    /** A positive number: no zero bytes at the start, and one if the first bit is set. */
    private fun integer(value: ByteArray): ByteArray {
        val digits = value.dropWhile { it == 0.toByte() }.toByteArray()
        val trimmed = if (digits.isEmpty()) byteArrayOf(0) else digits
        val positive = if (trimmed[0].toInt() and LONG_FORM != 0) byteArrayOf(0) + trimmed else trimmed
        return tlv(INTEGER, positive)
    }

    private fun tlv(tag: Int, content: ByteArray): ByteArray {
        val size = content.size
        val length = when {
            size < LONG_FORM -> byteArrayOf(size.toByte())
            size <= BYTE_MASK -> byteArrayOf((LONG_FORM or 1).toByte(), size.toByte())
            else -> byteArrayOf((LONG_FORM or 2).toByte(), (size shr BYTE_BITS).toByte(), (size and BYTE_MASK).toByte())
        }
        return byteArrayOf(tag.toByte()) + length + content
    }
}
