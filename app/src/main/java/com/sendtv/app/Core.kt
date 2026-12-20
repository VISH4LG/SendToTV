package com.sendtv.app

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest

const val PORT = 53318

fun isTv(ctx: Context): Boolean =
    (ctx.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager).currentModeType ==
        Configuration.UI_MODE_TYPE_TELEVISION

fun deviceName(ctx: Context): String =
    ctx.getSharedPreferences("p", 0).getString("name", null)
        ?: "${Build.MANUFACTURER} ${Build.MODEL}".trim()

/** Local IPv4 addresses on Wi-Fi / hotspot / ethernet (skips mobile data). */
fun localIps(): List<String> = try {
    NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
        .filter { n -> listOf("rmnet", "ccmni", "tun", "ppp", "dummy").none { n.name.startsWith(it) } }
        .flatMap { it.inetAddresses.toList() }
        .filterIsInstance<Inet4Address>()
        .filter { it.isSiteLocalAddress }
        .mapNotNull { it.hostAddress }
} catch (e: Exception) {
    emptyList()
}

/** Makes any incoming file name safe to store. */
fun sanitize(n: String): String {
    var s = n.substringAfterLast('/').substringAfterLast('\\')
    s = s.replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_").trim().trim('.')
    if (s.length > 120) {
        val ext = s.substringAfterLast('.', "")
        s = s.take(110) + if (ext.length in 1..8) ".$ext" else ""
    }
    return s.ifEmpty { "file" }
}

fun fmtSize(b: Long): String {
    if (b < 1024) return "$b B"
    val u = arrayOf("KB", "MB", "GB", "TB")
    var v = b / 1024.0
    var i = 0
    while (v >= 1024 && i < u.size - 1) { v /= 1024; i++ }
    return "%.1f %s".format(v, u[i])
}

fun sha256(ins: InputStream): String {
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(256 * 1024)
    ins.use {
        while (true) {
            val r = it.read(buf)
            if (r < 0) break
            md.update(buf, 0, r)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}
