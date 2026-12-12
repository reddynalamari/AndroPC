package com.andropc.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.andropc.andropcApp
import com.andropc.appSettings
import com.andropc.crypto.CryptoIdentity
import com.andropc.data.Accents
import com.andropc.service.OfferNotifier

@Composable
fun SettingsScreen(
    initialDeveloperOpen: Boolean = false,
    onReplayGuide: () -> Unit,
    onClose: () -> Unit,
) {
    val ctx = LocalContext.current
    val app = ctx.andropcApp
    val s = ctx.appSettings
    var showHistory by remember { mutableStateOf(false) }
    var showRotateConfirm by remember { mutableStateOf(false) }
    var showDeveloper by remember { mutableStateOf(initialDeveloperOpen) }
    var nameDraft by remember { mutableStateOf(s.deviceName) }
    var searchEnabled by remember { mutableStateOf(s.remoteSearchEnabled) }
    var searchScope by remember { mutableStateOf(s.remoteSearchScope) }
    var searchTreeLabel by remember { mutableStateOf(s.remoteSearchTreeLabel) }

    val pickSearchFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        if (treeUri != null) {
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            val label = DocumentFile.fromTreeUri(ctx, treeUri)?.name ?: "Selected Folder"
            s.remoteSearchTreeUri = treeUri.toString()
            s.remoteSearchTreeLabel = label
            s.remoteSearchScope = "folder"
            searchTreeLabel = label
            searchScope = "folder"
            Toast.makeText(ctx, "Search folder set: $label", Toast.LENGTH_SHORT).show()
        }
    }

    val requestMediaPerms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        val anyGranted = res.values.any { it }
        Toast.makeText(
            ctx,
            if (anyGranted) "MediaStore access granted" else "Media permission denied — you can still pick a folder",
            Toast.LENGTH_SHORT,
        ).show()
    }

    val requestNotifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        Toast.makeText(ctx, if (granted) "Notifications enabled" else "Notifications denied", Toast.LENGTH_SHORT).show()
    }

    if (showHistory) {
        VersionHistoryScreen(onBack = { showHistory = false })
        return
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
                Text("Settings", style = MaterialTheme.typography.titleLarge)
            }
        }

        item {
            SettingsCard("Security & Storage") {
                OutlinedTextField(
                    value = nameDraft,
                    onValueChange = { nameDraft = it.take(48) },
                    label = { Text("Phone name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = {
                        if (nameDraft.isNotBlank()) {
                            s.deviceName = nameDraft.trim()
                            Toast.makeText(ctx, "Saved", Toast.LENGTH_SHORT).show()
                        }
                    }) { Text("Save name") }
                }
                SettingRow("Ask before accepting new PCs", "Default policy for newly paired PCs. You can toggle Auto-accept per PC in Devices.", s.askBeforeAccept) {
                    s.askBeforeAccept = it
                }
                SettingRow("Auto-copy incoming text", "Automatically place received clipboard snippets onto your clipboard.", s.autoCopyClipboard) {
                    s.autoCopyClipboard = it
                }
                Text(
                    "Identity fingerprint: ${CryptoIdentity.formatFingerprint(app.transferEngine.identity.certSha256)}",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 6.dp),
                )
                Text(
                    "Received files are saved to Downloads/AndroPC after SHA-256 verification.",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
                )
                OutlinedButton(
                    onClick = { showRotateConfirm = true },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = StatusRed),
                ) { Text("Rotate Identity Keys") }
            }
        }

        item {
            SettingsCard("Remote Phone Search (from PC)") {
                SettingRow(
                    "Allow PC search requests",
                    "OFF by default. Every search and every file download requires your manual Allow tap via notification or popup.",
                    searchEnabled,
                ) { enabled ->
                    searchEnabled = enabled
                    s.remoteSearchEnabled = enabled
                }
                if (searchEnabled) {
                    Text(
                        "Search Scope",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
                        modifier = Modifier.padding(top = 6.dp),
                    )
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("folder" to "Picked Folder (Safest)", "mediastore" to "MediaStore Photos/DL").forEach { (key, label) ->
                            val active = searchScope == key
                            Box(
                                Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                                    .clickable {
                                        searchScope = key
                                        s.remoteSearchScope = key
                                    }
                                    .padding(vertical = 10.dp, horizontal = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(label, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = if (active) Color.White else MaterialTheme.colorScheme.onSurface)
                            }
                        }
                    }
                    if (searchScope == "folder") {
                        Text(
                            if (searchTreeLabel.isNotBlank()) "Allowed folder: $searchTreeLabel"
                            else "No folder selected yet — pick one explicit folder below.",
                            fontSize = 12.sp,
                            color = if (searchTreeLabel.isNotBlank()) StatusGreen else StatusOrange,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        OutlinedButton(
                            onClick = { pickSearchFolder.launch(null) },
                            modifier = Modifier.padding(top = 6.dp),
                        ) { Text(if (searchTreeLabel.isNotBlank()) "Change Search Folder" else "Pick Search Folder") }
                    } else {
                        val hasMedia = if (Build.VERSION.SDK_INT >= 33) {
                            ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED ||
                                ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
                        } else {
                            ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
                        }
                        Text(
                            if (hasMedia) "MediaStore access ready (Photos, Videos & App Downloads)."
                            else "Grant Photos & Videos access to search your MediaStore gallery from PC.",
                            fontSize = 12.sp,
                            color = if (hasMedia) StatusGreen else StatusOrange,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        if (!hasMedia) {
                            OutlinedButton(
                                onClick = {
                                    if (Build.VERSION.SDK_INT >= 33) {
                                        requestMediaPerms.launch(arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO))
                                    } else {
                                        requestMediaPerms.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE))
                                    }
                                },
                                modifier = Modifier.padding(top = 6.dp),
                            ) { Text("Grant Media Access") }
                        }
                    }
                }
            }
        }

        item {
            SettingsCard("Status Bar & Xiaomi Dynamic Island") {
                val islandStatus = OfferNotifier.hyperIslandStatus(ctx)
                Text(
                    islandStatus,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f),
                )
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (Build.VERSION.SDK_INT >= 33 &&
                        ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) {
                        Button(onClick = { requestNotifPerm.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                            Text("Allow Notifications")
                        }
                    }
                    OutlinedButton(onClick = {
                        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                            putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                        }
                        ctx.startActivity(intent)
                    }) { Text("System Notification Settings") }
                }
            }
        }

        item {
            SettingsCard("Appearance") {
                val themes = listOf("System", "Dark", "AMOLED", "Light")
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    themes.forEachIndexed { idx, label ->
                        val active = s.themeMode == idx
                        Box(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                                .clickable { s.themeMode = idx }
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(label, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = if (active) Color.White else MaterialTheme.colorScheme.onSurface)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Accents.forEachIndexed { idx, (_, hex) ->
                        val selected = s.accent == idx
                        Box(
                            Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(Color(hex))
                                .then(if (selected) Modifier.border(2.5.dp, MaterialTheme.colorScheme.onSurface, CircleShape) else Modifier)
                                .clickable { s.accent = idx },
                        )
                    }
                    if (Build.VERSION.SDK_INT >= 31) {
                        Text(
                            "Dynamic",
                            fontSize = 12.sp,
                            fontWeight = if (s.accent == -1) FontWeight.Bold else FontWeight.Normal,
                            color = if (s.accent == -1) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                            modifier = Modifier.clickable { s.accent = -1 }.padding(horizontal = 6.dp),
                        )
                    }
                }
                SettingRow("Keep screen awake", "Prevents sleep while AndroPC is visible.", s.keepAwake) { s.keepAwake = it }
            }
        }

        item { UpdatesCard(onHistory = { showHistory = true }) }
        item { BackupCard() }

        item {
            SettingsCard("Guides & About") {
                Row(Modifier.fillMaxWidth().clickable { onReplayGuide() }.padding(vertical = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Replay setup guide", fontWeight = FontWeight.Medium)
                    Text("Open", color = MaterialTheme.colorScheme.primary)
                }
                Text(
                    "AndroPC v${app.updates.installedName} · Apache 2.0 · Zero cloud, zero telemetry.",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                )
            }
        }

        item {
            SettingsCard("Developer options") {
                Row(
                    Modifier.fillMaxWidth().clickable { showDeveloper = !showDeveloper }.padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Diagnostics & live log", fontWeight = FontWeight.Medium)
                    Text(if (showDeveloper) "Hide" else "Show", color = MaterialTheme.colorScheme.primary)
                }
                if (showDeveloper) {
                    DeveloperSection()
                }
            }
        }
    }

    if (showRotateConfirm) {
        AlertDialog(
            onDismissRequest = { showRotateConfirm = false },
            title = { Text("Rotate Identity Keys?") },
            text = { Text("This generates a new TLS certificate and revokes all paired PCs. You will need to re-scan the QR code on each PC.") },
            confirmButton = {
                TextButton(onClick = {
                    app.rotateIdentityKeys()
                    showRotateConfirm = false
                    Toast.makeText(ctx, "Keys rotated", Toast.LENGTH_SHORT).show()
                }) { Text("Rotate", color = StatusRed) }
            },
            dismissButton = { TextButton(onClick = { showRotateConfirm = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun DeveloperSection() {
    val ctx = LocalContext.current
    val app = ctx.andropcApp
    val engine = app.transferEngine
    val disc = app.discovery
    val localIps = remember(engine.log.size) { disc.localIpv4Addresses() }
    val report = remember(engine.log, disc.peers.size, localIps) {
        engine.diagnostics(localIps, disc.peers.size) +
            "\n--- Log ---\n" +
            engine.log.joinToString("\n").ifEmpty { "(empty)" }
    }

    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("AndroPC log", report))
            Toast.makeText(ctx, "Copied", Toast.LENGTH_SHORT).show()
        }) { Text("Copy all") }
        OutlinedButton(onClick = {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, report)
            ctx.startActivity(Intent.createChooser(send, "Share log"))
        }) { Text("Share") }
        OutlinedButton(onClick = { engine.clearLog() }) { Text("Clear") }
    }
    OutlinedButton(
        onClick = {
            engine.restartServer()
            disc.scanNow()
            Toast.makeText(ctx, "Server & scan restarted", Toast.LENGTH_SHORT).show()
        },
        modifier = Modifier.padding(bottom = 8.dp),
    ) { Text("Restart server & scan") }

    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(12.dp),
    ) {
        SelectionContainer {
            Text(report, fontSize = 11.sp, fontFamily = FontFamily.Monospace, lineHeight = 15.sp)
        }
    }
}

@Composable
fun SettingsCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(bottom = 4.dp))
        content()
    }
}

@Composable
fun SettingRow(title: String, subtitle: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium, fontSize = 14.sp)
            Text(subtitle, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
