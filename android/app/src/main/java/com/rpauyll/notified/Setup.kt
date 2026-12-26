package com.rpauyll.notified

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.journeyapps.barcodescanner.CaptureActivity
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** The QR scanner, kept upright like the rest of the app. */
class ScanActivity : CaptureActivity()

// ---------------------------------------------------------------- pairing

@Composable
fun PairScreen(nav: Nav) {
    val t = LocalT.current
    val pal = LocalPal.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var server by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var typing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }

    fun connect() {
        val s = cleanServer(server); val c = cleanCode(code)
        if (s == null || c == null) { error = if (s == null) "pairBadAddr" else "pairShort"; return }
        busy = true; error = ""
        scope.launch {
            NotifiedService.stop(ctx)
            error = withContext(Dispatchers.IO) { Net.pair(Pairing(s, c)) }
            busy = false
            NotifiedService.start(ctx)
            if (error.isEmpty()) nav.go(Place("home"))
        }
    }
    // a link from outside only fills in the form: connecting always takes a tap here
    LaunchedEffect(Door.pairing) { Door.pairing?.let { server = it.server; code = it.code; typing = true; error = ""; Door.pairing = null } }
    val scan = rememberLauncherForActivityResult(ScanContract()) { r ->
        val text = r.contents ?: return@rememberLauncherForActivityResult
        val p = pairingOf(text)
        if (p == null) error = "notCode" else { server = p.server; code = p.code; typing = true; connect() }
    }
    if (Repo.paired) BackHandler { nav.go(Place("home")) }
    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
        if (Repo.paired) PushedHeader("", { nav.go(Place("home")) })
        else Row(Modifier.fillMaxWidth().padding(8.dp), Arrangement.End) { IconBtn(Icons.Rounded.Settings, t["settings"]) { nav.go(Place("settings")) } }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(20.dp))
            Box(Modifier.size(88.dp).clip(CircleShape).background(pal.accentSoft), contentAlignment = Alignment.Center) { Icon(Icons.Rounded.QrCodeScanner, null, Modifier.size(40.dp), tint = pal.accent) }
            Tx(t["pairT"], 28, 700, modifier = Modifier.padding(top = 22.dp, bottom = 8.dp), align = TextAlign.Center, lh = 1.22f)
            Tx(if (Repo.paired) t["replaceS", "s" to Repo.cfg.server.substringAfter("://")] else t["pairS"], 16, color = pal.muted, align = TextAlign.Center)
            Spacer(Modifier.height(28.dp))
            if (typing) {
                Card { Column(Modifier.padding(16.dp, 8.dp)) {
                    Field(t["pServer"], server, "https://notified.example.com", url = true) { server = it; error = "" }
                    Field(t["pCode"], code, "ABCD-2345", url = true) { code = it.uppercase(); error = "" }
                } }
                if (cleanServer(server)?.startsWith("http://") == true) Tx(t["pairHttp"], 14, color = pal.warning, modifier = Modifier.padding(top = 12.dp), align = TextAlign.Center)
            }
            if (error.isNotEmpty()) Tx(t[error], 14, 500, pal.danger, Modifier.padding(top = 12.dp), align = TextAlign.Center)
            Spacer(Modifier.height(18.dp))
            val scanNow = { error = ""; scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setCaptureActivity(ScanActivity::class.java).setOrientationLocked(false).setBeepEnabled(false).setPrompt(t["scanHint"])) }
            if (typing) {
                BigButton(if (busy) t["connecting"] else t["connect"], Modifier.fillMaxWidth(), enabled = !busy && server.isNotBlank() && code.isNotBlank()) { connect() }
                Spacer(Modifier.height(12.dp))
                SoftButton(t["scanCode"], Modifier.fillMaxWidth(), Icons.Rounded.QrCodeScanner, enabled = !busy, onClick = scanNow)
            } else {
                BigButton(t["scanCode"], Modifier.fillMaxWidth(), Icons.Rounded.QrCodeScanner, onClick = scanNow)
                Box(Modifier.padding(top = 8.dp).heightIn(min = 52.dp).press { typing = true }.padding(horizontal = 16.dp), contentAlignment = Alignment.Center) { Tx(t["typeCode"], 16, 500, pal.accent) }
            }
        }
    }
}

// ---------------------------------------------------------------- what Android must allow

private fun mayNotify(c: Context) = NotificationManagerCompat.from(c).areNotificationsEnabled()
private fun mayStayAwake(c: Context) = c.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(c.packageName)

/** The two things Android must allow before alerts can be trusted to arrive. */
@SuppressLint("BatteryLife")
@Composable
fun ReadyCard(onlyIfNeeded: Boolean) {
    val t = LocalT.current
    val pal = LocalPal.current
    val ctx = LocalContext.current
    var notif by remember { mutableStateOf(mayNotify(ctx)) }
    var awake by remember { mutableStateOf(mayStayAwake(ctx)) }
    LifecycleResumeEffect(Unit) { notif = mayNotify(ctx); awake = mayStayAwake(ctx); onPauseOrDispose {} }
    val settings = { runCatching { ctx.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)) }; Unit }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> notif = mayNotify(ctx); if (!ok) settings() }
    if (notif && awake) {
        if (!onlyIfNeeded) Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.CheckCircle, null, Modifier.size(22.dp), tint = pal.success); Spacer(Modifier.width(10.dp)); Tx(t["relOk"], 16, 500)
        }
        return
    }
    val rows: @Composable ColumnScope.() -> Unit = {
        if (!notif) NeedRow(t["relNotif"], t["relNotifS"], t["allow"]) {
            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) ask.launch(Manifest.permission.POST_NOTIFICATIONS) else settings()
        }
        if (!notif && !awake) Divider()
        if (!awake) NeedRow(t["relBat"], t["relBatS"], t["allow"]) {
            runCatching { ctx.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + ctx.packageName))) }
        }
    }
    if (onlyIfNeeded) Card { Column(Modifier.padding(16.dp, 14.dp)) { Tx(t["relT"], 17, 600, modifier = Modifier.padding(bottom = 4.dp)); rows() } } else Column { rows() }
}

@Composable
private fun NeedRow(title: String, sub: String, button: String, onClick: () -> Unit) = Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
    Column(Modifier.weight(1f).padding(end = 12.dp)) { Tx(title, 16, 500); Tx(sub, 14, color = LocalPal.current.muted) }
    Box(Modifier.heightIn(min = 48.dp).press(onClick = onClick).clip(RoundedCornerShape(14.dp)).background(LocalPal.current.accentSoft).padding(horizontal = 18.dp), contentAlignment = Alignment.Center) {
        Tx(button, 14, 600, LocalPal.current.accent)
    }
}

// ---------------------------------------------------------------- settings

@Composable
private fun Group(title: String, content: @Composable ColumnScope.() -> Unit) = Column(Modifier.padding(top = 18.dp)) {
    Tx(title, 13, 500, LocalPal.current.muted, Modifier.padding(start = 16.dp, bottom = 8.dp))
    Card(radius = 20.dp) { Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), content = content) }
}

@Composable
private fun Labelled(label: String, content: @Composable () -> Unit) = Column(Modifier.padding(vertical = 8.dp)) { Tx(label, 16, 500, modifier = Modifier.padding(bottom = 8.dp)); content() }

@Composable
private fun Line(title: String, sub: String?, color: androidx.compose.ui.graphics.Color = LocalPal.current.fg, onClick: () -> Unit) =
    Column(Modifier.fillMaxWidth().heightIn(min = 56.dp).press(onClick = onClick).padding(vertical = 8.dp), Arrangement.Center) { Tx(title, 16, 500, color); if (sub != null) Tx(sub, 14, color = LocalPal.current.muted) }

private data class WorkerRow(val name: String, val online: Boolean, val seen: Long)

@Composable
fun SettingsScreen(nav: Nav) {
    val t = LocalT.current
    val pal = LocalPal.current
    val ctx = LocalContext.current
    val c = Repo.cfg
    val scope = rememberCoroutineScope()
    var sure by remember { mutableStateOf(false) }
    val workers by produceState<List<WorkerRow>>(emptyList(), Repo.link) {
        if (Repo.paired) value = withContext(Dispatchers.IO) { runCatching {
            val a = Net.call("GET", "/v1/workers").json.getJSONArray("workers")
            List(a.length()) { i -> a.getJSONObject(i).let { WorkerRow(it.getString("name"), it.getBoolean("online"), it.getLong("last_seen")) } }
        }.getOrDefault(emptyList()) }
    }
    BackHandler { nav.go(Place("home")) }
    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        PushedHeader(t["settings"], { nav.go(Place("home")) })
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 32.dp)) {
            if (Repo.paired) Group(t["server"]) {
                Column(Modifier.padding(vertical = 8.dp)) { Tx(c.server.substringAfter("://"), 16, 500); LinkLine() }
                workers.forEach { w ->
                    Divider()
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                        Tx(if (w.name == "this server") t["thisServer"] else w.name, 16, modifier = Modifier.weight(1f), maxLines = 1)
                        Tx(if (w.online) t["online"] else if (w.seen == 0L) t["never"] else t["offline"], 14, 500, if (w.online) pal.success else pal.warning)
                    }
                }
                Divider()
                Line(t["sendTest"], t["sendTestS"]) {
                    scope.launch { nav.toast = if (withContext(Dispatchers.IO) { runCatching { Net.call("POST", "/v1/test").code == 202 }.getOrDefault(false) }) t["testSent"] else t["failed"] }
                }
                Divider()
                if (sure) Tx(t["disconnectQ"], 14, color = pal.muted, modifier = Modifier.padding(top = 10.dp))
                Line(t["disconnect"], null, pal.danger) {
                    if (!sure) sure = true else scope.launch {
                        withContext(Dispatchers.IO) { runCatching { Net.call("DELETE", "/v1/me") } }
                        NotifiedService.stop(ctx); NotificationManagerCompat.from(ctx).cancelAll(); Repo.unpair(); nav.go(Place("home"))
                    }
                }
            }
            Group(t["alerts"]) {
                ReadyCard(onlyIfNeeded = false)
                Divider()
                SwitchRow(t["unlock"], t["unlockS"], c.unlock) { v -> Repo.set { it.copy(unlock = v) } }
                Divider()
                Line(t["sounds"], t["soundsS"]) { runCatching { ctx.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)) } }
            }
            val apps = Repo.msgs.associate { it.app to it.appName }.toList().sortedBy { it.second }
            if (apps.isNotEmpty()) Group(t["from"]) {
                apps.forEachIndexed { i, (id, name) ->
                    if (i > 0) Divider()
                    val on = id !in c.muted
                    SwitchRow(name, if (on) null else t["mutedS"], on) { v -> Repo.set { it.copy(muted = if (v) it.muted - id else it.muted + id) } }
                }
            }
            Group(t["display"]) {
                Labelled(t["theme"]) { Segmented(listOf("system", "light", "dark").map { it to t["th_$it"] }, c.theme) { v -> Repo.set { it.copy(theme = v) } } }
                Divider()
                SwitchRow(t["calm"], t["calmS"], c.calm) { v -> Repo.set { it.copy(calm = v) } }
                Divider()
                Labelled(t["language"]) { Segmented(listOf("he" to "עברית", "en" to "English"), c.lang ?: "en") { v -> Repo.set { it.copy(lang = v) }; Shade.channels(ctx) } }
                if (c.lang == "he") { Divider(); Labelled(t["address"]) { Segmented(listOf("m" to t["male"], "f" to t["female"]), c.gender ?: "") { v -> Repo.set { it.copy(gender = v) } } } }
            }
            Group(t["app"]) {
                LocalUpdate.current?.let { u ->
                    if (Updater.enabled(LocalContext.current)) Line(t["updates"] + " · " + u.installed, updateLine(u)) { if (u.release != null) u.update() else u.check(force = true) }
                    UpdateDialog(u)
                    Divider()
                }
                Line(t["shareApp"], t["shareAppSub"]) {
                    scope.launch {
                        val f = withContext(Dispatchers.IO) { runCatching {
                            File(ctx.applicationInfo.sourceDir).copyTo(File(File(ctx.cacheDir, "share").apply { mkdirs() }, "Notified.apk"), overwrite = true)
                        }.getOrNull() }
                        if (f != null) shareFile(ctx, f, "application/vnd.android.package-archive", t["shareApp"]) else nav.toast = t["failed"]
                    }
                }
            }
        }
    }
}
