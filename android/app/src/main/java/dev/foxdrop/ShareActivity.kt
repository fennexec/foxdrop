package dev.foxdrop

import android.app.Activity
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.concurrent.thread

/**
 * "Share -> FoxDrop": pick a paired device and send. Also used by the in-app "Send files" button,
 * which just hands its picked files to this screen as an ACTION_SEND_MULTIPLE intent.
 */
class ShareActivity : Activity() {
    private lateinit var status: TextView
    private val buttons = ArrayList<Button>()
    private var uris: List<Uri> = emptyList()

    @Suppress("DEPRECATION")
    private fun extractUris(i: Intent): List<Uri> = when (i.action) {
        Intent.ACTION_SEND -> listOfNotNull(
            if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        )
        Intent.ACTION_SEND_MULTIPLE ->
            (if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)) ?: emptyList<Uri>()
        else -> emptyList()
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (!ReceiverService.running) {                  // safety net: normally not even offered while off
            android.widget.Toast.makeText(this, "FoxDrop is off. Turn it on with the FoxDrop tile.", android.widget.Toast.LENGTH_LONG).show()
            return finish()
        }
        uris = extractUris(intent).filter { shareable(it) }
        val pad = (24 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        col.addView(TextView(this).apply {
            text = if (uris.isEmpty()) "Nothing to send (FoxDrop sends files, not text)."
            else "Send ${uris.size} file${if (uris.size == 1) "" else "s"} to:"
            textSize = 20f
        })
        val peers = Store.peers(this)
        if (peers.isEmpty() && uris.isNotEmpty()) col.addView(TextView(this).apply {
            text = "\nNo paired devices yet. Open FoxDrop to pair one."
        })
        if (uris.isNotEmpty()) for (p in peers) {
            val btn = Button(this).apply {
                // same name twice (e.g. a reinstalled computer): show the ID too, as in the app's device list
                text = if (peers.count { it.name == p.name } > 1) "${p.name} · ${p.id.take(8)}" else p.name
                isAllCaps = false
                setOnClickListener { go(p) }
            }
            buttons.add(btn)
            col.addView(btn)
        }
        status = TextView(this).apply { gravity = Gravity.START; setPadding(0, pad, 0, 0); textSize = 16f }
        col.addView(status)
        setContentEdgeToEdge(ScrollView(this).apply { addView(col) })
    }

    /**
     * This screen is exported (any app can open it), so only accept other apps' content: a file:// address or one
     * of FoxDrop's own would make FoxDrop read its private files (paired devices, keys) on another app's behalf.
     */
    private fun shareable(u: Uri): Boolean {
        if (u.scheme != ContentResolver.SCHEME_CONTENT) return false
        val authority = u.authority ?: return false
        return packageManager.resolveContentProvider(authority, 0)?.packageName != packageName
    }

    private fun go(p: Peer) {
        buttons.forEach { it.isEnabled = false }
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        status.text = "Connecting to ${p.name}…"
        val app = applicationContext
        thread(name = "foxdrop-send") {
            var lastUi = 0L
            val msg = try {
                val items = Sender.resolve(app, uris)
                Sender.send(app, p, items, { msg -> runOnUiThread { status.text = msg } }) { sent, total ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastUi > 250 || sent == total) {
                        lastUi = now
                        runOnUiThread { status.text = "Sending to ${p.name}… ${if (total > 0) sent * 100 / total else 100}%\n(waiting for them to accept can take a moment)" }
                    }
                }
            } catch (e: Exception) {
                "Failed: ${e.message}"
            }
            runOnUiThread {
                status.text = msg
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                buttons.forEach { it.isEnabled = true }
            }
        }
    }
}
