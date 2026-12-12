package com.andropc.ui

import android.widget.Toast
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.andropc.andropcApp
import com.andropc.appSettings
import com.andropc.crypto.CryptoIdentity
import com.andropc.data.TrustedDevice
import com.andropc.net.DiscoveredPeer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun DevicesScreen(onOpenScanner: () -> Unit) {
    val ctx = LocalContext.current
    val view = LocalView.current
    val app = ctx.andropcApp
    val settings = ctx.appSettings
    val engine = app.transferEngine
    val store = app.trustedStore
    val disc = app.discovery
    val scope = rememberCoroutineScope()

    var showManualDialog by remember { mutableStateOf(false) }
    var pinPromptState by remember { mutableStateOf<Triple<String, String, CompletableDeferred<String?>>?>(null) }
    var pairingBusy by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }

    LaunchedEffect(engine.pairingPin) {
        while (engine.isPairingOpen()) {
            delay(1000L)
            tick++
        }
    }

    val localIps = remember(tick) { disc.localIpv4Addresses() }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Hero QR Scan Card
        item {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .border(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f), RoundedCornerShape(20.dp))
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(
                        Modifier
                            .size(46.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.QrCodeScanner, null, tint = MaterialTheme.colorScheme.primary)
                    }
                    Column(Modifier.weight(1f)) {
                        Text("Pair with Windows PC", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Scan the QR code displayed in AndroPC on your PC for instant encrypted connection.",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.68f),
                        )
                    }
                }
                Button(
                    onClick = {
                        Haptics.tap(view, settings)
                        onOpenScanner()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Icon(Icons.Rounded.QrCodeScanner, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Scan PC QR Code")
                }
            }
        }

        // This Phone Card
        item {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("This Phone: ${settings.deviceName}", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Text(
                    "IP: ${localIps.firstOrNull() ?: "Not on Wi-Fi"}  ·  Port ${engine.listenPort}",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.68f),
                )
                Text(
                    "Identity: ${CryptoIdentity.formatFingerprint(engine.identity.certSha256)}",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary,
                )
                val rem = engine.pairingRemainingSeconds()
                if (rem > 0 && engine.pairingPin != null) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column {
                            Text("PIN: ${engine.pairingPin}", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 20.sp, color = StatusGreen)
                            Text("Expires in ${rem}s", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                        }
                        TextButton(onClick = { engine.closePairing(); disc.scanNow() }) { Text("Close") }
                    }
                } else {
                    OutlinedButton(
                        onClick = {
                            Haptics.tap(view, settings)
                            engine.openPairing()
                            disc.scanNow()
                        },
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("Show 6-Digit Pairing PIN")
                    }
                }
            }
        }

        // Nearby PCs header
        item {
            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("Nearby PCs", style = MaterialTheme.typography.titleMedium)
                Row {
                    IconButton(onClick = { disc.scanNow() }) {
                        Icon(Icons.Rounded.Refresh, "Scan")
                    }
                    OutlinedButton(onClick = { showManualDialog = true }) {
                        Icon(Icons.Rounded.Link, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Add IP")
                    }
                }
            }
        }

        if (disc.peers.isEmpty()) {
            item {
                ScanningPlaceholderCard()
            }
        } else {
            items(disc.peers, key = { "peer_${it.deviceId}" }) { peer ->
                val isPaired = store.getDevice(peer.deviceId) != null
                PeerCard(peer = peer, isPaired = isPaired, busy = pairingBusy) {
                    pairingBusy = true
                    scope.launch {
                        try {
                            val dev = engine.pairManual(peer.ip, peer.port, peer.certSha256) { name, safety ->
                                val d = CompletableDeferred<String?>()
                                pinPromptState = Triple(name, safety, d)
                                d.await()
                            }
                            Toast.makeText(ctx, "Paired with ${dev.deviceName}", Toast.LENGTH_SHORT).show()
                        } catch (e: Exception) {
                            engine.appendLog("Peer pair failed: ${e.javaClass.simpleName}: ${e.message}")
                            if (e.message?.contains("cancelled", true) != true) {
                                Toast.makeText(ctx, e.message ?: "Pairing failed", Toast.LENGTH_LONG).show()
                            }
                        } finally {
                            pinPromptState = null
                            pairingBusy = false
                        }
                    }
                }
            }
        }

        // Trusted Paired PCs
        item {
            Text("Trusted Paired PCs", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 6.dp))
        }

        if (store.devices.isEmpty()) {
            item {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(18.dp),
                ) {
                    Text(
                        "No paired PCs yet. Scan the QR code on your Windows PC to get started.",
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                        fontSize = 13.sp,
                    )
                }
            }
        } else {
            items(store.devices, key = { "trusted_${it.deviceId}" }) { dev ->
                TrustedDeviceCard(
                    dev = dev,
                    localCert = engine.identity.certSha256,
                    onToggleAuto = { checked -> store.upsertDevice(dev.copy(autoAccept = checked)) },
                    onUnpair = { store.removeDevice(dev.deviceId) },
                )
            }
        }
    }

    if (showManualDialog) {
        ManualIpDialog(
            onDismiss = { showManualDialog = false },
            onPair = { ip, port ->
                showManualDialog = false
                pairingBusy = true
                scope.launch {
                    try {
                        val dev = engine.pairManual(ip, port, null) { name, safety ->
                            val d = CompletableDeferred<String?>()
                            pinPromptState = Triple(name, safety, d)
                            d.await()
                        }
                        Toast.makeText(ctx, "Paired with ${dev.deviceName}", Toast.LENGTH_SHORT).show()
                    } catch (e: Exception) {
                        engine.appendLog("Manual pair failed ($ip:$port): ${e.javaClass.simpleName}: ${e.message}")
                        if (e.message?.contains("cancelled", true) != true) {
                            Toast.makeText(ctx, e.message ?: "Pairing failed", Toast.LENGTH_LONG).show()
                        }
                    } finally {
                        pinPromptState = null
                        pairingBusy = false
                    }
                }
            },
        )
    }

    pinPromptState?.let { (peerName, safetyCode, deferred) ->
        PinEntryDialog(
            peerName = peerName,
            safetyCode = safetyCode,
            onSubmit = { pin -> if (!deferred.isCompleted) deferred.complete(pin) },
            onCancel = { if (!deferred.isCompleted) deferred.complete(null) },
        )
    }
}

@Composable
private fun ScanningPlaceholderCard() {
    val inf = rememberInfiniteTransition(label = "scan")
    val angle by inf.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(1800, easing = LinearEasing), RepeatMode.Restart),
        label = "rot",
    )
    val accent = MaterialTheme.colorScheme.primary
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Canvas(Modifier.size(26.dp)) {
            drawArc(accent, startAngle = angle, sweepAngle = 240f, useCenter = false, style = Stroke(3.dp.toPx(), cap = StrokeCap.Round))
        }
        Text(
            "Listening on Wi-Fi… Open AndroPC on your Windows PC or tap Scan PC QR Code above.",
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.68f),
        )
    }
}

@Composable
private fun PeerCard(peer: DiscoveredPeer, isPaired: Boolean, busy: Boolean, onPair: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Rounded.Computer, null, tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f)) {
            Text(peer.deviceName, fontWeight = FontWeight.SemiBold)
            Text(
                "${peer.ip}:${peer.port}  ·  ${if (peer.pairingOpen) "Pairing Open" else "Online"}",
                fontSize = 12.sp,
                color = if (peer.pairingOpen) StatusGreen else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
            )
        }
        if (busy) {
            CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
        } else {
            Button(onClick = onPair) { Text(if (isPaired) "Re-pair" else "Pair") }
        }
    }
}

@Composable
private fun TrustedDeviceCard(
    dev: TrustedDevice,
    localCert: String,
    onToggleAuto: (Boolean) -> Unit,
    onUnpair: () -> Unit,
) {
    val safety = remember(dev.certSha256, localCert) { CryptoIdentity.computeSafetyCode(localCert, dev.certSha256) }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Rounded.VerifiedUser, null, tint = StatusGreen)
            Column(Modifier.weight(1f)) {
                Text(dev.deviceName, fontWeight = FontWeight.SemiBold)
                Text("${dev.lastIp}:${dev.lastPort}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
            }
            IconButton(onClick = onUnpair) {
                Icon(Icons.Rounded.DeleteOutline, "Unpair", tint = StatusRed)
            }
        }
        Text("Safety Code: $safety", fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Auto-accept files from this PC", fontSize = 13.sp)
            Switch(checked = dev.autoAccept, onCheckedChange = onToggleAuto)
        }
    }
}

@Composable
private fun PinEntryDialog(
    peerName: String,
    safetyCode: String,
    onSubmit: (String) -> Unit,
    onCancel: () -> Unit,
) {
    var pin by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Pair with $peerName") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Confirm the Safety Code matches your PC, then enter the 6-digit PIN:", fontSize = 13.sp)
                Text(
                    "Safety: $safetyCode",
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = StatusGreen,
                    fontSize = 13.sp,
                )
                OutlinedTextField(
                    value = pin,
                    onValueChange = { if (it.length <= 6 && it.all(Char::isDigit)) pin = it },
                    label = { Text("6-digit PIN") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = pin.length == 6, onClick = { onSubmit(pin) }) { Text("Pair") }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text("Cancel") }
        },
    )
}

@Composable
private fun ManualIpDialog(onDismiss: () -> Unit, onPair: (String, Int) -> Unit) {
    var ip by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("49502") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Pair by IP Address") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(value = ip, onValueChange = { ip = it }, label = { Text("PC IP Address") }, singleLine = true)
                OutlinedTextField(
                    value = port,
                    onValueChange = { if (it.all(Char::isDigit)) port = it },
                    label = { Text("Port") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            }
        },
        confirmButton = {
            val p = port.toIntOrNull()
            TextButton(enabled = ip.isNotBlank() && p != null && p in 1024..65535, onClick = { onPair(ip.trim(), p!!) }) {
                Text("Connect")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
