package com.andropc.ui

import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.andropc.andropcApp
import com.andropc.appSettings
import com.andropc.data.SecurityUtils
import com.andropc.net.StagedAndroidItem
import com.andropc.net.TransferEngine
import com.andropc.net.TransferProgress
import com.andropc.service.TransferService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SendScreen(onOpenScanner: () -> Unit, onOpenDevices: () -> Unit) {
    val ctx = LocalContext.current
    val view = LocalView.current
    val app = ctx.andropcApp
    val settings = ctx.appSettings
    val store = app.trustedStore
    val engine = app.transferEngine
    val disc = app.discovery
    val scope = rememberCoroutineScope()

    var staged by remember { mutableStateOf<List<StagedAndroidItem>>(emptyList()) }
    var sending by remember { mutableStateOf(false) }
    var showClipboardDialog by remember { mutableStateOf(false) }
    var clipboardDraft by remember { mutableStateOf("") }

    val selectedDevice = store.getDevice(settings.selectedDeviceId) ?: store.devices.firstOrNull()
    val livePeer = selectedDevice?.let { dev -> disc.peers.firstOrNull { it.deviceId == dev.deviceId } }
    val targetDevice = if (selectedDevice != null && livePeer != null) {
        selectedDevice.copy(lastIp = livePeer.ip, lastPort = livePeer.port)
    } else selectedDevice

    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                val items = withContext(Dispatchers.IO) { TransferEngine.stageUris(ctx, uris) }
                staged = staged + items
            }
        }
    }
    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                val items = withContext(Dispatchers.IO) { TransferEngine.stageUris(ctx, uris) }
                staged = staged + items
            }
        }
    }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        if (treeUri != null) {
            scope.launch {
                val items = withContext(Dispatchers.IO) { TransferEngine.stageTreeUri(ctx, treeUri) }
                staged = staged + items
            }
        }
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Target PC Status Card
        item {
            if (targetDevice == null) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(20.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .border(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.65f), RoundedCornerShape(20.dp))
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("Connect to your Windows PC", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Open AndroPC on Windows and scan its QR code to send files and folders securely over Wi-Fi.",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                    )
                    Button(onClick = onOpenScanner, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
                        Icon(Icons.Rounded.QrCodeScanner, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Scan PC QR Code")
                    }
                }
            } else {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .clickable(onClick = onOpenDevices)
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        Modifier
                            .size(12.dp)
                            .clip(CircleShape)
                            .background(if (livePeer != null) StatusGreen else StatusOrange),
                    )
                    Column(Modifier.weight(1f)) {
                        Text(targetDevice.deviceName, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                        Text(
                            if (livePeer != null) "Online on Wi-Fi (${livePeer.ip})" else "Saved (${targetDevice.lastIp}:${targetDevice.lastPort})",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                        )
                    }
                    IconButton(onClick = {
                        disc.scanNow()
                        scope.launch {
                            val ok = engine.pingDevice(targetDevice)
                            if (!ok && livePeer != null) disc.removePeer(targetDevice.deviceId)
                            Toast.makeText(
                                ctx,
                                if (ok) "${targetDevice.deviceName} is reachable" else "${targetDevice.deviceName} is offline",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }) {
                        Icon(Icons.Rounded.Refresh, "Refresh connection")
                    }
                    Icon(Icons.Rounded.VerifiedUser, null, tint = StatusGreen)
                }
            }
        }

        // Quick Picker Grid
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PickerTile(
                    icon = Icons.AutoMirrored.Rounded.InsertDriveFile,
                    title = "Files",
                    subtitle = "Any document",
                    modifier = Modifier.weight(1f),
                    onClick = { Haptics.tap(view, settings); pickFiles.launch(arrayOf("*/*")) },
                )
                PickerTile(
                    icon = Icons.Rounded.PhotoLibrary,
                    title = "Photos & Video",
                    subtitle = "Gallery picker",
                    modifier = Modifier.weight(1f),
                    onClick = { Haptics.tap(view, settings); pickMedia.launch("*/*") },
                )
            }
        }
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PickerTile(
                    icon = Icons.Rounded.Folder,
                    title = "Folder",
                    subtitle = "Whole directory",
                    modifier = Modifier.weight(1f),
                    onClick = { Haptics.tap(view, settings); pickFolder.launch(null) },
                )
                PickerTile(
                    icon = Icons.Rounded.ContentPaste,
                    title = "Clipboard",
                    subtitle = "Send copied text",
                    modifier = Modifier.weight(1f),
                    onClick = {
                        Haptics.tap(view, settings)
                        val dev = targetDevice
                        if (dev == null) {
                            Toast.makeText(ctx, "Pair a PC first", Toast.LENGTH_SHORT).show()
                            return@PickerTile
                        }
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val clip = runCatching {
                            cm?.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString()
                        }.getOrNull().orEmpty()
                        if (clip.isBlank()) {
                            clipboardDraft = ""
                            showClipboardDialog = true
                            return@PickerTile
                        }
                        scope.launch {
                            runCatching { engine.sendClipboard(dev, clip) }
                                .onSuccess { Toast.makeText(ctx, "Clipboard sent to ${dev.deviceName}", Toast.LENGTH_SHORT).show() }
                                .onFailure { Toast.makeText(ctx, it.message ?: "Failed", Toast.LENGTH_LONG).show() }
                        }
                    },
                )
            }
        }

        // Staged Queue Card
        if (staged.isNotEmpty()) {
            item {
                val totalBytes = staged.sumOf { it.size }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(
                            "${staged.size} item(s) · ${SecurityUtils.formatBytes(totalBytes)}",
                            fontWeight = FontWeight.SemiBold,
                        )
                        TextButton(onClick = { staged = emptyList() }) { Text("Clear") }
                    }
                    staged.take(6).forEach { item ->
                        Text(
                            "• ${item.relPath} (${SecurityUtils.formatBytes(item.size)})",
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                        )
                    }
                    if (staged.size > 6) {
                        Text("… and ${staged.size - 6} more", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
                    }
                    Button(
                        enabled = targetDevice != null && !sending,
                        onClick = {
                            val dev = targetDevice ?: return@Button
                            val queue = staged
                            staged = emptyList()
                            sending = true
                            TransferService.ensureStarted(ctx)
                            scope.launch {
                                try {
                                    engine.sendItems(dev, queue)
                                    Toast.makeText(ctx, "Sent ${queue.size} file(s)", Toast.LENGTH_SHORT).show()
                                } catch (e: Exception) {
                                    Toast.makeText(ctx, e.message ?: "Send failed", Toast.LENGTH_LONG).show()
                                } finally {
                                    sending = false
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = StatusGreen, contentColor = Color.Black),
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.Send, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Send Encrypted", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // Active transfer card
        engine.activeProgress?.let { prog ->
            item {
                LaunchedEffect(prog.transferId, prog.status) {
                    if (prog.status == "completed" || prog.status == "cancelled") {
                        kotlinx.coroutines.delay(7000L)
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

    if (showClipboardDialog && targetDevice != null) {
        AlertDialog(
            onDismissRequest = { showClipboardDialog = false },
            title = { Text("Send Text to ${targetDevice.deviceName}") },
            text = {
                OutlinedTextField(
                    value = clipboardDraft,
                    onValueChange = { clipboardDraft = it },
                    placeholder = { Text("Type or paste text / link…") },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 5,
                )
            },
            confirmButton = {
                TextButton(
                    enabled = clipboardDraft.isNotBlank(),
                    onClick = {
                        val txt = clipboardDraft
                        showClipboardDialog = false
                        scope.launch {
                            runCatching { engine.sendClipboard(targetDevice, txt) }
                                .onSuccess { Toast.makeText(ctx, "Sent to ${targetDevice.deviceName}", Toast.LENGTH_SHORT).show() }
                                .onFailure { Toast.makeText(ctx, it.message ?: "Failed", Toast.LENGTH_LONG).show() }
                        }
                    },
                ) { Text("Send") }
            },
            dismissButton = { TextButton(onClick = { showClipboardDialog = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun PickerTile(
    icon: ImageVector,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Column(
        modifier
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surface)
            .clickable(onClick = onClick)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(26.dp))
        Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
        Text(subtitle, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
    }
}

@Composable
fun TransferProgressCard(
    p: TransferProgress,
    onCancel: () -> Unit,
    onDismiss: () -> Unit = {},
) {
    val ratio = if (p.totalBytes > 0L) (p.bytesDone.toFloat() / p.totalBytes).coerceIn(0f, 1f)
    else if (p.status == "completed") 1f else 0f
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val dir = if (p.direction == "sending") "Sending to" else "Receiving from"
            val pct = if (p.totalBytes > 0L) ((p.bytesDone * 100L) / p.totalBytes).toInt().coerceIn(0, 100) else 0
            val pctTag = if (p.status == "active" && p.totalBytes > 0L) " · $pct%" else ""
            Text(
                "$dir ${p.peerName} · ${p.status.replace('_', ' ')}$pctTag",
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
                IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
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
