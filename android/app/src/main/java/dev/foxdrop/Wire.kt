package dev.foxdrop

import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Framing helpers for PROTOCOL.md: uint32_be length || UTF-8 JSON. */
object Wire {
    const val MAX_HEADER = 1 shl 20
    const val VERSION = 1

    fun writeFrame(out: OutputStream, o: JSONObject) {
        val b = o.toString().toByteArray(Charsets.UTF_8)
        if (b.size > MAX_HEADER) throw IOException("too many files for one transfer: send them as one archive (.zip) instead")
        out.write(ByteBuffer.allocate(4).putInt(b.size).array())
        out.write(b)
        out.flush()
    }

    fun readFully(inp: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = inp.read(buf, off, n - off)
            if (r < 0) throw IOException("connection closed")
            off += r
        }
        return buf
    }

    fun readFrame(inp: InputStream): JSONObject {
        val n = ByteBuffer.wrap(readFully(inp, 4)).int
        if (n < 0 || n > MAX_HEADER) throw IOException("frame too large")
        val text = String(readFully(inp, n), Charsets.UTF_8)
        // org.json parses recursively: a deeply nested frame would overflow the stack, an Error that no
        // catch (Exception) stops, and crash the app (before pairing, too). Real frames nest 3 levels.
        if (!shallow(text, 16)) throw IOException("frame nested too deeply")
        return JSONObject(text)
    }

    private fun shallow(s: String, max: Int): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (ch in s) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{', '[' -> if (++depth > max) return false
                '}', ']' -> depth--
            }
        }
        return true
    }

    /**
     * Never allowed in a name: control characters (C0, DEL, C1) and invisible / bidirectional formatting characters,
     * which can disguise a name ("photo\u202egpj.exe" shows as "photoexe.jpg"). Same list as the Linux side.
     */
    private val BAD_CHARS = Regex("[\\u0000-\\u001f\\u007f-\\u009f\\u061c\\u200b-\\u200f\\u202a-\\u202e\\u2060-\\u2069\\ufeff]")

    /** Lone UTF-16 surrogates (they can't be stored as a file name). */
    private fun hasLoneSurrogate(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1])) i += 2
            else if (Character.isSurrogate(c)) return true
            else i++
        }
        return false
    }

    /** Same rules as the Linux side: relative, '/'-separated, no '.', '..', backslashes, hidden characters. */
    fun safeParts(p: String): List<String> {
        if (p.isEmpty() || BAD_CHARS.containsMatchIn(p) || hasLoneSurrogate(p) || p.toByteArray().size > 1024 ||
            p.startsWith("/") || p.contains('\\')
        ) throw IOException("bad path")
        val parts = p.split("/")
        for (x in parts) {
            if (x.isEmpty() || x == "." || x == ".." || x.toByteArray().size > 200) throw IOException("bad path")
        }
        return parts
    }

    /** [s] shortened (whole characters, keeping a short extension) to at most [limit] UTF-8 bytes. */
    fun fit(s: String, limit: Int = 200): String {
        if (s.toByteArray().size <= limit) return s
        val dot = s.lastIndexOf('.')
        val ext = if (dot > 0 && s.length - dot <= 20) s.substring(dot) else ""
        var stem = s.substring(0, s.length - ext.length)
        while (stem.isNotEmpty() && (stem + ext).toByteArray().size > limit)
            stem = stem.substring(0, stem.offsetByCodePoints(stem.length, -1))
        return stem + ext
    }

    /** A local file name as we offer it: separators and characters receivers refuse become '_'. */
    fun wireName(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1]) -> {
                    sb.append(c).append(s[i + 1]); i += 2; continue
                }
                Character.isSurrogate(c) || c == '/' || c == '\\' || BAD_CHARS.matches(c.toString()) -> sb.append('_')
                else -> sb.append(c)
            }
            i++
        }
        return sb.toString()
    }
}

/**
 * Keyed UDP discovery (PROTOCOL.md "Discovery"): nonce(16) || tag(16), 32 bytes that look random. No magic and no
 * clear timestamp: nothing shows that it is FoxDrop or which device it is about.
 */
object Disco {
    const val LEN = 32
    const val WINDOW_S = 30L
    /** Windows either side accepted for clock differences (6 x 30 s = 3 minutes). */
    const val SKEW_W = 6L

    fun window(): Long = System.currentTimeMillis() / 1000 / WINDOW_S

    fun packet(dk: ByteArray, kind: Char, targetId: String, nonce: ByteArray, window: Long): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(dk, "HmacSHA256"))
        mac.update(byteArrayOf('F'.code.toByte(), 'D'.code.toByte(), kind.code.toByte(), '3'.code.toByte()))
        mac.update(unhex(targetId))
        mac.update(nonce)
        mac.update(ByteBuffer.allocate(8).putLong(window).array())
        return nonce + mac.doFinal().copyOf(16)
    }

    fun nonce(p: ByteArray): ByteArray = p.copyOfRange(0, 16)

    fun same(a: ByteArray, b: ByteArray) = MessageDigest.isEqual(a, b)
}

/**
 * Knock (PROTOCOL.md "Knock"): 32 bytes sent before any TLS. Without a valid one the listener closes the connection
 * without a word, so strangers never get a TLS handshake and never see a certificate (a permanent fingerprint they
 * could recognise this device by).
 */
object Knock {
    const val LEN = 32
    private const val WITHIN_MS = 5_000L

    /** Reads a knock within [WITHIN_MS] in all, however slowly its bytes arrive (soTimeout alone restarts with each one). */
    fun read(s: java.net.Socket): ByteArray {
        val end = android.os.SystemClock.elapsedRealtime() + WITHIN_MS
        val buf = ByteArray(LEN)
        var off = 0
        while (off < LEN) {
            val left = end - android.os.SystemClock.elapsedRealtime()
            if (left <= 0) throw IOException("too slow")
            s.soTimeout = left.toInt()
            val r = s.getInputStream().read(buf, off, LEN - off)
            if (r < 0) throw IOException("connection closed")
            off += r
        }
        return buf
    }
    private val seen = LinkedHashMap<ByteBuffer, Long>()

    private fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        parts.forEach { mac.update(it) }
        return mac.doFinal().copyOf(16)
    }

    private fun tag(dk: ByteArray, receiverId: String, nonce: ByteArray, window: Long) =
        hmac(dk, "FDKN3".toByteArray(Charsets.US_ASCII), unhex(receiverId), nonce, ByteBuffer.allocate(8).putLong(window).array())

    /** What we send to [peer] before TLS. */
    fun forPeer(peer: Peer): ByteArray {
        if (peer.dk.length != 64) throw IOException("${peer.name} was paired with an old version: remove it and pair again")
        val nonce = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        return nonce + tag(unhex(peer.dk), peer.id, nonce, Disco.window())
    }

    /** The paired device that knocked with [data] (for [myId], within ±3 min, nonce never seen), or null. */
    fun from(data: ByteArray, myId: String, peers: List<Peer>): Peer? {
        if (data.size != LEN) return null
        val nonce = data.copyOfRange(0, 16)
        val got = data.copyOfRange(16, 32)
        val w0 = Disco.window()
        for (p in peers) {
            if (p.dk.length != 64) continue
            val dk = unhex(p.dk)
            for (w in w0 - Disco.SKEW_W..w0 + Disco.SKEW_W) {
                if (!MessageDigest.isEqual(got, tag(dk, myId, nonce, w))) continue
                return if (fresh(nonce)) p else null
            }
        }
        return null
    }

    @Synchronized
    private fun fresh(nonce: ByteArray): Boolean {
        val now = System.currentTimeMillis()
        seen.entries.removeIf { now - it.value > 2 * Disco.SKEW_W * Disco.WINDOW_S * 1000 }
        return seen.put(ByteBuffer.wrap(nonce), now) == null
    }

    /** Knock on a pairing port: proves the joiner holds the pairing link's token. */
    fun forPairing(token: String, nonce: ByteArray = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }) =
        nonce + hmac(token.toByteArray(Charsets.US_ASCII), "FDKNP3".toByteArray(Charsets.US_ASCII), nonce)

    fun pairingOk(data: ByteArray, token: String) =
        data.size == LEN && MessageDigest.isEqual(data, forPairing(token, data.copyOfRange(0, 16)))
}
