package com.sendtv.app

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class Xfer(n: String) {
    var name by mutableStateOf(n)
    var total by mutableLongStateOf(0L)
    var done by mutableLongStateOf(0L)
    var state by mutableStateOf("Queued")
}

class AppInfo(val label: String, val pkg: String, val icon: ImageBitmap?)

class AppVm(app: Application) : AndroidViewModel(app) {
    private val ctx: Context = app
    private val prefs = app.getSharedPreferences("p", 0)
    private val lock = Mutex()

    var mode by mutableIntStateOf(if (isTv(app)) 1 else 0) // 0 = send, 1 = receive
    val devices = mutableStateListOf<Device>()
    var selected by mutableStateOf<Device?>(null)
    var scanning by mutableStateOf(false)
    var pin by mutableStateOf(prefs.getString("send_pin", "") ?: "")
    var verify by mutableStateOf(true)
    var msg by mutableStateOf("")
    val jobs = mutableStateListOf<Xfer>()
    val pendingUris = mutableStateListOf<Uri>()
    var pendingText by mutableStateOf<String?>(null)
    var apps by mutableStateOf<List<AppInfo>>(emptyList())

    fun scan() {
        if (scanning) return
        scanning = true
        msg = ""
        viewModelScope.launch {
            try {
                Net.scan { d ->
                    viewModelScope.launch(Dispatchers.Main) {
                        if (devices.none { it.host == d.host }) devices.add(d)
                        if (selected == null) selected = d
                    }
                }
            } finally {
                scanning = false
                if (devices.isEmpty()) msg = "No receiver found. Open the app on the TV (Receive tab), or add its IP manually."
            }
        }
    }

    fun addManual(ip: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val d = Net.probe(ip.trim())
            if (d == null) msg = "No receiver at ${ip.trim()}"
            else viewModelScope.launch(Dispatchers.Main) {
                if (devices.none { it.host == d.host }) devices.add(d)
                selected = d
                msg = ""
            }
        }
    }

    private fun need(): Device? {
        val d = selected
        if (d == null) { msg = "Pick a device first"; return null }
        prefs.edit().putString("send_pin", pin).apply()
        return d
    }

    private fun enqueue(dev: Device, x: Xfer, prep: () -> Item) {
        jobs.add(x)
        viewModelScope.launch(Dispatchers.IO) {
            lock.withLock {
                var item: Item? = null
                try {
                    x.state = "Preparing"
                    item = prep()
                    x.name = item.name
                    x.total = item.size
                    Net.send(dev, pin, item, verify, { x.state = it }, { x.done = it })
                    x.state = "Done"
                } catch (e: Exception) {
                    x.state = "Failed: ${e.message}"
                } finally {
                    item?.cleanup?.invoke()
                }
            }
        }
    }

    fun sendUris(uris: List<Uri>) {
        val d = need() ?: return
        uris.forEach { u -> enqueue(d, Xfer("file")) { itemFromUri(u) } }
    }

    fun sendApps(pkgs: List<String>) {
        val d = need() ?: return
        pkgs.forEach { p -> enqueue(d, Xfer(p)) { itemFromApp(p) } }
    }

    fun sendText(t: String) {
        val d = need() ?: return
        val x = Xfer(if (t.trim().startsWith("http")) "Link" else "Text")
        x.total = 1
        jobs.add(x)
        viewModelScope.launch(Dispatchers.IO) {
            x.state = "Sending"
            try { Net.sendText(d, pin, t); x.done = 1; x.state = "Done" }
            catch (e: Exception) { x.state = "Failed: ${e.message}" }
        }
    }

    fun sendPending() {
        if (need() == null) return
        val u = pendingUris.toList()
        pendingUris.clear()
        if (u.isNotEmpty()) sendUris(u)
        pendingText?.let { sendText(it) }
        pendingText = null
    }

    private fun itemFromUri(uri: Uri): Item {
        val cr = ctx.contentResolver
        var name = uri.lastPathSegment ?: "file"
        var size = -1L
        cr.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val si = c.getColumnIndex(OpenableColumns.SIZE)
                if (ni >= 0) c.getString(ni)?.let { name = it }
                if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
            }
        }
        name = sanitize(name)
        if (size < 0) { // unknown size: stage a copy so we can resume reliably
            val tmp = File.createTempFile("send", null, ctx.cacheDir)
            cr.openInputStream(uri)!!.use { i -> tmp.outputStream().use { i.copyTo(it) } }
            return Item(name, tmp.length(), { tmp.delete() }) { tmp.inputStream() }
        }
        return Item(name, size) { cr.openInputStream(uri)!! }
    }

    @Suppress("DEPRECATION")
    private fun itemFromApp(pkg: String): Item {
        val pm = ctx.packageManager
        val ai = pm.getApplicationInfo(pkg, 0)
        val label = ai.loadLabel(pm).toString()
        val ver = pm.getPackageInfo(pkg, 0).versionName ?: ""
        val base = sanitize("$label $ver").replace(' ', '_')
        val splits = ai.splitSourceDirs
        if (splits.isNullOrEmpty()) {
            val f = File(ai.sourceDir)
            return Item("$base.apk", f.length()) { f.inputStream() }
        }
        val tmp = File(ctx.cacheDir, "$pkg.apks")
        ZipOutputStream(tmp.outputStream().buffered()).use { z ->
            z.setLevel(0)
            for (p in listOf(ai.sourceDir) + splits) {
                z.putNextEntry(ZipEntry(File(p).name))
                File(p).inputStream().use { it.copyTo(z) }
                z.closeEntry()
            }
        }
        return Item("$base.apks", tmp.length(), { tmp.delete() }) { tmp.inputStream() }
    }

    @Suppress("DEPRECATION")
    fun loadApps() {
        viewModelScope.launch(Dispatchers.IO) {
            val pm = ctx.packageManager
            apps = pm.getInstalledApplications(0)
                .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
                .map {
                    AppInfo(
                        it.loadLabel(pm).toString(), it.packageName,
                        try { it.loadIcon(pm).toBitmap(72, 72).asImageBitmap() } catch (e: Exception) { null }
                    )
                }
                .sortedBy { it.label.lowercase() }
        }
    }
}
