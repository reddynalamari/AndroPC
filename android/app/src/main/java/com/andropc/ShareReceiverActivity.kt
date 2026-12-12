package com.andropc

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.andropc.data.SecurityUtils
import com.andropc.net.TransferEngine
import com.andropc.service.TransferService
import com.andropc.ui.AndroPCTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ShareReceiverActivity : ComponentActivity() {
    private var sending by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uris = extractUris(intent)
        val sharedText = intent?.getStringExtra(Intent.EXTRA_TEXT)

        if (uris.isEmpty() && sharedText.isNullOrBlank()) {
            Toast.makeText(this, "Nothing to send", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val app = andropcApp
        val store = app.trustedStore
        val engine = app.transferEngine
        val disc = app.discovery

        setContent {
            AndroPCTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Column(
                        Modifier.fillMaxSize().padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Text("Send with AndroPC", style = MaterialTheme.typography.titleLarge)
                        val summary = if (uris.isNotEmpty()) "${uris.size} file(s) ready to send"
                        else "Text snippet (${sharedText?.length ?: 0} chars)"
                        Text(summary, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f))

                        if (sending) {
                            val prog = engine.activeProgress
                            if (prog != null) {
                                val pct = if (prog.totalBytes > 0L) ((prog.bytesDone * 100L) / prog.totalBytes).toInt().coerceIn(0, 100) else 0
                                val ratio = if (prog.totalBytes > 0L) (prog.bytesDone.toFloat() / prog.totalBytes).coerceIn(0f, 1f) else 0f
                                val speed = if (prog.speedBps > 1.0) " · ${SecurityUtils.formatBytes(prog.speedBps.toLong())}/s" else ""
                                val eta = if (prog.status == "active" && prog.speedBps > 1024.0 && prog.totalBytes > prog.bytesDone) {
                                    val sec = ((prog.totalBytes - prog.bytesDone) / prog.speedBps).toLong().coerceAtLeast(1L)
                                    if (sec < 60) " · ~${sec}s left" else " · ~${sec / 60}m ${sec % 60}s left"
                                } else ""
                                Text(
                                    "${prog.currentFile.ifEmpty { "Connecting…" }} ($pct%$speed$eta)",
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                LinearProgressIndicator(progress = { ratio }, modifier = Modifier.fillMaxWidth())
                                Text(
                                    "File ${prog.fileIndex}/${prog.fileCount} · ${SecurityUtils.formatBytes(prog.bytesDone)} / ${SecurityUtils.formatBytes(prog.totalBytes)}",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                                )
                                OutlinedButton(
                                    onClick = { engine.cancelTransfer(prog.transferId) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text("Cancel Transfer") }
                            } else {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    CircularProgressIndicator()
                                    Text("Staging files & connecting…")
                                }
                            }
                            Button(onClick = { finish() }, modifier = Modifier.fillMaxWidth()) {
                                Text("Continue in Background (Status Bar)")
                            }
                        } else if (store.devices.isEmpty()) {
                            Text("No paired PCs yet. Open AndroPC and scan your PC's QR code first.")
                            Button(onClick = {
                                startActivity(Intent(this@ShareReceiverActivity, MainActivity::class.java))
                                finish()
                            }) { Text("Open AndroPC") }
                        } else {
                            Text("Choose target PC:", fontWeight = FontWeight.SemiBold)
                            store.devices.forEach { dev ->
                                val live = disc.peers.firstOrNull { it.deviceId == dev.deviceId }
                                val target = if (live != null) dev.copy(lastIp = live.ip, lastPort = live.port) else dev
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(MaterialTheme.colorScheme.surface)
                                        .clickable {
                                            sending = true
                                            TransferService.ensureStarted(this@ShareReceiverActivity)
                                            app.appScope.launch {
                                                try {
                                                    if (uris.isNotEmpty()) {
                                                        val items = withContext(Dispatchers.IO) {
                                                            TransferEngine.stageUris(this@ShareReceiverActivity, uris)
                                                        }
                                                        engine.sendItems(target, items)
                                                    } else if (!sharedText.isNullOrBlank()) {
                                                        engine.sendClipboard(target, sharedText)
                                                    }
                                                    if (!isFinishing && !isDestroyed) {
                                                        Toast.makeText(this@ShareReceiverActivity, "Sent to ${target.deviceName}", Toast.LENGTH_SHORT).show()
                                                        finish()
                                                    }
                                                } catch (e: Exception) {
                                                    sending = false
                                                    if (!isFinishing && !isDestroyed) {
                                                        Toast.makeText(this@ShareReceiverActivity, e.message ?: "Send failed", Toast.LENGTH_LONG).show()
                                                    }
                                                }
                                            }
                                        }
                                        .padding(16.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column {
                                        Text(target.deviceName, fontWeight = FontWeight.SemiBold)
                                        Text("${target.lastIp}:${target.lastPort}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                                    }
                                    Text("Send", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                }
                            }
                        }

                        OutlinedButton(onClick = { finish() }, modifier = Modifier.fillMaxWidth()) {
                            Text("Cancel")
                        }
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun extractUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                val u = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                listOfNotNull(u)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
                } else {
                    intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
                }
            }
            else -> emptyList()
        }
    }
}
