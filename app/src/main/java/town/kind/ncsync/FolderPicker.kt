package town.kind.ncsync

import android.content.Context
import android.os.Environment
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import town.kind.ncsync.engine.ServerProbe
import town.kind.ncsync.engine.Transfers
import town.kind.ncsync.engine.WebDav
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** One entry in a folder, as the picker shows it. */
data class PickEntry(val name: String, val isDir: Boolean)

/**
 * One side's folders, for [FolderPicker]. A path is "/"-separated and relative
 * to the side's root; "" is the root. Both calls run off the main thread and
 * throw with a message fit to show.
 */
interface FolderSource {
    val rootLabel: String
    /** Whether the root itself can be picked: the server's can (a pair of all your files); the phone's can't. */
    val rootIsPickable: Boolean
    suspend fun list(path: String): List<PickEntry>
    suspend fun mkdir(path: String, name: String)
}

private fun join(path: String, name: String) = if (path.isEmpty()) name else "$path/$name"

/** The phone's shared storage, read with plain file calls (ncsync has all-files access). */
class PhoneFolders(val root: File = Environment.getExternalStorageDirectory()) : FolderSource {
    override val rootLabel = "Phone"
    override val rootIsPickable = false
    private fun file(path: String) = if (path.isEmpty()) root else File(root, path)

    /** The full path the pair stores. */
    fun absolute(path: String): String = file(path).path

    /** [absolute] back to a picker path, or "" if it isn't under [root]. */
    fun relative(absolute: String): String =
        absolute.trimEnd('/').removePrefix(root.path).trim('/').takeIf { absolute.startsWith(root.path) } ?: ""

    override suspend fun list(path: String) = withContext(Dispatchers.IO) {
        val files = file(path).listFiles() ?: throw IOException("Can't read this folder.")
        files.map { PickEntry(it.name, it.isDirectory) }
    }

    override suspend fun mkdir(path: String, name: String) = withContext(Dispatchers.IO) {
        val f = File(file(path), name)
        if (f.exists()) throw IOException("There's already something called $name here.")
        if (!f.mkdir()) throw IOException("Couldn't make the folder $name.")
    }
}

/** The signed-in user's files on the server, read a level at a time (`PROPFIND`, `Depth: 1`). */
class ServerFolders(private val context: Context) : FolderSource {
    override val rootLabel = "Server"
    override val rootIsPickable = true
    private var dav: WebDav? = null

    private fun dav(): WebDav = dav ?: run {
        val account = CredentialStore(context).load() ?: throw IOException("Not signed in.")
        val http = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
        WebDav(http, account, ServerProbe.detect(http, account).userId, "").also { dav = it }
    }

    override suspend fun list(path: String) = withContext(Dispatchers.IO) {
        dav().list(path).map { PickEntry(it.path.substringAfterLast('/'), it.isDir) }
    }

    override suspend fun mkdir(path: String, name: String) {
        withContext(Dispatchers.IO) {
            val d = dav()
            if (d.stat(join(path, name)) != null) throw IOException("There's already something called $name here.")
            Transfers(d, false).mkdir(join(path, name))
        }
    }
}

/** Why [name] can't be a new folder's name, or null if it can. */
private fun badName(name: String): String? = when {
    name.isBlank() -> "Give the folder a name."
    '/' in name -> "A folder name can't contain /."
    name == "." || name == ".." -> "That name is taken by the system."
    else -> null
}

/**
 * A full-screen folder browser for one side of a pair. Folders can be opened,
 * made and picked; files are shown greyed out, so you can tell where you are.
 * Hidden entries (names starting with ".") are left out. The root can be picked
 * only where [FolderSource.rootIsPickable] says so: on the server, a pair can
 * be all of your files; on the phone, it can't be the whole of shared storage.
 */
@Composable
fun FolderPicker(source: FolderSource, start: String, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    var path by rememberSaveable { mutableStateOf(start) }
    var entries by remember { mutableStateOf<List<PickEntry>?>(null) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    var reload by rememberSaveable { mutableIntStateOf(0) }
    var naming by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(path, reload) {
        entries = null; error = null
        try {
            entries = source.list(path).filter { !it.name.startsWith(".") }
                .sortedWith(compareBy<PickEntry> { !it.isDir }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        } catch (e: Exception) {
            // A start folder that's gone opens the root instead.
            if (path.isNotEmpty() && path == start) path = "" else error = "Couldn't list this folder: ${e.message}"
        }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // Back goes up a folder, and out of the picker from the root.
        BackHandler { if (path.isEmpty()) onDismiss() else path = path.substringBeforeLast('/', "") }
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Choose a folder: ${source.rootLabel.lowercase()}", style = MaterialTheme.typography.titleMedium)
                // Breadcrumbs: each part opens that folder.
                Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                    val parts = path.split('/').filter { it.isNotEmpty() }
                    TextButton(onClick = { path = "" }) { Text(source.rootLabel) }
                    parts.forEachIndexed { i, part ->
                        Text("/")
                        TextButton(onClick = { path = parts.take(i + 1).joinToString("/") }) { Text(part) }
                    }
                }
                HorizontalDivider()
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    val list = entries
                    when {
                        error != null -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(error!!, color = MaterialTheme.colorScheme.error)
                            OutlinedButton(onClick = { reload++ }) { Text("Try again") }
                        }
                        list == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                        list.isEmpty() -> Text("This folder is empty.", style = MaterialTheme.typography.bodySmall)
                        else -> LazyColumn {
                            items(list, key = { it.name }) { e ->
                                if (e.isDir) {
                                    Text("📁  ${e.name}", maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.fillMaxWidth().clickable { path = join(path, e.name) }.padding(vertical = 12.dp))
                                } else {
                                    Text("      ${e.name}", maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
                                }
                            }
                        }
                    }
                }
                HorizontalDivider()
                if (path.isEmpty()) Text(
                    if (source.rootIsPickable) "Use the whole ${source.rootLabel.lowercase()} to sync all your files, or open a folder to sync part of it."
                    else "Open or make a folder to sync; the whole ${source.rootLabel.lowercase()} can't be a pair.",
                    style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                    OutlinedButton(onClick = { naming = true }, enabled = error == null) { Text("New folder") }
                    Button(onClick = { onPick(path) }, enabled = path.isNotEmpty() || source.rootIsPickable) { Text("Use this folder") }
                }
            }
        }
    }

    if (naming) {
        var name by rememberSaveable { mutableStateOf("") }
        var nameError by rememberSaveable { mutableStateOf<String?>(null) }
        var busy by rememberSaveable { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { if (!busy) naming = false },
            title = { Text("New folder") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(name, { name = it; nameError = null }, label = { Text("Name") }, singleLine = true)
                    nameError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                Button(enabled = !busy, onClick = {
                    val n = name.trim()
                    badName(n)?.let { nameError = it; return@Button }
                    busy = true
                    scope.launch {
                        try { source.mkdir(path, n); naming = false; path = join(path, n) }
                        catch (e: Exception) { nameError = e.message ?: "Couldn't make the folder." }
                        finally { busy = false }
                    }
                }) { Text("Make it") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { naming = false }) { Text("Cancel") } },
        )
    }
}
