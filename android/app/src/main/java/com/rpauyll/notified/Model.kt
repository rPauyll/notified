package com.rpauyll.notified

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder

data class Btn(val id: String, val label: String, val danger: Boolean, val confirm: String)

/** One message. [state]: open, working, done or failed. [note]: what happened after a tap. */
data class Msg(
    val id: String, val seq: Long, val app: String, val appName: String, val title: String, val body: String, val level: String,
    val url: String, val image: Boolean, val buttons: List<Btn>, val state: String, val note: String, val created: Long, val expires: Long,
    val seen: Boolean = false,
) {
    /** The buttons that can be pressed now. */
    fun live(nowS: Long): List<Btn> = if ((state == "open" || state == "failed") && nowS < expires) buttons else emptyList()
}

private val ID = Regex("^[A-Za-z0-9_-]{1,40}$")

/** Reads a message from the server; null when it isn't one (ids become file names, so they are checked). */
fun msgOf(o: JSONObject): Msg? {
    val id = o.optString("id")
    if (!ID.matches(id)) return null
    val a = o.optJSONArray("actions") ?: JSONArray()
    val url = o.optString("url").takeIf { it.startsWith("https://") || it.startsWith("http://") }.orEmpty()
    return Msg(id, o.optLong("seq"), o.optString("app"), o.optString("app_name"), o.optString("title"), o.optString("body"), o.optString("level", "normal"),
        url, o.optBoolean("image"), List(a.length()) { i -> a.getJSONObject(i).let { Btn(it.getString("id"), it.getString("label"), it.optString("style") == "danger", it.optString("confirm")) } },
        o.optString("state", "open"), o.optString("note"), o.optLong("created"), o.optLong("expires"))
}

/** What a pairing QR code or link holds. */
data class Pairing(val server: String, val code: String)

fun cleanServer(raw: String): String? {
    var s = raw.trim().trimEnd('/')
    if (s.isEmpty() || s.endsWith(":")) return null
    if (!s.contains("://")) s = "https://$s"
    val u = runCatching { URI(s) }.getOrNull() ?: return null
    if (u.scheme?.lowercase() !in listOf("http", "https") || u.host.isNullOrEmpty() || u.userInfo != null || u.query != null || u.fragment != null) return null
    return s
}

fun cleanCode(raw: String): String? = raw.uppercase().filter { it != '-' && it != ' ' }.takeIf { c -> c.length == 8 && c.all { it in 'A'..'Z' || it in '0'..'9' } }

/** Accepts `https://server/pair#CODE` (the QR code) and `notified://pair?server=…&code=…` (the button on the web page). */
fun pairingOf(text: String): Pairing? {
    if (text.startsWith("notified://pair?")) {
        val q = text.substringAfter('?').split('&').associate { it.substringBefore('=') to runCatching { URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }.getOrDefault("") }
        return Pairing(cleanServer(q["server"].orEmpty()) ?: return null, cleanCode(q["code"].orEmpty()) ?: return null)
    }
    if (!text.contains("/pair#")) return null
    return Pairing(cleanServer(text.substringBeforeLast("/pair#")) ?: return null, cleanCode(text.substringAfterLast("/pair#")) ?: return null)
}

/** Seconds to wait before connecting again: 1, 2, 4 … at most a minute. */
fun backoff(tries: Int): Long = if (tries >= 6) 60 else 1L shl tries.coerceAtLeast(0)

/** What the phone should do with a message that just came in. */
enum class Ring { ALERT, QUIETLY, NOTHING }

/** A new message rings. A change to one still in the shade updates it silently. One the user swiped away stays away,
 *  unless it went wrong after a tap on this phone. */
fun ring(old: Msg?, new: Msg, muted: Boolean, tappedHere: Boolean): Ring = when {
    tappedHere && new.state == "failed" -> Ring.ALERT
    muted -> Ring.NOTHING
    old == null -> if (new.state == "open") Ring.ALERT else Ring.NOTHING
    old.seen && !tappedHere -> Ring.NOTHING
    else -> Ring.QUIETLY
}

data class Cfg(
    val lang: String? = null, val gender: String? = null, val theme: String = "system", val calm: Boolean = false,
    val server: String = "", val muted: Set<String> = emptySet(), val unlock: Boolean = true,
)

/** Everything the app remembers. */
object Repo {
    private lateinit var app: Context
    private lateinit var db: SQLiteDatabase
    private var started = false

    var cfg by mutableStateOf(Cfg()); private set
    var msgs by mutableStateOf<List<Msg>>(emptyList()); private set
    /** "off" (not paired), "connecting", "on", "waiting" (no connection, trying again) or "refused" (this phone was removed). */
    var link by mutableStateOf("connecting")

    @Synchronized fun init(c: Context) {
        if (started) return
        app = c.applicationContext
        val p = prefs()
        cfg = Cfg(p.getString("lang", null), p.getString("gender", null), p.getString("theme", "system")!!, p.getBoolean("calm", false),
            p.getString("server", "")!!, p.getStringSet("muted", emptySet())!!.toSet(), p.getBoolean("unlock", true))
        db = object : SQLiteOpenHelper(app, "notified.db", null, 1) {
            override fun onCreate(d: SQLiteDatabase) = d.execSQL("CREATE TABLE m(id TEXT PRIMARY KEY, seq INT NOT NULL, json TEXT NOT NULL, created INT NOT NULL, seen INT NOT NULL, hidden INT NOT NULL)")
            override fun onUpgrade(d: SQLiteDatabase, a: Int, b: Int) {}
        }.writableDatabase
        db.delete("m", "created<?", arrayOf((System.currentTimeMillis() / 1000 - 30 * 86400).toString()))
        reload()
        started = true
    }

    private fun prefs() = app.getSharedPreferences("cfg", Context.MODE_PRIVATE)

    @Synchronized fun set(f: (Cfg) -> Cfg) {
        cfg = f(cfg)
        prefs().edit().putString("lang", cfg.lang).putString("gender", cfg.gender).putString("theme", cfg.theme).putBoolean("calm", cfg.calm)
            .putString("server", cfg.server).putStringSet("muted", cfg.muted).putBoolean("unlock", cfg.unlock).apply()
    }

    val token: String get() = prefs().getString("token", "").orEmpty()
    val paired: Boolean get() = cfg.server.isNotEmpty() && token.isNotEmpty()

    @Synchronized fun pairedWith(server: String, token: String, seq: Long) {
        db.delete("m", null, null)
        prefs().edit().putString("token", token).putLong("since", seq).commit()
        set { it.copy(server = server) }
        link = "connecting"
        reload()
    }

    @Synchronized fun unpair() {
        prefs().edit().remove("token").remove("since").commit()
        set { it.copy(server = "") }
        db.delete("m", null, null)
        java.io.File(app.cacheDir, "img").deleteRecursively()
        link = "off"
        reload()
    }

    val since: Long get() = prefs().getLong("since", 0)

    /** Stores a message and gives back the one it replaces. Older news than we have is ignored (second = false). */
    @Synchronized fun put(o: JSONObject, m: Msg): Pair<Msg?, Boolean> {
        var old: Msg? = null
        db.rawQuery("SELECT json,seen FROM m WHERE id=?", arrayOf(m.id)).use { if (it.moveToFirst()) old = msgOf(JSONObject(it.getString(0)))?.copy(seen = it.getInt(1) == 1) }
        if (old != null && old!!.seq >= m.seq) return old to false
        val v = ContentValues().apply { put("seq", m.seq); put("json", o.toString()) }
        if (old == null) {
            v.put("id", m.id); v.put("created", m.created); v.put("seen", 0); v.put("hidden", 0)
            db.insert("m", null, v)
        } else db.update("m", v, "id=?", arrayOf(m.id))
        if (m.seq > since) prefs().edit().putLong("since", m.seq).apply()
        reload()
        return old to true
    }

    @Synchronized fun seen(id: String) { db.execSQL("UPDATE m SET seen=1 WHERE id=?", arrayOf(id)); reload() }
    @Synchronized fun hide(ids: List<String>) { ids.forEach { db.execSQL("UPDATE m SET hidden=1,seen=1 WHERE id=?", arrayOf(it)) }; reload() }

    /** Each app gets the next colour the first time it shows up, and keeps it. */
    @Synchronized fun colour(app: String): Int {
        val p = this.app.getSharedPreferences("colours", Context.MODE_PRIVATE)
        if (!p.contains(app)) p.edit().putInt(app, p.all.size).apply()
        return p.getInt(app, 0)
    }

    fun find(id: String): Msg? = msgs.firstOrNull { it.id == id }

    /** A tap shows at once, before the server answers. The server's own word replaces it. */
    @Synchronized fun pretend(id: String, state: String, note: String) { msgs = msgs.map { if (it.id == id) it.copy(state = state, note = note) else it } }

    @Synchronized private fun reload() {
        val out = ArrayList<Msg>()
        db.rawQuery("SELECT json,seen FROM m WHERE hidden=0 ORDER BY created DESC, seq DESC LIMIT 300", null).use {
            while (it.moveToNext()) msgOf(JSONObject(it.getString(0)))?.let { m -> out += m.copy(seen = it.getInt(1) == 1) }
        }
        msgs = out
    }
}
