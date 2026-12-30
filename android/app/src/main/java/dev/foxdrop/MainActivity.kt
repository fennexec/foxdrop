package dev.foxdrop

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.graphics.Color
import android.view.Gravity
import android.view.WindowManager
import android.widget.ImageView
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import android.content.res.ColorStateList
import android.view.View
import android.view.ViewGroup
import androidx.core.view.WindowInsetsControllerCompat
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.integration.android.IntentIntegrator
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** One screen: the fox and the master switch, send, devices and pairing, this phone. Plain views, no extra libraries. */
class MainActivity : Activity() {
    private companion object {
        const val REQ_PICK = 41
        const val REQ_NOTIF = 42
    }

    private lateinit var col: LinearLayout
    private lateinit var look: Look
    private lateinit var fox: FoxView
    private val pad by lazy { (16 * resources.displayMetrics.density).toInt() }
    private var showLinkField = false

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Identity.ensure()
        look = Look(this)
        fox = FoxView(this)
        col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(look.dp(16), look.dp(8), look.dp(16), look.dp(24))
        }
        val scroll = ScrollView(this).apply { addView(col); isFillViewport = true; setBackgroundColor(look.bg) }
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(look.bg))
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !look.dark
            isAppearanceLightNavigationBars = !look.dark
        }
        setContentEdgeToEdge(scroll)
        // notifications (13+): the Accept prompt; Wi-Fi Direct (nearby devices on 13+, location before) and the
        // Bluetooth doorbell (12+); each only exists as a runtime permission from the Android version named
        val wanted = buildList {
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            if (Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_ADVERTISE)
            if (Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_SCAN)      // doorbell from other phones
            add(Direct.permission)
        }
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_NOTIF)
    }

    override fun onResume() {
        super.onResume()
        ReceiverService.setShareTarget(this, ReceiverService.running)   // in sync even if Android killed the service
        Direct.refreshAddress(this)
        render()
    }

    override fun onRequestPermissionsResult(req: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(req, perms, results)
        Direct.refreshAddress(this)
        ReceiverService.refreshBells(this)
        render()
    }

    private fun label(t: String, size: Float = 16f) = TextView(this).apply {
        text = t; textSize = size; setPadding(0, pad / 2, 0, pad / 2)
    }

    private fun render() {
        val on = ReceiverService.running
        val window = on && ReceiverService.windowActive()
        col.removeAllViews()

        // ---- hero: the fox (asleep while FoxDrop is off), name, status and the master switch
        (fox.parent as? ViewGroup)?.removeView(fox)
        fox.asleep = !on
        col.addView(fox, look.lp(h = look.dp(130), top = 8))
        col.addView(look.text("FoxDrop", 30f, bold = true).apply { gravity = Gravity.CENTER }, look.lp(top = 4))
        col.addView(look.text(when {
            window -> "Visible to your devices nearby, even without a shared Wi-Fi"
            on -> "Ready · your paired devices can send you files"
            else -> "Asleep · nothing FoxDrop runs in the background"
        }, 14f, look.sub).apply { gravity = Gravity.CENTER }, look.lp(top = 2))

        val hero = look.card().apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = look.pressable(if (on) look.tonal else look.card, 28f)
        }
        val heroText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        heroText.addView(look.text(if (on) "FoxDrop is on" else "FoxDrop is off", 17f, if (on) look.onTonal else look.text, bold = true))
        heroText.addView(look.text("Same as the paw tile in Quick Settings", 13f, if (on) look.onTonal else look.sub))
        hero.addView(heroText, look.lp(w = 0, weight = 1f))
        val sw = Switch(this).apply {
            isChecked = on
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = ColorStateList(states, intArrayOf(look.accent, look.sub))
            trackTintList = ColorStateList(states, intArrayOf((look.accent and 0x00FFFFFF) or 0x80000000.toInt(), look.field))
            setOnCheckedChangeListener { _, now ->
                if (now) ReceiverService.start(this@MainActivity) else ReceiverService.stop(this@MainActivity)
                fox.asleep = !now
                if (now) fox.postDelayed({ fox.celebrate() }, 300)
                postDelayed({ render() }, 1500)                      // show / hide the send and receive buttons
            }
        }
        hero.setOnClickListener { sw.toggle() }
        hero.addView(sw)
        col.addView(hero, look.lp(top = 20))

        // ---- actions (off means off: no sending, no receive window)
        if (on) {
            col.addView(look.pill("Send files", filled = true) {
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), REQ_PICK
                )
            }, look.lp(top = 12))
            val vis = look.pill(if (window) "Stop being visible nearby" else "Be visible nearby for 10 minutes") {
                if (window) ReceiverService.stopWindow(this) else ReceiverService.startWindow(this)
                fox.postDelayed({ render() }, 500)
            }
            vis.isEnabled = Direct.allowed(this)
            vis.alpha = if (vis.isEnabled) 1f else 0.5f
            col.addView(vis, look.lp(top = 8))
            col.addView(look.text(if (Direct.allowed(this)) "For devices without a shared Wi-Fi (Wi-Fi Direct). Files always need your Accept."
                else Direct.permissionHint, 13f, look.sub).apply { gravity = Gravity.CENTER }, look.lp(top = 6))
        }

        // ---- devices
        val devices = look.card()
        val peers = Store.peers(this)
        devices.addView(look.text("Your devices", 18f, bold = true))
        devices.addView(look.text(if (peers.isEmpty()) "Nothing paired yet. Pair once and they find each other from then on."
            else "Tap a device to remove it.", 13f, look.sub), look.lp(top = 2))
        for (p in peers) devices.addView(deviceRow(p), look.lp(top = 10))
        devices.addView(look.text("Pair a new device", 15f, bold = true), look.lp(top = 20))
        devices.addView(look.text("One shows a code, the other scans it. Same Wi-Fi (or one phone's hotspot) while pairing.",
            13f, look.sub), look.lp(top = 2))
        val pairRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        pairRow.addView(look.pill("Show my code") { hostPairing() }, look.lp(w = 0, weight = 1f))
        pairRow.addView(look.pill("Scan a code") {
            IntentIntegrator(this@MainActivity).setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
                .setPrompt("Scan the code FoxDrop shows on the other device")
                .setBeepEnabled(false).setOrientationLocked(false).initiateScan()
        }, look.lp(w = 0, weight = 1f).apply { marginStart = look.dp(8) })
        devices.addView(pairRow, look.lp(top = 10))
        if (!showLinkField) devices.addView(look.text("Paste a pairing link instead", 13f, look.accent, bold = true).apply {
            setPadding(0, look.dp(12), 0, look.dp(4))
            setOnClickListener { showLinkField = true; render() }
        }) else {
            val link = look.input(hint = "foxdrop://pair?…")
            devices.addView(link, look.lp(top = 12))
            devices.addView(look.pill("Pair with this link") { pair(link.text.toString()) }, look.lp(top = 8))
        }
        col.addView(devices, look.lp(top = 20))

        // ---- this phone
        val phone = look.card()
        phone.addView(look.text("This phone", 18f, bold = true))
        phone.addView(look.text("Name other devices see", 13f, look.sub), look.lp(top = 10))
        val nameRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val name = look.input(Store.deviceName(this))
        nameRow.addView(name, look.lp(w = 0, weight = 1f))
        nameRow.addView(look.pill("Save") {
            Store.setDeviceName(this, name.text.toString())
            Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
        }, look.lp(w = ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = look.dp(8) })
        phone.addView(nameRow, look.lp(top = 6))
        val panelOk = IncomingSheet.allowed(this)
        phone.addView(settingRow("Drop-down panel for incoming files",
            if (panelOk) "On: incoming files drop down from the top" else "Needs \"Display over other apps\"",
            if (panelOk) null else "Allow") {
            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }, look.lp(top = 16))
        phone.addView(look.text("Files go to Downloads/FoxDrop · key kept in ${Identity.keyLocation()} · ID ${Identity.id().take(12)}",
            12f, look.sub), look.lp(top = 16))
        col.addView(phone, look.lp(top = 12))
    }

    private fun deviceRow(p: Peer): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = look.pressable(look.bg, 20f)
            setPadding(look.dp(12), look.dp(10), look.dp(12), look.dp(10))
            setOnClickListener { confirmRemove(p) }
        }
        row.addView(look.text(p.name.take(1).uppercase(), 17f, look.onTonal, bold = true).apply {
            gravity = Gravity.CENTER
            background = look.round(look.tonal, 100f)
        }, LinearLayout.LayoutParams(look.dp(40), look.dp(40)))
        val t = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(look.dp(14), 0, 0, 0) }
        t.addView(look.text(p.name, 16f, bold = true))
        t.addView(look.text("Paired · ${p.id.take(8)}", 12f, look.sub))
        row.addView(t, look.lp(w = 0, weight = 1f))
        row.addView(look.text("Remove", 13f, look.danger, bold = true))
        return row
    }

    private fun settingRow(title: String, sub: String, action: String?, onAction: () -> Unit): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val t = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        t.addView(look.text(title, 15f, bold = true))
        t.addView(look.text(sub, 13f, look.sub))
        row.addView(t, look.lp(w = 0, weight = 1f))
        if (action != null) row.addView(look.pill(action, filled = true, onClick = onAction),
            look.lp(w = ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = look.dp(8) })
        return row
    }

    private fun pair(link: String) {
        if (link.isBlank()) return
        Toast.makeText(this, "Pairing…", Toast.LENGTH_SHORT).show()
        val app = applicationContext
        thread(name = "foxdrop-pair") {
            val msg = try {
                "Paired with ${Pairing.join(app, link) { mine, theirs -> confirmCode(mine, theirs) }}"
            } catch (e: Exception) {
                "Pairing failed: ${e.message}"
            }
            runOnUiThread {
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                render()
            }
        }
    }

    /** Asks, tells the other device (only while FoxDrop is on: off means off), then forgets it here either way. */
    private fun confirmRemove(p: Peer) {
        AlertDialog.Builder(this)
            .setTitle("Remove ${p.name}?")
            .setMessage("${p.name} can then no longer send to or receive from this phone. If it's reachable now, " +
                "it removes this phone too; otherwise remove this phone there as well.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Remove") { _, _ ->
                val app = applicationContext
                val on = ReceiverService.running
                thread(name = "foxdrop-unpair") {
                    val told = on && Sender.unpair(app, p)
                    Store.remove(app, p.id)
                    runOnUiThread {
                        Toast.makeText(this, if (told) "Removed ${p.name} on both devices."
                            else "Removed ${p.name} here. ${p.name} wasn't reachable" +
                                (if (on) "" else " (FoxDrop is off)") + ": remove this phone there too.",
                            Toast.LENGTH_LONG).show()
                        render()
                    }
                }
            }
            .show()
    }

    /** Shows our pairing code as a QR (Pairing.Host) until another device pairs, the user cancels or 2 min pass. */
    private fun hostPairing() {
        val host = try { Pairing.Host(applicationContext) } catch (e: Exception) {
            Toast.makeText(this, "Can't show a pairing code: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }
        // small enough to be seen whole when the phone is turned sideways, too
        val dm = resources.displayMetrics
        val size = minOf(260 * dm.density, minOf(dm.widthPixels, dm.heightPixels) - 200 * dm.density)
            .coerceAtLeast(160 * dm.density).toInt()
        val qr = ImageView(this).apply {
            setImageBitmap(BarcodeEncoder().encodeBitmap(host.link, BarcodeFormat.QR_CODE, size, size))
            setBackgroundColor(Color.WHITE)
            setPadding(pad, pad, pad, pad)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad, pad, 0)
            addView(qr, LinearLayout.LayoutParams(size + 2 * pad, size + 2 * pad))
            addView(label("On the other phone: FoxDrop → Scan a code. On a computer: Copy link, then " +
                "Pair a device → Enter a code (or: foxdrop pair --uri '<link>'). Valid for 2 minutes; this phone is ${Store.deviceName(this@MainActivity)}.", 13f))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Pair with this phone")
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("Cancel") { _, _ -> host.cancel() }
            .setNeutralButton("Copy link", null)
            .setOnCancelListener { host.cancel() }
            .create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val clip = ClipData.newPlainText("FoxDrop pairing link", host.link)
            if (Build.VERSION.SDK_INT >= 33)
                clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
            getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
            Toast.makeText(this, "Link copied (valid 2 minutes)", Toast.LENGTH_SHORT).show()
        }
        thread(name = "foxdrop-pair-host") {
            val msg = try {
                "Paired with " + host.run { name, mine, theirs ->
                    runOnUiThread { dialog.dismiss() }
                    confirmCode(mine, theirs, name)
                }
            } catch (e: Exception) {
                if (e.message == "Pairing cancelled.") null else "Pairing failed: ${e.message}"
            }
            runOnUiThread {
                dialog.dismiss()
                msg?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
                render()
            }
        }
    }

    /**
     * Blocks the pairing thread: shows our code ([mine], to type on the other device) and asks for the code the other
     * device shows. True only if [theirs] is typed correctly (3 tries); our own code is never accepted.
     */
    private fun confirmCode(mine: String, theirs: String, other: String = "the other device"): Boolean {
        val answer = CompletableFuture<Boolean>()
        runOnUiThread {
            if (isFinishing) {
                answer.complete(false)
                return@runOnUiThread
            }
            val field = look.input(hint = "Code shown on $other").apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                filters = arrayOf(android.text.InputFilter.LengthFilter(7))
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            }
            val error = look.text("", 13f, look.danger)
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad + pad / 2, pad / 2, pad + pad / 2, 0)
                addView(look.text("Type this code on $other:", 14f, look.sub))
                addView(look.text(mine, 32f, bold = true).apply { setPadding(0, pad / 4, 0, pad) })
                addView(look.text("Then type the code $other shows:", 14f, look.sub))
                addView(field, look.lp(top = 6))
                addView(error, look.lp(top = 4))
            }
            var tries = 0
            val dialog = AlertDialog.Builder(this)
                .setTitle("Confirm pairing")
                .setView(box)
                .setPositiveButton("Pair", null)
                .setNegativeButton("Cancel") { _, _ -> answer.complete(false) }
                .setOnCancelListener { answer.complete(false) }
                .create()
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)     // no screenshots of the codes
            dialog.show()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val typed = field.text.toString().filter { it.isDigit() }
                if (typed.isEmpty()) return@setOnClickListener
                if (java.security.MessageDigest.isEqual(typed.toByteArray(), theirs.replace(" ", "").toByteArray())) {
                    answer.complete(true)
                    dialog.dismiss()
                } else if (++tries >= 3) {
                    answer.complete(false)
                    dialog.dismiss()
                } else {
                    error.text = if (typed == mine.replace(" ", "")) "That's this phone's code. Type the one $other shows."
                        else "That isn't the code on $other. Try again."
                    field.text.clear()
                }
            }
        }
        return try { answer.get(120, TimeUnit.SECONDS) } catch (_: Exception) { false }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        val scan = IntentIntegrator.parseActivityResult(req, res, data)
        if (scan != null) {
            scan.contents?.let { pair(it) }
            return
        }
        if (req == REQ_PICK && res == RESULT_OK && data != null) {
            val picked = ArrayList<Uri>()
            data.clipData?.let { c -> for (i in 0 until c.itemCount) picked.add(c.getItemAt(i).uri) }
            data.data?.let { if (picked.isEmpty()) picked.add(it) }
            if (picked.isNotEmpty()) startActivity(
                Intent(this, ShareActivity::class.java).setAction(Intent.ACTION_SEND_MULTIPLE)
                    .putParcelableArrayListExtra(Intent.EXTRA_STREAM, picked)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
            return
        }
        super.onActivityResult(req, res, data)
    }
}
