package dev.anywhere.core.ssh

import net.i2p.crypto.eddsa.EdDSAPrivateKey
import net.i2p.crypto.eddsa.EdDSAPublicKey
import net.i2p.crypto.eddsa.spec.EdDSANamedCurveTable
import net.i2p.crypto.eddsa.spec.EdDSAPrivateKeySpec
import net.i2p.crypto.eddsa.spec.EdDSAPublicKeySpec
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.userauth.keyprovider.KeyPairWrapper
import net.schmizz.sshj.userauth.keyprovider.KeyProvider
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.util.PrivateKeyFactory
import org.bouncycastle.crypto.util.PrivateKeyInfoFactory
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.util.io.pem.PemObject
import org.bouncycastle.util.io.pem.PemReader
import org.bouncycastle.util.io.pem.PemWriter
import java.io.StringReader
import java.io.StringWriter
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Security
import java.util.Base64

data class GeneratedEd25519Key(
    val privateKeyPkcs8Pem: String,
    val openSshPublicKey: String,
    val fingerprintSha256: String,
)

object Ed25519KeyTools {
    @Volatile
    private var providerInstalled = false

    fun ensureBouncyCastleProvider() {
        if (providerInstalled) return
        synchronized(this) {
            if (!providerInstalled) {
                // Replace Android's stripped BC provider with full bcprov-jdk18on for Ed25519 & modern ciphers.
                Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
                Security.insertProviderAt(BouncyCastleProvider(), 1)
                providerInstalled = true
            }
        }
    }

    /** Generates a fresh Ed25519 device keypair ready for `~/.ssh/authorized_keys` + SSHJ PKCS#8 PEM. */
    fun generateDeviceKey(comment: String = "anywhere@android"): GeneratedEd25519Key {
        ensureBouncyCastleProvider()
        val gen = Ed25519KeyPairGenerator()
        gen.init(Ed25519KeyGenerationParameters(SecureRandom()))
        val pair = gen.generateKeyPair()
        val priv = pair.private as Ed25519PrivateKeyParameters
        val pub = pair.public as Ed25519PublicKeyParameters

        val pkcs8Bytes = PrivateKeyInfoFactory.createPrivateKeyInfo(priv).encoded
        val sw = StringWriter()
        PemWriter(sw).use { it.writeObject(PemObject("PRIVATE KEY", pkcs8Bytes)) }
        val pem = sw.toString()

        val wireBlob = encodeOpenSshEd25519PubBlob(pub.encoded)
        val b64 = Base64.getEncoder().encodeToString(wireBlob)
        val openSshLine = "ssh-ed25519 $b64 $comment"
        val fp = sha256FingerprintFromBlob(wireBlob)

        return GeneratedEd25519Key(
            privateKeyPkcs8Pem = pem,
            openSshPublicKey = openSshLine,
            fingerprintSha256 = fp,
        )
    }

    /**
     * Converts a PKCS#8 Ed25519 PEM (`BEGIN PRIVATE KEY`, OID 1.3.101.112) directly into
     * SSHJ's native `net.i2p.crypto.eddsa` [KeyPairWrapper], avoiding SSHJ 0.39's PKCS8 OID gap.
     * Returns null if [pem] is not an unencrypted PKCS#8 Ed25519 key.
     */
    fun tryLoadPkcs8Ed25519KeyProvider(pem: String): KeyProvider? {
        ensureBouncyCastleProvider()
        val obj = runCatching { PemReader(StringReader(pem.trim())).use { it.readPemObject() } }.getOrNull() ?: return null
        if (obj.type != "PRIVATE KEY") return null
        val params = runCatching {
            val info = PrivateKeyInfo.getInstance(obj.content)
            PrivateKeyFactory.createKey(info) as? Ed25519PrivateKeyParameters
        }.getOrNull() ?: return null

        val spec = EdDSANamedCurveTable.ED_25519_CURVE_SPEC
        val priv = EdDSAPrivateKey(EdDSAPrivateKeySpec(params.encoded, spec))
        val pub = EdDSAPublicKey(EdDSAPublicKeySpec(priv.abyte, spec))
        return KeyPairWrapper(pub, priv)
    }

    /** Computes standard OpenSSH `SHA256:...` fingerprint for any SSHJ [PublicKey]. */
    fun computeHostKeySha256(key: PublicKey): String {
        val blob = Buffer.PlainBuffer().putPublicKey(key).compactData
        return sha256FingerprintFromBlob(blob)
    }

    private fun sha256FingerprintFromBlob(blob: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(blob)
        val b64 = Base64.getEncoder().withoutPadding().encodeToString(digest)
        return "SHA256:$b64"
    }

    private fun encodeOpenSshEd25519PubBlob(raw32: ByteArray): ByteArray {
        val type = "ssh-ed25519".toByteArray(Charsets.US_ASCII)
        val out = ByteArray(4 + type.size + 4 + raw32.size)
        writeBe32(out, 0, type.size)
        System.arraycopy(type, 0, out, 4, type.size)
        val off = 4 + type.size
        writeBe32(out, off, raw32.size)
        System.arraycopy(raw32, 0, out, off + 4, raw32.size)
        return out
    }

    private fun writeBe32(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = ((value ushr 24) and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 3] = (value and 0xFF).toByte()
    }
}
