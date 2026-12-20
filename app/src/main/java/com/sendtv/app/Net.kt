package com.sendtv.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class Device(val name: String, val host: String, val port: Int, val pin: Boolean)

class Item(
    val name: String,
    val size: Long,
    val cleanup: () -> Unit = {},
    val open: () -> InputStream
)

object Net {
    private val scanClient = OkHttpClient.Builder()
        .connectTimeout(1200, TimeUnit.MILLISECONDS)
        .readTimeout(1500, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private val xferClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)   // receiver may hash + copy a huge file before replying
        .writeTimeout(2, TimeUnit.MINUTES)
        .retryOnConnectionFailure(false)
        .build()

    fun probe(host: String): Device? {
        return try {
            val req = Request.Builder().url("http://$host:$PORT/info").build()
            scanClient.newCall(req).execute().use { r ->
                if (!r.isSuccessful) null else {
                    val j = JSONObject(r.body!!.string())
                    if (j.optString("app") == "sendtotv")
                        Device(j.optString("name", host), host, PORT, j.optBoolean("pin"))
                    else null
                }
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Scans every /24 the phone is on (works without multicast/mDNS). */
    suspend fun scan(onFound: (Device) -> Unit) = withContext(Dispatchers.IO) {
        val mine = localIps()
        val sem = Semaphore(80)
        coroutineScope {
            for (prefix in mine.map { it.substringBeforeLast('.') }.distinct()) {
                for (i in 1..254) {
                    val h = "$prefix.$i"
                    if (h in mine) continue
                    launch { sem.withPermit { probe(h)?.let(onFound) } }
                }
            }
        }
    }

    private fun Request.Builder.pin(pin: String): Request.Builder =
        if (pin.isNotEmpty()) header("X-Pin", pin) else this

    private fun offset(base: String, pin: String, item: Item): Long {
        val url = "$base/offset".toHttpUrl().newBuilder()
            .addQueryParameter("name", item.name)
            .addQueryParameter("size", item.size.toString())
            .build()
        xferClient.newCall(Request.Builder().url(url).pin(pin).build()).execute().use { r ->
            if (r.code == 401) throw IllegalStateException("Wrong or missing PIN")
            return JSONObject(r.body!!.string()).getLong("offset")
        }
    }

    /** Resumable upload: asks the receiver how much it already has, sends the rest, retries on network errors. */
    suspend fun send(
        dev: Device, pin: String, item: Item, verify: Boolean,
        onState: (String) -> Unit, onProgress: (Long) -> Unit
    ) {
        val base = "http://${dev.host}:${dev.port}"
        var sha: String? = null
        if (verify) {
            onState("Verifying checksum")
            sha = sha256(item.open())
        }
        onState("Sending")
        var fails = 0
        var lastErr = ""
        while (fails < 8) {
            try {
                val off = offset(base, pin, item)
                onProgress(off)
                val body = object : RequestBody() {
                    override fun contentType(): MediaType? = "application/octet-stream".toMediaType()
                    override fun contentLength(): Long = item.size - off
                    override fun isOneShot(): Boolean = true
                    override fun writeTo(sink: BufferedSink) {
                        item.open().use { ins ->
                            var skipped = 0L
                            while (skipped < off) {
                                val s = ins.skip(off - skipped)
                                if (s <= 0) {
                                    if (ins.read() < 0) throw IOException("source shorter than expected")
                                    skipped++
                                } else skipped += s
                            }
                            val buf = ByteArray(256 * 1024)
                            var sent = off
                            while (true) {
                                val r = ins.read(buf)
                                if (r < 0) break
                                sink.write(buf, 0, r)
                                sent += r
                                onProgress(sent)
                            }
                        }
                    }
                }
                val req = Request.Builder().url("$base/upload").put(body)
                    .header("X-Name", URLEncoder.encode(item.name, "UTF-8"))
                    .header("X-Size", item.size.toString())
                    .header("X-Offset", off.toString())
                    .apply { if (sha != null) header("X-Sha256", sha) }
                    .pin(pin).build()
                val j = xferClient.newCall(req).execute().use { r ->
                    if (r.code == 401) throw IllegalStateException("Wrong or missing PIN")
                    JSONObject(r.body!!.string())
                }
                if (j.optBoolean("done")) { onProgress(item.size); return }
                lastErr = j.optString("error", "incomplete")
                fails++
            } catch (e: IOException) {
                fails++
                lastErr = e.message ?: "network error"
                onState("Retrying ($fails)")
                delay(1000L * fails)
                onState("Sending")
            }
        }
        throw IOException("Failed after retries: $lastErr")
    }

    fun sendText(dev: Device, pin: String, t: String) {
        val req = Request.Builder().url("http://${dev.host}:${dev.port}/text")
            .post(t.toRequestBody("text/plain".toMediaType())).pin(pin).build()
        xferClient.newCall(req).execute().use { r ->
            if (r.code == 401) throw IllegalStateException("Wrong or missing PIN")
            if (!r.isSuccessful) throw IllegalStateException("HTTP ${r.code}")
        }
    }
}