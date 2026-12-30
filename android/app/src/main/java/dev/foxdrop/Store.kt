package dev.foxdrop

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/**
 * dk = hex discovery key shared at pairing (PROTOCOL.md "Discovery"); empty for devices paired before pairing v2.
 * p2p = the computer's Wi-Fi Direct address, learned over TLS (PROTOCOL.md "Wi-Fi Direct"); empty until known.
 * joins = the peer (a phone) can join a Wi-Fi Direct group we create with derived credentials (PROTOCOL.md
 *   "Phone to phone"), learned over TLS as "p2p_join".
 */
data class Peer(val id: String, val name: String, val addrs: List<String>, val port: Int, val dk: String = "",
                val p2p: String = "", val joins: Boolean = false)

/** Paired devices and the device name, in app-private SharedPreferences (no backup). */
object Store {
    private fun prefs(c: Context) = c.getSharedPreferences("foxdrop", Context.MODE_PRIVATE)

    fun deviceName(c: Context): String = prefs(c).getString("name", null) ?: Build.MODEL
    fun setDeviceName(c: Context, n: String) {
        prefs(c).edit().putString("name", n.replace(Regex("[\\u0000-\\u001f\\u007f]"), "").trim().take(64)).apply()
    }

    @Synchronized
    fun peers(c: Context): List<Peer> {
        val arr = JSONArray(prefs(c).getString("peers", "[]"))
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val a = o.getJSONArray("addrs")
            Peer(o.getString("id"), o.getString("name"), (0 until a.length()).map { a.getString(it) }, o.getInt("port"),
                o.optString("dk", ""), o.optString("p2p", ""), o.optBoolean("joins", false))
        }
    }

    private fun write(c: Context, list: List<Peer>) {
        val arr = JSONArray()
        for (p in list) arr.put(
            JSONObject().put("id", p.id).put("name", p.name).put("addrs", JSONArray(p.addrs)).put("port", p.port)
                .put("dk", p.dk).put("p2p", p.p2p).put("joins", p.joins)
        )
        prefs(c).edit().putString("peers", arr.toString()).apply()
    }

    @Synchronized
    fun upsert(c: Context, p: Peer) = write(c, peers(c).filter { it.id != p.id } + p)

    @Synchronized
    fun remove(c: Context, id: String) = write(c, peers(c).filter { it.id != id })

    /** Remember a paired computer's Wi-Fi Direct address (only ever called with a value from its TLS session). */
    @Synchronized
    fun setP2p(c: Context, id: String, value: String?) {
        val mac = Direct.mac(value) ?: return
        val all = peers(c)
        if (all.none { it.id == id && it.p2p != mac }) return
        write(c, all.map { if (it.id == id) it.copy(p2p = mac) else it })
    }

    /** Remember whether a paired device can join our Wi-Fi Direct groups (value from its TLS session only). */
    @Synchronized
    fun setJoins(c: Context, id: String, joins: Boolean) {
        val all = peers(c)
        if (all.none { it.id == id && it.joins != joins }) return
        write(c, all.map { if (it.id == id) it.copy(joins = joins) else it })
    }

    /** Remember the most recent address a peer was seen at (put first, keep a few). */
    @Synchronized
    fun touch(c: Context, id: String, addr: String) {
        val all = peers(c)
        val p = all.firstOrNull { it.id == id } ?: return
        if (p.addrs.firstOrNull() == addr) return
        write(c, all.map { if (it.id == id) it.copy(addrs = (listOf(addr) + it.addrs.filter { a -> a != addr }).take(4)) else it })
    }
}
