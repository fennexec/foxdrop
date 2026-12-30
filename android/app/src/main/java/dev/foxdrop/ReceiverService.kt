package dev.foxdrop

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.pm.PackageManager
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLConnection
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * Listens for FoxDrop transfers (PROTOCOL.md "Transfer") while it is running. Only devices in the
 * paired list can even finish the TLS handshake; each offer additionally needs a tap on "Accept".
 * Files land in Downloads/FoxDrop via MediaStore (no storage permission needed, never overwrites).
 */
class ReceiverService : Service() {
    companion object {
        const val PORT = 47813
        private const val TAG = "FoxDrop"
        private const val ACTION_ACCEPT = "dev.foxdrop.ACCEPT"
        private const val ACTION_DECLINE = "dev.foxdrop.DECLINE"
        private const val CH_STATUS = "status"
        private const val CH_REQUEST = "requests"
        private const val CH_REQUEST_QUIET = "requests_quiet"        // while the drop-down panel is showing
        private const val CH_DONE = "done"
        /** mDNS would announce this phone's name to everyone on the Wi-Fi; UDP discovery makes it unnecessary. */
        private const val ADVERTISE_MDNS = false
        private const val MAX_FILES = 10_000
        private const val MAX_TOTAL = 20L * 1024 * 1024 * 1024

        @Volatile var running = false

        fun start(c: Context) = ContextCompat.startForegroundService(c, Intent(c, ReceiverService::class.java))
        /** FoxDrop off: stops everything (receiver, discovery, Wi-Fi Direct window/group/visibility, locks). */
        fun stop(c: Context) { c.stopService(Intent(c, ReceiverService::class.java)) }

        /** Off means off: while FoxDrop is off it isn't even offered in Android's share sheet. */
        fun setShareTarget(c: Context, on: Boolean) = c.packageManager.setComponentEnabledSetting(
            ComponentName(c, ShareActivity::class.java),
            if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP
        )

        // "Receive from PC" (tile / button): visible over Wi-Fi Direct for a limited time only
        private const val ACTION_WINDOW = "dev.foxdrop.WINDOW"
        private const val ACTION_WINDOW_OFF = "dev.foxdrop.WINDOW_OFF"
        private const val ACTION_BELLS = "dev.foxdrop.BELLS"
        /** After a permission change: (re)start the doorbell listener if FoxDrop is on. */
        fun refreshBells(c: Context) { if (running) c.startService(Intent(c, ReceiverService::class.java).setAction(ACTION_BELLS)) }
        private const val WINDOW_MS = 10 * 60_000L
        @Volatile var windowUntil = 0L
            private set

        fun windowActive() = running && System.currentTimeMillis() < windowUntil
        fun startWindow(c: Context) =
            ContextCompat.startForegroundService(c, Intent(c, ReceiverService::class.java).setAction(ACTION_WINDOW))
        fun stopWindow(c: Context) { if (running) c.startService(Intent(c, ReceiverService::class.java).setAction(ACTION_WINDOW_OFF)) }
    }

    private val pending = ConcurrentHashMap<Int, CompletableFuture<Boolean>>()
    private val nextId = AtomicInteger(100)
    private val busy = AtomicBoolean(false)
    private val gate = FailGate()
    private val handshakes = Slots()
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var server: java.net.ServerSocket? = null
    private val tlsCtx by lazy { Identity.sslContext(PinTrust { Store.peers(this).map { it.id }.toSet() }) }
    @Volatile private var udp: DatagramSocket? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private val main = Handler(Looper.getMainLooper())
    private var windowRx: BroadcastReceiver? = null
    private val requested = ConcurrentHashMap<String, Long>()
    private val renewWindow = object : Runnable {
        override fun run() {
            if (System.currentTimeMillis() >= windowUntil) return endWindow()
            Direct.setVisible(this@ReceiverService, true)       // Android stops being visible after ~2 min
            main.postDelayed(this, 90_000)
        }
    }
    /** Android's Wi-Fi packet filter drops broadcasts (i.e. discovery probes) unless an app holds this. */
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_STATUS, "Receiving", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_REQUEST, "Incoming files", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CH_REQUEST_QUIET, "Incoming files (panel shown)", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_DONE, "Received files", NotificationManager.IMPORTANCE_DEFAULT))
        ServiceCompat.startForeground(this, 1, status(),
            if (android.os.Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)   // type unknown before 14
        running = true
        setShareTarget(this, true)
        FoxDropTile.refresh(this)
        Identity.ensure()
        Direct.refreshAddress(this)
        multicastLock = getSystemService(WifiManager::class.java)?.createMulticastLock("FoxDrop discovery")
            ?.apply { setReferenceCounted(false); acquire() }
        pool.execute { serve() }
        pool.execute { answerDiscovery() }
        if (ADVERTISE_MDNS) registerMdns()
        bells.start()
        getSystemService(android.net.ConnectivityManager::class.java).registerNetworkCallback(
            android.net.NetworkRequest.Builder().addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), joined)
        ContextCompat.registerReceiver(this, bluetoothState,
            IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    /** Phone to phone: a paired phone created a Wi-Fi Direct group for us and rang; join it (FoxDrop on only). */
    private val bells = BellListener(this) { peer, window ->
        if (!busy.get()) pool.execute {
            // If the sender never connects (it crashed, or went out of range), don't stay in its group.
            if (Direct.join(this, peer, window)) main.postDelayed({
                if (running && !busy.get() && !windowActive()) Direct.leave(this)
            }, 120_000)
        }
    }
    /** Our address changed: tell the paired devices we last saw (Sender.sayHello), once things have settled. */
    private val hello = Runnable {
        if (running) pool.execute { try { Sender.sayHello(this) } catch (e: Exception) { Log.w(TAG, "hello: ${e.message}") } }
    }
    private val joined = object : android.net.ConnectivityManager.NetworkCallback() {
        private var last = emptyList<android.net.LinkAddress>()
        override fun onLinkPropertiesChanged(n: android.net.Network, p: android.net.LinkProperties) {
            val now = p.linkAddresses.filter { it.address is Inet4Address }
            if (now.isEmpty() || now == last) return
            last = now
            main.removeCallbacks(hello)
            main.postDelayed(hello, 1500)
        }
        override fun onLost(n: android.net.Network) { last = emptyList() }
    }
    private val bluetoothState = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (running && i.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1) ==
                android.bluetooth.BluetoothAdapter.STATE_ON) bells.start()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getIntExtra("id", -1) ?: -1
        when (intent?.action) {
            // Android 12+ asks for the unlock itself (setAuthenticationRequired); before that we have to insist
            ACTION_ACCEPT -> if (!getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked) pending[id]?.complete(true)
            ACTION_DECLINE -> pending[id]?.complete(false)
            ACTION_WINDOW -> startWindow()
            ACTION_WINDOW_OFF -> endWindow()
            ACTION_BELLS -> bells.start()
        }
        return START_NOT_STICKY
    }

    private fun status(): android.app.Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val window = windowUntil > System.currentTimeMillis()
        return NotificationCompat.Builder(this, CH_STATUS)
            .setSmallIcon(R.drawable.ic_paw)
            .setContentTitle(if (window) "FoxDrop: visible to your devices nearby" else "FoxDrop is ready to receive")
            .setContentText(
                if (window) "Visible over Wi-Fi Direct until " +
                    java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(windowUntil))
                else "Paired devices on this network can send you files"
            )
            .setOngoing(true).setContentIntent(open).build()
    }

    private fun refreshStatus() {
        getSystemService(NotificationManager::class.java).notify(1, status())
        FoxDropTile.refresh(this)
    }

    /** Visible for [WINDOW_MS]; asks for a paired computer (and nobody else) when it searches for us. */
    private fun startWindow() {
        if (!Direct.allowed(this)) {
            Log.w(TAG, "Receive from PC: " + Direct.permissionHint)
            return
        }
        windowUntil = System.currentTimeMillis() + WINDOW_MS
        if (windowRx == null) windowRx = Direct.watch(this) { a ->
            val now = System.currentTimeMillis()
            if (now < windowUntil && now - (requested[a] ?: 0L) > 30_000) {
                requested[a] = now
                Direct.request(this, a)
            }
        }
        main.removeCallbacks(renewWindow)
        renewWindow.run()
        refreshStatus()
    }

    private fun endWindow() {
        val was = windowRx != null
        windowUntil = 0L
        main.removeCallbacks(renewWindow)
        windowRx?.let { try { applicationContext.unregisterReceiver(it) } catch (_: Exception) {} }
        windowRx = null
        requested.clear()
        if (was) {
            Direct.setVisible(this, false)
            Direct.leave(this)
        }
        if (running) refreshStatus()
    }

    override fun onDestroy() {
        running = false                 // first: endWindow() must not re-post the status notification
        bells.stop()
        main.removeCallbacks(hello)
        try { getSystemService(android.net.ConnectivityManager::class.java).unregisterNetworkCallback(joined) } catch (_: Exception) {}
        try { unregisterReceiver(bluetoothState) } catch (_: Exception) {}
        endWindow()
        multicastLock?.release()
        try { server?.close() } catch (_: Exception) {}
        try { udp?.close() } catch (_: Exception) {}
        nsdListener?.let { try { getSystemService(NsdManager::class.java).unregisterService(it) } catch (_: Exception) {} }
        pending.values.forEach { it.complete(false) }
        pool.shutdownNow()
        getSystemService(NotificationManager::class.java).cancel(1)
        setShareTarget(this, false)
        FoxDropTile.refresh(this)
        super.onDestroy()
    }

    // ---------------------------------------------------------------- discovery (hint only)

    private fun registerMdns() {
        val info = NsdServiceInfo()
        info.serviceName = "FoxDrop " + Store.deviceName(this)
        info.serviceType = "_foxdrop._tcp"
        info.port = PORT
        info.setAttribute("id", Identity.id().take(16))
        info.setAttribute("v", "1")
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) { Log.w(TAG, "mDNS registration failed: $e") }
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
        }
        nsdListener = l
        try {
            getSystemService(NsdManager::class.java).registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: Exception) {
            Log.w(TAG, "mDNS unavailable: ${e.message}")
        }
    }

    /**
     * Answers keyed discovery probes (PROTOCOL.md "Discovery"): only a fresh, never-seen probe for this device,
     * tagged with a paired device's key, from a local address, gets an answer of the same size.
     */
    private fun answerDiscovery() {
        try {
            val me = Identity.id()
            val s = DatagramSocket(null)
            s.reuseAddress = true
            s.bind(InetSocketAddress(PORT))
            udp = s
            val buf = ByteArray(256)
            val seen = HashMap<ByteBuffer, Long>()
            var keys = emptyList<Pair<ByteArray, String>>()
            var loaded = 0L
            // each probe costs a few dozen HMACs: at most 10 per address and 100 in total per second
            var second = 0L
            val counts = HashMap<String, Int>()
            while (!s.isClosed) {
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (e: java.io.IOException) {
                    if (s.isClosed) break
                    Thread.sleep(200)
                    continue
                }
                if (p.length != Disco.LEN || !Net.isLocal(p.address) || Net.onTether(p.address)) continue
                val d = p.data.copyOf(p.length)
                val nonce = Disco.nonce(d)
                if (seen.containsKey(ByteBuffer.wrap(nonce))) continue
                val now = System.currentTimeMillis()
                if (now / 1000 != second) { second = now / 1000; counts.clear() }
                val ip = p.address.hostAddress ?: continue
                counts[ip] = (counts[ip] ?: 0) + 1
                counts[""] = (counts[""] ?: 0) + 1
                if (counts[ip]!! > 10 || counts[""]!! > 100) continue
                if (now - loaded > 5000) {
                    keys = Store.peers(this).filter { it.dk.length == 64 }.map { unhex(it.dk) to it.id }
                    loaded = now
                }
                val w0 = now / 1000 / Disco.WINDOW_S
                search@ for ((dk, id) in keys) for (w in w0 - Disco.SKEW_W..w0 + Disco.SKEW_W) {
                    if (!Disco.same(d, Disco.packet(dk, 'Q', me, nonce, w))) continue
                    seen[ByteBuffer.wrap(nonce)] = now
                    val r = Disco.packet(dk, 'R', me, nonce, w)
                    // the network can vanish between question and answer: that must not end discovery for good
                    try { s.send(DatagramPacket(r, r.size, p.address, p.port)) } catch (e: java.io.IOException) {
                        Log.w(TAG, "UDP answer: ${e.message}")
                    }
                    if (p.address is Inet4Address) Store.touch(this, id, ip)      // where it is now (a hint, never trust)
                    break@search
                }
                if (seen.size > 1024) seen.entries.removeIf { now - it.value > 2 * Disco.SKEW_W * Disco.WINDOW_S * 1000 }
            }
        } catch (e: Exception) {
            if (running) Log.w(TAG, "UDP discovery stopped: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- server

    private fun serve() {
        try {
            val ss = java.net.ServerSocket()          // plain TCP first: the knock comes before any TLS
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(PORT))
            server = ss
            while (!ss.isClosed) {
                val s = try { ss.accept() } catch (e: java.io.IOException) {
                    if (ss.isClosed) break
                    Log.w(TAG, "accept: ${e.message}")          // e.g. out of file handles: go on, don't stop receiving
                    Thread.sleep(200)
                    continue
                }
                val a = s.inetAddress
                // PROTOCOL.md "Network policy": local addresses only (never USB tethering), failure limit, bounded handshakes
                if (!Net.isLocal(a) || Net.onTether(a) || !gate.allowed(a) || !handshakes.take(a)) {
                    try { s.close() } catch (_: Exception) {}
                    continue
                }
                pool.execute { handle(s) }
            }
        } catch (e: Exception) {
            if (running) Log.e(TAG, "listener stopped: ${e.message}")
        }
    }

    private fun handle(raw: java.net.Socket) {
        var tls: SSLSocket? = null
        try {
            val knocker: Peer
            val s: SSLSocket
            try {
                // PROTOCOL.md "Knock": without a valid knock there is no TLS, so no certificate is ever shown
                knocker = Knock.from(Knock.read(raw), Identity.id(), Store.peers(this)) ?: throw IOException("no valid knock")
                raw.soTimeout = 10_000
                s = (tlsCtx.socketFactory.createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket).apply {
                    useClientMode = false
                    needClientAuth = true
                    enabledProtocols = arrayOf("TLSv1.3")
                    Identity.noResumption(this)
                }
                tls = s
                s.startHandshake()
            } catch (e: Exception) {
                gate.failed(raw.inetAddress)
                Log.w(TAG, "connection from ${raw.inetAddress.hostAddress} closed: ${e.message}")
                return
            } finally {
                handshakes.free(raw.inetAddress)
            }
            val id = sha256Hex(s.session.peerCertificates[0].encoded)
            val peer = Store.peers(this).firstOrNull { it.id == id } ?: return
            if (peer.id != knocker.id) return                // the knock and the certificate must be the same device
            val addr = s.inetAddress
            if (addr is Inet4Address) addr.hostAddress?.let { Store.touch(this, id, it) }
            val out = BufferedOutputStream(s.outputStream, 65536)
            if (!busy.compareAndSet(false, true)) {
                Wire.writeFrame(out, JSONObject().put("type", "reject").put("reason", "busy"))
                return
            }
            try { transfer(s, out, peer) } finally { busy.set(false) }
        } catch (e: Exception) {
            Log.w(TAG, "connection dropped: ${e.message}")
        } finally {
            try { (tls ?: raw).close() } catch (_: Exception) {}
            if (onDirectLink(raw.inetAddress)) main.postDelayed({ if (!windowActive()) Direct.leave(this) }, 3000)
        }
    }

    /** Android's Wi-Fi Direct group subnet (we always host it). */
    private fun onDirectLink(a: InetAddress?): Boolean {
        val b = a?.address ?: return false
        return b.size == 4 && b[0] == 192.toByte() && b[1] == 168.toByte() && b[2] == 49.toByte()
    }

    private fun reject(out: BufferedOutputStream, why: String) =
        Wire.writeFrame(out, JSONObject().put("type", "reject").put("reason", why))

    private fun transfer(s: SSLSocket, out: BufferedOutputStream, peer: Peer) {
        val inp = s.inputStream
        s.soTimeout = 120_000
        val offer = Wire.readFrame(inp)
        if (offer.optString("type") == "unpair") {
            // PROTOCOL.md "Unpair": an authenticated paired device asks to be forgotten; it can only remove itself
            Store.remove(this, peer.id)
            Wire.writeFrame(out, JSONObject().put("type", "unpaired"))
            Log.i(TAG, "${peer.name} unpaired itself")
            getSystemService(NotificationManager::class.java).notify(nextId.getAndIncrement(),
                NotificationCompat.Builder(this, CH_DONE).setSmallIcon(R.drawable.ic_paw)
                    .setContentTitle("${peer.name} removed this phone")
                    .setContentText("${peer.name} is no longer paired with FoxDrop on this phone.")
                    .setAutoCancel(true).build())
            return
        }
        if (offer.optString("type") != "offer") throw IOException("expected offer")
        Store.setP2p(this, peer.id, offer.optString("p2p"))
        Store.setJoins(this, peer.id, offer.optBoolean("p2p_join", false))
        val arr = offer.getJSONArray("files")
        if (arr.length() < 1 || arr.length() > MAX_FILES) throw IOException("bad file list")
        val entries = ArrayList<Pair<List<String>, Long>>()
        var total = 0L
        for (i in 0 until arr.length()) {
            val f = arr.getJSONObject(i)
            val size = f.get("size")
            val path = f.get("path")
            if ((size !is Int && size !is Long) || path !is String) throw IOException("bad entry")
            val n = (size as Number).toLong()
            if (n < 0) throw IOException("bad size")
            entries.add(Wire.safeParts(path) to n)
            if (n > MAX_TOTAL - total) return reject(out, "too large")    // no Long overflow past the size check
            total += n
        }
        val free = getExternalFilesDir(null)?.usableSpace ?: 0L
        if (total > free - 100L * 1024 * 1024) return reject(out, "not enough space")
        if (!askUser(peer, entries, total)) return reject(out, "declined")
        Net.awake(this) { receive(inp, out, s, peer, entries, total) }
    }

    private fun receive(inp: java.io.InputStream, out: BufferedOutputStream, s: SSLSocket, peer: Peer,
                        entries: List<Pair<List<String>, Long>>, total: Long) {
        Wire.writeFrame(out, Direct.identity(JSONObject().put("type", "accept")))

        s.soTimeout = 60_000
        var received = 0
        for ((parts, size) in entries) {
            val uri = createPending(parts)
            try {
                val md = MessageDigest.getInstance("SHA-256")
                contentResolver.openOutputStream(uri)!!.use { os ->
                    val buf = ByteArray(65536)
                    var left = size
                    while (left > 0) {
                        val r = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (r < 0) throw IOException("connection closed mid-file")
                        os.write(buf, 0, r)
                        md.update(buf, 0, r)
                        left -= r
                    }
                }
                if (!MessageDigest.isEqual(Wire.readFully(inp, 32), md.digest())) throw IOException("checksum mismatch")
                val v = ContentValues()
                v.put(MediaStore.MediaColumns.IS_PENDING, 0)
                contentResolver.update(uri, v, null, null)
                received++
            } catch (e: Exception) {
                contentResolver.delete(uri, null, null)
                try {
                    Wire.writeFrame(out, JSONObject().put("type", "done").put("ok", false).put("reason", e.message ?: "error"))
                } catch (_: Exception) {}
                throw e
            }
        }
        Wire.writeFrame(out, JSONObject().put("type", "done").put("ok", true).put("received", received))
        val done = NotificationCompat.Builder(this, CH_DONE)
            .setSmallIcon(R.drawable.ic_paw)
            .setContentTitle("Received $received file${if (received == 1) "" else "s"} from ${peer.name}")
            .setContentText("Saved in Downloads/FoxDrop (${human(total)})")
            .setAutoCancel(true).build()
        getSystemService(NotificationManager::class.java).notify(nextId.getAndIncrement(), done)
    }

    private fun createPending(parts: List<String>): Uri {
        val name = parts.last()
        val v = ContentValues()
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        v.put(MediaStore.MediaColumns.MIME_TYPE, URLConnection.guessContentTypeFromName(name) ?: "application/octet-stream")
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, (listOf("Download", "FoxDrop") + parts.dropLast(1)).joinToString("/"))
        v.put(MediaStore.MediaColumns.IS_PENDING, 1)
        // MediaStore picks a free name by itself, except when its index still lists a file that was deleted behind its
        // back (seen on Android 10): then the insert fails, so choose the next name ourselves.
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        var why = "cannot create file"
        for (i in 0..50) {
            if (i > 0) v.put(MediaStore.MediaColumns.DISPLAY_NAME, "${name.substring(0, dot)} ($i)${name.substring(dot)}")
            try {
                contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)?.let { return it }
            } catch (e: Exception) {
                why = e.message ?: why
            }
        }
        throw IOException(why)
    }

    // ---------------------------------------------------------------- accept / decline prompt

    private fun askUser(peer: Peer, entries: List<Pair<List<String>, Long>>, total: Long): Boolean {
        val id = nextId.getAndIncrement()
        val answer = CompletableFuture<Boolean>()
        pending[id] = answer
        fun action(a: String, code: Int) = PendingIntent.getService(
            this, code, Intent(this, ReceiverService::class.java).setAction(a).putExtra("id", id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val names = entries.take(4).joinToString(", ") { it.first.joinToString("/") } + if (entries.size > 4) " …" else ""
        val title = "${peer.name} wants to send ${entries.size} file${if (entries.size == 1) "" else "s"}"
        // AirDrop-style panel (when allowed and unlocked); whichever is answered first, panel or notification, wins.
        // With the panel up, the notification stays silent in the shade instead of popping up over it.
        val sheet = IncomingSheet.show(this, title, "$names · ${human(total)}", "From device ${peer.id.take(8)}") { ok ->
            answer.complete(ok)
        }
        val channel = if (sheet != null) CH_REQUEST_QUIET else CH_REQUEST
        // Lock screen: no sender, no file names.
        val public = NotificationCompat.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_paw)
            .setContentTitle("Incoming files")
            .setContentText("Unlock to see and accept")
            .build()
        val n = NotificationCompat.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_paw)
            .setContentTitle(title)
            .setContentText("$names · ${human(total)}")
            .setStyle(NotificationCompat.BigTextStyle().bigText("$names\n${human(total)}\nFrom device ${peer.id.take(8)}"))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .apply { if (android.os.Build.VERSION.SDK_INT >= 31) setColor(getColor(android.R.color.system_accent1_500)) }  // phone's accent
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setTimeoutAfter(60_000)
            // Decline first and Accept clearly labelled, so the two are hard to confuse;
            // accepting writes to storage, so it needs the phone unlocked (Android 12+).
            .addAction(NotificationCompat.Action.Builder(0, "Decline", action(ACTION_DECLINE, id * 2 + 1)).build())
            .addAction(
                NotificationCompat.Action.Builder(0, "Accept files", action(ACTION_ACCEPT, id * 2))
                    .setAuthenticationRequired(true).build()
            )
            .build()
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(id, n)
        return try {
            answer.get(60, TimeUnit.SECONDS)
        } catch (e: Exception) {
            false
        } finally {
            pending.remove(id)
            nm.cancel(id)
            sheet?.dismiss()
        }
    }
}
