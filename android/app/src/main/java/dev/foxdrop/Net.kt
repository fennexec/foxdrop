package dev.foxdrop

import android.content.Context
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.LinkAddress
import android.net.Network
import android.net.NetworkCapabilities
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Android only routes an *unbound* socket over the DEFAULT network. If the phone is joined to a Wi-Fi with
 * no internet (a PC-hosted hotspot, an offline router) the default stays cellular, and a plain
 * connect() to 10.42.0.1 would leave through the mobile network and fail. So we bind sockets to a
 * specific Network ourselves.
 */
object Net {
    /** USB tethering: FoxDrop doesn't use it (with a cable there are other ways to copy files). */
    private val TETHER = Regex("^(rndis|ncm|usb)\\d*$")
    /** Interfaces that are never a shared network with a nearby device. */
    val SKIP = Regex("^(lo|rmnet|ccmni|dummy|tun|p2p|ip6tnl|ifb|sit|ip_vti|ip6_vti|gre|rndis|ncm|usb).*")

    /** Is [a] on this phone's USB tethering link? Such connections and probes are ignored. */
    fun onTether(a: InetAddress?): Boolean {
        val b = (a as? Inet4Address)?.address ?: return false
        return (NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()).any { ni ->
            TETHER.matches(ni.name) && ni.interfaceAddresses.any { ia ->
                val mine = (ia.address as? Inet4Address)?.address ?: return@any false
                val bits = ia.networkPrefixLength.toInt()
                val mask = if (bits == 0) 0 else -1 shl (32 - bits)
                (ByteBuffer.wrap(mine).int and mask) == (ByteBuffer.wrap(b).int and mask)
            }
        }
    }

    /** Wi-Fi / Ethernet networks first (they are often "no internet", so never the default), then null = default. */
    @Suppress("DEPRECATION")
    fun candidates(ctx: Context): List<Network?> {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val local = cm.allNetworks.filter { n ->
            val c = cm.getNetworkCapabilities(n)
            c != null && !c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        return local + listOf<Network?>(null)
    }

    /**
     * Could a computer share a network with us? A connected Wi-Fi/Ethernet network, or a local interface such as our
     * hotspot. If not, senders skip the LAN attempts and go straight to Wi-Fi Direct.
     */
    fun hasLan(ctx: Context): Boolean {
        if (candidates(ctx).any { it != null }) return true
        val skip = SKIP
        return (java.net.NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()).any { ni ->
            ni.isUp && !skip.matches(ni.name) && ni.interfaceAddresses.any { it.address is Inet4Address && it.address.isSiteLocalAddress }
        }
    }

    /**
     * This device's IPv4 addresses that a nearby device could reach: Wi-Fi, Ethernet, our hotspot.
     * Never the mobile network, VPNs or Wi-Fi Direct groups; only private addresses (for a pairing code).
     */
    fun localIPv4s(): List<String> {
        val skip = SKIP
        return (java.net.NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList())
            .filter { it.isUp && !it.isLoopback && !skip.matches(it.name) }
            .flatMap { ni -> ni.interfaceAddresses.map { it.address } }
            .filter { it is Inet4Address && it.isSiteLocalAddress }
            .mapNotNull { it.hostAddress }
            .distinct()
    }

    /**
     * TCP to host:port, the knock (PROTOCOL.md "Knock"), then the TLS 1.3 handshake, trying each network in turn.
     * Throws the last error.
     */
    fun open(factory: SSLSocketFactory, host: String, port: Int, nets: List<Network?>, timeoutMs: Int = 2000,
             knock: () -> ByteArray): SSLSocket {
        var last: Exception? = null
        for (n in nets) {
            val raw = Socket()
            try {
                n?.bindSocket(raw)
                raw.connect(InetSocketAddress(host, port), timeoutMs)
                raw.soTimeout = 10_000
                raw.getOutputStream().apply { write(knock()); flush() }
                val s = factory.createSocket(raw, host, port, true) as SSLSocket
                s.enabledProtocols = arrayOf("TLSv1.3")
                Identity.noResumption(s)
                s.startHandshake()
                return s
            } catch (e: Exception) {
                last = e
                try { raw.close() } catch (_: Exception) {}
            }
        }
        throw last ?: IOException("no network available")
    }

    /** PROTOCOL.md "Network policy": only private, link-local or loopback addresses, never the internet. */
    fun isLocal(a: InetAddress?): Boolean {
        if (a == null || a.isAnyLocalAddress || a.isMulticastAddress) return false
        if (a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress) return true
        return a is Inet6Address && (a.address[0].toInt() and 0xfe) == 0xfc          // fc00::/7 unique local
    }

    /** Literal IP strings only: never resolves names, so it can't cause a DNS lookup. */
    fun isLocal(host: String): Boolean =
        InetAddresses.isNumericAddress(host) && isLocal(InetAddresses.parseNumericAddress(host))

    /** Open, with every non-local host refused before any packet is sent. */
    fun openLocal(factory: SSLSocketFactory, host: String, port: Int, nets: List<Network?>, timeoutMs: Int = 2000,
                  knock: () -> ByteArray): SSLSocket {
        if (!isLocal(host)) throw IOException("$host is not a local address, refused")
        return open(factory, host, port, nets, timeoutMs, knock)
    }

    /** Runs [work] with the processor and Wi-Fi kept awake, so a transfer goes on at full speed with the screen off. */
    @Suppress("DEPRECATION")
    fun <T> awake(ctx: Context, work: () -> T): T {
        val cpu = ctx.getSystemService(android.os.PowerManager::class.java)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "FoxDrop:transfer").apply { setReferenceCounted(false) }
        val wifi = ctx.applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
            ?.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "FoxDrop:transfer")
            ?.apply { setReferenceCounted(false) }
        try {
            cpu.acquire(6 * 3_600_000L)                 // the timeout is only a safety net: released below
            wifi?.acquire()
            return work()
        } finally {
            if (cpu.isHeld) cpu.release()
            wifi?.release()
        }
    }

    /** Directed broadcast address of an IPv4 link address (e.g. 10.42.0.5/24 -> 10.42.0.255). */
    fun broadcastOf(la: LinkAddress): InetAddress? {
        val a = la.address as? Inet4Address ?: return null
        val ip = ByteBuffer.wrap(a.address).int
        val mask = if (la.prefixLength == 0) 0 else (-1 shl (32 - la.prefixLength))
        return InetAddress.getByAddress(ByteBuffer.allocate(4).putInt(ip or mask.inv()).array())
    }

}

/**
 * Connections that haven't proven anything yet: at most [total], and [perIp] from one address, so that a single
 * stranger can't occupy every slot.
 */
class Slots(private val total: Int = 16, private val perIp: Int = 4) {
    private val used = HashMap<InetAddress, Int>()

    @Synchronized
    fun take(a: InetAddress): Boolean {
        val n = used[a] ?: 0
        if (n >= perIp || used.values.sum() >= total) return false
        used[a] = n + 1
        return true
    }

    @Synchronized
    fun free(a: InetAddress) {
        val n = (used[a] ?: return) - 1
        if (n <= 0) used.remove(a) else used[a] = n
    }
}

/** Per-address limit on failed handshakes: [limit] failures within [windowMs] -> ignored for [banMs]. Loopback exempt. */
class FailGate(private val limit: Int = 5, private val windowMs: Long = 60_000, private val banMs: Long = 300_000) {
    private val fails = ConcurrentHashMap<String, MutableList<Long>>()
    private val banned = ConcurrentHashMap<String, Long>()

    fun allowed(a: InetAddress): Boolean {
        val until = banned[a.hostAddress ?: return false] ?: return true
        if (until > System.currentTimeMillis()) return false
        banned.remove(a.hostAddress)
        return true
    }

    @Synchronized
    fun failed(a: InetAddress) {
        if (a.isLoopbackAddress) return
        val ip = a.hostAddress ?: return
        val now = System.currentTimeMillis()
        if (fails.size > 4096) fails.entries.removeIf { now - it.value.last() >= windowMs }
        val recent = (fails[ip].orEmpty().filter { now - it < windowMs } + now).toMutableList()
        if (recent.size >= limit) {
            fails.remove(ip)
            banned[ip] = now + banMs
        } else fails[ip] = recent
    }
}
