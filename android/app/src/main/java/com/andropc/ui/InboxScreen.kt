package com.andropc.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.andropc.andropcApp
import com.andropc.appSettings
import com.andropc.data.SecurityUtils
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@Composable
fun InboxScreen() {
    val ctx = LocalContext.current
    val app = ctx.andropcApp
    val settings = ctx.appSettings
    val store = app.trustedStore
    val engine = app.transferEngine
    val disc = app.discovery
    val scope = rememberCoroutineScope()

    var draftText by remember { mutableStateOf("") }
    val selectedDevice = store.getDevice(settings.selectedDeviceId) ?: store.devices.firstOrNull()
    val livePeer = selectedDevice?.let { dev -> disc.peers.firstOrNull { it.deviceId == dev.deviceId } }
    val targetDevice = if (selectedDevice != null && livePeer != null) {
        selectedDevice.copy(lastIp = livePeer.ip, lastPort = livePeer.port)
    } else selectedDevice

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Pending incoming approval banners
        items(engine.pendingOffers, key = { it.transferId }) { offer ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .border(2.dp, StatusOrange, RoundedCornerShape(18.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Incoming from ${offer.peer.deviceName}", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Text(
                    "${offer.fileCount} file(s) · ${SecurityUtils.formatBytes(offer.totalBytes)} (${offer.firstFileName})",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { offer.respond(true) },
                        colors = ButtonDefaults.buttonColors(containerColor = StatusGreen, contentColor = Color.Black),
                    ) { Text("Accept") }
                    OutlinedButton(onClick = { offer.respond(false) }) { Text("Decline") }
                }
            }
        }

        // Active transfer progress if any
        engine.activeProgress?.let { prog ->
            item {
                TransferProgressCard(prog, onCancel = { engine.cancelTransfer(prog.transferId) })
            }
        }

        // Send quick text/link to PC
        item {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Send Text or Link to PC", fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    value = draftText,
                    onValueChange = { draftText = it },
                    placeholder = { Text("Type or paste URL / snippet…") },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 4,
                )
                Button(
                    enabled = targetDevice != null && draftText.isNotBlank(),
                    onClick = {
                        val dev = targetDevice ?: return@Button
                        val msg = draftText
                        draftText = ""
                        scope.launch {
                            runCatching { engine.sendClipboard(dev, msg) }
                                .onSuccess { Toast.makeText(ctx, "Sent to ${dev.deviceName}", Toast.LENGTH_SHORT).show() }
                                .onFailure { Toast.makeText(ctx, it.message ?: "Failed", Toast.LENGTH_LONG).show() }
                        }
                    },
                    modifier = Modifier.align(Alignment.End),
                ) {
                    Text("Send Encrypted Text")
                }
            }
        }

        // Activity header
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Activity & Received Files", style = MaterialTheme.typography.titleMedium)
                if (store.history.isNotEmpty()) {
                    TextButton(onClick = { store.clearHistory() }) { Text("Clear") }
                }
            }
        }

        if (store.history.isEmpty()) {
            item {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(18.dp),
                ) {
                    Text("No transfers yet. Received files are saved in Downloads/AndroPC.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
                }
            }
        } else {
            items(store.history, key = { it.entryId }) { item ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        val dir = if (item.direction == "sent") "↗ To" else "↙ From"
                        Text(
                            "${item.title} ($dir ${item.peerName})",
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val ts = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(item.timestamp * 1000L))
                        Text("${item.detail} · $ts", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                        if (item.kind == "clipboard" && item.text.isNotEmpty()) {
                            Text(item.text, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    if (item.kind == "clipboard" && item.text.isNotEmpty()) {
                        OutlinedButton(onClick = {
                            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("AndroPC", item.text))
                            Toast.makeText(ctx, "Copied", Toast.LENGTH_SHORT).show()
                        }) { Text("Copy") }
                    } else if (item.uriOrPath.startsWith("content://")) {
                        OutlinedButton(onClick = {
                            runCatching {
                                ctx.startActivity(
                                    Intent(Intent.ACTION_VIEW)
                                        .setData(Uri.parse(item.uriOrPath))
                                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                                )
                            }.onFailure {
                                Toast.makeText(ctx, "Saved in Downloads/AndroPC", Toast.LENGTH_SHORT).show()
                            }
                        }) { Text("Open") }
                    }
                }
            }
        }
    }
}
