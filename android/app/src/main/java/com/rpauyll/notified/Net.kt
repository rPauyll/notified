package com.rpauyll.notified

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Talks to the user's own Notified server. Everything here blocks: call it off the main thread. */
object Net {
    class Answer(val code: Int, val json: JSONObject)

    fun open(server: String, path: String, method: String, token: String): HttpURLConnection = (URL(server + path).openConnection() as HttpURLConnection).apply {
        requestMethod = method
        connectTimeout = 10_000; readTimeout = 15_000
        instanceFollowRedirects = false // the token goes to this server and nowhere else
        setRequestProperty("User-Agent", "Notified")
        if (token.isNotEmpty()) setRequestProperty("Authorization", "Bearer $token")
    }

    fun call(method: String, path: String, body: JSONObject? = null, server: String = Repo.cfg.server, token: String = Repo.token): Answer {
        val c = open(server, path, method, token)
        try {
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = c.responseCode
            val text = (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes().decodeToString() }.orEmpty()
            return Answer(code, runCatching { JSONObject(text) }.getOrDefault(JSONObject()))
        } finally { c.disconnect() }
    }

    /** "" when it worked, otherwise the key of the text that explains why not. */
    fun pair(p: Pairing): String {
        val a = runCatching { call("POST", "/v1/pair", JSONObject().put("code", p.code).put("name", android.os.Build.MODEL ?: "Phone"), p.server, "") }
            .getOrElse { return "pairNoServer" }
        val token = a.json.optString("token")
        return when {
            a.code == 200 && token.startsWith("ntfp_") -> { Repo.pairedWith(p.server, token, a.json.optLong("seq")); "" }
            a.code == 403 -> "pairBadCode"
            a.code == 429 -> "pairWait"
            else -> "pairNotUs"
        }
    }

    /** The picture of a message, kept in the cache. */
    fun picture(c: Context, id: String): File? {
        val f = File(File(c.cacheDir, "img").apply { mkdirs() }, id)
        if (f.length() > 0) return f
        val con = open(Repo.cfg.server, "/v1/images/$id", "GET", Repo.token)
        return try {
            if (con.responseCode != 200) return null
            val part = File.createTempFile("picture", null, c.cacheDir)
            con.inputStream.use { i -> part.outputStream().use { o -> i.copyTo(o) } }
            if (part.renameTo(f)) f else null
        } catch (_: java.io.IOException) { null } finally { con.disconnect() }
    }

    fun small(f: File, longest: Int): Bitmap? {
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, b)
        if (b.outWidth <= 0) return null
        var s = 1
        while (maxOf(b.outWidth, b.outHeight) / (s * 2) >= longest) s *= 2
        return BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = s })
    }
}
