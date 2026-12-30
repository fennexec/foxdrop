package dev.foxdrop

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.Log
import java.math.BigInteger
import java.net.Socket
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import android.net.ssl.SSLSockets
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

fun sha256Hex(b: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

fun unhex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

/** What the joiner sends first instead of its random number (PROTOCOL.md "Pairing" step 2). */
fun pairCommit(joinerId: String, nonce: ByteArray): String =
    sha256Hex("FOXDROP-COMMIT1".toByteArray(Charsets.US_ASCII) + unhex(joinerId) + nonce)

/**
 * PROTOCOL.md "Pairing" step 4: the two 6-digit codes, (host's code, joiner's code). Each device shows its own and
 * the user types it on the other; each side computes both on its own from the certificates it saw. The two random
 * numbers (the joiner's is committed to before the host's is known) keep a man in the middle from trying
 * certificates until the codes happen to match: it gets a single blind guess.
 */
fun sasCodes(hostId: String, joinerId: String, token: String, hostNonce: ByteArray, joinerNonce: ByteArray): Pair<String, String> {
    val md = MessageDigest.getInstance("SHA-256")
    md.update("FOXDROP-SAS3".toByteArray(Charsets.US_ASCII))
    md.update(unhex(hostId))
    md.update(unhex(joinerId))
    md.update(hostNonce)
    md.update(joinerNonce)
    md.update(token.toByteArray(Charsets.US_ASCII))
    val d = md.digest()
    fun code(off: Int): String {
        val n = java.lang.Long.remainderUnsigned(ByteBuffer.wrap(d, off, 8).long, 1_000_000)
        return "%03d %03d".format(n / 1000, n % 1000)
    }
    return code(0) to code(8)
}

fun human(n: Long): String {
    var v = n.toDouble()
    for (u in listOf("B", "KB", "MB")) {
        if (v < 1024) return if (u == "B") "${v.toLong()} B" else "%.1f %s".format(v, u)
        v /= 1024
    }
    return "%.1f GB".format(v)
}

/** Accepts a peer only if its certificate's SHA-256 fingerprint is in the allowed set. No CA involved. */
class PinTrust(private val allowed: () -> Set<String>) : X509TrustManager {
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = check(chain)
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = check(chain)
    private fun check(chain: Array<X509Certificate>) {
        if (chain.isEmpty() || sha256Hex(chain[0].encoded) !in allowed())
            throw CertificateException("unknown device")
    }
    override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
}

/**
 * This phone's identity: an EC P-256 key generated inside the AndroidKeyStore, in the StrongBox security chip
 * (Titan M2 on Pixels) when the device has one, else the TEE; it never leaves that hardware. Plus the
 * self-signed certificate Android creates for it. Device ID = SHA-256 of that certificate.
 */
object Identity {
    private const val ALIAS = "foxdrop-identity-v2"
    private const val OLD_ALIAS = "foxdrop-identity"       // pre-StrongBox key: replaced, devices must pair again

    private fun store(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    // The key never changes once made: look it up once instead of on every handshake (each lookup is a call into
    // the keystore service). The private key object is only a handle; the key itself stays in the hardware.
    @Volatile private var cachedCert: X509Certificate? = null
    @Volatile private var cachedKey: PrivateKey? = null
    @Volatile private var cachedId: String? = null

    @Synchronized
    fun ensure() {
        if (cachedCert != null) return
        val ks = store()
        if (ks.containsAlias(ALIAS)) return
        if (ks.containsAlias(OLD_ALIAS)) ks.deleteEntry(OLD_ALIAS)
        try {
            generate(strongBox = true)
        } catch (e: Exception) {                             // no StrongBox chip, or it refused the parameters
            Log.w("FoxDrop", "StrongBox key generation failed, using the TEE: $e")
            generate(strongBox = false)
        }
    }

    private fun generate(strongBox: Boolean) {
        val now = System.currentTimeMillis()
        val gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        gen.initialize(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                // NONE is required: Conscrypt hands the already-hashed TLS transcript to the keystore.
                // StrongBox supports only NONE and SHA-256, which is all TLS 1.3 with P-256 needs.
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                .setIsStrongBoxBacked(strongBox)
                .setCertificateSubject(X500Principal("CN=FoxDrop"))
                .setCertificateSerialNumber(BigInteger.valueOf(now))
                .setCertificateNotBefore(Date(now - 86_400_000L))
                .setCertificateNotAfter(Date(now + 20L * 365 * 86_400_000L))
                .build()
        )
        gen.generateKeyPair()
    }

    /** Where the private key lives, as shown in the app. */
    fun keyLocation(): String {
        ensure()
        val key = store().getKey(ALIAS, null) as PrivateKey
        val info = KeyFactory.getInstance(key.algorithm, "AndroidKeyStore").getKeySpec(key, KeyInfo::class.java)
        return if (Build.VERSION.SDK_INT >= 31) when (info.securityLevel) {
            KeyProperties.SECURITY_LEVEL_STRONGBOX -> "StrongBox security chip"
            KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "secure hardware (TEE)"
            else -> "software (not hardware-protected!)"
        } else @Suppress("DEPRECATION") if (info.isInsideSecureHardware) "secure hardware" else "software"
    }

    @Synchronized
    fun cert(): X509Certificate = cachedCert ?: run {
        ensure()
        (store().getCertificate(ALIAS) as X509Certificate).also { cachedCert = it }
    }

    @Synchronized
    private fun privateKey(): PrivateKey = cachedKey ?: run {
        ensure()
        (store().getKey(ALIAS, null) as PrivateKey).also { cachedKey = it }
    }

    fun id(): String = cachedId ?: sha256Hex(cert().encoded).also { cachedId = it }

    /** PROTOCOL.md "Transport": no session tickets / resumption, every connection checks the certificate again. */
    fun noResumption(s: SSLSocket) {
        try {
            if (SSLSockets.isSupportedSocket(s)) SSLSockets.setUseSessionTickets(s, false)
        } catch (_: Exception) {}
    }

    /** Always presents our one identity, whatever the other side's "acceptable issuers" list says. */
    private val keyManager = object : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<Principal>?): Array<String> = arrayOf(ALIAS)
        override fun chooseClientAlias(keyType: Array<String>?, issuers: Array<Principal>?, socket: Socket?): String = ALIAS
        override fun getServerAliases(keyType: String?, issuers: Array<Principal>?): Array<String> = arrayOf(ALIAS)
        override fun chooseServerAlias(keyType: String?, issuers: Array<Principal>?, socket: Socket?): String = ALIAS
        override fun chooseEngineClientAlias(keyType: Array<String>?, issuers: Array<Principal>?, engine: SSLEngine?): String = ALIAS
        override fun chooseEngineServerAlias(keyType: String?, issuers: Array<Principal>?, engine: SSLEngine?): String = ALIAS
        override fun getCertificateChain(alias: String?): Array<X509Certificate> = arrayOf(cert())
        override fun getPrivateKey(alias: String?): PrivateKey = privateKey()
    }

    /** TLS 1.3 context. withIdentity=false is used only for the pairing connection (server-auth only). */
    fun sslContext(trust: X509TrustManager, withIdentity: Boolean = true): SSLContext {
        ensure()
        val ctx = SSLContext.getInstance("TLSv1.3")
        ctx.init(
            if (withIdentity) arrayOf<KeyManager>(keyManager) else null,
            arrayOf<TrustManager>(trust),
            SecureRandom()
        )
        return ctx
    }
}
