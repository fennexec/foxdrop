package dev.foxdrop

import android.content.Context
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.Network
import android.net.Uri
import android.util.Log
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

class Item(val uri: Uri, val path: String, val size: Long)

/** Phone -> computer (PROTOCOL.md "Transfer"). Blocking: call from a background thread. */
object Sender {
    fun resolve(ctx: Context, uris: List<Uri>): List<Item> {
        val used = HashSet<String>()
        return uris.map { uri ->
            var name = "file"
            var size = -1L
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
            if (size < 0) size = ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            if (size < 0) throw IOException("Cannot determine size of $name")
            name = Wire.fit(Wire.wireName(name), 180)     // room for " (1)"
            if (name == "." || name == "..") name = "file"
            var unique = name
            var i = 1
            while (!used.add(unique)) unique = "${name.substringBeforeLast('.', name)} (${i++})" +
                (if (name.contains('.')) "." + name.substringAfterLast('.') else "")
            Item(uri, unique, size)
        }
    }

    fun send(ctx: Context, peer: Peer, items: List<Item>, status: (String) -> Unit = {},
             progress: (sent: Long, total: Long) -> Unit): String {
        var linked = false
        if (items.size > 10_000) throw IOException("too many files for one transfer: send them as one archive (.zip) instead")
        try {
            return Net.awake(ctx) { transfer(ctx, peer, connect(ctx, peer, status, onLink = { linked = true }), items, progress) }
        } finally {
            if (linked) Direct.leave(ctx)
        }
    }

    private fun transfer(ctx: Context, peer: Peer, sock: SSLSocket, items: List<Item>,
                         progress: (sent: Long, total: Long) -> Unit): String {
        sock.use { s ->
            val inp = s.inputStream
            val out = BufferedOutputStream(s.outputStream, 65536)
            s.soTimeout = 150_000                       // the other side has to accept
            val files = JSONArray()
            for (item in items) files.put(JSONObject().put("path", item.path).put("size", item.size))
            Wire.writeFrame(
                out, JSONObject().put("v", Wire.VERSION).put("type", "offer")
                    .put("name", Store.deviceName(ctx)).put("files", files)
                    .let { Direct.identity(it) }
            )
            val r = Wire.readFrame(inp)
            if (r.optString("type") != "accept") throw IOException("${peer.name}: ${r.optString("reason", "declined")}")
            Store.setP2p(ctx, peer.id, r.optString("p2p"))
            Store.setJoins(ctx, peer.id, r.optBoolean("p2p_join", false))
            s.soTimeout = 60_000
            val total = items.sumOf { it.size }
            var sent = 0L
            for (item in items) {
                val md = MessageDigest.getInstance("SHA-256")
                var n = 0L
                ctx.contentResolver.openInputStream(item.uri)!!.use { src ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val k = src.read(buf)
                        if (k < 0) break
                        n += k
                        if (n > item.size) throw IOException("${item.path} changed while sending")
                        md.update(buf, 0, k)
                        out.write(buf, 0, k)
                        sent += k
                        progress(sent, total)
                    }
                }
                if (n != item.size) throw IOException("${item.path} changed while sending")
                out.write(md.digest())
            }
            out.flush()
            val d = Wire.readFrame(inp)
            if (!d.optBoolean("ok")) throw IOException("${peer.name} reported: ${d.optString("reason", "error")}")
            return "Sent ${items.size} file${if (items.size == 1) "" else "s"} (${human(total)}) to ${peer.name}"
        }
    }

    /**
     * PROTOCOL.md "Unpair": tells [peer] (over the local network only, a few seconds at most) that we forget it,
     * so it forgets us too. Returns true if it confirmed; the caller removes the peer locally either way.
     */
    fun unpair(ctx: Context, peer: Peer): Boolean = try {
        connect(ctx, peer, {}, {}, lanOnly = true).use { s ->
            s.soTimeout = 5000
            Wire.writeFrame(s.outputStream, JSONObject().put("v", Wire.VERSION).put("type", "unpair"))
            Wire.readFrame(s.inputStream).optString("type") == "unpaired"
        }
    } catch (e: Exception) {
        Log.i("FoxDrop", "unpair: ${peer.name} not told (${e.message})")
        false
    }

    /**
     * This phone joined a network and may have a new address: one keyed probe (32 random-looking bytes, no broadcast) to
     * where each paired device was last seen. Its answer tells us it's there, and the probe tells it where we are now, so
     * it can send to us although many Wi-Fi routers don't pass its broadcasts on to phones.
     */
    fun sayHello(ctx: Context) {
        val nets = Net.candidates(ctx).filterNotNull()               // never the mobile network
        if (nets.isEmpty()) return
        for (p in Store.peers(ctx)) if (p.addrs.isNotEmpty())
            udpDiscover(ctx, p, nets, 400, broadcast = false)?.let { (host, _) -> Store.touch(ctx, p.id, host) }
    }

    // ---------------------------------------------------------------- finding the other device

    /** The shared network first, then a Wi-Fi Direct link to the paired computer ([onLink] = the link is ours to close). */
    private fun connect(ctx: Context, peer: Peer, status: (String) -> Unit, onLink: () -> Unit,
                        lanOnly: Boolean = false): SSLSocket {
        val factory = Identity.sslContext(PinTrust { setOf(peer.id) }).socketFactory
        val nets = Net.candidates(ctx)
        var last: Exception? = null
        fun attempt(host: String, port: Int, ns: List<Network?>, timeoutMs: Int = 2000): SSLSocket? = try {
            Net.openLocal(factory, host, port, ns, timeoutMs) { Knock.forPeer(peer) }.also { s ->
                if (sha256Hex(s.session.peerCertificates[0].encoded) != peer.id) {
                    s.close()
                    throw IOException("unexpected certificate")
                }
                Store.touch(ctx, peer.id, host)
            }
        } catch (e: Exception) {
            last = e
            null
        }
        // 1-3 only if a shared network is possible at all; otherwise go straight to Wi-Fi Direct
        if (Net.hasLan(ctx)) {
            // 1. unicast keyed probe to where we last saw it: finds the peer without a sound on the network
            if (peer.addrs.isNotEmpty())
                udpDiscover(ctx, peer, nets, 1000, broadcast = false)?.let { (h, n) -> attempt(h, peer.port, listOf(n))?.let { return it } }
            // 2. direct TLS to the addresses we have seen before
            for (a in peer.addrs) attempt(a, peer.port, nets, 1000)?.let { return it }
            // 3. broadcast only if the peer wasn't where we last saw it (first contact, or its address changed): the
            //    one unavoidable "a transfer is starting" signal on a shared Wi-Fi (PROTOCOL.md "Discovery")
            udpDiscover(ctx, peer, nets, 1000)?.let { (h, n) -> attempt(h, peer.port, listOf(n))?.let { return it } }
            // 4. mDNS, only for devices paired before keyed discovery existed
            if (peer.dk.length != 64) discover(ctx, peer.id)?.let { (h, p) -> attempt(h, p, nets)?.let { return it } }
        }
        // 4a. no shared network, the peer is a phone: our group with credentials only it can compute + doorbell v2
        if (!lanOnly && peer.joins && Direct.mac(peer.p2p) == null && Direct.allowed(ctx)) {
            status("No shared network: connecting to ${peer.name} over Wi-Fi Direct…")
            Direct.hostFor(ctx, peer)?.use {
                onLink()
                status("Waiting for ${peer.name} to join (FoxDrop and Bluetooth on there)…")
                val until = System.currentTimeMillis() + 75_000
                while (System.currentTimeMillis() < until) {
                    udpDiscover(ctx, peer, listOf(null), 700)?.let { (h, _) -> attempt(h, peer.port, listOf(null))?.let { s -> return s } }
                }
            }
        }
        // 4b. no shared network: our own Wi-Fi Direct link (the computer joins it, see Direct)
        if (!lanOnly && Direct.mac(peer.p2p) != null && Direct.allowed(ctx)) {
            status("No shared network: connecting to ${peer.name} over Wi-Fi Direct…" +
                if (Bell.allowed(ctx)) "" else "\n(on the computer: foxdrop link ${peer.name})")
            if (Direct.link(ctx, peer)) {
                onLink()
                status("Wi-Fi Direct link up, connecting…")
                // the computer gets its address from our group's DHCP a moment after the link forms: keep asking
                val until = System.currentTimeMillis() + 15_000
                while (System.currentTimeMillis() < until) {
                    udpDiscover(ctx, peer, listOf(null), 500)?.let { (h, _) -> attempt(h, peer.port, listOf(null))?.let { return it } }
                }
            }
        }
        throw IOException(
            "Can't reach ${peer.name} (${last?.message ?: "no address"}). " +
                "Is FoxDrop on there (on a computer: the foxdrop service, and TCP+UDP 47813 open in its firewall), " +
                "are both devices on the same network with the right time (within 3 minutes) " +
                "(and is a VPN with 'block connections without VPN' off)?"
        )
    }

    private class Probe(val sock: DatagramSocket, val net: Network?)

    /**
     * Broadcast "is <id prefix> here?" (PROTOCOL.md "Discovery") on every Wi-Fi/Ethernet Network, and on every
     * raw interface (our own hotspot is an interface, not a Network). The answer's source address
     * is the peer. Returns that address and the Network it was reached on (null = default/raw interface).
     */
    private fun udpDiscover(ctx: Context, peer: Peer, nets: List<Network?>, timeoutMs: Long = 1500,
                            broadcast: Boolean = true): Pair<String, Network?>? {
        if (peer.dk.length != 64) return null                 // paired before keyed discovery: stored addresses only
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val dk = unhex(peer.dk)
        val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val w = Disco.window()
        val msg = Disco.packet(dk, 'Q', peer.id, nonce, w)
        val want = Disco.packet(dk, 'R', peer.id, nonce, w)
        val probes = ArrayList<Probe>()
        fun probe(net: Network?, local: InetAddress?, targets: List<InetAddress>) {
            try {
                val s = DatagramSocket(null)
                net?.bindSocket(s)
                s.bind(InetSocketAddress(local, 0))
                s.broadcast = true
                s.soTimeout = 20                       // several sockets are polled in turn: keep each wait short
                probes.add(Probe(s, net))
                for (t in targets) try { s.send(DatagramPacket(msg, msg.size, t, peer.port)) } catch (_: Exception) {}
            } catch (_: Exception) {}
        }
        try {
            // unicast to where we last saw it first; keyed probes reveal nothing
            val known = peer.addrs.filter { Net.isLocal(it) }.map { InetAddresses.parseNumericAddress(it) }
            if (known.isNotEmpty()) for (n in nets) probe(n, null, known)
            if (broadcast) {
                for (n in nets) {
                    if (n == null) continue
                    val directed = cm.getLinkProperties(n)?.linkAddresses.orEmpty().mapNotNull { Net.broadcastOf(it) }
                    probe(n, null, listOf(InetAddress.getByName("255.255.255.255")) + directed)
                }
                for (ni in NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()) {
                    if (!ni.isUp || ni.isLoopback) continue
                    if (Net.SKIP.matches(ni.name)) continue       // not the mobile network, VPNs or USB tethering
                    for (ia in ni.interfaceAddresses) {
                        val brd = ia.broadcast ?: continue
                        probe(null, ia.address, listOf(brd))
                    }
                }
            }
            val end = System.currentTimeMillis() + timeoutMs
            val buf = ByteArray(128)
            while (System.currentTimeMillis() < end && probes.isNotEmpty()) {
                for (pr in probes) {
                    try {
                        val p = DatagramPacket(buf, buf.size)
                        pr.sock.receive(p)
                        val from = p.address
                        if (from is Inet4Address && Net.isLocal(from) && Disco.same(p.data.copyOf(p.length), want))
                            return Pair(from.hostAddress ?: continue, pr.net)
                    } catch (_: SocketTimeoutException) {
                    } catch (_: Exception) {}
                }
            }
            return null
        } finally {
            probes.forEach { try { it.sock.close() } catch (_: Exception) {} }
        }
    }

    /** mDNS lookup of the peer; best effort, only a hint (trust comes from the pinned certificate). */
    private fun discover(ctx: Context, peerId: String, timeoutMs: Long = 4000): Pair<String, Int>? {
        val nsd = ctx.getSystemService(NsdManager::class.java)
        val latch = CountDownLatch(1)
        val found = java.util.concurrent.atomic.AtomicReference<Pair<String, Int>?>(null)
        fun resolver() = object : NsdManager.ResolveListener {
            override fun onResolveFailed(i: NsdServiceInfo, e: Int) {}
            override fun onServiceResolved(i: NsdServiceInfo) {
                val id = i.attributes["id"]?.toString(Charsets.UTF_8)
                val host = i.host
                if (id == peerId.take(16) && host is Inet4Address && host.hostAddress != null) {
                    found.set(host.hostAddress!! to i.port)
                    latch.countDown()
                }
            }
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(i: NsdServiceInfo) { try { nsd.resolveService(i, resolver()) } catch (_: Exception) {} }
            override fun onServiceLost(i: NsdServiceInfo) {}
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) { latch.countDown() }
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
        }
        return try {
            nsd.discoverServices("_foxdrop._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            found.get()
        } catch (e: Exception) {
            null
        } finally {
            try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {}
        }
    }
}
