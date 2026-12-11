package town.kind.ncsync

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Switch
import androidx.compose.ui.Alignment
import androidx.core.content.ContextCompat
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.material3.TextButton
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.work.WorkInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import town.kind.ncsync.data.PairRow
import town.kind.ncsync.data.RunRow
import town.kind.ncsync.data.SyncDb
import java.io.File
import java.text.DateFormat
import java.util.Date

/** One folder pair for now (several come later): set it up, sync it, see what each run did. */
@OptIn(ExperimentalCoroutinesApi::class)
class PairModel(private val app: Application) : AndroidViewModel(app) {
    private val dao = SyncDb.get(app).dao()

    val pair: StateFlow<PairRow?> = dao.firstPairFlow()
        // A pair saved before triggers existed gets them now; arming again changes nothing.
        .onEach { p -> p?.let { Triggers.arm(app, it.id) } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val runs: StateFlow<List<RunRow>> = pair.flatMapLatest { p -> p?.let { dao.runsFlow(it.id) } ?: flowOf(emptyList()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val syncing: StateFlow<Boolean> = pair.flatMapLatest { p ->
        p?.let { SyncWorker.isRunning(app, it.id).map { infos -> infos.any { i -> !i.state.isFinished } } } ?: flowOf(false)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    /** What a running or waiting sync is doing, or null when none is. */
    val progress: StateFlow<SyncProgress?> = pair.flatMapLatest { p ->
        p?.let { SyncWorker.isRunning(app, it.id).map { infos -> SyncProgress.of(infos) } } ?: flowOf(null)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Null if the pair was saved; otherwise why not. */
    fun save(localPath: String, remotePath: String, done: (String?) -> Unit) {
        val local = localPath.trim().trimEnd('/')
        val remote = remotePath.trim().trim('/')
        when {
            !local.startsWith("/") -> return done("The phone folder needs a full path, starting with /storage/emulated/0/.")
            local == Environment.getExternalStorageDirectory().path.trimEnd('/') ->
                return done("Choose a folder on the phone; the whole phone storage can't be a pair.")
        }
        // An empty remote path is the server's root: a pair of all your files.
        viewModelScope.launch(Dispatchers.IO) {
            val err = if (!File(local).isDirectory) "There's no folder at $local." else { val id = dao.insertPair(PairRow(localPath = local, remotePath = remote)); Triggers.arm(app, id); null }
            launch(Dispatchers.Main) { done(err) }
        }
    }

    fun syncNow(allowMassDelete: Boolean = false, allowEmptySide: Boolean = false) {
        pair.value?.let { p -> viewModelScope.launch(Dispatchers.IO) { SyncWorker.syncNow(app, p.id, allowMassDelete, allowEmptySide) } }
    }

    /** Saves the pair's safety settings; the next run uses them. */
    fun saveSettings(update: (PairRow) -> PairRow) {
        pair.value?.let { p -> viewModelScope.launch(Dispatchers.IO) { dao.updatePair(update(p)) } }
    }

    /** Forgets the pair and its sync records here. No files are touched on either side. */
    fun forget() { pair.value?.let { p -> Triggers.disarm(app, p.id); LiveService.set(app, false); viewModelScope.launch(Dispatchers.IO) { dao.forgetPair(p.id); SyncWorker.baseDir(app, p.id).deleteRecursively() } } }
}

@Composable
fun PairSection(model: PairModel = viewModel()) {
    val context = LocalContext.current
    var allFiles by rememberSaveable { mutableStateOf(Environment.isExternalStorageManager()) }
    LifecycleResumeEffect(Unit) { allFiles = Environment.isExternalStorageManager(); onPauseOrDispose {} }
    val pair by model.pair.collectAsState()
    val runs by model.runs.collectAsState()
    val syncing by model.syncing.collectAsState()
    val progress by model.progress.collectAsState()

    HorizontalDivider()
    Text("Folder pair", style = MaterialTheme.typography.titleMedium)
    if (!allFiles) {
        Text("ncsync needs access to all files, so a pair can be any folder on the phone (an Obsidian vault, say).")
        Text("It lists folders while you choose one, and reads and writes only in the folder you pick and in an \"ncsync trash\" folder at the top of the phone's storage.")
        Text("On the next screen, turn on \"Allow access to manage all files\", then come back.")
        Button(onClick = {
            context.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}")))
        }) { Text("Allow access to all files") }
        return
    }

    val p = pair
    if (p == null) {
        val phone = remember { PhoneFolders() }
        val server = remember { ServerFolders(context.applicationContext) }
        var local by rememberSaveable { mutableStateOf("") }   // full path on the phone
        var remote by rememberSaveable { mutableStateOf<String?>(null) }  // path under the user's files on the server; "" is all of them; null is not chosen yet
        var picking by rememberSaveable { mutableStateOf<String?>(null) }  // "phone", "server" or null
        var error by rememberSaveable { mutableStateOf<String?>(null) }
        FolderChoice("On the phone", local.ifEmpty { null }) { picking = "phone" }
        FolderChoice("On the server", remote?.let { it.ifEmpty { "All your files" } }) { picking = "server" }
        Text("The first sync only adds: a file on one side goes to the other, a file on both that differs is left as a conflict, and nothing is deleted.")
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(onClick = { model.save(local, remote ?: "") { error = it } }, enabled = local.isNotEmpty() && remote != null) { Text("Start syncing") }
        when (picking) {
            "phone" -> FolderPicker(phone, phone.relative(local), onPick = { local = phone.absolute(it); picking = null; error = null }, onDismiss = { picking = null })
            "server" -> FolderPicker(server, remote ?: "", onPick = { remote = it; picking = null; error = null }, onDismiss = { picking = null })
        }
        return
    }

    Text("${p.localPath}\n⇄ ${p.remotePath.ifEmpty { "all your files" }} on the server")
    Text("Syncs when files in the folder change, and every 15 minutes for changes on the server.", style = MaterialTheme.typography.bodySmall)
    LiveSwitch()
    ChargingSwitch()
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(onClick = { model.syncNow() }, enabled = !syncing) { Text(if (syncing) "Syncing…" else "Sync now") }
        OutlinedButton(onClick = { model.forget() }, enabled = !syncing) { Text("Forget pair") }
    }
    progress?.let { pr ->
        Text(pr.step, style = MaterialTheme.typography.bodySmall)
        if (pr.total > 0) LinearProgressIndicator(progress = { pr.done.toFloat() / pr.total }, modifier = Modifier.fillMaxWidth())
        else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }
    // While a sync runs or waits, the last run's pause is old news: the new run plans again and pauses
    // again if it must. Seen on the tablet: a stale "would delete 86 files" over a sync going fine.
    runs.firstOrNull()?.takeIf { !syncing }?.let { r ->
        when (r.pauseKind) {
            "mass" -> {
                Text("The last run stopped: ${r.pauseMessage ?: "it would have deleted many files."} Check the server's trash and the phone folder, then:", color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = { model.syncNow(allowMassDelete = true) }, enabled = !syncing) { Text("Run it anyway, deleting ${r.pausedDeletes ?: "these"} files") }
            }
            "empty" -> {
                Text("The last run stopped: ${r.pauseMessage ?: "a folder is empty or missing."} If it's meant to be that way, then:", color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = { model.syncNow(allowEmptySide = true) }, enabled = !syncing) { Text("Run it anyway") }
            }
            // A run from before pauses were stored in full.
            null -> r.pausedDeletes?.let { n ->
                Text("The last run stopped before deleting $n files. Check the server's trash and the phone folder, then:", color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = { model.syncNow(allowMassDelete = true) }, enabled = !syncing) { Text("Run it anyway, deleting $n files") }
            }
        }
    }
    SafetySettings(p, model)
    SpeedSettings()

    Text("Sync log", style = MaterialTheme.typography.titleSmall)
    if (runs.isEmpty()) Text("No runs yet.")
    runs.forEach { r -> RunCard(r) }
}

/** One side of a new pair: where it is (or "Not chosen yet") and a button to choose. */
@Composable
private fun FolderChoice(label: String, path: String?, onChoose: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.titleSmall)
            Text(path ?: "Not chosen yet", style = MaterialTheme.typography.bodyMedium,
                color = if (path == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
        }
        OutlinedButton(onClick = onChoose) { Text(if (path == null) "Choose" else "Change") }
    }
}

@Composable
private fun RunCard(r: RunRow) {
    val fmt = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().then(Modifier), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("${fmt.format(Date(r.startedAt))} · ${"%.1f".format((r.finishedAt - r.startedAt) / 1000.0)} s",
                style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(start = 12.dp, top = 8.dp, end = 12.dp))
            Text("${r.done} done, ${r.conflicts} conflict(s), ${r.failed} failed",
                modifier = Modifier.padding(horizontal = 12.dp))
            // A big run's detail can be thousands of lines (one per merged, conflicted or failed
            // file). Drawn whole, it froze the screen while a sync was updating its progress.
            val shown = remember(r.detail) { shortDetail(r.detail) }
            Text(shown, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 12.dp, end = 12.dp))
            val context = LocalContext.current
            TextButton(onClick = { copyRunDetails(context, r) }, modifier = Modifier.padding(start = 4.dp)) { Text("Copy run details") }
        }
    }
}

/**
 * Puts one run's details on the clipboard as plain text, for pasting into a bug report or a message: what the
 * app shows on the card, but every stored line. Nothing is sent anywhere; the user sees the text before pasting
 * it. It holds file names from the run's detail, and nothing else about the phone or the account.
 */
private fun copyRunDetails(context: Context, r: RunRow) {
    val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "?"
    val clip = context.getSystemService(ClipboardManager::class.java)
    clip.setPrimaryClip(ClipData.newPlainText("ncsync run details", runDetailsText(r, version)))
    // Android 13+ shows its own note when something is copied.
    if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, "Run details copied", Toast.LENGTH_SHORT).show()
}

internal fun runDetailsText(r: RunRow, version: String): String = buildString {
    val fmt = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
    appendLine("ncsync $version, Android ${Build.VERSION.RELEASE}")
    appendLine("Run at ${fmt.format(Date(r.startedAt))}, ${"%.1f".format((r.finishedAt - r.startedAt) / 1000.0)} s")
    appendLine("${r.done} done, ${r.conflicts} conflict(s), ${r.failed} failed")
    appendLine()
    append(r.detail)
}

/** The first [keep] lines of a run's detail, and how many more there are. The full text stays in the database. */
internal fun shortDetail(detail: String, keep: Int = 12): String {
    var end = -1
    repeat(keep) { end = detail.indexOf('\n', end + 1); if (end < 0) return detail }
    val more = detail.count { it == '\n' } - keep + 1
    return detail.substring(0, end) + "\n… and $more more line${if (more == 1) "" else "s"}"
}

@Composable
private fun LiveSwitch() {
    val context = LocalContext.current
    var on by rememberSaveable { mutableStateOf(LiveService.isOn(context)) }
    // The service's notification needs this on Android 13+; live mode works without it, just unseen.
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> LiveService.set(context, true); on = true }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Switch(checked = on, onCheckedChange = { want ->
            if (want && Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) ask.launch(Manifest.permission.POST_NOTIFICATIONS)
            else { LiveService.set(context, want); on = want }
        })
        Column {
            Text("Live mode")
            Text("Hears changes on the server within seconds. Keeps a notification up and uses a little more battery.",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ChargingSwitch() {
    val context = LocalContext.current
    var on by rememberSaveable { mutableStateOf(LiveService.whileCharging(context)) }
    var exempt by remember { mutableStateOf(LiveService.isExempt(context)) }
    LifecycleResumeEffect(Unit) { exempt = LiveService.isExempt(context); onPauseOrDispose {} }
    fun askExemption() = context.startActivity(
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Switch(checked = on, onCheckedChange = { want ->
            LiveService.setWhileCharging(context, want); on = want
            if (want && !exempt) askExemption()
        })
        Column {
            Text("Live while charging")
            Text("Turns live mode on by itself when the phone is plugged in.", style = MaterialTheme.typography.bodySmall)
        }
    }
    if (on && !exempt) {
        Text("Android starts it only if ncsync may run unrestricted (battery optimisation off).",
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { askExemption() }) { Text("Allow") }
    }
}

/** How many folders a scan reads at once: one setting for the app, defaulting to [Scan.recommended]. */
@Composable
private fun SpeedSettings() {
    val context = LocalContext.current
    val recommended = remember { Scan.recommended() }
    var value by remember { mutableStateOf(Scan.readsAtOnce(context)) }
    Text("Speed", style = MaterialTheme.typography.titleSmall)
    NumberSetting("Read the phone folder this many folders at a time:", "at once", true, value, Scan.range, "Whole number, ${Scan.range.first} to ${Scan.range.last}.",
        { _, n -> Scan.setReadsAtOnce(context, n); value = n }, canTurnOff = false)
    Text("Recommended for this device: $recommended (one per processor core).${if (value == recommended) " That's what it's set to." else ""} " +
        "More can be faster, until Android's storage can't keep up; then it's slower.", style = MaterialTheme.typography.bodySmall)
    if (value != recommended) OutlinedButton(onClick = { Scan.setReadsAtOnce(context, recommended); value = recommended }) { Text("Use $recommended") }
}

/** A positive whole number in [range], or null. */
private fun parseIn(text: String, range: IntRange): Int? = text.trim().toIntOrNull()?.takeIf { it in range }

@Composable
private fun SafetySettings(p: PairRow, model: PairModel) {
    Text("Safety", style = MaterialTheme.typography.titleSmall)
    NumberSetting("Pause if a sync would delete more than", "files", p.limitFilesOn, p.limitFiles, 1..1_000_000, "Whole number, 1 or more.",
        { on, n -> model.saveSettings { it.copy(limitFilesOn = on, limitFiles = n) } })
    NumberSetting("Pause if a sync would delete more than", "% of synced files (once 10 or more would go)", p.limitShareOn, p.limitSharePct, 1..99, "Whole number, 1 to 99.",
        { on, n -> model.saveSettings { it.copy(limitShareOn = on, limitSharePct = n) } })
    NumberSetting("Keep deleted phone files in \u201Cncsync trash\u201D for", "days", true, p.trashKeepDays, 1..36500, "Whole number, 1 or more.",
        { _, n -> model.saveSettings { it.copy(trashKeepDays = n) } }, canTurnOff = false)
}

@Composable
private fun NumberSetting(
    before: String, after: String, on: Boolean, value: Int, range: IntRange, hint: String,
    save: (Boolean, Int) -> Unit, canTurnOff: Boolean = true,
) {
    var text by rememberSaveable(value) { mutableStateOf(value.toString()) }
    val valid = parseIn(text, range) != null
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (canTurnOff) Switch(checked = on, onCheckedChange = { save(it, parseIn(text, range) ?: value) })
            Text(before, Modifier.weight(1f, fill = false))
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(text, { t ->
                text = t.filter { it.isDigit() }
                parseIn(text, range)?.let { n -> save(on, n) }
            }, singleLine = true, enabled = on, isError = !valid, modifier = Modifier.width(110.dp),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            Text(after, Modifier.weight(1f))
        }
        if (!valid) Text(hint, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

/** A sync's step and its files finished of total, from WorkManager: the running one's progress, or "waiting" if one is only queued. */
data class SyncProgress(val step: String, val done: Int = 0, val total: Int = 0) {
    companion object {
        fun of(infos: List<WorkInfo>): SyncProgress? {
            infos.firstOrNull { it.state == WorkInfo.State.RUNNING }?.let { i ->
                val d = i.progress
                return SyncProgress(d.getString(SyncWorker.PROGRESS_STEP) ?: "Starting",
                    d.getInt(SyncWorker.PROGRESS_DONE, 0), d.getInt(SyncWorker.PROGRESS_TOTAL, 0))
            }
            if (infos.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED })
                return SyncProgress("Waiting to start")
            return null
        }
    }
}
