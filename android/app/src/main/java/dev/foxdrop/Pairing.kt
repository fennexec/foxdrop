package dev.foxdrop

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.net.ServerSocket
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * Pairing (PROTOCOL.md "Pairing"): [join] scans another device's code, [Host] shows our own code (so two phones,
 * or a computer running `foxdrop pair --uri`, can pair with this phone). Blocking: call from a background thread.
 */
object Pairing {
    const val VERSION = 5
    const val PAIR_PORT = 47814
    const val WINDOW_MS = 120_000
    private const val CONFIRM_TIMEOUT_MS = 120_000
    private val NONCE = Regex("[0-9a-f]{64}")

    private fun random32() = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** The other device's 32-byte random number (hex) from a pairing message, or null. */
    private fun nonceOf(m: JSONObject, key: String): ByteArray? = (m.opt(key) as? String)?.takeIf { NONCE.matches(it) }?.let { unhex(it) }

    /**
     * @param confirm shows our code ([mine], to type on the other device) and returns true only if the user types
     *   the other device's code ([theirs]) correctly (blocking; called from this background thread)
     * @return the name of the computer we paired with
     */
    fun join(ctx: Context, link: String, confirm: (mine: String, theirs: String) -> Boolean): String {
        val u = Uri.parse(link.trim())
        if (u.scheme != "foxdrop" || u.getQueryParameter("v") != VERSION.toString())
            throw IOException("Not a FoxDrop v$VERSION pairing code (update FoxDrop on both devices)")
        val hosts = (u.getQueryParameter("h") ?: "").split(",").filter { Net.isLocal(it) }
        val pairPort = u.getQueryParameter("p")?.toIntOrNull()?.takeIf { it in 1..65535 } ?: throw IOException("bad code")
        val listenPort = u.getQueryParameter("l")?.toIntOrNull()?.takeIf { it in 1..65535 } ?: throw IOException("bad code")
        val fp = (u.getQueryParameter("f") ?: "").lowercase()
        val token = u.getQueryParameter("t") ?: throw IOException("bad code")
        if (fp.length != 64 || !fp.all { it in '0'..'9' || it in 'a'..'f' }) throw IOException("bad code")
        if (fp == Identity.id()) throw IOException("That's this phone's own pairing code")
        if (hosts.isEmpty()) throw IOException("The code contains no local address")

        // The fingerprint from the QR code is the only thing we trust: the handshake aborts if the
        // server presents any other certificate, i.e. before the token is ever sent.
        val tls = Identity.sslContext(PinTrust { setOf(fp) }, withIdentity = false).socketFactory
        var last: Exception? = null
        val nets = Net.candidates(ctx)
        for (host in hosts) {
            var s: SSLSocket? = null
            try {
                s = Net.openLocal(tls, host, pairPort, nets, 3000) { Knock.forPairing(token) }
                s.soTimeout = 15000
                val nonce = random32()
                Wire.writeFrame(
                    s.outputStream, JSONObject()
                        .put("type", "pair").put("v", VERSION).put("commit", pairCommit(Identity.id(), nonce)).put("token", token)
                        .put("name", Store.deviceName(ctx)).put("port", ReceiverService.PORT)
                        .let { Direct.identity(it) }
                        .put("cert", Base64.encodeToString(Identity.cert().encoded, Base64.NO_WRAP))
                )
                val c = Wire.readFrame(s.inputStream)
                if (c.optString("type") != "confirm") throw PairingRefused("Pairing refused: " + c.optString("reason"))
                val hostNonce = nonceOf(c, "nonce")                // never fall back to the older, weaker codes
                    ?: throw PairingRefused("The other device runs an older FoxDrop: update it, then pair again.")
                Wire.writeFrame(s.outputStream, JSONObject().put("type", "reveal").put("nonce", hex(nonce)))
                val (hostCode, joinerCode) = sasCodes(fp, Identity.id(), token, hostNonce, nonce)
                val ok = confirm(joinerCode, hostCode)
                Wire.writeFrame(s.outputStream, JSONObject().put("type", "confirm").put("ok", ok))
                if (!ok) throw PairingRefused("Pairing cancelled. Nothing was saved.")
                s.soTimeout = CONFIRM_TIMEOUT_MS + 30_000
                val r = Wire.readFrame(s.inputStream)
                if (r.optString("type") != "paired") throw PairingRefused("Pairing refused: " + r.optString("reason"))
                val dk = Base64.decode(r.optString("dk"), Base64.DEFAULT)
                if (dk.size != 32) throw PairingRefused("Pairing refused: bad discovery key")
                val name = clean(r.optString("name"), clean(u.getQueryParameter("n") ?: "", "device"))
                Store.upsert(ctx, Peer(fp, name, hosts, listenPort, dk.joinToString("") { "%02x".format(it) },
                    Direct.mac(r.optString("p2p")) ?: "", r.optBoolean("p2p_join", false)))
                return name
            } catch (e: PairingRefused) {
                throw e                                    // the computer answered: don't retry other addresses
            } catch (e: Exception) {
                last = e
            } finally {
                try { s?.close() } catch (_: Exception) {}
            }
        }
        throw IOException("Could not reach the other device (${last?.message ?: "no address"}). Are both on the same " +
            "Wi-Fi? Is its pairing code still shown? A computer's firewall must allow TCP $pairPort while pairing.")
    }

    private class PairingRefused(msg: String) : IOException(msg)

    private fun clean(s: String, default: String) =
        s.replace(Regex("[\\u0000-\\u001f\\u007f]"), "").trim().take(64).ifEmpty { default }

    /**
     * Our side of a pairing window: listens on [PAIR_PORT] (TLS 1.3, server authentication only) for up to
     * [WINDOW_MS]. Same rules as the computer's `foxdrop pair`: the joiner checks our certificate against the code
     * before sending the single-use token; a valid token is spent whatever happens next; at most 5 wrong attempts;
     * both users confirm the 6-digit code; only then is the joiner stored, with a fresh discovery key.
     */
    class Host(private val ctx: Context) {
        private val token = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        private val server: ServerSocket
        private val tlsCtx: SSLContext = Identity.sslContext(PinTrust { emptySet() })
        @Volatile private var cancelled = false
        /** The foxdrop://pair?… link to show as a QR code. */
        val link: String

        init {
            val hosts = Net.localIPv4s()
            if (hosts.isEmpty()) throw IOException("Connect to a Wi-Fi first (or turn on the hotspot): " +
                "the other device has to reach this one over a shared network to pair.")
            server = ServerSocket().apply {         // plain TCP first: the knock comes before any TLS
                reuseAddress = true
                bind(InetSocketAddress(PAIR_PORT))
                soTimeout = 1000
            }
            link = Uri.Builder().scheme("foxdrop").authority("pair")
                .appendQueryParameter("v", VERSION.toString())
                .appendQueryParameter("h", hosts.joinToString(","))
                .appendQueryParameter("p", PAIR_PORT.toString())
                .appendQueryParameter("l", ReceiverService.PORT.toString())
                .appendQueryParameter("f", Identity.id())
                .appendQueryParameter("t", token)
                .appendQueryParameter("n", Store.deviceName(ctx))
                .build().toString()
        }

        fun cancel() {
            cancelled = true
            try { server.close() } catch (_: Exception) {}
        }

        /**
         * Waits for the other device. [confirm] shows the joiner's name and our code and returns true only if the user
         * types the joiner's code correctly (blocking). @return the paired device's name
         */
        fun run(confirm: (name: String, mine: String, theirs: String) -> Boolean): String {
            val deadline = System.currentTimeMillis() + WINDOW_MS
            var failures = 0
            try {
                while (!cancelled && System.currentTimeMillis() < deadline && failures < 5) {
                    val raw = try { server.accept() } catch (_: SocketTimeoutException) { continue }
                    var spent = false
                    var s: SSLSocket? = null
                    try {
                        val addr = raw.inetAddress
                        if (!Net.isLocal(addr) || Net.onTether(addr)) continue  // PROTOCOL.md "Network policy"
                        val knock = try { Knock.read(raw) } catch (_: Exception) { continue }  // a port scan: not a guess
                        raw.soTimeout = 10_000
                        // no TLS (and no certificate shown) without a knock made with our token
                        if (!Knock.pairingOk(knock, token)) {
                            failures++
                            continue
                        }
                        s = (tlsCtx.socketFactory.createSocket(raw, addr.hostAddress, raw.port, true) as SSLSocket).apply {
                            useClientMode = false
                            needClientAuth = false
                            enabledProtocols = arrayOf("TLSv1.3")
                            Identity.noResumption(this)
                            soTimeout = 10_000
                        }
                        val out = BufferedOutputStream(s.outputStream)
                        val m = Wire.readFrame(s.inputStream)
                        if (m.optString("type") != "pair" ||
                            !MessageDigest.isEqual(m.optString("token").toByteArray(), token.toByteArray())) {
                            failures++
                            Wire.writeFrame(out, JSONObject().put("type", "error").put("reason", "bad token"))
                            continue
                        }
                        spent = true                     // from here on this pairing window closes, whatever happens
                        val commit = nonceOf(m, "commit")
                        if (m.optInt("v") != VERSION || commit == null) {
                            Wire.writeFrame(out, JSONObject().put("type", "error")
                                .put("reason", "different FoxDrop versions: update FoxDrop on both devices"))
                            throw IOException("the other device runs a different FoxDrop version: update FoxDrop on both")
                        }
                        val der = Base64.decode(m.optString("cert"), Base64.DEFAULT)
                        if (der.isEmpty() || der.size > 4096) throw IOException("bad certificate")
                        CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream())  // must parse
                        val joinerId = sha256Hex(der)
                        if (joinerId == Identity.id()) throw IOException("that's this device")
                        val name = clean(m.optString("name"), "device")
                        val port = m.optInt("port", ReceiverService.PORT).takeIf { it in 1..65535 } ?: ReceiverService.PORT
                        val nonce = random32()
                        Wire.writeFrame(out, JSONObject().put("type", "confirm").put("nonce", hex(nonce)))
                        val m2 = Wire.readFrame(s.inputStream)
                        val joinerNonce = if (m2.optString("type") == "reveal") nonceOf(m2, "nonce") else null
                        if (joinerNonce == null || !MessageDigest.isEqual(unhex(pairCommit(joinerId, joinerNonce)), commit))
                            throw IOException("the other device broke the pairing rules (possible attack)")
                        s.soTimeout = CONFIRM_TIMEOUT_MS + 30_000
                        val (hostCode, joinerCode) = sasCodes(Identity.id(), joinerId, token, nonce, joinerNonce)
                        if (!confirm(name, hostCode, joinerCode)) {
                            Wire.writeFrame(out, JSONObject().put("type", "error").put("reason", "code not confirmed"))
                            throw PairingRefused("Pairing cancelled: the code was not confirmed. Nothing was saved.")
                        }
                        val r = Wire.readFrame(s.inputStream)
                        if (r.optString("type") != "confirm" || r.opt("ok") != true)
                            throw PairingRefused("Pairing cancelled on the other device. Nothing was saved.")
                        val dk = ByteArray(32).also { SecureRandom().nextBytes(it) }
                        Store.upsert(ctx, Peer(joinerId, name, listOfNotNull(addr.hostAddress), port,
                            dk.joinToString("") { "%02x".format(it) }, Direct.mac(m.optString("p2p")) ?: "",
                            m.optBoolean("p2p_join", false)))
                        Wire.writeFrame(out, JSONObject().put("type", "paired").put("name", Store.deviceName(ctx))
                            .put("dk", Base64.encodeToString(dk, Base64.NO_WRAP)).let { Direct.identity(it) })
                        return name
                    } catch (e: PairingRefused) {
                        throw e
                    } catch (e: Exception) {
                        if (cancelled) break
                        if (spent) throw IOException("Pairing failed: ${e.message}")
                        failures++                                             // e.g. a failed handshake
                        Log.w("FoxDrop", "pairing attempt failed: ${e.message}")
                    } finally {
                        try { (s ?: raw).close() } catch (_: Exception) {}
                    }
                }
            } finally {
                cancel()
            }
            throw IOException(if (cancelled) "Pairing cancelled." else "Nothing paired within 2 minutes.")
        }
    }
}
