package com.sendtv.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

class MainActivity : ComponentActivity() {
    private val vm: AppVm by viewModels()
    private val perms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val need = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT < 29) need += Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (need.isNotEmpty()) perms.launch(need.toTypedArray())
        ensurePin(this)
        if (savedInstanceState == null) handleShare(intent)
        if (isTv(this) && !RState.running.value) startReceiver(this) // TV is ready to receive as soon as you open the app
        setContent {
            val dark = isSystemInDarkTheme() || isTv(this)
            MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) { App(vm) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    @Suppress("DEPRECATION")
    private fun handleShare(i: Intent?) {
        i ?: return
        when (i.action) {
            Intent.ACTION_SEND -> {
                val u: Uri? = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else i.getParcelableExtra(Intent.EXTRA_STREAM)
                if (u != null) vm.pendingUris.add(u)
                else i.getStringExtra(Intent.EXTRA_TEXT)?.let { vm.pendingText = it }
                vm.mode = 0
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val l: List<Uri>? = if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else i.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                l?.let { vm.pendingUris.addAll(it) }
                vm.mode = 0
            }
        }
    }
}

@Composable
fun App(vm: AppVm) {
    val view = LocalView.current
    val busy = vm.jobs.any { it.state == "Sending" || it.state == "Preparing" || it.state == "Verifying checksum" }
    SideEffect { view.keepScreenOn = busy }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.padding(16.dp)) {
            Text("Send to TV", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(8.dp))
            TabRow(selectedTabIndex = vm.mode) {
                Tab(selected = vm.mode == 0, onClick = { vm.mode = 0 }, text = { Text("Send") })
                Tab(selected = vm.mode == 1, onClick = { vm.mode = 1 }, text = { Text("Receive") })
            }
            Spacer(Modifier.height(8.dp))
            if (vm.mode == 0) SendScreen(vm) else ReceiveScreen()
        }
    }
}

@Composable
fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, Modifier.weight(1f))
        Switch(checked, onChange)
    }
}

@Composable
fun ReceiveScreen() {
    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("p", 0) }
    val running by RState.running.collectAsState()
    val received by RState.received.collectAsState()
    val active by RState.active.collectAsState()
    val texts by RState.texts.collectAsState()
    val status by RState.status.collectAsState()
    val pin by RState.pin.collectAsState()
    var pinOn by remember { mutableStateOf(prefs.getBoolean("pin_on", false)) }
    var auto by remember { mutableStateOf(prefs.getBoolean("auto_install", true)) }
    val ips = remember(running) { localIps() }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Text("This device: ${deviceName(ctx)}")
            Text(
                if (running) "Listening on: " + ips.joinToString { "$it:$PORT" } else "Receiver is stopped",
                style = MaterialTheme.typography.titleMedium
            )
        }
        item {
            Button(onClick = { if (running) stopReceiver(ctx) else startReceiver(ctx) }) {
                Text(if (running) "Stop receiving" else "Start receiving")
            }
        }
        item {
            SwitchRow(if (pinOn) "Require PIN: $pin" else "Require PIN", pinOn) {
                pinOn = it; prefs.edit().putBoolean("pin_on", it).apply()
            }
        }
        item {
            SwitchRow("Open installer automatically for received apps", auto) {
                auto = it; prefs.edit().putBoolean("auto_install", it).apply()
            }
        }
        if (status.isNotEmpty()) item { Text(status, style = MaterialTheme.typography.bodyMedium) }
        items(active.toList()) { (name, p) ->
            Column {
                Text("$name  ${fmtSize(p.first)} / ${fmtSize(p.second)}")
                LinearProgressIndicator(
                    progress = { if (p.second > 0) p.first.toFloat() / p.second else 0f },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
        items(texts) { t ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(t, maxLines = 6)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("text", t))
                        }) { Text("Copy") }
                        if (t.trim().startsWith("http")) OutlinedButton(onClick = {
                            try {
                                ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(t.trim())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            } catch (_: Exception) {}
                        }) { Text("Open link") }
                    }
                }
            }
        }
        items(received) { r ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(r.name)
                    Text(fmtSize(r.size), style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (r.name.endsWith(".apk", true) || r.name.endsWith(".apks", true)) {
                            Button(onClick = { Thread { installReceived(ctx, r) }.start() }) { Text("Install") }
                        }
                        if (r.uri != null) OutlinedButton(onClick = {
                            try {
                                val mime = android.webkit.MimeTypeMap.getSingleton()
                                    .getMimeTypeFromExtension(r.name.substringAfterLast('.', "").lowercase()) ?: "*/*"
                                ctx.startActivity(
                                    Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(r.uri), mime)
                                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            } catch (_: Exception) {}
                        }) { Text("Open") }
                    }
                }
            }
        }
    }
}

@Composable
fun SendScreen(vm: AppVm) {
    val ctx = LocalContext.current
    var showApps by remember { mutableStateOf(false) }
    var showText by remember { mutableStateOf(false) }
    var ip by remember { mutableStateOf("") }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) vm.sendUris(uris)
    }
    LaunchedEffect(Unit) { if (vm.devices.isEmpty()) vm.scan() }

    if (showApps) AppPicker(vm) { showApps = false }
    if (showText) TextDialog(vm) { showText = false }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (vm.pendingUris.isNotEmpty() || vm.pendingText != null) item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("Shared to this app: ${vm.pendingUris.size} file(s)" + if (vm.pendingText != null) " + text" else "")
                    Text("Pick a device below, then send.", style = MaterialTheme.typography.bodySmall)
                    Button(onClick = { vm.sendPending() }) { Text("Send shared items") }
                }
            }
        }
        item { Text("Devices", style = MaterialTheme.typography.titleMedium) }
        items(vm.devices, key = { it.host }) { d ->
            val sel = vm.selected?.host == d.host
            val label = "${d.name}  (${d.host})" + if (d.pin) "  🔒" else ""
            if (sel) Button(onClick = { vm.selected = d }, modifier = Modifier.fillMaxWidth()) { Text("✔ $label") }
            else OutlinedButton(onClick = { vm.selected = d }, modifier = Modifier.fillMaxWidth()) { Text(label) }
        }
        item {
            OutlinedButton(onClick = { vm.scan() }, enabled = !vm.scanning) {
                Text(if (vm.scanning) "Scanning…" else "Scan network")
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = ip, onValueChange = { ip = it }, modifier = Modifier.weight(1f),
                    label = { Text("Add by IP (192.168.x.x)") }, singleLine = true
                )
                Button(onClick = { vm.addManual(ip) }, enabled = ip.isNotBlank()) { Text("Add") }
            }
        }
        item {
            OutlinedTextField(
                value = vm.pin, onValueChange = { vm.pin = it.filter(Char::isDigit).take(8) },
                label = { Text("PIN (only if the receiver asks)") }, singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }
        item { SwitchRow("Verify checksum (safest, slower start)", vm.verify) { vm.verify = it } }
        item { Button(onClick = { pick.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) { Text("Send files") } }
        item { Button(onClick = { showApps = true }, modifier = Modifier.fillMaxWidth()) { Text("Send apps (APK)") } }
        item { Button(onClick = { showText = true }, modifier = Modifier.fillMaxWidth()) { Text("Send text / link") } }
        if (vm.msg.isNotEmpty()) item { Text(vm.msg, color = MaterialTheme.colorScheme.error) }
        if (vm.jobs.isNotEmpty()) item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Transfers", style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = {
                    vm.jobs.removeAll { it.state == "Done" || it.state.startsWith("Failed") }
                }) { Text("Clear finished") }
            }
        }
        items(vm.jobs) { x ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(x.name)
                    Text(x.state, style = MaterialTheme.typography.bodySmall)
                    if (x.total > 0) {
                        LinearProgressIndicator(
                            progress = { (x.done.toFloat() / x.total).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text("${fmtSize(x.done)} / ${fmtSize(x.total)}", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
fun AppPicker(vm: AppVm, onClose: () -> Unit) {
    var q by remember { mutableStateOf("") }
    val sel = remember { mutableStateListOf<String>() }
    LaunchedEffect(Unit) { if (vm.apps.isEmpty()) vm.loadApps() }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.padding(16.dp)) {
                OutlinedTextField(
                    value = q, onValueChange = { q = it }, label = { Text("Search apps") },
                    singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                LazyColumn(Modifier.weight(1f)) {
                    items(vm.apps.filter { it.label.contains(q, true) }, key = { it.pkg }) { a ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { if (a.pkg in sel) sel.remove(a.pkg) else sel.add(a.pkg) }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Checkbox(checked = a.pkg in sel, onCheckedChange = null)
                            a.icon?.let { Image(it, null, Modifier.size(36.dp)) }
                            Text(a.label)
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onClose) { Text("Cancel") }
                    Button(onClick = { vm.sendApps(sel.toList()); onClose() }, enabled = sel.isNotEmpty()) {
                        Text("Send ${sel.size}")
                    }
                }
            }
        }
    }
}

@Composable
fun TextDialog(vm: AppVm, onClose: () -> Unit) {
    val ctx = LocalContext.current
    var t by remember { mutableStateOf(vm.pendingText ?: "") }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Send text / link") },
        text = {
            Column {
                OutlinedTextField(value = t, onValueChange = { t = it }, modifier = Modifier.fillMaxWidth())
                TextButton(onClick = {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString()?.let { t = it }
                }) { Text("Paste clipboard") }
            }
        },
        confirmButton = { Button(onClick = { vm.sendText(t); onClose() }, enabled = t.isNotBlank()) { Text("Send") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } }
    )
}
