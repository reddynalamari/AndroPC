package com.andropc.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Notification
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberTrayState
import androidx.compose.ui.window.rememberWindowState
import com.andropc.desktop.crypto.CryptoIdentity
import com.andropc.desktop.data.ConfigStore
import com.andropc.desktop.data.SecurityUtils
import com.andropc.desktop.net.AppInfo
import com.andropc.desktop.net.DiscoveryService
import com.andropc.desktop.net.TransferEngine
import com.andropc.desktop.ui.AndroPCDesktopTheme
import com.andropc.desktop.ui.DesktopState
import com.andropc.desktop.ui.DevicesScreen
import com.andropc.desktop.ui.HistoryScreen
import com.andropc.desktop.ui.SearchPhoneScreen
import com.andropc.desktop.ui.SendReceiveScreen
import com.andropc.desktop.ui.SettingsScreen
import com.andropc.desktop.ui.StatusGreen
import com.andropc.desktop.ui.isThemeDark
import com.andropc.desktop.update.UpdateManager
import com.andropc.desktop.win.WindowsIntegration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Frame
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTarget
import java.awt.dnd.DropTargetAdapter
import java.awt.dnd.DropTargetDragEvent
import java.awt.dnd.DropTargetDropEvent
import java.awt.dnd.DropTargetEvent
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileLock
import java.util.Base64
import javax.swing.SwingUtilities

private fun parseCliFiles(args: Array<String>): List<File> =
    args.filter { !it.startsWith("--") && it.isNotBlank() }
        .map { File(it) }
        .filter { it.exists() }

private fun trySendToExistingInstance(dataDir: File, paths: List<File>): Boolean {
    val portFile = File(dataDir, "instance.port")
    if (!portFile.exists()) return false
    val port = portFile.readText().trim().toIntOrNull() ?: return false
    return runCatching {
        Socket(InetAddress.getLoopbackAddress(), port).use { s ->
            s.soTimeout = 1500
            val payload = if (paths.isEmpty()) {
                "SHOW\n"
            } else {
                val enc = Base64.getEncoder()
                "STAGE|" + paths.joinToString("|") {
                    enc.encodeToString(it.absolutePath.toByteArray(Charsets.UTF_8))
                } + "\n"
            }
            s.getOutputStream().write(payload.toByteArray(Charsets.UTF_8))
            s.getOutputStream().flush()
        }
        true
    }.getOrDefault(false)
}

private var instanceLockRaf: RandomAccessFile? = null
private var instanceLock: FileLock? = null

private fun acquireInstanceOrForward(dataDir: File, paths: List<File>): Boolean {
    if (trySendToExistingInstance(dataDir, paths)) return false
    dataDir.mkdirs()
    val lockFile = File(dataDir, "instance.lock")
    val raf = runCatching { RandomAccessFile(lockFile, "rw") }.getOrNull()
    val lock = runCatching { raf?.channel?.tryLock() }.getOrNull()
    if (lock != null) {
        instanceLockRaf = raf
        instanceLock = lock
        return true
    }
    runCatching { raf?.close() }
    // Another instance is currently booting (e.g., multi-select from Windows Explorer); wait briefly for its port.
    repeat(25) {
        Thread.sleep(100L)
        if (trySendToExistingInstance(dataDir, paths)) return false
    }
    return true
}

fun main(args: Array<String>) {
    val preStore = ConfigStore()
    Thread.setDefaultUncaughtExceptionHandler { thread, ex ->
        runCatching {
            val crash = File(preStore.dataDir, "crash.log")
            crash.appendText("[${java.util.Date()}] Thread ${thread.name}: ${ex.stackTraceToString()}\n")
        }
    }
    val cliFiles = parseCliFiles(args)
    if (!acquireInstanceOrForward(preStore.dataDir, cliFiles)) {
        return
    }
    runApplication(preStore, cliFiles)
}

private fun runApplication(store: ConfigStore, initialCliFiles: List<File>) = application {
    val identity = remember { CryptoIdentity.loadOrCreate(store.identityDir) }
    val updates = remember { UpdateManager() }
    val trayState = rememberTrayState()
    var bringToFront: (() -> Unit)? = remember { null }

    val engine = remember {
        TransferEngine(
            store = store,
            identity = identity,
            onClipboardReceived = { dev, text ->
                SwingUtilities.invokeLater {
                    if (store.config.autoCopyClipboard) {
                        runCatching {
                            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
                        }
                    }
                    runCatching {
                        trayState.sendNotification(
                            Notification("Text from ${dev.deviceName}", text.take(120), Notification.Type.Info)
                        )
                    }
                }
            },
            onIncomingOfferNotify = { offer ->
                SwingUtilities.invokeLater {
                    runCatching {
                        trayState.sendNotification(
                            Notification(
                                "Incoming from ${offer.peer.deviceName}",
                                "${offer.fileCount} file(s) · ${SecurityUtils.formatBytes(offer.totalBytes)} (${offer.firstFileName})",
                                Notification.Type.Info,
                            )
                        )
                    }
                    runCatching { bringToFront?.invoke() }
                }
            },
            onTransferCompletedNotify = { prog ->
                SwingUtilities.invokeLater {
                    runCatching {
                        trayState.sendNotification(
                            Notification(
                                "Received from ${prog.peerName}",
                                prog.currentFile,
                                Notification.Type.Info,
                            )
                        )
                    }
                }
            },
        )
    }

    Tray(
        state = trayState,
        icon = painterResource("icon.png"),
        tooltip = "${AppInfo.APP_NAME} v${AppInfo.APP_VERSION}",
        onAction = { SwingUtilities.invokeLater { bringToFront?.invoke() } },
        menu = {
            Item("Open AndroPC") { SwingUtilities.invokeLater { bringToFront?.invoke() } }
            Separator()
            Item("Exit", onClick = ::exitApplication)
        },
    )
    val discovery = remember {
        DiscoveryService(
            identity = identity,
            store = store,
            getPort = { engine.listenPort },
            isPairingOpen = { engine.isPairingOpen() },
        )
    }

    DisposableEffect(Unit) {
        engine.startServer()
        discovery.start()
        if (store.devices.isEmpty()) {
            engine.openPairing()
            discovery.scanNow()
        }
        onDispose {
            discovery.stop()
            engine.stopServer()
        }
    }

    val winState = rememberWindowState(size = DpSize(1080.dp, 720.dp))
    val state = remember {
        DesktopState(
            store = store,
            engine = engine,
            discovery = discovery,
            updates = updates,
            onOpenThemeApply = {},
            onExitApp = ::exitApplication,
        ).apply {
            if (initialCliFiles.isNotEmpty()) {
                stagedFiles = TransferEngine.expandPaths(initialCliFiles)
            }
        }
    }

    Window(
        onCloseRequest = ::exitApplication,
        state = winState,
        title = "${AppInfo.APP_NAME} v${AppInfo.APP_VERSION}",
        icon = painterResource("icon.png"),
    ) {
        val cfg = store.config
        val snackbarHostState = remember { SnackbarHostState() }
        val appScope = rememberCoroutineScope()

        bringToFront = {
            window.isVisible = true
            window.extendedState = Frame.NORMAL
            window.toFront()
            window.requestFocus()
        }

        // Single-instance loopback listener so re-opening brings this window to the front
        DisposableEffect(window) {
            val portFile = File(store.dataDir, "instance.port")
            val srv = runCatching { ServerSocket(0, 4, InetAddress.getLoopbackAddress()) }.getOrNull()
            if (srv != null) {
                portFile.writeText(srv.localPort.toString())
                Thread({
                    while (!srv.isClosed) {
                        val sock = runCatching { srv.accept() }.getOrNull() ?: break
                        runCatching {
                            sock.use { s ->
                                val cmd = s.getInputStream().bufferedReader(Charsets.UTF_8).readLine() ?: ""
                                if (cmd == "SHOW") {
                                    SwingUtilities.invokeLater {
                                        window.isVisible = true
                                        window.extendedState = Frame.NORMAL
                                        window.toFront()
                                        window.requestFocus()
                                    }
                                } else if (cmd.startsWith("STAGE|")) {
                                    val dec = Base64.getDecoder()
                                    val files = cmd.removePrefix("STAGE|").split('|')
                                        .filter { it.isNotBlank() }
                                        .mapNotNull { runCatching { File(String(dec.decode(it), Charsets.UTF_8)) }.getOrNull() }
                                        .filter { it.exists() }
                                    val expanded = if (files.isNotEmpty()) TransferEngine.expandPaths(files) else emptyList()
                                    SwingUtilities.invokeLater {
                                        if (expanded.isNotEmpty()) {
                                            val existing = state.stagedFiles.mapTo(HashSet()) { it.file.absolutePath }
                                            val added = expanded.filter { it.file.absolutePath !in existing }
                                            state.stagedFiles = state.stagedFiles + added
                                            state.currentTab = "transfer"
                                            state.notify("Added ${expanded.size} file(s) from Windows Explorer")
                                        }
                                        window.isVisible = true
                                        window.extendedState = Frame.NORMAL
                                        window.toFront()
                                        window.requestFocus()
                                    }
                                }
                            }
                        }
                    }
                }, "andropc-single-instance").apply { isDaemon = true; start() }
            }
            onDispose {
                runCatching { srv?.close() }
                runCatching { portFile.delete() }
            }
        }

        LaunchedEffect(cfg.themeMode) {
            WindowsIntegration.setDarkTitlebar(window, isThemeDark(cfg.themeMode))
        }
        LaunchedEffect(Unit) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val curExe = ProcessHandle.current().info().command().orElse("")
                    val legacyAppBin = File(store.dataDir, "app_bin")
                    if (legacyAppBin.exists() && !curExe.contains("app_bin", ignoreCase = true)) {
                        legacyAppBin.deleteRecursively()
                    }
                }
            }
            val fw = withContext(Dispatchers.IO) { WindowsIntegration.isFirewallConfigured() }
            state.firewallOk = fw
            engine.appendLog("Firewall rule check: ${if (fw) "OK" else "NOT FOUND"}")
            if (cfg.explorerContextMenu) {
                withContext(Dispatchers.IO) { WindowsIntegration.setExplorerMenuRegistered(true) }
            }
            if (cfg.updateAuto) updates.check(manual = false)
        }
        LaunchedEffect(state.toastMessage) {
            val m = state.toastMessage ?: return@LaunchedEffect
            state.toastMessage = null
            snackbarHostState.showSnackbar(m)
        }

        // Native Windows Explorer Drag & Drop onto the ComposeWindow
        DisposableEffect(window) {
            val dt = DropTarget(window.contentPane, object : DropTargetAdapter() {
                override fun dragEnter(dtde: DropTargetDragEvent) {
                    if (dtde.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                        dtde.acceptDrag(DnDConstants.ACTION_COPY)
                        state.dragOver = true
                    } else dtde.rejectDrag()
                }
                override fun dragExit(dte: DropTargetEvent) {
                    state.dragOver = false
                }
                @Suppress("UNCHECKED_CAST")
                override fun drop(dtde: DropTargetDropEvent) {
                    state.dragOver = false
                    if (dtde.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                        dtde.acceptDrop(DnDConstants.ACTION_COPY)
                        val files = dtde.transferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<File>
                        if (!files.isNullOrEmpty()) {
                            state.stagedFiles = state.stagedFiles + TransferEngine.expandPaths(files)
                            state.currentTab = "transfer"
                        }
                        dtde.dropComplete(true)
                    } else dtde.rejectDrop()
                }
            })
            onDispose { dt.isActive = false }
        }

        AndroPCDesktopTheme(cfg.themeMode, cfg.accent) {
            Scaffold(
                snackbarHost = { SnackbarHost(snackbarHostState) },
                containerColor = MaterialTheme.colorScheme.background,
            ) { innerPad ->
                Row(Modifier.fillMaxSize().padding(innerPad)) {
                    // Left Sidebar
                    Column(
                        Modifier
                            .width(232.dp)
                            .fillMaxHeight()
                            .background(MaterialTheme.colorScheme.surface)
                            .padding(16.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.padding(bottom = 14.dp, start = 4.dp),
                            ) {
                                Box(
                                    Modifier.size(38.dp).clip(RoundedCornerShape(11.dp)).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(Icons.Rounded.SwapHoriz, null, tint = MaterialTheme.colorScheme.primary)
                                }
                                Column {
                                    Text(AppInfo.APP_NAME, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                                    Text("v${AppInfo.APP_VERSION} · TLS 1.3", fontSize = 11.sp, color = StatusGreen)
                                }
                            }

                            val nav = listOf(
                                Triple("transfer", "Send & Receive", Icons.AutoMirrored.Rounded.Send),
                                Triple("search", "Search Phone", Icons.Rounded.Search),
                                Triple("devices", "Devices & Pairing", Icons.Rounded.Devices),
                                Triple("history", "Clipboard & History", Icons.Rounded.History),
                                Triple("settings", "Settings & Dev", Icons.Rounded.Settings),
                            )
                            nav.forEach { (key, label, icon) ->
                                val active = state.currentTab == key
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (active) MaterialTheme.colorScheme.primary else Color.Transparent)
                                        .clickable { state.currentTab = key }
                                        .padding(horizontal = 12.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Icon(
                                        icon,
                                        null,
                                        tint = if (active) Color.White else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f),
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Text(
                                        label,
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                        fontSize = 13.sp,
                                        color = if (active) Color.White else MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }

                        // Bottom Listening Status Pill
                        val ips = remember(discovery.peers.size) { discovery.localIpv4Addresses() }
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Box(Modifier.size(8.dp).clip(CircleShape).background(StatusGreen))
                                    Text("This PC Listening", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                }
                                IconButton(
                                    onClick = {
                                        discovery.scanNow()
                                        state.selectedDevice()?.let { dev ->
                                            appScope.launch {
                                                val ok = engine.pingDevice(dev)
                                                if (!ok) discovery.removePeer(dev.deviceId)
                                                state.notify(if (ok) "${dev.deviceName} connected" else "${dev.deviceName} offline")
                                            }
                                        }
                                    },
                                    modifier = Modifier.size(24.dp),
                                ) {
                                    Icon(Icons.Rounded.Refresh, "Refresh", modifier = Modifier.size(16.dp))
                                }
                            }
                            Text(
                                "${ips.firstOrNull() ?: "No LAN IP"}:${engine.listenPort}",
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }

                    // Main Content
                    Surface(
                        Modifier.weight(1f).fillMaxHeight().padding(24.dp),
                        color = MaterialTheme.colorScheme.background,
                    ) {
                        when (state.currentTab) {
                            "transfer" -> SendReceiveScreen(state)
                            "search" -> SearchPhoneScreen(state)
                            "devices" -> DevicesScreen(state)
                            "history" -> HistoryScreen(state)
                            else -> SettingsScreen(state)
                        }
                    }
                }
            }

            // In-app popup modal for incoming file offers (works on any tab)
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
                            runCatching {
                                Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(clipText), null)
                            }
                            state.notify("Copied to Windows clipboard")
                            engine.dismissClipboardBanner()
                        }) { Text("Copy") }
                    },
                    dismissButton = {
                        TextButton(onClick = { engine.dismissClipboardBanner() }) { Text("Close") }
                    },
                )
            }
        }
    }
}
