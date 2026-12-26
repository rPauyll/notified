package com.rpauyll.notified

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the updater is doing right now (shared by the "new version" dialog and the Settings card). */
sealed interface UpdatePhase {
    data object Idle : UpdatePhase
    data object Checking : UpdatePhase
    data object UpToDate : UpdatePhase
    data object Offline : UpdatePhase
    data object NeedPermission : UpdatePhase
    data class Downloading(val fraction: Float) : UpdatePhase
    data object Installing : UpdatePhase
    data object Failed : UpdatePhase
}

class UpdateState(private val context: android.content.Context, private val scope: CoroutineScope) {
    var release by mutableStateOf<Updater.Release?>(null)
    var phase by mutableStateOf<UpdatePhase>(UpdatePhase.Idle)
    /** The dialog shows for an offered release the learner has not put off. */
    var dialog by mutableStateOf(false)
    val installed: String = runCatching { Updater.installedName(context) }.getOrDefault("")

    fun check(force: Boolean) {
        if (phase is UpdatePhase.Checking || phase is UpdatePhase.Downloading) return
        if (force) phase = UpdatePhase.Checking
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { Updater.fetch(context, force) } }
            release = result.getOrNull()
            phase = when {
                result.isFailure -> if (force) UpdatePhase.Offline else UpdatePhase.Idle
                release == null -> if (force) UpdatePhase.UpToDate else UpdatePhase.Idle
                else -> UpdatePhase.Idle
            }
            release?.let { if (force || !Updater.snoozed(context, it)) dialog = true }
        }
    }

    fun later() { release?.let { Updater.snooze(context, it) }; dialog = false }

    fun update() {
        val r = release ?: return
        if (!Updater.canInstall(context)) { phase = UpdatePhase.NeedPermission; dialog = true; return }
        phase = UpdatePhase.Downloading(0f); dialog = true
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val apk = Updater.download(context, r) { f -> scope.launch(Dispatchers.Main) { phase = UpdatePhase.Downloading(f) } }
                    Updater.install(context, apk)
                }.isSuccess
            }
            phase = if (ok) UpdatePhase.Installing else UpdatePhase.Failed
            dialog = !ok
        }
    }

    fun openPermission() { context.startActivity(Updater.installPermissionIntent(context)); phase = UpdatePhase.Idle; dialog = false }
}

val LocalUpdate = staticCompositionLocalOf<UpdateState?> { null }

/** Checks the shelf once on start (at most every 12 h) and keeps the state for the dialog and Settings. */
@Composable
fun rememberUpdateState(): UpdateState {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state = remember { UpdateState(context.applicationContext, scope) }
    // screenshot tests (Robolectric) never touch the network
    LaunchedEffect(Unit) { if (android.os.Build.FINGERPRINT != "robolectric") state.check(force = false) }
    return state
}

/** "A new version is ready": Update / Later, the first-time permission, download progress, or a failure. */
@Composable
fun UpdateDialog(state: UpdateState) {
    if (!state.dialog) return
    val t = LocalT.current
    val r = state.release ?: return
    when (val ph = state.phase) {
        UpdatePhase.NeedPermission -> AlertDialog(
            onDismissRequest = { state.dialog = false },
            title = { Text(t["updTitle"]) }, text = { Text(t["updPermission"]) },
            confirmButton = { TextButton(onClick = state::openPermission) { Text(t["updAllow"]) } },
            dismissButton = { TextButton(onClick = state::later) { Text(t["updLater"]) } },
        )
        is UpdatePhase.Downloading -> AlertDialog(
            onDismissRequest = {},
            title = { Text(t["updTitle"]) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(t["updDownloading", "p" to (ph.fraction * 100).toInt()])
                    androidx.compose.material3.LinearProgressIndicator(progress = { ph.fraction }, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {},
        )
        UpdatePhase.Failed -> AlertDialog(
            onDismissRequest = { state.dialog = false },
            title = { Text(t["updTitle"]) }, text = { Text(t["updFailed"]) },
            confirmButton = { TextButton(onClick = { state.dialog = false }) { Text(t["updLater"]) } },
        )
        UpdatePhase.Installing -> {}  // Android's own screen takes over
        else -> AlertDialog(
            onDismissRequest = state::later,
            title = { Text(t["updTitle"]) }, text = { Text(t["updBody", "v" to r.versionName]) },
            confirmButton = { TextButton(onClick = state::update) { Text(t["updNow"]) } },
            dismissButton = { TextButton(onClick = state::later) { Text(t["updLater"]) } },
        )
    }
}

/** The line under "Updates" in Settings. */
@Composable
fun updateLine(state: UpdateState): String {
    val t = LocalT.current
    return when (state.phase) {
        UpdatePhase.Checking -> t["updChecking"]
        UpdatePhase.UpToDate -> t["updLatest"]
        UpdatePhase.Offline -> t["updOffline"]
        UpdatePhase.Failed -> t["updFailed"]
        else -> state.release?.let { t["updReady", "v" to it.versionName] } ?: t["updTap"]
    }
}
