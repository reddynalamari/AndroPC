package com.andropc

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.andropc.data.SecurityUtils
import com.andropc.service.TransferService
import com.andropc.ui.AndroPCTheme
import com.andropc.ui.DevicesScreen
import com.andropc.ui.InboxScreen
import com.andropc.ui.QrScannerScreen
import com.andropc.ui.SendScreen
import com.andropc.ui.SettingsScreen
import com.andropc.ui.SetupGuide
import com.andropc.ui.StatusGreen
import com.andropc.ui.StatusGrey
import com.andropc.ui.StatusOrange
import com.andropc.ui.UpdatePrompt
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        TransferService.ensureStarted(this)

        setContent {
            AndroPCTheme {
                Surface(
                    Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                    contentColor = MaterialTheme.colorScheme.onBackground,
                ) {
                    MainShell()
                }
            }
        }
    }
}

@Composable
private fun MainShell() {
    val ctx = LocalContext.current
    val app = ctx.andropcApp
    val settings = ctx.appSettings
    val store = app.trustedStore
    val engine = app.transferEngine
    val disc = app.discovery
    val scope = rememberCoroutineScope()

    var tab by remember { mutableIntStateOf(0) }
    var showSettings by remember { mutableStateOf(false) }
    var openDeveloperOnSettings by remember { mutableStateOf(false) }
    var showScanner by remember { mutableStateOf(false) }
    var showGuide by remember { mutableStateOf(!settings.guideSeen) }
    var qrPairingBusy by remember { mutableStateOf(false) }
    var connectionError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(settings.keepAwake) {
        val activity = ctx as? ComponentActivity ?: return@LaunchedEffect
        if (settings.keepAwake) activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    val notifPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(showGuide) {
        if (!showGuide && Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    UpdatePrompt()

    if (showGuide) {
        SetupGuide(
            onDone = { settings.guideSeen = true; showGuide = false },
            onScanNow = { settings.guideSeen = true; showGuide = false; showScanner = true },
        )
        return
    }

    if (showScanner) {
        BackHandler { showScanner = false }
        QrScannerScreen(
            onPayloadScanned = { payload ->
                showScanner = false
                qrPairingBusy = true
                scope.launch {
                    try {
                        val dev = engine.pairFromQr(payload)
                        Toast.makeText(ctx, "Paired & verified with ${dev.deviceName}", Toast.LENGTH_SHORT).show()
                        tab = 0
                    } catch (e: Exception) {
                        connectionError = e.message ?: "QR pairing failed"
                    } finally {
                        qrPairingBusy = false
                    }
                }
            },
            onDismiss = { showScanner = false },
        )
        return
    }

    if (showSettings) {
        BackHandler { showSettings = false; openDeveloperOnSettings = false }
        SettingsScreen(
            initialDeveloperOpen = openDeveloperOnSettings,
            onReplayGuide = { showSettings = false; openDeveloperOnSettings = false; showGuide = true },
            onClose = { showSettings = false; openDeveloperOnSettings = false },
        )
        return
    }

    val selected = store.getDevice(settings.selectedDeviceId) ?: store.devices.firstOrNull()
    val live = selected?.let { dev -> disc.peers.firstOrNull { it.deviceId == dev.deviceId } }
    val statusColor = when {
        selected == null -> StatusGrey
        live != null -> StatusGreen
        else -> StatusOrange
    }

    val items = listOf(
        Triple("Send", Icons.AutoMirrored.Rounded.Send, 0),
        Triple("Inbox", Icons.Rounded.Inbox, 1),
        Triple("Devices", Icons.Rounded.Devices, 2),
    )
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    val contentBody: @Composable (Modifier) -> Unit = { mod ->
        Column(mod.fillMaxSize()) {
            // Top Header
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("AndroPC", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .clickable { tab = 2 }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(statusColor))
                        Text(
                            selected?.deviceName ?: "Not paired",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = {
                        disc.scanNow()
                        selected?.let { dev ->
                            scope.launch {
                                val target = if (live != null) dev.copy(lastIp = live.ip, lastPort = live.port) else dev
                                val ok = engine.pingDevice(target)
                                if (!ok && live != null) disc.removePeer(dev.deviceId)
                                Toast.makeText(
                                    ctx,
                                    if (ok) "${dev.deviceName} connected" else "${dev.deviceName} offline",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                    }) {
                        Icon(Icons.Rounded.Refresh, "Refresh")
                    }
                    IconButton(onClick = { showScanner = true }) {
                        Icon(Icons.Rounded.QrCodeScanner, "Scan PC QR")
                    }
                    IconButton(onClick = { showSettings = true }) {
                        Icon(Icons.Rounded.Settings, "Settings")
                    }
                }
            }

            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (tab) {
                    0 -> SendScreen(onOpenScanner = { showScanner = true }, onOpenDevices = { tab = 2 })
                    1 -> InboxScreen()
                    else -> DevicesScreen(onOpenScanner = { showScanner = true })
                }
            }
        }
    }

    if (landscape) {
        Row(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.displayCutout)) {
            NavigationRail(Modifier.fillMaxHeight()) {
                items.forEach { (label, icon, idx) ->
                    NavigationRailItem(
                        selected = tab == idx,
                        onClick = { tab = idx },
                        icon = { Icon(icon, label) },
                        label = { Text(label) },
                    )
                }
            }
            contentBody(Modifier.weight(1f))
        }
    } else {
        Scaffold(
            bottomBar = {
                NavigationBar {
                    items.forEach { (label, icon, idx) ->
                        NavigationBarItem(
                            selected = tab == idx,
                            onClick = { tab = idx },
                            icon = { Icon(icon, label) },
                            label = { Text(label) },
                        )
                    }
                }
            },
        ) { pad ->
            contentBody(Modifier.padding(pad))
        }
    }

    if (qrPairingBusy) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Connecting to PC…") },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    CircularProgressIndicator(Modifier.size(26.dp))
                    Text("Verifying TLS certificate fingerprint and deriving keys…", fontSize = 13.sp)
                }
            },
            confirmButton = {},
        )
    }

    connectionError?.let { err ->
        AlertDialog(
            onDismissRequest = { connectionError = null },
            title = { Text("Connection failed") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(err, fontSize = 13.sp)
                    Text(
                        "Quick checks:\n1. Both devices must be on the same Wi-Fi (or phone hotspot).\n2. In AndroPC on your Windows PC, click 'Fix Firewall' to allow ports 49502-49510.\n3. Check Settings → Developer options for exact connection logs.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    connectionError = null
                    openDeveloperOnSettings = true
                    showSettings = true
                }) { Text("Developer log") }
            },
            dismissButton = {
                TextButton(onClick = { connectionError = null }) { Text("Close") }
            },
        )
    }

    // In-app popup for incoming file offers (works on any tab)
    engine.pendingOffers.firstOrNull()?.let { offer ->
        AlertDialog(
            onDismissRequest = { engine.respondToOffer(offer.transferId, accept = false) },
            title = { Text("Incoming from ${offer.peer.deviceName}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "${offer.fileCount} file(s) · ${SecurityUtils.formatBytes(offer.totalBytes)}",
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        offer.firstFileName,
                        fontSize = 13.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
                    )
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { engine.respondToOffer(offer.transferId, accept = true, alwaysAutoAccept = true) }) {
                        Text("Always Accept")
                    }
                    Button(
                        onClick = { engine.respondToOffer(offer.transferId, accept = true) },
                        colors = ButtonDefaults.buttonColors(containerColor = StatusGreen, contentColor = Color.Black),
                    ) { Text("Accept", fontWeight = FontWeight.Bold) }
                }
            },
            dismissButton = {
                TextButton(onClick = { engine.respondToOffer(offer.transferId, accept = false) }) {
                    Text("Decline")
                }
            },
        )
    }

    // In-app popup for per-request remote phone search approval
    engine.pendingSearchRequests.firstOrNull()?.let { req ->
        AlertDialog(
            onDismissRequest = { engine.respondToSearch(req.requestId, allow = false) },
            title = { Text("${req.peer.deviceName} wants to search") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Search query: \"${req.query}\"",
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "Scope: ${req.scopeLabel}",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f),
                    )
                    Text(
                        "Only filenames in this scope are returned. No file is transferred unless you also approve a download.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = { engine.respondToSearch(req.requestId, allow = true) },
                    colors = ButtonDefaults.buttonColors(containerColor = StatusGreen, contentColor = Color.Black),
                ) { Text("Allow Once", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { engine.respondToSearch(req.requestId, allow = false) }) {
                    Text("Deny")
                }
            },
        )
    }

    // In-app popup for per-request file download approval
    engine.pendingPullRequests.firstOrNull()?.let { req ->
        AlertDialog(
            onDismissRequest = { engine.respondToPull(req.requestId, allow = false) },
            title = { Text("${req.peer.deviceName} requests file(s)") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "${req.items.size} file(s) · ${SecurityUtils.formatBytes(req.totalBytes)}",
                        fontWeight = FontWeight.SemiBold,
                    )
                    req.items.take(4).forEach { item ->
                        Text(
                            "• ${item.relPath} (${SecurityUtils.formatBytes(item.size)})",
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                        )
                    }
                    if (req.items.size > 4) {
                        Text("… and ${req.items.size - 4} more", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = { engine.respondToPull(req.requestId, allow = true) },
                    colors = ButtonDefaults.buttonColors(containerColor = StatusGreen, contentColor = Color.Black),
                ) { Text("Allow Send", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { engine.respondToPull(req.requestId, allow = false) }) {
                    Text("Deny")
                }
            },
        )
    }

    // In-app popup for received clipboard text
    engine.latestClipboardBanner?.let { (fromName, clipText) ->
        AlertDialog(
            onDismissRequest = { engine.dismissClipboardBanner() },
            title = { Text("Text from $fromName") },
            text = {
                Text(
                    clipText.take(600),
                    fontSize = 13.sp,
                    maxLines = 10,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            confirmButton = {
                Button(onClick = {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("AndroPC", clipText))
                    Toast.makeText(ctx, "Copied to clipboard", Toast.LENGTH_SHORT).show()
                    engine.dismissClipboardBanner()
                }) { Text("Copy") }
            },
            dismissButton = {
                TextButton(onClick = { engine.dismissClipboardBanner() }) { Text("Close") }
            },
        )
    }
}
