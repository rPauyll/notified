package com.rpauyll.notified

import android.Manifest
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

private const val TAG = "Notified"
private const val LINK_ID = 1

/** Builds what the user sees in the notification shade. */
object Shade {
    private fun t() = T(Repo.cfg.lang ?: "en", Repo.cfg.gender)

    fun channels(c: Context) {
        val t = t()
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannels(listOf(
            NotificationChannel("urgent", t["chUrgent"], NotificationManager.IMPORTANCE_HIGH).apply { enableVibration(true); vibrationPattern = longArrayOf(0, 300, 150, 300, 150, 300) },
            NotificationChannel("normal", t["chNormal"], NotificationManager.IMPORTANCE_HIGH),
            NotificationChannel("quiet", t["chQuiet"], NotificationManager.IMPORTANCE_LOW),
            NotificationChannel("link", t["chLink"], NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) },
        ))
    }

    private fun open(c: Context, m: Msg, action: String?): PendingIntent {
        val i = Intent(c, MainActivity::class.java).setAction("open").setData(Uri.parse("notified-local:${m.id}/${action.orEmpty()}"))
            .putExtra("id", m.id).putExtra("ask", action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(c, 0, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun service(c: Context, m: Msg, what: String, action: String) = Intent(c, NotifiedService::class.java).setAction(what)
        .setData(Uri.parse("notified-local:${m.id}/$action")).putExtra("id", m.id).putExtra("act", action)

    fun build(c: Context, m: Msg, alert: Boolean, picture: Bitmap?): Notification {
        val text = if (m.note.isNotEmpty()) m.note else m.body
        val b = NotificationCompat.Builder(c, if (m.level in listOf("urgent", "quiet")) m.level else "normal")
            .setSmallIcon(R.drawable.ic_stat).setColor(0xFF4338CA.toInt()).setSubText(m.appName)
            .setContentTitle(m.title).setContentText(text)
            .setWhen(m.created * 1000).setShowWhen(true).setAutoCancel(true).setOnlyAlertOnce(!alert)
            .setCategory(if (m.level == "urgent") NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_MESSAGE)
            .setContentIntent(open(c, m, null))
            .setDeleteIntent(PendingIntent.getService(c, 0, service(c, m, "seen", ""), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        if (picture != null) b.setLargeIcon(picture).setStyle(NotificationCompat.BigPictureStyle().bigPicture(picture).bigLargeIcon(null as Bitmap?).setSummaryText(text))
        else b.setStyle(NotificationCompat.BigTextStyle().bigText(if (m.note.isNotEmpty() && m.body.isNotEmpty()) "${m.note}\n${m.body}" else text))
        if (m.state == "working") b.setProgress(0, 0, true)
        if (m.state == "done") b.setTimeoutAfter(60_000)
        for (x in m.live(System.currentTimeMillis() / 1000).take(3)) {
            // a button that asks first opens the app; the others answer from right here
            val intent = if (x.confirm.isNotEmpty()) open(c, m, x.id)
            else PendingIntent.getForegroundService(c, 0, service(c, m, "act", x.id), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            b.addAction(NotificationCompat.Action.Builder(0, x.label, intent).build())
        }
        return b.build()
    }

    fun show(c: Context, m: Msg, alert: Boolean, picture: Bitmap? = null) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(c, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        NotificationManagerCompat.from(c).notify(m.id, 2, build(c, m, alert, picture))
    }

    fun drop(c: Context, id: String) = NotificationManagerCompat.from(c).cancel(id, 2)

    fun link(c: Context, state: String): Notification = NotificationCompat.Builder(c, "link").setSmallIcon(R.drawable.ic_stat).setColor(0xFF4338CA.toInt())
        .setContentTitle(t()["link_$state"]).setOngoing(true).setShowWhen(false).setSilent(true).setPriority(NotificationCompat.PRIORITY_MIN)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
        .setContentIntent(PendingIntent.getActivity(c, 1, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()
}

/** Keeps one connection to the user's server open, so a message is here the moment it is sent. */
class NotifiedService : Service() {
    companion object {
        /** Messages answered on this phone: their result is shown even if the notification was swiped away.
         *  True = tapped inside the app, where the card itself shows the result. */
        val tapped = ConcurrentHashMap<String, Boolean>()
        @Volatile var visible = false

        fun start(c: Context) {
            Repo.init(c)
            if (!Repo.paired) return
            runCatching { ContextCompat.startForegroundService(c, Intent(c, NotifiedService::class.java)) }.onFailure { Log.w(TAG, "can't start now: $it") }
        }

        fun stop(c: Context) { c.stopService(Intent(c, NotifiedService::class.java)) }

        fun act(c: Context, id: String, action: String) {
            ContextCompat.startForegroundService(c, Intent(c, NotifiedService::class.java).setAction("act").putExtra("id", id).putExtra("act", action).putExtra("inApp", true))
        }

        private const val CHECK_MS = 10 * 60_000L

        /** A sleeping phone also stops our timers, so an alarm looks after the connection now and then. */
        fun alarm(c: Context) {
            val pi = PendingIntent.getBroadcast(c, 0, Intent(c, StartReceiver::class.java).setAction("check"), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            c.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + CHECK_MS, pi)
        }
    }

    private val work = Executors.newCachedThreadPool()
    private val lock = Object()
    @Volatile private var alive = false
    @Volatile private var current: HttpURLConnection? = null
    @Volatile private var lastByte = 0L
    private var hurry = false
    private var network: Network? = null
    private lateinit var wake: PowerManager.WakeLock

    private val watcher = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) { if (network != n) { network = n; reconnect() } } // Wi-Fi to mobile: the old connection is dead
        override fun onLost(n: Network) { if (network == n) network = null }
    }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Repo.init(this)
        Shade.channels(this)
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "notified:message").apply { setReferenceCounted(false) }
    }

    private fun foreground() = ServiceCompat.startForeground(this, LINK_ID, Shade.link(this, Repo.link),
        if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        val id = i?.getStringExtra("id")
        if (i?.action == "seen" && id != null) { // may come without foreground rights, so it only writes this down
            Repo.seen(id)
            if (!alive) stopSelf()
            return START_STICKY
        }
        runCatching { foreground() }.onFailure { Log.w(TAG, "no foreground: $it"); stopSelf(); return START_NOT_STICKY }
        if (!Repo.paired) { stopSelf(); return START_NOT_STICKY }
        if (!alive) {
            alive = true
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(watcher)
            Thread(::loop, "notified-link").start()
        } else if (i?.action == "check" && SystemClock.elapsedRealtime() - lastByte > 100_000) reconnect()
        alarm(this)
        if (i?.action == "act" && id != null) i.getStringExtra("act")?.let { a -> later { answer(id, a, i.getBooleanExtra("inApp", false)) } }
        return START_STICKY
    }

    override fun onDestroy() {
        if (alive) runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(watcher) }
        alive = false
        reconnect()
        work.shutdown()
        super.onDestroy()
    }

    /** Runs something on the side; if it goes wrong, the connection lives on. */
    private inline fun later(crossinline job: () -> Unit) = work.execute { try { job() } catch (e: Exception) { Log.w(TAG, "side job failed", e) } }

    private fun reconnect() {
        synchronized(lock) { hurry = true; lock.notifyAll() }
        val c = current
        if (c != null) Thread { runCatching { c.disconnect() } }.start()
    }

    private fun say(state: String) {
        if (Repo.link == state) return
        Repo.link = state
        if (alive && Repo.paired) NotificationManagerCompat.from(this).let { nm -> runCatching { nm.notify(LINK_ID, Shade.link(this, state)) } }
    }

    private fun loop() {
        var tries = 0
        while (alive) {
            val began = SystemClock.elapsedRealtime()
            wake.acquire(30_000)
            val refused = try { listen(); false } catch (e: SecurityException) { true } catch (e: Exception) { Log.i(TAG, "connection ended: $e"); false }
            current = null
            if (!alive) break
            if (refused) { say("refused"); stopSelf(); break }
            if (SystemClock.elapsedRealtime() - began > 60_000) tries = 0
            if (tries > 0) say("waiting")
            synchronized(lock) {
                if (!hurry) lock.wait(backoff(tries) * 1000)
                if (hurry) { hurry = false; tries = 0 } else tries++
            }
        }
        if (wake.isHeld) wake.release()
    }

    /** Reads messages until the connection breaks. The server sends a sign of life every 45 seconds. */
    private fun listen() {
        val c = Net.open(Repo.cfg.server, "/v1/stream?since=${Repo.since}", "GET", Repo.token)
        current = c
        c.readTimeout = 100_000
        c.setRequestProperty("Accept", "text/event-stream")
        c.setRequestProperty("Accept-Encoding", "identity")
        try {
            val code = c.responseCode
            if (code == 401) throw SecurityException("this phone was removed")
            if (code != 200) throw IOException("HTTP $code")
            c.inputStream.bufferedReader().use { r ->
                while (alive) {
                    val line = r.readLine() ?: throw IOException("closed")
                    lastByte = SystemClock.elapsedRealtime()
                    if (!line.startsWith("data: ")) continue
                    wake.acquire(10_000)
                    say("on")
                    val o = JSONObject(line.substring(6))
                    if (o.optString("t") == "msg") o.optJSONObject("msg")?.let { m -> runCatching { take(m) }.onFailure { Log.w(TAG, "message skipped", it) } }
                }
            }
        } finally { c.disconnect() }
    }

    private fun take(o: JSONObject) {
        val m = msgOf(o) ?: return
        val (old, fresh) = Repo.put(o, m)
        if (!fresh) return
        val inApp = tapped[m.id]
        val here = inApp != null
        val how = ring(old, m, m.app in Repo.cfg.muted, here)
        if (m.state != "working") tapped.remove(m.id)
        if (inApp == true && visible) { Shade.drop(this, m.id); return }
        if (how == Ring.NOTHING) { if (old != null && m.state == "done") Shade.drop(this, m.id); return }
        Shade.show(this, m, how == Ring.ALERT)
        // words first, the picture follows: a slow picture never holds up an alert
        if (m.image) later {
            val pic = Net.picture(this, m.id)?.let { Net.small(it, 1000) } ?: return@later
            val now = Repo.find(m.id) ?: return@later
            if (now.seq == m.seq && !now.seen) Shade.show(this, now, false, pic)
        }
    }

    /** Sends a tap to the server. Sending it twice is safe: the server lets only one through. */
    private fun answer(id: String, action: String, inApp: Boolean) {
        wake.acquire(45_000)
        val t = T(Repo.cfg.lang ?: "en", Repo.cfg.gender)
        // checked here and not with Android's own "needs unlock" mark: that one also closes the shade, so you'd never see the result
        if (Repo.cfg.unlock && getSystemService(KeyguardManager::class.java).isDeviceLocked) {
            val was = Repo.find(id) ?: return
            Shade.show(this, was.copy(note = t["unlockFirst"]), false)
            return
        }
        tapped[id] = inApp
        if (inApp) Shade.drop(this, id)
        fun local(state: String, note: String, alert: Boolean = false) { Repo.pretend(id, state, note); if (!(inApp && visible)) Repo.find(id)?.let { Shade.show(this, it, alert) } }
        local("working", t["sending"])
        var sent = false
        for (n in 0..2) {
            val code = runCatching { Net.call("POST", "/v1/messages/$id/act", JSONObject().put("action", action)).code }.getOrElse { Log.i(TAG, "answer: $it"); 0 }
            when (code) {
                202 -> return // what happens next comes over the open connection
                409 -> { if (!sent) reconnect(); return } // answered already, here or on another phone
                410 -> { local("failed", t["tooOld"], true); return }
                401, 404 -> { local("failed", t["gone"], true); return }
                0 -> { sent = true; Thread.sleep(1500) }
                else -> Thread.sleep(1500)
            }
        }
        tapped.remove(id)
        local("failed", t["noServer"], true)
    }
}

/** After a restart, an update, or when the alarm rings: make sure we are connected. */
class StartReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action !in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, "check")) return
        Repo.init(c)
        if (!Repo.paired) return
        NotifiedService.alarm(c)
        runCatching { ContextCompat.startForegroundService(c, Intent(c, NotifiedService::class.java).setAction("check")) }.onFailure { Log.w(TAG, "can't start now: $it") }
    }
}
