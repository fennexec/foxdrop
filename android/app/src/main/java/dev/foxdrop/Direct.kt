package dev.foxdrop

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Wi-Fi Direct link (PROTOCOL.md "Wi-Fi Direct"). The phone always hosts the group (group owner intent 15,
 * Android's 192.168.49.0/24) next to its normal Wi-Fi; the computer joins as a plain client.
 * Android connects without a prompt only when we asked for the peer ourselves, so the phone requests the
 * computer while the computer requests the phone. Only paired computers' addresses (learned over TLS) are ever
 * requested, the phone is only visible while sending or during a "Receive from PC" window, and the group is
 * removed afterwards. The link carries nothing but FoxDrop's pinned TLS; it is never trusted by itself.
 */
object Direct {
    private const val TAG = "FoxDrop"
    private val MAC = Regex("^[0-9a-f]{2}(:[0-9a-f]{2}){5}$")
    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null

    /**
     * This phone's own Wi-Fi Direct address and name, sent to paired computers over TLS. Android hides the real
     * address from apps (02:00:00:00:00:00), so computers find the phone by its name; TLS decides trust.
     */
    @Volatile var myAddress: String? = null
        private set
    @Volatile var myName: String? = null
        private set

    fun mac(v: String?): String? =
        v?.lowercase()?.takeIf { MAC.matches(it) && it != "02:00:00:00:00:00" && it != "00:00:00:00:00:00" }

    /** Adds what we tell a paired device about our Wi-Fi Direct side (PROTOCOL.md "Wi-Fi Direct"). */
    fun identity(o: JSONObject): JSONObject {
        myAddress?.let { o.put("p2p", it) }
        myName?.let { o.put("p2p_name", it) }
        o.put("p2p_join", true)                 // we can join a group created with derived credentials (Android 10+)
        return o
    }

    /**
     * The runtime permission Wi-Fi Direct needs: "Nearby devices" on Android 13+. Android 10-12 have no such
     * permission and only allow Wi-Fi Direct with precise location (FoxDrop still never reads a location).
     */
    val permission: String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION

    fun allowed(ctx: Context) = ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    /** What to tell the user when [allowed] is false. */
    val permissionHint: String =
        if (Build.VERSION.SDK_INT >= 33) "Wi-Fi Direct needs the Nearby devices permission (Settings → Apps → FoxDrop → Permissions)."
        else "On this Android version Wi-Fi Direct needs the Location permission and Location switched on (FoxDrop never reads your location)."

    private fun channel(ctx: Context): Pair<WifiP2pManager, WifiP2pManager.Channel> {
        val m = manager ?: ctx.getSystemService(WifiP2pManager::class.java).also { manager = it }
        val c = channel ?: m.initialize(ctx.applicationContext, Looper.getMainLooper(), null).also { channel = it }
        return m to c
    }

    private fun logged(what: String) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() { Log.i(TAG, "Wi-Fi Direct: $what") }
        override fun onFailure(reason: Int) { Log.w(TAG, "Wi-Fi Direct: $what failed ($reason)") }
    }

    @SuppressLint("MissingPermission")
    fun refreshAddress(ctx: Context) {
        if (!allowed(ctx)) return
        val (m, c) = channel(ctx)
        m.requestDeviceInfo(c) { d ->
            myAddress = mac(d?.deviceAddress)
            myName = d?.deviceName?.replace(Regex("[\\u0000-\\u001f\\u007f]"), "")?.trim()?.take(64)?.ifEmpty { null }
        }
    }

    /**
     * Findable by nearby Wi-Fi Direct devices; Android stops by itself after about 2 minutes. Searches the three
     * social channels only (where Wi-Fi Direct devices meet) instead of first scanning every 2.4/5/6 GHz channel.
     */
    @SuppressLint("MissingPermission")
    fun setVisible(ctx: Context, on: Boolean) {
        if (!allowed(ctx)) return
        val (m, c) = channel(ctx)
        when {
            !on -> m.stopPeerDiscovery(c, logged("hidden"))
            Build.VERSION.SDK_INT >= 33 && m.isChannelConstrainedDiscoverySupported ->
                m.discoverPeersOnSocialChannels(c, logged("visible (social channels)"))
            else -> m.discoverPeers(c, logged("visible"))
        }
    }

    /** Asks for the paired computer at [address]; we always host (intent 15) so the computer never routes. */
    @SuppressLint("MissingPermission")
    fun request(ctx: Context, address: String) {
        if (!allowed(ctx) || mac(address) == null) return
        val (m, c) = channel(ctx)
        val cfg = WifiP2pConfig().apply {
            deviceAddress = address
            wps.setup = WpsInfo.PBC
            groupOwnerIntent = 15
        }
        m.connect(c, cfg, logged("request $address"))
    }

    fun leave(ctx: Context) {
        if (!allowed(ctx)) return
        val (m, c) = channel(ctx)
        m.removeGroup(c, logged("group removed"))
    }

    /** Paired computers' Wi-Fi Direct addresses: the only peers this phone ever asks for. */
    fun pairedAddresses(ctx: Context): Set<String> = Store.peers(ctx).mapNotNull { mac(it.p2p) }.toSet()

    /** Calls [onSeen] with each paired computer currently searching for us (while a receiver is registered). */
    fun watch(ctx: Context, onSeen: (String) -> Unit): BroadcastReceiver {
        val app = ctx.applicationContext
        val (m, c) = channel(app)
        val rx = object : BroadcastReceiver() {
            @SuppressLint("MissingPermission")
            override fun onReceive(context: Context, i: Intent) {
                if (!allowed(app)) return
                m.requestPeers(c) { list ->
                    val paired = pairedAddresses(app)
                    list?.deviceList?.mapNotNull { mac(it.deviceAddress) }?.filter { it in paired }?.forEach(onSeen)
                }
            }
        }
        ContextCompat.registerReceiver(app, rx, IntentFilter(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        return rx
    }

    /**
     * Blocking (background thread): rings the Bluetooth doorbell (see Bell), becomes visible, waits until [peer]
     * searches for us (doorbell, `foxdrop link` or `foxdrop send`), asks for it and waits until our group is up.
     * true = link ready.
     */
    fun link(ctx: Context, peer: Peer, timeoutMs: Long = 90_000): Boolean {
        val address = mac(peer.p2p) ?: return false
        if (!allowed(ctx)) return false
        val app = ctx.applicationContext
        val (m, c) = channel(app)
        val up = CountDownLatch(1)
        var requested = false
        val seen = watch(app) { a ->
            if (a == address && !requested) {
                requested = true
                request(app, a)
            }
        }
        val formed = object : BroadcastReceiver() {
            override fun onReceive(context: Context, i: Intent) {
                m.requestConnectionInfo(c) { info -> if (info?.groupFormed == true && info.isGroupOwner) up.countDown() }
            }
        }
        ContextCompat.registerReceiver(app, formed, IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        val bell = Bell.ring(app, peer)
        return try {
            setVisible(app, true)
            val end = System.currentTimeMillis() + timeoutMs
            var ok = false
            while (!ok && System.currentTimeMillis() < end) {
                ok = up.await(1, TimeUnit.SECONDS)
                bell?.refresh()
            }
            ok
        } finally {
            bell?.stop()
            app.unregisterReceiver(seen)
            app.unregisterReceiver(formed)
            setVisible(app, false)
        }
    }

    // ---------------------------------------------------------------- phone to phone (PROTOCOL.md "Phone to phone")

    /** Polls until we are in a formed group as owner ([owner]) or client; false after [timeoutMs]. */
    private fun waitGroup(app: Context, owner: Boolean, timeoutMs: Long): Boolean {
        val (m, c) = channel(app)
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val got = CountDownLatch(1)
            var ok = false
            m.requestConnectionInfo(c) { info -> ok = info?.groupFormed == true && info.isGroupOwner == owner; got.countDown() }
            got.await(2, TimeUnit.SECONDS)
            if (ok) return true
            Thread.sleep(500)
        }
        return false
    }

    private fun groupConfig(peer: Peer, receiverId: String, window: Long): WifiP2pConfig {
        val (ssid, psk) = Bell.groupCredentials(unhex(peer.dk), receiverId, window)
        return WifiP2pConfig.Builder().setNetworkName(ssid).setPassphrase(psk)
            .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO).enablePersistentMode(false).build()
    }

    /**
     * Sender, blocking: creates our group with the credentials only [peer] can compute, then rings the version 2
     * doorbell so it joins. Returns a handle that stops the doorbell (the group stays until [leave]), or null.
     * No prompt on either phone: the other phone joins with the passphrase, there is no negotiation to approve.
     */
    @SuppressLint("MissingPermission")
    fun hostFor(ctx: Context, peer: Peer): AutoCloseable? {
        if (!allowed(ctx) || peer.dk.length != 64) return null
        val app = ctx.applicationContext
        val (m, c) = channel(app)
        val window = System.currentTimeMillis() / 1000 / Bell.WINDOW_S
        val removed = CountDownLatch(1)                           // a leftover group of ours would block createGroup
        m.removeGroup(c, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = removed.countDown()
            override fun onFailure(reason: Int) = removed.countDown()
        })
        removed.await(3, TimeUnit.SECONDS)
        val created = CountDownLatch(1)
        var ok = false
        m.createGroup(c, groupConfig(peer, peer.id, window), object : WifiP2pManager.ActionListener {
            override fun onSuccess() { ok = true; created.countDown() }
            override fun onFailure(reason: Int) { Log.w(TAG, "Wi-Fi Direct: creating our group failed ($reason)"); created.countDown() }
        })
        created.await(5, TimeUnit.SECONDS)
        if (!ok || !waitGroup(app, owner = true, timeoutMs = 10_000)) {
            leave(app)
            return null
        }
        Log.i(TAG, "Wi-Fi Direct: our group for ${peer.name} is up")
        val bell = Bell.ringPhone(app, peer, window)
        if (bell == null) Log.w(TAG, "Wi-Fi Direct: doorbell unavailable (Bluetooth off or no permission)")
        return AutoCloseable { bell?.stop() }
    }

    /** Receiver, blocking: joins the group [peer] created for us in [window]. true = joined. */
    @SuppressLint("MissingPermission")
    fun join(ctx: Context, peer: Peer, window: Long): Boolean {
        if (!allowed(ctx) || peer.dk.length != 64) return false
        val app = ctx.applicationContext
        val (m, c) = channel(app)
        m.connect(c, groupConfig(peer, Identity.id(), window), logged("joining ${peer.name}"))
        val ok = waitGroup(app, owner = false, timeoutMs = 45_000)
        if (!ok) {
            m.cancelConnect(c, null)
            Log.w(TAG, "Wi-Fi Direct: couldn't join ${peer.name}'s group")
        } else Log.i(TAG, "Wi-Fi Direct: joined ${peer.name}'s group")
        return ok
    }
}
