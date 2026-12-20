package com.sendtv.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import java.io.FileInputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

object Installer {
    /** Installs a single .apk, or a .apks bundle (zip of split apks), through PackageInstaller. */
    fun install(ctx: Context, bundle: Boolean, open: () -> InputStream) {
        try {
            if (!ctx.packageManager.canRequestPackageInstalls()) {
                RState.status.value = "Allow 'Install unknown apps' for Send to TV, then tap Install again"
                try {
                    ctx.startActivity(
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (_: Exception) {}
                return
            }
            RState.status.value = "Preparing install…"
            val pi = ctx.packageManager.packageInstaller
            val id = pi.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
            val s = pi.openSession(id)
            try {
                if (bundle) {
                    ZipInputStream(open()).use { z ->
                        var e = z.nextEntry
                        while (e != null) {
                            if (e.name.endsWith(".apk", true)) {
                                s.openWrite(e.name.replace('/', '_'), 0, -1).use { o ->
                                    z.copyTo(o, 256 * 1024)
                                    s.fsync(o)
                                }
                            }
                            e = z.nextEntry
                        }
                    }
                } else {
                    open().use { i ->
                        s.openWrite("base.apk", 0, -1).use { o ->
                            i.copyTo(o, 256 * 1024)
                            s.fsync(o)
                        }
                    }
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val pending = PendingIntent.getBroadcast(
                    ctx, id,
                    Intent(ctx, InstallResultReceiver::class.java).setAction("com.sendtv.app.INSTALL_RESULT"),
                    flags
                )
                s.commit(pending.intentSender)
            } catch (e: Exception) {
                s.abandon()
                throw e
            } finally {
                s.close()
            }
        } catch (e: Exception) {
            RState.status.value = "Install failed: ${e.message}"
        }
    }
}

fun installReceived(ctx: Context, r: Received) {
    val bundle = r.name.endsWith(".apks", true)
    Installer.install(ctx, bundle) {
        if (r.uri != null) ctx.contentResolver.openInputStream(Uri.parse(r.uri))!!
        else FileInputStream(r.path!!)
    }
}

class InstallResultReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(c: Context, i: Intent) {
        when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val conf = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (conf != null) {
                    conf.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try { c.startActivity(conf) } catch (e: Exception) {
                        RState.status.value = "Could not open installer: ${e.message}"
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> RState.status.value = "Installed ✔"
            else -> RState.status.value =
                "Install failed: ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}"
        }
    }
}
