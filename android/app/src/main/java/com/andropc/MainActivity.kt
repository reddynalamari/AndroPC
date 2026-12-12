package com.andropc

import android.content.res.Configuration
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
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
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
}
