package dev.foxdrop

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import java.nio.ByteBuffer
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Bluetooth LE doorbell (PROTOCOL.md "Doorbell"): while this phone waits to send over Wi-Fi Direct, it advertises a
 * keyed token so the paired computer (listening passively) starts its Wi-Fi Direct search. Non-connectable and
 * non-scannable (no GATT, nothing to connect to), random address, token changes every 30 s and identifies nobody
 * without the pair's discovery key. Only ever on for a user-started send.
 */
class Bell private constructor(private val peer: Peer, private val dk: ByteArray, private val phoneWindow: Long? = null) {
    companion object {
        private const val TAG = "FoxDrop"
        private const val COMPANY = 0xFFFF                     // Bluetooth SIG: reserved for internal use
        const val COMPANY_ID = COMPANY
        const val WINDOW_S = 30L
        /** The advertisement carries only the keyed tag: no magic, no version byte (PROTOCOL.md "Doorbell"). */
        const val LEN = 16

        /** "Open a Wi-Fi Direct link, I want to send to you" (to a computer). */
        fun tag(dk: ByteArray, receiverId: String, window: Long): ByteArray =
            hmac(dk, "FDBELL3".toByteArray(Charsets.US_ASCII), unhex(receiverId), be(window)).copyOf(LEN)

        /** Android 12+: the "Nearby devices" runtime permission; older versions grant BLUETOOTH_ADMIN at install. */
        fun allowed(ctx: Context) = android.os.Build.VERSION.SDK_INT < 31 ||
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED

        private fun hmac(dk: ByteArray, vararg parts: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(dk, "HmacSHA256"))
            parts.forEach { mac.update(it) }
            return mac.doFinal()
        }
        private fun be(window: Long) = ByteBuffer.allocate(8).putLong(window).array()

        /** "Join the group I created for you" (to a phone), for [window] = the 30-s window the group was made in. */
        fun tag2(dk: ByteArray, receiverId: String, window: Long): ByteArray =
            hmac(dk, "FDBELL4".toByteArray(Charsets.US_ASCII), unhex(receiverId), be(window)).copyOf(LEN)

        /**
         * The one-time Wi-Fi Direct group both phones compute on their own (nothing is sent over the air): network
         * name "DIRECT-" + 10 hex characters and a 22-character passphrase, from the pair's key, the receiver and
         * the window. Different for every send and every pair; reveals nothing to anyone without the key.
         */
        fun groupCredentials(dk: ByteArray, receiverId: String, window: Long): Pair<String, String> {
            val k = hmac(dk, "FDGRP1".toByteArray(Charsets.US_ASCII), unhex(receiverId), be(window))
            val ssid = "DIRECT-" + k.copyOfRange(0, 5).joinToString("") { "%02x".format(it) }
            val psk = android.util.Base64.encodeToString(k.copyOfRange(5, 21),
                android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING or android.util.Base64.URL_SAFE)
            return ssid to psk
        }

        /** Starts ringing for [peer], or null (no permission, Bluetooth off, no key). */
        @SuppressLint("MissingPermission")
        fun ring(ctx: Context, peer: Peer): Bell? {
            if (!allowed(ctx) || peer.dk.length != 64) return null
            val adv = ctx.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled }
                ?.bluetoothLeAdvertiser ?: return null
            return Bell(peer, unhex(peer.dk)).also { it.start(adv) }
        }

        /** Version 2 doorbell for a phone: "our group for window [window] is up". Same rules as [ring]. */
        @SuppressLint("MissingPermission")
        fun ringPhone(ctx: Context, peer: Peer, window: Long): Bell? {
            if (!allowed(ctx) || peer.dk.length != 64) return null
            val adv = ctx.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled }
                ?.bluetoothLeAdvertiser ?: return null
            return Bell(peer, unhex(peer.dk), window).also { it.start(adv) }
        }
    }

    private var set: AdvertisingSet? = null
    private var window = -1L
    @Volatile private var stopped = false
    private var advertiser: android.bluetooth.le.BluetoothLeAdvertiser? = null

    private val callback = object : AdvertisingSetCallback() {
        override fun onAdvertisingSetStarted(s: AdvertisingSet?, txPower: Int, status: Int) {
            if (status != ADVERTISE_SUCCESS) Log.w(TAG, "doorbell: advertising failed ($status)")
            set = s
            if (stopped) stop()
        }
    }

    private fun data(): AdvertiseData {
        window = phoneWindow ?: (System.currentTimeMillis() / 1000 / WINDOW_S)
        val payload = if (phoneWindow != null) tag2(dk, peer.id, phoneWindow) else tag(dk, peer.id, window)
        return AdvertiseData.Builder().setIncludeDeviceName(false).setIncludeTxPowerLevel(false)
            .addManufacturerData(COMPANY, payload).build()
    }

    @SuppressLint("MissingPermission")
    private fun start(adv: android.bluetooth.le.BluetoothLeAdvertiser) {
        advertiser = adv
        val params = AdvertisingSetParameters.Builder()
            .setLegacyMode(true).setConnectable(false).setScannable(false)
            .setInterval(AdvertisingSetParameters.INTERVAL_LOW)            // ~100 ms, only for these seconds
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_MEDIUM)
            .build()
        adv.startAdvertisingSet(params, data(), null, null, null, callback)
        Log.i(TAG, "doorbell: ringing ${peer.name}")
    }

    /** Call about once a second: rotates the token at each window boundary. */
    @SuppressLint("MissingPermission")
    fun refresh() {
        if (!stopped && phoneWindow == null && System.currentTimeMillis() / 1000 / WINDOW_S != window) set?.setAdvertisingData(data())
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        stopped = true
        try { advertiser?.stopAdvertisingSet(callback) } catch (_: Exception) {}
        Log.i(TAG, "doorbell: stopped")
    }
}

/**
 * Listens for "join my group" doorbells addressed to this phone (PROTOCOL.md "Phone to phone") while FoxDrop is on.
 * Low-power scan with a hardware filter on the doorbell's prefix: the Bluetooth chip does the matching and only
 * wakes us for a candidate; we then check the keyed token against every paired key. Never transmits.
 */
class BellListener(private val ctx: Context, private val onRing: (peer: Peer, window: Long) -> Unit) {
    private companion object { const val TAG = "FoxDrop" }
    private var scanner: android.bluetooth.le.BluetoothLeScanner? = null
    private val heard = HashMap<String, Long>()          // "peer id/window" -> when, so one doorbell rings once

    fun allowed() = if (android.os.Build.VERSION.SDK_INT >= 31)
        ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
    else ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private val callback = object : android.bluetooth.le.ScanCallback() {
        override fun onScanResult(type: Int, r: android.bluetooth.le.ScanResult) = check(r)
        override fun onBatchScanResults(rs: MutableList<android.bluetooth.le.ScanResult>) = rs.forEach { check(it) }
        override fun onScanFailed(code: Int) { Log.w(TAG, "doorbell listener: scan failed ($code)") }
    }

    private fun check(r: android.bluetooth.le.ScanResult) {
        val d = r.scanRecord?.getManufacturerSpecificData(Bell.COMPANY_ID) ?: return
        if (d.size != Bell.LEN) return
        val tag = d
        val me = Identity.id()
        val now = System.currentTimeMillis() / 1000 / Bell.WINDOW_S
        for (p in Store.peers(ctx)) {
            if (p.dk.length != 64) continue
            val dk = unhex(p.dk)
            for (w in now - 3..now + 1) {                 // the sender keeps one window's token for up to 90 s
                if (!java.security.MessageDigest.isEqual(Bell.tag2(dk, me, w), tag)) continue
                val key = p.id + "/" + w
                synchronized(heard) {
                    val t = System.currentTimeMillis()
                    heard.entries.removeAll { t - it.value > 5 * 60_000 }
                    if (heard.containsKey(key)) return
                    heard[key] = t
                }
                Log.i(TAG, "doorbell: ${p.name} wants to send over Wi-Fi Direct")
                onRing(p, w)
                return
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        stop()
        if (!allowed()) { Log.i(TAG, "doorbell listener off: no Bluetooth scan permission"); return }
        val s = ctx.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
        if (s == null) { Log.i(TAG, "doorbell listener off: Bluetooth is off"); return }
        // the Bluetooth chip wakes us only for this company id; the keyed tag is checked in [check]
        val filter = android.bluetooth.le.ScanFilter.Builder().setManufacturerData(Bell.COMPANY_ID, byteArrayOf()).build()
        val settings = android.bluetooth.le.ScanSettings.Builder()
            .setScanMode(android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_POWER).build()
        try {
            s.startScan(listOf(filter), settings, callback)
            scanner = s
            Log.i(TAG, "doorbell listener: on (low power, hardware filter)")
        } catch (e: Exception) {
            Log.w(TAG, "doorbell listener: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        try { scanner?.stopScan(callback) } catch (_: Exception) {}
        scanner = null
    }
}
