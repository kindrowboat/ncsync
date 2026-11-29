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
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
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

    /** Null if the pair was saved; otherwise why not. */
    fun save(localPath: String, remotePath: String, done: (String?) -> Unit) {
        val local = localPath.trim().trimEnd('/')
        val remote = remotePath.trim().trim('/')
        when {
            !local.startsWith("/") -> return done("The phone folder needs a full path, starting with /storage/emulated/0/.")
            remote.isEmpty() -> return done("Choose a folder on the server; syncing all your files isn't supported.")
        }
        viewModelScope.launch(Dispatchers.IO) {
            val err = if (!File(local).isDirectory) "There's no folder at $local." else { val id = dao.insertPair(PairRow(localPath = local, remotePath = remote)); Triggers.arm(app, id); null }
            launch(Dispatchers.Main) { done(err) }
        }
    }

    fun syncNow(allowMassDelete: Boolean = false) { pair.value?.let { p -> viewModelScope.launch(Dispatchers.IO) { SyncWorker.syncNow(app, p.id, allowMassDelete) } } }

    /** Forgets the pair and its sync records here. No files are touched on either side. */
    fun forget() { pair.value?.let { p -> Triggers.disarm(app, p.id); LiveService.set(app, false); viewModelScope.launch(Dispatchers.IO) { dao.forgetPair(p.id) } } }
}

@Composable
fun PairSection(model: PairModel = viewModel()) {
    val context = LocalContext.current
    var allFiles by rememberSaveable { mutableStateOf(Environment.isExternalStorageManager()) }
    LifecycleResumeEffect(Unit) { allFiles = Environment.isExternalStorageManager(); onPauseOrDispose {} }
    val pair by model.pair.collectAsState()
    val runs by model.runs.collectAsState()
    val syncing by model.syncing.collectAsState()

    HorizontalDivider()
    Text("Folder pair", style = MaterialTheme.typography.titleMedium)
    if (!allFiles) {
        Text("ncsync needs access to all files, so a pair can be any folder on the phone (an Obsidian vault, say).")
        Button(onClick = {
            context.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}")))
        }) { Text("Allow access to all files") }
        return
    }

    val p = pair
    if (p == null) {
        var local by rememberSaveable { mutableStateOf("/storage/emulated/0/") }
        var remote by rememberSaveable { mutableStateOf("") }
        var error by rememberSaveable { mutableStateOf<String?>(null) }
        Text("The first sync only adds: a file on one side goes to the other, a file on both that differs is left as a conflict, and nothing is deleted.")
        OutlinedTextField(local, { local = it }, label = { Text("Folder on the phone") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(remote, { remote = it }, label = { Text("Folder on the server") }, placeholder = { Text("ncsync-test/phone") },
            singleLine = true, modifier = Modifier.fillMaxWidth())
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(onClick = { model.save(local, remote) { error = it } }) { Text("Save pair") }
        return
    }

    Text("${p.localPath}\n⇄ ${p.remotePath} on the server")
    Text("Syncs when files in the folder change, and every 15 minutes for changes on the server.", style = MaterialTheme.typography.bodySmall)
    LiveSwitch()
    ChargingSwitch()
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(onClick = { model.syncNow() }, enabled = !syncing) { Text(if (syncing) "Syncing…" else "Sync now") }
        OutlinedButton(onClick = { model.forget() }, enabled = !syncing) { Text("Forget pair") }
    }
    runs.firstOrNull()?.pausedDeletes?.let { n ->
        Text("The last run stopped before deleting $n files. Check the server's trash and the phone folder, then:", color = MaterialTheme.colorScheme.error)
        OutlinedButton(onClick = { model.syncNow(allowMassDelete = true) }, enabled = !syncing) { Text("Run it anyway, deleting $n files") }
    }

    Text("Sync log", style = MaterialTheme.typography.titleSmall)
    if (runs.isEmpty()) Text("No runs yet.")
    runs.forEach { r -> RunCard(r) }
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
            Text(r.detail, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp))
        }
    }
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
