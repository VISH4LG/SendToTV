package com.sendtv.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLDecoder

data class Received(val name: String, val size: Long, val uri: String?, val path: String?, val time: Long)

object RState {
    val running = MutableStateFlow(false)
    val received = MutableStateFlow<List<Received>>(emptyList())
    val active = MutableStateFlow<Map<String, Pair<Long, Long>>>(emptyMap())
    val texts = MutableStateFlow<List<String>>(emptyList())
    val pin = MutableStateFlow("")
    val status = MutableStateFlow("")
}

fun ensurePin(ctx: Context) {
    val p = ctx.getSharedPreferences("p", 0)
    var s = p.getString("pin", null)
    if (s == null) {
        s = (1000..9999).random().toString()
        p.edit().putString("pin", s).apply()
    }
    RState.pin.value = s
}

fun startReceiver(ctx: Context) {
    ensurePin(ctx)
    ContextCompat.startForegroundService(ctx, Intent(ctx, ReceiverService::class.java))
}

fun stopReceiver(ctx: Context) {
    ctx.stopService(Intent(ctx, ReceiverService::class.java))
}

class ReceiverService : Service() {
    private var server: Server? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private val prefs by lazy { getSharedPreferences("p", 0) }

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val ch = "recv"
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(ch, "Receiver", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val n: Notification = NotificationCompat.Builder(this, ch)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Send to TV")
            .setContentText("Ready to receive on port $PORT")
            .setOngoing(true)
            .setContentIntent(
                PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            )
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(1, n)
        }
        if (server == null) {
            ensurePin(this)
            cleanOldParts()
            try {
                server = Server().also { it.start(120_000, false) }
                wake = (getSystemService(POWER_SERVICE) as PowerManager)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sendtv:recv").apply { acquire() }
                wifi = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
                    .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "sendtv:wifi").apply { acquire() }
                RState.running.value = true
                RState.status.value = "Receiving on port $PORT"
            } catch (e: Exception) {
                RState.status.value = "Cannot start receiver: ${e.message}"
                stopSelf()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        try { server?.stop() } catch (_: Exception) {}
        server = null
        wake?.takeIf { it.isHeld }?.release()
        wifi?.takeIf { it.isHeld }?.release()
        RState.running.value = false
        RState.status.value = "Receiver stopped"
        super.onDestroy()
    }

    private fun cleanOldParts() {
        getExternalFilesDir("incoming")?.listFiles()
            ?.filter { System.currentTimeMillis() - it.lastModified() > 3 * 86_400_000L }
            ?.forEach { it.delete() }
    }

    private fun part(name: String, size: Long): File =
        File(getExternalFilesDir("incoming") ?: filesDir, "$name.$size.part")

    private fun setActive(name: String, done: Long, total: Long) {
        RState.active.update { it + (name to (done to total)) }
    }

    private fun saveFinal(f: File, name: String, size: Long): Received {
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/SendToTV")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)!!
            contentResolver.openOutputStream(uri)!!.use { o ->
                f.inputStream().use { it.copyTo(o, 256 * 1024) }
            }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            contentResolver.update(uri, done, null, null)
            f.delete()
            return Received(name, size, uri.toString(), null, System.currentTimeMillis())
        }
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "SendToTV")
            .apply { mkdirs() }
        val base = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        var dest = File(dir, name)
        var i = 1
        while (dest.exists()) { dest = File(dir, "$base ($i)$ext"); i++ }
        f.copyTo(dest)
        f.delete()
        MediaScannerConnection.scanFile(this, arrayOf(dest.path), null, null)
        return Received(dest.name, size, null, dest.path, System.currentTimeMillis())
    }

    private inner class Server : NanoHTTPD(PORT) {

        override fun serve(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response =
            try { route(session) } catch (e: Exception) {
                err(NanoHTTPD.Response.Status.INTERNAL_ERROR, e.message ?: "error")
            }

        private fun json(o: JSONObject, close: Boolean = false): NanoHTTPD.Response =
            NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/json", o.toString())
                .apply { if (close) addHeader("Connection", "close") }

        private fun err(st: NanoHTTPD.Response.IStatus, m: String): NanoHTTPD.Response =
            NanoHTTPD.newFixedLengthResponse(st, "text/plain", m).apply { addHeader("Connection", "close") }

        private fun route(s: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
            val h = s.headers
            val pinOn = prefs.getBoolean("pin_on", false)
            if (s.uri == "/info") {
                return json(
                    JSONObject().put("app", "sendtotv")
                        .put("name", deviceName(this@ReceiverService)).put("pin", pinOn)
                )
            }
            if (pinOn && h["x-pin"] != RState.pin.value) return err(NanoHTTPD.Response.Status.UNAUTHORIZED, "pin")
            return when (s.uri) {
                "/offset" -> {
                    val name = sanitize(s.parameters["name"]?.firstOrNull() ?: "")
                    val size = s.parameters["size"]?.firstOrNull()?.toLongOrNull() ?: 0L
                    val f = part(name, size)
                    if (f.exists() && f.length() > size) f.delete()
                    json(JSONObject().put("offset", if (f.exists()) f.length() else 0L))
                }
                "/upload" -> upload(s)
                "/text" -> {
                    val len = h["content-length"]?.toIntOrNull() ?: 0
                    val b = ByteArray(minOf(len, 100_000))
                    var n = 0
                    while (n < b.size) {
                        val r = s.inputStream.read(b, n, b.size - n)
                        if (r < 0) break
                        n += r
                    }
                    val t = String(b, 0, n, Charsets.UTF_8)
                    RState.texts.update { listOf(t) + it }
                    json(JSONObject().put("ok", true), close = true)
                }
                else -> err(NanoHTTPD.Response.Status.NOT_FOUND, "not found")
            }
        }

        private fun upload(s: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
            val h = s.headers
            val rawName = h["x-name"] ?: return err(NanoHTTPD.Response.Status.BAD_REQUEST, "name")
            val name = sanitize(URLDecoder.decode(rawName, "UTF-8"))
            val total = h["x-size"]?.toLongOrNull() ?: return err(NanoHTTPD.Response.Status.BAD_REQUEST, "size")
            val offset = h["x-offset"]?.toLongOrNull() ?: 0L
            val len = h["content-length"]?.toLongOrNull() ?: 0L
            val f = part(name, total)
            val have = if (f.exists()) f.length() else 0L
            if (offset != have) {
                return json(JSONObject().put("ok", false).put("error", "offset").put("offset", have), close = true)
            }

            var left = len
            var done = offset
            var lastUi = 0L
            val buf = ByteArray(256 * 1024)
            try {
                FileOutputStream(f, true).use { out ->
                    val ins = s.inputStream
                    while (left > 0) {
                        val r = ins.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (r < 0) break
                        out.write(buf, 0, r)
                        left -= r
                        done += r
                        if (done - lastUi > 512 * 1024) { lastUi = done; setActive(name, done, total) }
                    }
                }
            } catch (e: IOException) {
                RState.active.update { it - name }
                return err(NanoHTTPD.Response.Status.INTERNAL_ERROR, "io")
            }
            if (left > 0) {
                RState.active.update { it - name }
                return err(NanoHTTPD.Response.Status.BAD_REQUEST, "short") // partial file is kept for resume
            }
            setActive(name, done, total)

            if (f.length() < total) {
                return json(JSONObject().put("ok", true).put("done", false).put("offset", f.length()))
            }
            if (f.length() > total) {
                f.delete()
                RState.active.update { it - name }
                return json(JSONObject().put("ok", false).put("error", "size"))
            }

            val want = h["x-sha256"]
            if (want != null) {
                RState.status.value = "Verifying $name…"
                if (!sha256(f.inputStream()).equals(want, true)) {
                    f.delete()
                    RState.active.update { it - name }
                    RState.status.value = "Checksum mismatch for $name, retrying"
                    return json(JSONObject().put("ok", false).put("error", "checksum"))
                }
            }
            RState.status.value = "Saving $name…"
            val rec = saveFinal(f, name, total)
            RState.received.update { listOf(rec) + it }
            RState.active.update { it - name }
            RState.status.value = "Received ${rec.name}"
            if (prefs.getBoolean("auto_install", true) &&
                (rec.name.endsWith(".apk", true) || rec.name.endsWith(".apks", true))
            ) {
                val ctx = this@ReceiverService
                Thread { installReceived(ctx, rec) }.start()
            }
            return json(JSONObject().put("ok", true).put("done", true))
        }
    }
}
