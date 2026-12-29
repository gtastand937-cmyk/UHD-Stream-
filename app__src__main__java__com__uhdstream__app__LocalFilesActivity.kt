package com.uhdstream.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.storage.StorageManager
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread

/** Browses internal storage, SD cards and USB drives, and plays files in PlayerActivity. */
class LocalFilesActivity : AppCompatActivity() {
    companion object {
        const val PICK_ROOT = "pickRoot" // set to choose a download folder on this drive
        const val PICKED = "picked"

        /** Internal storage first, then connected SD cards and USB drives. */
        fun drives(context: Context): List<File> {
            val found = LinkedHashSet<String>()
            found.add(Environment.getExternalStorageDirectory().path)
            if (Build.VERSION.SDK_INT >= 30) {
                context.getSystemService(StorageManager::class.java).storageVolumes
                    .filter { it.state == Environment.MEDIA_MOUNTED }
                    .forEach { v -> v.directory?.let { found.add(it.path) } }
            }
            context.getExternalFilesDirs(null).filterNotNull()
                .filter { Environment.getExternalStorageState(it) == Environment.MEDIA_MOUNTED }
                .forEach { found.add(it.path.substringBefore("/Android/")) }
            return found.map { File(it) }
        }
    }

    private val pickRoot: File? by lazy { intent.getStringExtra(PICK_ROOT)?.let { File(it) } }
    private lateinit var saveHere: Button
    private lateinit var newFolder: Button
    private lateinit var header: TextView
    private lateinit var grant: Button
    private lateinit var list: ListView
    private var dir: File? = null // null = list of storage devices
    private var entries: List<File> = emptyList()
    private val media = setOf(
        "mkv", "mp4", "m4v", "avi", "mov", "ts", "m2ts", "mts", "webm", "flv", "wmv", "mpg", "mpeg", "vob",
        "iso", "3gp", "ogv", "rmvb", "hevc", "mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "mka", "dts", "ac3"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // TV stays in landscape, like the main screen and player; phones keep rotating freely
        if (isTv()) requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        val pad = (16 * resources.displayMetrics.density).toInt()
        header = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(pad, pad, pad, pad)
        }
        grant = Button(this).apply {
            text = "Allow access to files"
            setOnClickListener { askPermission() }
            isFocusable = true
            // clear focus highlight for TV remotes
            fun paint(on: Boolean) {
                setBackgroundColor(if (on) Color.WHITE else Color.DKGRAY)
                setTextColor(if (on) Color.BLACK else Color.WHITE)
            }
            paint(false)
            setOnFocusChangeListener { _, has -> paint(has) }
        }
        list = ListView(this).apply {
            selector = ColorDrawable(0x66ffffff) // visible TV remote focus
            setDrawSelectorOnTop(true)
            isFocusable = true
        }
        saveHere = Button(this).apply {
            text = "Save here"
            setOnClickListener { pick() }
        }
        newFolder = Button(this).apply {
            text = "New folder"
            setOnClickListener { askFolderName() }
        }
        dir = pickRoot
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0f0f0f"))
            fitsSystemWindows = true
            addView(header)
            addView(grant)
            addView(saveHere)
            addView(newFolder)
            addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        setContentView(root)
        list.setOnItemClickListener { _, _, i, _ -> open(entries[i]) }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val d = dir
                if (d == null || d == pickRoot) {
                    finish()
                } else {
                    dir = if (roots().any { it.path == d.path }) null else d.parentFile
                    refresh()
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        refresh()
    }

    private fun allowed(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun askPermission() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                } catch (_: Exception) {
                    try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) } catch (_: Exception) {}
                    Toast.makeText(this, "Turn on file access for this app in device settings", Toast.LENGTH_LONG).show()
                }
            }
        } else {
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 7)
        }
    }

    private fun roots(): List<File> = drives(this)

    private fun writable(folder: File): Boolean = try {
        File.createTempFile(".probe", null, folder).delete()
    } catch (_: Exception) {
        false
    }

    private fun pick() {
        var target = dir ?: return
        if (!writable(target)) {
            // Android 10 and older only lets apps write to their own folder on a removable drive
            val own = getExternalFilesDirs(null).filterNotNull().firstOrNull { it.path.startsWith(pickRoot!!.path + "/") }
            if (Build.VERSION.SDK_INT >= 30 || own == null) {
                Toast.makeText(this, "Can't save in this folder. Choose another.", Toast.LENGTH_LONG).show()
                return
            }
            target = own
            Toast.makeText(this, "Saving in the app's folder on this drive (removed if you uninstall)", Toast.LENGTH_LONG).show()
        }
        setResult(RESULT_OK, Intent().putExtra(PICKED, target.path))
        finish()
    }

    private fun askFolderName() {
        val parent = dir ?: return
        val input = EditText(this)
        AlertDialog.Builder(this).setTitle("New folder").setView(input)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text.toString().trim().replace(Regex("[\\\\/:*?\"<>|]"), "_")
                val folder = File(parent, name)
                if (name.isNotEmpty() && name != "." && name != ".." && (folder.isDirectory || folder.mkdir())) {
                    dir = folder
                    refresh()
                } else {
                    Toast.makeText(this, "Couldn't create the folder", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun refresh() {
        val ok = allowed()
        grant.visibility = if (ok) View.GONE else View.VISIBLE
        // Older Android can still pick a drive without permission (app folder)
        val canPick = pickRoot != null && (ok || Build.VERSION.SDK_INT < 30)
        saveHere.visibility = if (canPick) View.VISIBLE else View.GONE
        newFolder.visibility = if (pickRoot != null && ok) View.VISIBLE else View.GONE
        val d = dir
        header.text = if (!ok) "File access is needed to show your videos" else d?.path ?: "Storage"
        if (!ok) {
            show(emptyList())
            return
        }
        if (d == null) {
            show(roots())
            return
        }
        thread {
            val found = d.listFiles()?.sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() })).orEmpty()
            runOnUiThread { if (dir == d && !isDestroyed) show(found) }
        }
    }

    private fun show(files: List<File>) {
        entries = files
        val rootPaths = roots().map { it.path }
        val labels = files.map {
            when {
                dir == null -> if (it.path == rootPaths.firstOrNull()) "📱  Internal storage" else "💾  ${it.name}"
                it.isDirectory -> "📁  ${it.name}"
                else -> "${if (it.extension.lowercase() in media) "🎬" else "📄"}  ${it.name}\n${size(it.length())}"
            }
        }
        list.adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, labels) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                super.getView(position, convertView, parent).also { (it as TextView).setTextColor(Color.WHITE) }
        }
        focusFirst()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && grant.visibility == View.VISIBLE) focusFirst()
    }

    /** Give the remote something selected: leaves touch mode, which TV boxes need. */
    private fun focusFirst() {
        val target: View = when {
            grant.visibility == View.VISIBLE -> grant
            entries.isNotEmpty() -> list
            saveHere.visibility == View.VISIBLE -> saveHere
            else -> return
        }
        if (!isTv()) return
        target.isFocusableInTouchMode = true
        target.post {
            target.requestFocusFromTouch()
            if (target === list) list.setSelection(0)
        }
    }

    private fun isTv(): Boolean =
        getSharedPreferences("ui", MODE_PRIVATE).getString("mode", "") == "tv" ||
            packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            !packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)

    /** Some remotes send OK as a key the list ignores, so handle it here. */
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val ok = e.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || e.keyCode == KeyEvent.KEYCODE_ENTER ||
            e.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER || e.keyCode == KeyEvent.KEYCODE_BUTTON_A
        // While access is missing, OK always presses the grant button
        if (ok && grant.visibility == View.VISIBLE) {
            if (e.action == KeyEvent.ACTION_UP) askPermission()
            return true
        }
        if (ok && list.hasFocus()) {
            val i = list.selectedItemPosition
            if (e.action == KeyEvent.ACTION_UP && i in entries.indices) open(entries[i])
            return true
        }
        return super.dispatchKeyEvent(e)
    }

    private fun size(bytes: Long): String =
        if (bytes >= 1L shl 30) "%.2f GB".format(bytes / 1073741824.0) else "%.1f MB".format(bytes / 1048576.0)

    private fun open(f: File) {
        if (f.isDirectory) {
            dir = f
            refresh()
            return
        }
        if (pickRoot != null) return
        if (f.extension.lowercase() !in media) {
            Toast.makeText(this, "This isn't a video or audio file", Toast.LENGTH_SHORT).show()
            return
        }
        val source = JSONObject().put("url", Uri.fromFile(f).toString()).put("file", f.name).put("ext", f.extension)
        val data = JSONObject().put("title", f.name).put("movie", true).put("sources", JSONArray().put(source))
        startActivity(Intent(this, PlayerActivity::class.java).putExtra("data", data.toString()))
    }
}
