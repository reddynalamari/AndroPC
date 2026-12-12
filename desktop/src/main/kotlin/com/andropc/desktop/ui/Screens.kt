package com.andropc.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.andropc.desktop.crypto.CryptoIdentity
import com.andropc.desktop.data.Accents
import com.andropc.desktop.data.ConfigStore
import com.andropc.desktop.data.SecurityUtils
import com.andropc.desktop.data.TrustedDevice
import com.andropc.desktop.net.AppInfo
import com.andropc.desktop.net.DiscoveryService
import com.andropc.desktop.net.FrameCodec
import com.andropc.desktop.net.IncomingOffer
import com.andropc.desktop.net.RemoteSearchResult
import com.andropc.desktop.net.StagedFile
import com.andropc.desktop.net.TransferEngine
import com.andropc.desktop.net.TransferProgress
import com.andropc.desktop.update.UpdateManager
import com.andropc.desktop.win.WindowsIntegration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.io.File
import java.text.DateFormat
import java.util.Date
import javax.swing.JFileChooser

class DesktopState(
    val store: ConfigStore,
    val engine: TransferEngine,
    val discovery: DiscoveryService,
    val updates: UpdateManager,
    val onOpenThemeApply: () -> Unit,
    val onExitApp: () -> Unit,
) {
    var selectedDeviceId by mutableStateOf(store.devices.firstOrNull()?.deviceId ?: "")
    var stagedFiles by mutableStateOf<List<StagedFile>>(emptyList())
    var firewallOk by mutableStateOf(true)
    var dragOver by mutableStateOf(false)
    var toastMessage by mutableStateOf<String?>(null)
    var currentTab by mutableStateOf("transfer")

    fun notify(msg: String) {
        toastMessage = msg
    }

    fun selectedDevice(): TrustedDevice? {
        val base = store.getDevice(selectedDeviceId) ?: store.devices.firstOrNull() ?: return null
        val live = discovery.peers.firstOrNull { it.deviceId == base.deviceId }
        return if (live != null) base.copy(lastIp = live.ip, lastPort = live.port) else base
    }
}

@Composable
fun FirewallBanner(state: DesktopState) {
    val scope = rememberCoroutineScope()
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(StatusOrange.copy(alpha = 0.12f))
            .border(1.5.dp, StatusOrange, RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Rounded.Warning, null, tint = StatusOrange)
        Column(Modifier.weight(1f)) {
            Text("Windows Firewall rule not configured", fontWeight = FontWeight.SemiBold, color = StatusOrange, fontSize = 14.sp)
            Text(
                "Allow TCP 49502-49510 & UDP 49501 (Private + Public Wi-Fi) so your phone can connect.",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f),
            )
        }
        Button(
            onClick = {
                scope.launch {
                    val (ok, msg) = withContext(Dispatchers.IO) { WindowsIntegration.configureFirewallElevated() }
                    state.engine.appendLog("Firewall configure: $msg")
                    state.notify(msg)
                    state.firewallOk = withContext(Dispatchers.IO) { WindowsIntegration.isFirewallConfigured() } || ok
                }
            },
            colors = ButtonDefaults.buttonColors(containerColor = StatusOrange, contentColor = Color.Black),
            shape = RoundedCornerShape(12.dp),
        ) {
            Text("Fix Firewall", fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
fun QrPairingCard(state: DesktopState) {
    val engine = state.engine
    val pin = engine.pairingPin ?: return
    var rem by remember(pin) { mutableIntStateOf(engine.pairingRemainingSeconds()) }
    LaunchedEffect(pin) {
        while (engine.isPairingOpen()) {
            rem = engine.pairingRemainingSeconds()
            delay(1000L)
        }
        rem = 0
    }
    if (rem <= 0) return

    val ips = remember(state.discovery.peers.size, pin) { state.discovery.localIpv4Addresses() }
    val qrPayload = remember(pin, ips, engine.listenPort, state.store.config.deviceName) {
        FrameCodec.buildQrPayload(
            ips = ips,
            port = engine.listenPort,
            deviceId = engine.identity.deviceId,
            deviceName = state.store.config.deviceName,
            certSha256 = engine.identity.certSha256,
            pin = pin,
        )
    }

    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.surface)
            .border(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.7f), RoundedCornerShape(20.dp))
            .padding(20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(22.dp),
    ) {
        QrCodeView(payload = qrPayload, size = 176.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Scan QR with AndroPC on Android", style = MaterialTheme.typography.titleMedium, fontSize = 18.sp)
            Text(
                "Open AndroPC on your phone and tap Scan PC QR Code. It pins this PC's TLS certificate fingerprint and connects automatically.",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
            )
            Text(
                "PIN: $pin   ·   ${ips.firstOrNull() ?: "No LAN IP"}:${engine.listenPort}   ·   Expires in ${rem}s",
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                color = StatusGreen,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 4.dp)) {
                OutlinedButton(onClick = {
                    engine.openPairing()
                    state.discovery.scanNow()
                }) {
                    Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Refresh QR")
                }
                TextButton(onClick = {
                    engine.closePairing()
                    state.discovery.scanNow()
                }) { Text("Close QR") }
            }
        }
    }
}

@Composable
fun SendReceiveScreen(state: DesktopState) {
    val scope = rememberCoroutineScope()
    val engine = state.engine
    val target = state.selectedDevice()
    val live = target?.let { t -> state.discovery.peers.firstOrNull { it.deviceId == t.deviceId } }
    var deviceMenuOpen by remember { mutableStateOf(false) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column {
            Text("Send & Receive Files", style = MaterialTheme.typography.titleLarge)
            Text(
                "End-to-end encrypted over local Wi-Fi with TLS 1.3 and SHA-256 verification.",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
            )
        }

        if (!state.firewallOk) FirewallBanner(state)

        // Target Device Card
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(MaterialTheme.colorScheme.surface)
                .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f), RoundedCornerShape(18.dp))
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                Modifier.size(42.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.PhoneAndroid, null, tint = MaterialTheme.colorScheme.primary)
            }
            Column(Modifier.weight(1f)) {
                Text("Target Android Device", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                if (target == null) {
                    Text("No paired phone yet — scan the QR below to connect", fontWeight = FontWeight.SemiBold, color = StatusOrange)
                } else {
                    Box {
                        Row(
                            Modifier.clickable { deviceMenuOpen = true },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(Modifier.size(9.dp).clip(CircleShape).background(if (live != null) StatusGreen else StatusOrange))
                            Text(target.deviceName, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                            Text("(${target.lastIp}:${target.lastPort})", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                        }
                        DropdownMenu(expanded = deviceMenuOpen, onDismissRequest = { deviceMenuOpen = false }) {
                            state.store.devices.forEach { d ->
                                DropdownMenuItem(
                                    text = { Text("${d.deviceName} (${d.lastIp})") },
                                    onClick = {
                                        state.selectedDeviceId = d.deviceId
                                        deviceMenuOpen = false
                                    },
                                )
                            }
                        }
                    }
                    Text(
                        "Safety Code: ${CryptoIdentity.computeSafetyCode(engine.identity.certSha256, target.certSha256)}",
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = StatusGreen,
                    )
                }
            }
            target?.let { dev ->
                IconButton(onClick = {
                    state.discovery.scanNow()
                    scope.launch {
                        val ok = engine.pingDevice(dev)
                        if (!ok) state.discovery.removePeer(dev.deviceId)
                        state.notify(if (ok) "${dev.deviceName} is connected" else "${dev.deviceName} is offline")
                    }
                }) {
                    Icon(Icons.Rounded.Refresh, "Refresh connection")
                }
            }
            Button(
                onClick = {
                    engine.openPairing()
                    state.discovery.scanNow()
                },
                shape = RoundedCornerShape(12.dp),
            ) {
                Icon(Icons.Rounded.QrCode2, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Show Pair QR")
            }
        }

        if (target == null || engine.isPairingOpen()) {
            QrPairingCard(state)
        }

        // Drag & Drop Zone
        val borderCol = if (state.dragOver) StatusGreen else MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.surface)
                .border(2.dp, borderCol, RoundedCornerShape(20.dp))
                .padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                Icons.Rounded.UploadFile,
                null,
                tint = if (state.dragOver) StatusGreen else MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(40.dp),
            )
            Text(
                if (state.dragOver) "Drop files or folders to stage" else "Drag & drop files or folders anywhere on this window",
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp,
            )
            Text(
                "Or pick from Windows Explorer — transferred directly over TLS with SHA-256 verification.",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 6.dp)) {
                Button(onClick = {
                    val fd = FileDialog(null as Frame?, "Select Files to Send", FileDialog.LOAD).apply {
                        isMultipleMode = true
                        isVisible = true
                    }
                    val chosen = fd.files?.toList().orEmpty()
                    if (chosen.isNotEmpty()) {
                        state.stagedFiles = state.stagedFiles + TransferEngine.expandPaths(chosen)
                    }
                }) {
                    Icon(Icons.AutoMirrored.Rounded.InsertDriveFile, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Choose Files")
                }
                OutlinedButton(onClick = {
                    val fc = JFileChooser().apply {
                        fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                        dialogTitle = "Select Folder to Send"
                    }
                    if (fc.showOpenDialog(null) == JFileChooser.APPROVE_OPTION && fc.selectedFile != null) {
                        state.stagedFiles = state.stagedFiles + TransferEngine.expandPaths(listOf(fc.selectedFile))
                    }
                }) {
                    Icon(Icons.Rounded.Folder, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Choose Folder")
                }
                OutlinedButton(onClick = {
                    val dev = state.selectedDevice()
                    if (dev == null) {
                        state.notify("Pair an Android device first.")
                        return@OutlinedButton
                    }
                    val clip = runCatching {
                        Toolkit.getDefaultToolkit().systemClipboard.getData(DataFlavor.stringFlavor) as? String
                    }.getOrNull().orEmpty()
                    if (clip.isBlank()) {
                        state.notify("Windows clipboard has no text.")
                        return@OutlinedButton
                    }
                    scope.launch {
                        runCatching { engine.sendClipboard(dev, clip) }
                            .onSuccess { state.notify("Clipboard sent to ${dev.deviceName}") }
                            .onFailure { state.notify("Send clipboard failed: ${it.message}") }
                    }
                }) {
                    Icon(Icons.Rounded.ContentPaste, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Send Clipboard")
                }
            }
        }

        // Staged Queue
        if (state.stagedFiles.isNotEmpty()) {
            val totalSize = state.stagedFiles.sumOf { it.size }
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f), RoundedCornerShape(18.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Ready to Send: ${state.stagedFiles.size} file(s) · ${SecurityUtils.formatBytes(totalSize)}",
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { state.stagedFiles = emptyList() }) { Text("Clear") }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        enabled = target != null,
                        onClick = {
                            val dev = state.selectedDevice() ?: return@Button
                            val queue = state.stagedFiles
                            state.stagedFiles = emptyList()
                            scope.launch {
                                runCatching { engine.sendFiles(dev, queue) }
                                    .onFailure { state.notify("Transfer failed: ${it.message}") }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = StatusGreen, contentColor = Color.Black),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.Send, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Send Encrypted", fontWeight = FontWeight.Bold)
                    }
                }
                state.stagedFiles.take(6).forEach { sf ->
                    Text(
                        "• ${sf.relPath}  (${SecurityUtils.formatBytes(sf.size)})",
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                    )
                }
                if (state.stagedFiles.size > 6) {
                    Text("… and ${state.stagedFiles.size - 6} more", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
                }
            }
        }

        // Progress card
        engine.activeProgress?.let { prog ->
            LaunchedEffect(prog.transferId, prog.status) {
                if (prog.status == "completed" || prog.status == "cancelled") {
                    delay(7000L)
                    if (engine.activeProgress?.transferId == prog.transferId &&
                        engine.activeProgress?.status == prog.status
                    ) {
                        engine.dismissProgress()
                    }
                }
            }
            TransferProgressCard(
                p = prog,
                onCancel = { engine.cancelTransfer(prog.transferId) },
                onDismiss = { engine.dismissProgress() },
            )
        }
    }
}

@Composable
fun TransferProgressCard(
    p: TransferProgress,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ratio = if (p.totalBytes > 0L) (p.bytesDone.toFloat() / p.totalBytes).coerceIn(0f, 1f)
    else if (p.status == "completed") 1f else 0f
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f), RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val dir = if (p.direction == "sending") "Sending to" else "Receiving from"
            val pct = if (p.totalBytes > 0L) ((p.bytesDone * 100L) / p.totalBytes).toInt().coerceIn(0, 100) else 0
            val pctTag = if (p.status == "active" && p.totalBytes > 0L) " · $pct%" else ""
            Text(
                "$dir ${p.peerName}  ·  ${p.status.replace('_', ' ').replaceFirstChar { it.uppercase() }}$pctTag",
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                color = when (p.status) {
                    "completed" -> StatusGreen
                    "failed" -> StatusRed
                    else -> MaterialTheme.colorScheme.onSurface
                },
                modifier = Modifier.weight(1f).padding(end = 10.dp),
            )
            if (p.status == "active" || p.status == "pending_approval") {
                OutlinedButton(onClick = onCancel, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)) {
                    Text("Cancel", maxLines = 1, softWrap = false)
                }
            } else {
                IconButton(onClick = onDismiss, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Rounded.Close, "Dismiss")
                }
            }
        }
        LinearProgressIndicator(progress = { ratio }, modifier = Modifier.fillMaxWidth())
        val speed = if (p.speedBps > 1.0) " · ${SecurityUtils.formatBytes(p.speedBps.toLong())}/s" else ""
        val eta = if (p.status == "active" && p.speedBps > 1024.0 && p.totalBytes > p.bytesDone) {
            val sec = ((p.totalBytes - p.bytesDone) / p.speedBps).toLong().coerceAtLeast(1L)
            if (sec < 60) " · ~${sec}s left" else " · ~${sec / 60}m ${sec % 60}s left"
        } else ""
        Text(
            p.error.ifEmpty {
                "${p.currentFile} (${p.fileIndex}/${p.fileCount}) · ${SecurityUtils.formatBytes(p.bytesDone)} / ${SecurityUtils.formatBytes(p.totalBytes)}$speed$eta"
            },
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
        )
    }
}

@Composable
fun SearchPhoneScreen(state: DesktopState) {
    val scope = rememberCoroutineScope()
    val engine = state.engine
    val target = state.selectedDevice()
    val live = target?.let { t -> state.discovery.peers.firstOrNull { it.deviceId == t.deviceId } }

    var query by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var pulling by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var scopeLabel by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<RemoteSearchResult>>(emptyList()) }
    var selectedTokens by remember { mutableStateOf<Set<String>>(emptySet()) }

    fun runSearch() {
        val dev = state.selectedDevice() ?: return
        val q = query.trim()
        if (q.isEmpty() || searching) return
        searching = true
        errorMsg = null
        results = emptyList()
        selectedTokens = emptySet()
        scope.launch {
            runCatching { engine.searchPhone(dev, q) }
                .onSuccess { (label, list) ->
                    scopeLabel = label
                    results = list
                }
                .onFailure {
                    errorMsg = it.message ?: "Search failed or denied"
                }
            searching = false
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column {
            Text("Search Phone Files", style = MaterialTheme.typography.titleLarge)
            Text(
                "Zero-trust remote search: OFF by default on your phone. Every search and every download asks for manual approval on your phone.",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
            )
        }

        // Security & Target status card
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surface)
                .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(Icons.Rounded.Security, null, tint = StatusGreen)
            Column(Modifier.weight(1f)) {
                if (target == null) {
                    Text("No paired phone yet", fontWeight = FontWeight.SemiBold, color = StatusOrange)
                    Text("Pair your phone in Devices & Pairing first.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(if (live != null) StatusGreen else StatusOrange))
                        Text("Target: ${target.deviceName}", fontWeight = FontWeight.SemiBold)
                    }
                    Text(
                        "On your phone: Settings → Remote Phone Search must be ON and scoped to a picked folder or MediaStore.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                    )
                }
            }
        }

        // Search Bar
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surface)
                .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it.take(120) },
                placeholder = { Text("Search filename or keyword (e.g. invoice, pdf, IMG_2026)…") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Button(
                enabled = target != null && query.isNotBlank() && !searching,
                onClick = { runSearch() },
                shape = RoundedCornerShape(12.dp),
            ) {
                Icon(Icons.Rounded.Search, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (searching) "Waiting…" else "Ask Phone")
            }
        }

        if (searching && target != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CircularProgressIndicator(Modifier.size(22.dp))
                Column {
                    Text("Waiting for approval on ${target.deviceName}…", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text(
                        "Tap 'Allow Once' on your phone's notification or in-app popup (expires in 60s).",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
                    )
                }
            }
        }

        errorMsg?.let { err ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(StatusOrange.copy(alpha = 0.12f))
                    .border(1.dp, StatusOrange.copy(alpha = 0.6f), RoundedCornerShape(14.dp))
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(Icons.Rounded.Warning, null, tint = StatusOrange)
                Text(err, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
            }
        }

        // Results
        if (scopeLabel.isNotEmpty() && !searching) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("${results.size} match(es) in $scopeLabel", fontWeight = FontWeight.SemiBold)
                    if (results.isNotEmpty()) {
                        Text("Links expire in 10 minutes. Downloading still requires phone confirmation.", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                    }
                }
                if (results.isNotEmpty()) {
                    TextButton(onClick = {
                        selectedTokens = if (selectedTokens.size == results.size) emptySet() else results.mapTo(HashSet()) { it.token }
                    }) {
                        Text(if (selectedTokens.size == results.size) "Clear Selection" else "Select All")
                    }
                    Spacer(Modifier.width(6.dp))
                    Button(
                        enabled = selectedTokens.isNotEmpty() && !pulling && target != null,
                        onClick = {
                            val dev = state.selectedDevice() ?: return@Button
                            val chosen = results.filter { it.token in selectedTokens }
                            if (chosen.isEmpty()) return@Button
                            pulling = true
                            errorMsg = null
                            scope.launch {
                                runCatching { engine.pullFilesFromPhone(dev, chosen) }
                                    .onSuccess { state.notify("Downloaded ${chosen.size} file(s) from ${dev.deviceName}") }
                                    .onFailure { errorMsg = it.message ?: "Download failed or denied" }
                                pulling = false
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = StatusGreen, contentColor = Color.Black),
                    ) {
                        Icon(Icons.Rounded.Download, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Download (${selectedTokens.size})", fontWeight = FontWeight.Bold)
                    }
                }
            }

            if (results.isEmpty() && errorMsg == null) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(18.dp),
                ) {
                    Text("No matching files found in $scopeLabel.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.68f))
                }
            } else {
                results.forEach { item ->
                    val checked = item.token in selectedTokens
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(MaterialTheme.colorScheme.surface)
                            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f), RoundedCornerShape(14.dp))
                            .clickable {
                                selectedTokens = if (checked) selectedTokens - item.token else selectedTokens + item.token
                            }
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { c ->
                                selectedTokens = if (c) selectedTokens + item.token else selectedTokens - item.token
                            },
                        )
                        Icon(Icons.AutoMirrored.Rounded.InsertDriveFile, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                        Column(Modifier.weight(1f)) {
                            Text(item.name, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "${item.relPath}  ·  ${SecurityUtils.formatBytes(item.size)}",
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                            )
                        }
                        OutlinedButton(
                            enabled = !pulling && target != null,
                            onClick = {
                                val dev = state.selectedDevice() ?: return@OutlinedButton
                                pulling = true
                                errorMsg = null
                                scope.launch {
                                    runCatching { engine.pullFilesFromPhone(dev, listOf(item)) }
                                        .onSuccess { state.notify("Downloaded ${item.name} from ${dev.deviceName}") }
                                        .onFailure { errorMsg = it.message ?: "Download failed or denied" }
                                    pulling = false
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Icon(Icons.Rounded.Download, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Get")
                        }
                    }
                }
            }
        }

        engine.activeProgress?.let { prog ->
            TransferProgressCard(
                p = prog,
                onCancel = { engine.cancelTransfer(prog.transferId) },
                onDismiss = { engine.dismissProgress() },
            )
        }
    }
}

@Composable
fun DevicesScreen(state: DesktopState) {
    val scope = rememberCoroutineScope()
    val engine = state.engine
    val ips = remember(state.discovery.peers.size) { state.discovery.localIpv4Addresses() }
    var showManualDialog by remember { mutableStateOf(false) }
    var pinPrompt by remember { mutableStateOf<Triple<String, String, CompletableDeferred<String?>>?>(null) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column {
            Text("Devices & Pairing", style = MaterialTheme.typography.titleLarge)
            Text("Pair instantly via QR code or 6-digit PIN with cryptographic certificate pinning.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
        }

        if (!state.firewallOk) FirewallBanner(state)

        // This PC Card
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(MaterialTheme.colorScheme.surface)
                .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f), RoundedCornerShape(18.dp))
                .padding(18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("This PC: ${state.store.config.deviceName}", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Text(
                    "IP: ${ips.joinToString().ifEmpty { "Unavailable" }}  ·  Port ${engine.listenPort}",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.68f),
                )
                Text(
                    "Identity: ${CryptoIdentity.formatFingerprint(engine.identity.certSha256)}",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (!engine.isPairingOpen()) {
                Button(onClick = {
                    engine.openPairing()
                    state.discovery.scanNow()
                }) {
                    Icon(Icons.Rounded.QrCode2, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Show Pairing QR (5m)")
                }
            }
        }

        if (engine.isPairingOpen()) {
            QrPairingCard(state)
        }

        // Nearby Android devices
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Nearby Android Devices", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            OutlinedButton(onClick = { state.discovery.scanNow() }) {
                Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Scan Now")
            }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = { showManualDialog = true }) {
                Icon(Icons.Rounded.Link, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Pair by IP")
            }
        }

        if (state.discovery.peers.isEmpty()) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(18.dp),
            ) {
                Text(
                    "Listening on Wi-Fi… Open AndroPC on your Android phone on the same Wi-Fi or Hotspot.",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                )
            }
        } else {
            state.discovery.peers.forEach { peer ->
                val isPaired = state.store.getDevice(peer.deviceId) != null
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.Rounded.PhoneAndroid, null, tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f)) {
                        Text(peer.deviceName, fontWeight = FontWeight.SemiBold)
                        Text(
                            "${peer.ip}:${peer.port}  ·  ${if (peer.pairingOpen) "Pairing Open" else "Online"}",
                            fontSize = 12.sp,
                            color = if (peer.pairingOpen) StatusGreen else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                        )
                    }
                    Button(onClick = {
                        scope.launch {
                            runCatching {
                                val dev = engine.pairManual(peer.ip, peer.port, peer.certSha256) { name, safety ->
                                    val d = CompletableDeferred<String?>()
                                    pinPrompt = Triple(name, safety, d)
                                    d.await()
                                }
                                state.selectedDeviceId = dev.deviceId
                                state.notify("Paired with ${dev.deviceName}")
                            }.onFailure {
                                if (it.message?.contains("cancelled", true) != true) {
                                    state.notify("Pairing failed: ${it.message}")
                                }
                            }
                            pinPrompt = null
                        }
                    }) {
                        Text(if (isPaired) "Re-pair" else "Pair")
                    }
                }
            }
        }

        Text("Trusted Paired Devices", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 4.dp))
        if (state.store.devices.isEmpty()) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(18.dp),
            ) {
                Text("No paired devices yet.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
            }
        } else {
            state.store.devices.forEach { dev ->
                val safety = remember(dev.certSha256) { CryptoIdentity.computeSafetyCode(engine.identity.certSha256, dev.certSha256) }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.Rounded.VerifiedUser, null, tint = StatusGreen)
                    Column(Modifier.weight(1f)) {
                        Text(dev.deviceName, fontWeight = FontWeight.SemiBold)
                        Text("${dev.lastIp}:${dev.lastPort}  ·  Safety: $safety", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Auto-accept", fontSize = 12.sp)
                        Switch(checked = dev.autoAccept, onCheckedChange = { c ->
                            state.store.upsertDevice(dev.copy(autoAccept = c))
                        })
                    }
                    IconButton(onClick = {
                        state.store.removeDevice(dev.deviceId)
                        if (state.selectedDeviceId == dev.deviceId) {
                            state.selectedDeviceId = state.store.devices.firstOrNull()?.deviceId ?: ""
                        }
                    }) {
                        Icon(Icons.Rounded.DeleteOutline, "Unpair", tint = StatusRed)
                    }
                }
            }
        }
    }

    if (showManualDialog) {
        var ip by remember { mutableStateOf("") }
        var port by remember { mutableStateOf("49502") }
        AlertDialog(
            onDismissRequest = { showManualDialog = false },
            title = { Text("Pair Android by IP") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(value = ip, onValueChange = { ip = it }, label = { Text("Phone IP Address") }, singleLine = true)
                    OutlinedTextField(value = port, onValueChange = { if (it.all(Char::isDigit)) port = it }, label = { Text("Port") }, singleLine = true)
                }
            },
            confirmButton = {
                val p = port.toIntOrNull()
                TextButton(enabled = ip.isNotBlank() && p != null && p in 1024..65535, onClick = {
                    showManualDialog = false
                    val targetIp = ip.trim()
                    val targetPort = p!!
                    scope.launch {
                        runCatching {
                            val dev = engine.pairManual(targetIp, targetPort, null) { name, safety ->
                                val d = CompletableDeferred<String?>()
                                pinPrompt = Triple(name, safety, d)
                                d.await()
                            }
                            state.selectedDeviceId = dev.deviceId
                            state.notify("Paired with ${dev.deviceName}")
                        }.onFailure {
                            if (it.message?.contains("cancelled", true) != true) {
                                state.notify("Pairing failed: ${it.message}")
                            }
                        }
                        pinPrompt = null
                    }
                }) { Text("Pair") }
            },
            dismissButton = { TextButton(onClick = { showManualDialog = false }) { Text("Cancel") } },
        )
    }

    pinPrompt?.let { (peerName, safetyCode, deferred) ->
        var pin by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { if (!deferred.isCompleted) deferred.complete(null) },
            title = { Text("Pair with $peerName") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Confirm this Safety Code matches your phone, then enter the 6-digit PIN shown on your phone:", fontSize = 13.sp)
                    Text("Safety: $safetyCode", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = StatusGreen)
                    OutlinedTextField(
                        value = pin,
                        onValueChange = { if (it.length <= 6 && it.all(Char::isDigit)) pin = it },
                        label = { Text("6-digit PIN") },
                        singleLine = true,
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = pin.length == 6, onClick = { if (!deferred.isCompleted) deferred.complete(pin) }) { Text("Verify & Pair") }
            },
            dismissButton = {
                TextButton(onClick = { if (!deferred.isCompleted) deferred.complete(null) }) { Text("Cancel") }
            },
        )
    }
}

@Composable
fun HistoryScreen(state: DesktopState) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    var draft by remember { mutableStateOf("") }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Clipboard & Transfer History", style = MaterialTheme.typography.titleLarge)

        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(MaterialTheme.colorScheme.surface)
                .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f), RoundedCornerShape(18.dp))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Send Text or Link to Phone", fontWeight = FontWeight.SemiBold)
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                placeholder = { Text("Type or paste URL / snippet…") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 3,
                maxLines = 5,
            )
            Button(
                enabled = state.selectedDevice() != null && draft.isNotBlank(),
                onClick = {
                    val dev = state.selectedDevice() ?: return@Button
                    val txt = draft
                    draft = ""
                    scope.launch {
                        runCatching { state.engine.sendClipboard(dev, txt) }
                            .onSuccess { state.notify("Sent text to ${dev.deviceName}") }
                            .onFailure { state.notify("Send failed: ${it.message}") }
                    }
                },
                modifier = Modifier.align(Alignment.End),
            ) { Text("Send Encrypted Text") }
        }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Recent Activity", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            if (state.store.history.isNotEmpty()) {
                TextButton(onClick = { state.store.clearHistory() }) { Text("Clear All") }
            }
        }

        if (state.store.history.isEmpty()) {
            Box(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(18.dp),
            ) {
                Text("No transfers or snippets yet.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
            }
        } else {
            state.store.history.forEach { item ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.Rounded.CheckCircle, null, tint = StatusGreen, modifier = Modifier.size(20.dp))
                    Column(Modifier.weight(1f)) {
                        val dir = if (item.direction == "sent") "↗ Sent to" else "↙ Received from"
                        Text("${item.title}  ($dir ${item.peerName})", fontWeight = FontWeight.SemiBold)
                        val ts = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(item.timestamp * 1000L))
                        Text("${item.detail}  ·  $ts", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                        if (item.kind == "clipboard" && item.text.isNotEmpty()) {
                            Text(item.text, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    if (item.kind == "clipboard" && item.text.isNotEmpty()) {
                        OutlinedButton(onClick = {
                            clipboard.setText(AnnotatedString(item.text))
                            state.notify("Copied to clipboard")
                        }) {
                            Icon(Icons.Rounded.ContentCopy, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Copy")
                        }
                    } else if (item.path.isNotEmpty()) {
                        OutlinedButton(onClick = { WindowsIntegration.openInExplorer(File(item.path)) }) {
                            Icon(Icons.Rounded.FolderOpen, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Show")
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SettingsScreen(state: DesktopState) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val cfg = state.store.config
    var nameDraft by remember(cfg.deviceName) { mutableStateOf(cfg.deviceName) }
    var showRotateConfirm by remember { mutableStateOf(false) }

    val ips = remember(state.discovery.peers.size) { state.discovery.localIpv4Addresses() }
    val report = remember(state.engine.log, state.firewallOk, state.discovery.peers.size) {
        state.engine.diagnostics(ips, state.discovery.peers.size, state.firewallOk) +
            "\n--- Log ---\n" +
            state.engine.log.joinToString("\n").ifEmpty { "(empty)" }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Settings & Security", style = MaterialTheme.typography.titleLarge)

        // Storage & Name
        SettingsCard("Storage & PC Name") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = nameDraft,
                    onValueChange = { nameDraft = it.take(48) },
                    label = { Text("PC Name") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = {
                    if (nameDraft.isNotBlank()) {
                        state.store.updateConfig { it.copy(deviceName = nameDraft.trim()) }
                        state.notify("PC name saved")
                    }
                }) { Text("Save") }
            }
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("Save Folder", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                    Text(cfg.downloadDir, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(onClick = {
                    val fc = JFileChooser(File(cfg.downloadDir)).apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY }
                    if (fc.showOpenDialog(null) == JFileChooser.APPROVE_OPTION && fc.selectedFile != null) {
                        state.store.updateConfig { it.copy(downloadDir = fc.selectedFile.absolutePath) }
                    }
                }) { Text("Change") }
                OutlinedButton(onClick = { WindowsIntegration.openInExplorer(File(cfg.downloadDir)) }) { Text("Open") }
            }
        }

        // Security & Firewall
        SettingsCard("Security & Network") {
            SettingToggle("Ask before accepting newly paired devices", cfg.askBeforeAccept) { v ->
                state.store.updateConfig { it.copy(askBeforeAccept = v) }
            }
            SettingToggle("Automatically copy incoming clipboard text", cfg.autoCopyClipboard) { v ->
                state.store.updateConfig { it.copy(autoCopyClipboard = v) }
            }
            SettingToggle("Show 'Send via AndroPC' in Windows Explorer right-click & Send to", cfg.explorerContextMenu) { v ->
                state.store.updateConfig { it.copy(explorerContextMenu = v) }
                scope.launch {
                    val (_, msg) = withContext(Dispatchers.IO) { WindowsIntegration.setExplorerMenuRegistered(v) }
                    state.notify(msg)
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = {
                    scope.launch {
                        val (ok, msg) = withContext(Dispatchers.IO) { WindowsIntegration.configureFirewallElevated() }
                        state.engine.appendLog("Firewall configure: $msg")
                        state.notify(msg)
                        state.firewallOk = withContext(Dispatchers.IO) { WindowsIntegration.isFirewallConfigured() } || ok
                    }
                }) {
                    Icon(Icons.Rounded.Security, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Allow in Windows Firewall")
                }
                OutlinedButton(
                    onClick = { showRotateConfirm = true },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = StatusRed),
                ) { Text("Rotate Identity Keys") }
            }
        }

        // Appearance
        SettingsCard("Appearance") {
            val themes = listOf("System", "Dark", "AMOLED", "Light")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                themes.forEachIndexed { idx, label ->
                    val active = cfg.themeMode == idx
                    Box(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                            .clickable {
                                state.store.updateConfig { it.copy(themeMode = idx) }
                                state.onOpenThemeApply()
                            }
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(label, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = if (active) Color.White else MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Accent:", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
                Accents.forEachIndexed { idx, (aname, ahex) ->
                    val sel = cfg.accent == idx
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(ahex))
                            .then(if (sel) Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, RoundedCornerShape(10.dp)) else Modifier)
                            .clickable { state.store.updateConfig { it.copy(accent = idx) } }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(aname, fontSize = 12.sp, color = Color.White, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        // Updates
        SettingsCard("Updates (GitHub Releases + SHA-256)") {
            val um = state.updates
            Text(um.statusText, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            if (um.busy && um.progress > 0f) {
                LinearProgressIndicator(progress = { um.progress }, modifier = Modifier.fillMaxWidth())
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 4.dp)) {
                OutlinedButton(enabled = !um.busy, onClick = { scope.launch { um.check(manual = true) } }) { Text("Check Now") }
                um.availableRelease?.let { rel ->
                    Button(enabled = !um.busy, onClick = {
                        scope.launch { um.downloadAndInstall(rel, state.onExitApp) }
                    }) { Text("Install ${rel.tag}") }
                }
            }
        }

        // Developer Options
        SettingsCard("Developer Options") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    clipboard.setText(AnnotatedString(report))
                    state.notify("Diagnostics copied")
                }) { Text("Copy All") }
                OutlinedButton(onClick = { state.engine.clearLog() }) { Text("Clear Log") }
                OutlinedButton(onClick = {
                    scope.launch {
                        val res = runCatching { state.engine.testLocalTls() }.getOrElse { "Self-test failed: ${it.message}" }
                        state.notify(res)
                    }
                }) { Text("Test Local TLS") }
                OutlinedButton(onClick = {
                    state.engine.restartServer()
                    state.discovery.scanNow()
                    state.notify("TLS server restarted")
                }) { Text("Restart Server") }
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(12.dp),
            ) {
                SelectionContainer {
                    Text(report, fontSize = 11.sp, fontFamily = FontFamily.Monospace, lineHeight = 16.sp)
                }
            }
        }
    }

    if (showRotateConfirm) {
        AlertDialog(
            onDismissRequest = { showRotateConfirm = false },
            title = { Text("Rotate Identity Keys?") },
            text = { Text("Generating a new certificate will revoke all paired Android devices. You will need to re-scan the QR code.") },
            confirmButton = {
                TextButton(onClick = {
                    val fresh = CryptoIdentity.loadOrCreate(state.store.identityDir, rotate = true)
                    state.engine.stopServer()
                    state.engine.identity = fresh
                    state.store.clearDevices()
                    state.selectedDeviceId = ""
                    state.engine.startServer()
                    showRotateConfirm = false
                    state.notify("New identity keys generated")
                }) { Text("Rotate", color = StatusRed) }
            },
            dismissButton = { TextButton(onClick = { showRotateConfirm = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SettingsCard(title: String, content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f), RoundedCornerShape(18.dp))
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
        content()
    }
}

@Composable
private fun SettingToggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 14.sp, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
