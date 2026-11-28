package town.kind.ncsync.probe

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var logView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        logView = TextView(this).apply { textSize = 11f; setTextIsSelectable(true) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 64, 32, 32)
            addView(Button(context).apply {
                text = "Grant all-files access"
                setOnClickListener {
                    startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")))
                }
            })
            addView(Button(context).apply { text = "Refresh log"; setOnClickListener { refresh() } })
            addView(Button(context).apply {
                text = "Clear log"
                setOnClickListener { ProbeLog.file(context).delete(); refresh() }
            })
            addView(ScrollView(context).apply { addView(logView) })
        }
        setContentView(root)
        armTrigger(this, "app opened")
        handleWrite(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleWrite(intent)
    }

    /** Test hook: `am start -n …/.MainActivity --es path /sdcard/… --es mode append|overwrite|create|atomic` */
    private fun handleWrite(i: Intent?) {
        val path = i?.getStringExtra("path") ?: return
        val mode = i.getStringExtra("mode") ?: "append"
        val f = java.io.File(path)
        val text = "written by app ($mode) ${System.currentTimeMillis()}\n"
        when (mode) {
            "append" -> f.appendText(text)
            "overwrite", "create" -> { f.parentFile?.mkdirs(); f.writeText(text) }
            "atomic" -> {
                val tmp = java.io.File(f.parentFile, ".${f.name}.tmp")
                tmp.writeText(text); tmp.renameTo(f)
            }
        }
        ProbeLog.log(this, "app wrote $path ($mode)")
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val access = if (Environment.isExternalStorageManager()) "all-files access: yes" else "all-files access: NO"
        val f = ProbeLog.file(this)
        logView.text = access + "\n\n" + (if (f.exists()) f.readLines().takeLast(200).reversed().joinToString("\n") else "(empty)")
    }
}
