package com.rpauyll.notified

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Repo.init(this)
        Shade.channels(this)
        if (!Repo.paired) Repo.link = "off"
        if (savedInstanceState == null) Door.take(intent)
        setContent { NotifiedApp() }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); Door.take(intent) }
    override fun onStart() { super.onStart(); NotifiedService.visible = true; NotifiedService.start(this) }
    override fun onStop() { super.onStop(); NotifiedService.visible = false }
}

/** What someone wants to open from outside: a message (perhaps with a button to confirm) or a pairing link. */
object Door {
    var msg by mutableStateOf<Pair<String, String?>?>(null)
    var pairing by mutableStateOf<Pairing?>(null)

    fun take(i: Intent?) {
        when (i?.action) {
            "open" -> i.getStringExtra("id")?.let { msg = it to i.getStringExtra("ask") }
            Intent.ACTION_VIEW -> i.dataString?.let { pairing = pairingOf(it) }
        }
    }
}

/** Where we are. [id]: which message. */
data class Place(val name: String, val id: String = "")

class Nav(start: Place) {
    var at by mutableStateOf(start)
    var toast by mutableStateOf<String?>(null)
    /** A button waiting for "are you sure": message and button. */
    var ask by mutableStateOf<Pair<String, Btn>?>(null)
    fun go(p: Place) { at = p }

    companion object { val Saver = listSaver<Nav, String>({ listOf(it.at.name, it.at.id) }, { Nav(Place(it[0], it[1])) }) }
}

@Composable
fun NotifiedApp() {
    val c = Repo.cfg
    val sys = isSystemInDarkTheme()
    val dark = when (c.theme) { "dark" -> true; "light" -> false; else -> sys }
    val pal = if (dark) DarkPal else LightPal
    val ctx = LocalContext.current
    val view = LocalView.current
    val sysCalm = remember { android.provider.Settings.Global.getFloat(ctx.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
    val calm = c.calm || sysCalm
    val nav = rememberSaveable(saver = Nav.Saver) { Nav(Place("home")) }
    LaunchedEffect(Door.msg) {
        val (id, ask) = Door.msg ?: return@LaunchedEffect
        Door.msg = null
        val m = Repo.find(id) ?: return@LaunchedEffect
        nav.go(Place("msg", id))
        if (ask != null) m.live(nowS()).firstOrNull { it.id == ask }?.let { nav.ask = id to it }
    }
    LaunchedEffect(Door.pairing) { if (Door.pairing != null) nav.go(Place("pair")) }
    SideEffect {
        (ctx as? Activity)?.window?.let { w -> WindowCompat.getInsetsController(w, view).apply { isAppearanceLightStatusBars = !dark; isAppearanceLightNavigationBars = !dark } }
    }
    val scheme = if (dark) darkColorScheme(primary = pal.accent, onPrimary = pal.accentFg, background = pal.app, surface = pal.surface, onSurface = pal.fg)
    else lightColorScheme(primary = pal.accent, onPrimary = pal.accentFg, background = pal.app, surface = pal.surface, onSurface = pal.fg)
    val update = rememberUpdateState()
    MaterialTheme(scheme) {
        CompositionLocalProvider(
            LocalUpdate provides update, LocalPal provides pal, LocalCalm provides calm, LocalT provides T(c.lang ?: "en", c.gender),
            LocalLayoutDirection provides if (c.lang == "he") LayoutDirection.Rtl else LayoutDirection.Ltr,
        ) {
            Box(Modifier.fillMaxSize().background(pal.app)) {
                if (c.lang == null || (c.lang == "he" && c.gender == null)) Welcome()
                else {
                    val place = if (!Repo.paired && nav.at.name != "settings") Place("pair") else nav.at
                    if (place.name == "home") UpdateDialog(update)
                    AnimatedContent(place, transitionSpec = { fadeIn(tween(if (calm) 0 else 260)) togetherWith fadeOut(tween(if (calm) 0 else 180)) }, label = "place") { p ->
                        when (p.name) {
                            "pair" -> PairScreen(nav)
                            "msg" -> MsgScreen(nav, p.id)
                            "settings" -> SettingsScreen(nav)
                            else -> Home(nav)
                        }
                    }
                    AskSheet(nav)
                    Toast(nav)
                }
            }
        }
    }
}

fun nowS() = System.currentTimeMillis() / 1000

/** The time, refreshed every few seconds so "2 min ago" and old buttons stay right. */
@Composable
fun rememberNow(): Long = produceState(nowS()) { while (true) { delay(5000); value = nowS() } }.value

@Composable
private fun BoxScope.Toast(nav: Nav) {
    val pal = LocalPal.current
    var last by remember { mutableStateOf("") }
    nav.toast?.let { last = it }
    LaunchedEffect(nav.toast) { if (nav.toast != null) { delay(2300); nav.toast = null } }
    AnimatedVisibility(
        nav.toast != null, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 32.dp, start = 20.dp, end = 20.dp),
        enter = fadeIn() + slideInVertically { it / 2 }, exit = fadeOut() + slideOutVertically { it / 2 },
    ) { Box(Modifier.clip(CircleShape).background(pal.fg).padding(horizontal = 20.dp, vertical = 12.dp)) { Tx(last, 14, 500, pal.app, align = TextAlign.Center) } }
}

@Composable
private fun Welcome() {
    val c = Repo.cfg
    val t = LocalT.current
    Column(Modifier.fillMaxSize().systemBarsPadding().padding(20.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Box(Modifier.size(72.dp).clip(RoundedCornerShape(22.dp)).background(LocalPal.current.accent), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.Notifications, null, Modifier.size(38.dp), tint = LocalPal.current.accentFg)
        }
        Spacer(Modifier.height(28.dp))
        Tx(if (c.lang == null) t["chooseLang"] else t["genderQ"], 22, 600, align = TextAlign.Center)
        Spacer(Modifier.height(28.dp))
        val (a, b) = if (c.lang == null) ("עברית" to { x: Cfg -> x.copy(lang = "he") }) to ("English" to { x: Cfg -> x.copy(lang = "en") })
        else (t["male"] to { x: Cfg -> x.copy(gender = "m") }) to (t["female"] to { x: Cfg -> x.copy(gender = "f") })
        BigButton(a.first, Modifier.fillMaxWidth()) { Repo.set(a.second) }
        Spacer(Modifier.height(12.dp))
        BigButton(b.first, Modifier.fillMaxWidth()) { Repo.set(b.second) }
    }
}

// ---------------------------------------------------------------- shared helpers

fun shareFile(ctx: Context, f: File, type: String, title: String) {
    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
    val send = Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    send.clipData = android.content.ClipData.newRawUri(null, uri)
    ctx.startActivity(Intent.createChooser(send, title))
}

fun ago(t: T, atS: Long, nowS: Long): String {
    val min = (nowS - atS) / 60
    val at = Instant.ofEpochSecond(atS).atZone(ZoneId.systemDefault())
    return when {
        min < 1 -> t["now"]
        min < 60 -> t["minAgo", "n" to min]
        at.toLocalDate() == LocalDate.now() -> at.format(DateTimeFormatter.ofPattern("HH:mm", t.locale))
        else -> at.format(DateTimeFormatter.ofPattern("d MMM, HH:mm", t.locale))
    }
}

@Composable
private fun rememberPicture(m: Msg, longest: Int): ImageBitmap? {
    val ctx = LocalContext.current
    return produceState<ImageBitmap?>(null, m.id) {
        if (m.image) value = withContext(Dispatchers.IO) { runCatching { Net.picture(ctx, m.id)?.let { Net.small(it, longest) }?.asImageBitmap() }.getOrNull() }
    }.value
}

@Composable
fun AppBadge(id: String, name: String) = Box(Modifier.size(36.dp).clip(CircleShape).background(SWATCHES[remember(id) { Repo.colour(id) } % SWATCHES.size]), contentAlignment = Alignment.Center) {
    Tx(name.take(1).uppercase(), 17, 600, INK)
}

// ---------------------------------------------------------------- home

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Home(nav: Nav) {
    val t = LocalT.current
    val ctx = LocalContext.current
    val calm = LocalCalm.current
    val now = rememberNow()
    val (waiting, earlier) = Repo.msgs.partition { it.live(now).isNotEmpty() || it.state == "working" }
    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Tx("Notified", 28, 700, lh = 1.2f); LinkLine() }
            IconBtn(Icons.Rounded.Settings, t["settings"]) { nav.go(Place("settings")) }
        }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(20.dp, 12.dp, 20.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item(key = "ready") { ReadyCard(onlyIfNeeded = true) }
            if (Repo.msgs.isEmpty()) item(key = "empty") {
                Column(Modifier.fillParentMaxHeight(.7f).fillMaxWidth().padding(16.dp), Arrangement.Center, Alignment.CenterHorizontally) {
                    Box(Modifier.size(88.dp).clip(CircleShape).background(LocalPal.current.accentSoft), contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Notifications, null, Modifier.size(40.dp), tint = LocalPal.current.accent)
                    }
                    Tx(t["emptyT"], 22, 600, modifier = Modifier.padding(top = 20.dp, bottom = 8.dp), align = TextAlign.Center)
                    Tx(t["emptyS"], 16, color = LocalPal.current.muted, align = TextAlign.Center)
                }
            }
            if (waiting.isNotEmpty()) item(key = "h1") { SectionTitle(t["waiting"]) }
            items(waiting, key = { it.id }) { MsgCard(it, now, nav, if (calm) Modifier else Modifier.animateItemPlacement()) }
            if (earlier.isNotEmpty()) item(key = "h2") {
                SectionTitle(t["earlier"], t["clearAll"]) { earlier.forEach { Shade.drop(ctx, it.id) }; Repo.hide(earlier.map { it.id }) }
            }
            items(earlier, key = { it.id }) { MsgCard(it, now, nav, if (calm) Modifier else Modifier.animateItemPlacement()) }
        }
    }
}

@Composable
private fun SectionTitle(s: String, action: String? = null, onAction: () -> Unit = {}) = Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
    Tx(s, 13, 500, LocalPal.current.muted, Modifier.weight(1f).padding(start = 4.dp))
    if (action != null) Box(Modifier.heightIn(min = 48.dp).press(onClick = onAction).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) { Tx(action, 14, 500, LocalPal.current.accent) }
}

@Composable
fun LinkLine() {
    val pal = LocalPal.current
    val c by animateColorAsState(when (Repo.link) { "on" -> pal.success; "connecting" -> pal.muted; else -> pal.warning }, label = "link")
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(c)); Spacer(Modifier.width(8.dp))
        Tx(LocalT.current["link_${Repo.link}"], 14, color = pal.muted)
    }
}

@Composable
fun NoteLine(m: Msg) {
    if (m.note.isEmpty()) return
    val pal = LocalPal.current
    val (icon, color) = when (m.state) {
        "working" -> Icons.Rounded.HourglassTop to pal.warning
        "failed" -> Icons.Rounded.ErrorOutline to pal.danger
        else -> Icons.Rounded.CheckCircle to pal.success
    }
    Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(20.dp), tint = color); Spacer(Modifier.width(8.dp)); Tx(m.note, 14, 500, color, own = true)
    }
}

@Composable
private fun MsgCard(m: Msg, now: Long, nav: Nav, modifier: Modifier) {
    val t = LocalT.current
    val pal = LocalPal.current
    val pic = rememberPicture(m, 800)
    Card(modifier.press { nav.go(Place("msg", m.id)) }) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppBadge(m.app, m.appName)
                Tx(m.appName, 14, 500, pal.muted, Modifier.weight(1f).padding(horizontal = 10.dp), maxLines = 1)
                Tx(ago(t, m.created, now), 13, 500, pal.muted)
            }
            Tx(m.title, 17, 600, modifier = Modifier.padding(top = 10.dp), maxLines = 2, own = true)
            if (m.body.isNotEmpty()) Tx(m.body, 14, color = pal.muted, maxLines = 2, modifier = Modifier.padding(top = 2.dp), own = true)
            val live = m.live(now)
            if (m.image && (live.isNotEmpty() || m.state == "working")) Box(Modifier.padding(top = 12.dp).fillMaxWidth().aspectRatio(16 / 9f).clip(RoundedCornerShape(16.dp)).background(pal.app)) {
                if (pic != null) Image(pic, t["picture"], Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            }
            NoteLine(m)
            if (live.isNotEmpty()) Buttons(m, live, nav, Modifier.padding(top = 14.dp))
        }
    }
}

/** The buttons of a message, side by side when they fit, below each other when not. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Buttons(m: Msg, live: List<Btn>, nav: Nav, modifier: Modifier) {
    val pal = LocalPal.current
    val ctx = LocalContext.current
    val buzz = rememberBuzz()
    FlowRow(modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) {
        live.forEachIndexed { i, b ->
            val (bg, fg) = when {
                b.danger -> pal.danger.copy(alpha = .13f) to pal.danger
                i == 0 -> pal.accent to pal.accentFg
                else -> pal.accentSoft to pal.accent
            }
            Box(
                Modifier.weight(1f).heightIn(min = 50.dp).press { buzz(); if (b.confirm.isNotEmpty()) nav.ask = m.id to b else NotifiedService.act(ctx, m.id, b.id) }
                    .clip(RoundedCornerShape(16.dp)).background(bg).padding(horizontal = 14.dp, vertical = 8.dp), contentAlignment = Alignment.Center,
            ) { Tx(b.label, 16, 600, fg, align = TextAlign.Center, maxLines = 2) }
        }
    }
}

@Composable
private fun BoxScope.AskSheet(nav: Nav) {
    val t = LocalT.current
    val pal = LocalPal.current
    val ctx = LocalContext.current
    val calm = LocalCalm.current
    val ask = nav.ask
    var last by remember { mutableStateOf<Pair<String, Btn>?>(null) }
    if (ask != null) last = ask
    if (ask != null) BackHandler { nav.ask = null }
    AnimatedVisibility(ask != null, Modifier.matchParentSize(), enter = fadeIn(tween(if (calm) 0 else 250)), exit = fadeOut(tween(if (calm) 0 else 250))) {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .45f)).clickable(remember { MutableInteractionSource() }, null) { nav.ask = null })
    }
    AnimatedVisibility(ask != null, Modifier.align(Alignment.BottomCenter), enter = slideInVertically(tween(if (calm) 0 else 420)) { it }, exit = slideOutVertically(tween(if (calm) 0 else 250)) { it }) {
        val (id, b) = last ?: return@AnimatedVisibility
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)).background(pal.surface).clickable(remember { MutableInteractionSource() }, null) {}
            .navigationBarsPadding().padding(20.dp, 28.dp, 20.dp, 16.dp)) {
            Tx(b.confirm, 22, 600, own = true)
            Repo.find(id)?.let { Tx("${it.appName} · ${it.title}", 14, color = pal.muted, modifier = Modifier.padding(top = 6.dp)) }
            Spacer(Modifier.height(24.dp))
            Box(Modifier.fillMaxWidth().heightIn(min = 58.dp).press { if (nav.ask != null) { nav.ask = null; NotifiedService.act(ctx, id, b.id) } }.clip(RoundedCornerShape(18.dp))
                .background(if (b.danger) pal.danger else pal.accent).padding(16.dp, 8.dp), contentAlignment = Alignment.Center) {
                Tx(b.label, 18, 600, if (b.danger && pal === DarkPal) INK else if (b.danger) Color.White else pal.accentFg)
            }
            Box(Modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 52.dp).press { nav.ask = null }, contentAlignment = Alignment.Center) { Tx(t["cancel"], 16, 500, pal.accent) }
        }
    }
}

// ---------------------------------------------------------------- one message

@Composable
private fun MsgScreen(nav: Nav, id: String) {
    val t = LocalT.current
    val pal = LocalPal.current
    val ctx = LocalContext.current
    val now = rememberNow()
    val m = Repo.find(id)
    BackHandler { nav.go(Place("home")) }
    LaunchedEffect(id, m == null) { if (m == null) nav.go(Place("home")) else { Repo.seen(id); Shade.drop(ctx, id) } }
    if (m == null) return
    val pic = rememberPicture(m, 1600)
    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        PushedHeader(m.appName, { nav.go(Place("home")) })
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(20.dp, 8.dp, 20.dp, 32.dp)) {
            if (m.image) Box(Modifier.padding(bottom = 18.dp).fillMaxWidth().then(if (pic == null) Modifier.aspectRatio(16 / 9f) else Modifier.aspectRatio((pic.width.toFloat() / pic.height).coerceIn(.6f, 2.5f)))
                .clip(RoundedCornerShape(24.dp)).background(pal.surface)) {
                if (pic != null) Image(pic, t["picture"], Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            }
            Tx(m.title, 28, 700, lh = 1.22f, own = true)
            Tx(ago(t, m.created, now), 14, color = pal.muted, modifier = Modifier.padding(top = 4.dp))
            if (m.body.isNotEmpty()) Tx(m.body, 16, modifier = Modifier.padding(top = 14.dp), own = true)
            NoteLine(m)
            val live = m.live(now)
            if (live.isNotEmpty()) Buttons(m, live, nav, Modifier.padding(top = 22.dp))
            else if (m.state == "open" && m.buttons.isNotEmpty()) Tx(t["tooOldBtn"], 14, color = pal.muted, modifier = Modifier.padding(top = 16.dp))
            if (m.url.isNotEmpty()) SoftButton(t["openLink"], Modifier.fillMaxWidth().padding(top = 22.dp), Icons.AutoMirrored.Rounded.OpenInNew) {
                runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(m.url))) }.onFailure { nav.toast = t["failed"] }
            }
            Box(Modifier.fillMaxWidth().padding(top = 10.dp).heightIn(min = 52.dp).press { Repo.hide(listOf(id)); nav.go(Place("home")) }, contentAlignment = Alignment.Center) { Tx(t["clear"], 16, 500, pal.muted) }
        }
    }
}
