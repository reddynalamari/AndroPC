package com.andropc.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.andropc.andropcApp
import com.andropc.appSettings
import com.andropc.data.Backup
import com.andropc.update.RELEASE_WORKFLOW_URL
import com.andropc.update.ReleaseInfo
import com.andropc.update.UpdateStatus

private fun plainNotes(md: String): String = md.lines()
    .map { it.trim().trimStart('#', '*', '-', ' ').replace("`", "").replace(Regex("https?://\\S+"), "").trim() }
    .filter { it.isNotEmpty() && !it.startsWith("Full Changelog") && !it.startsWith("What's Changed") }
    .take(6)
    .joinToString("\n")

private fun statusLine(s: UpdateStatus, installed: String): String = when (s) {
    UpdateStatus.Idle -> "Installed: v$installed"
    UpdateStatus.Checking -> "Checking GitHub…"
    UpdateStatus.UpToDate -> "You're up to date (v$installed)"
    is UpdateStatus.Available -> "${s.release.tag} is available"
    is UpdateStatus.Downloading -> "Downloading ${s.release.tag}… ${(s.progress * 100).toInt()}%"
    is UpdateStatus.Installing -> "Installing ${s.release.tag}…"
    is UpdateStatus.NeedsPermission -> "Allow installing from AndroPC, then tap Install again"
    is UpdateStatus.Error -> s.message
}

@Composable
fun UpdatePrompt() {
    val ctx = LocalContext.current
    val um = ctx.andropcApp.updates
    LaunchedEffect(Unit) { um.checkOnLaunch() }

    val release = um.prompt ?: return
    val busy = um.status is UpdateStatus.Downloading || um.status is UpdateStatus.Installing

    AlertDialog(
        onDismissRequest = { if (!busy) um.prompt = null },
        title = { Text("Update available") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("AndroPC ${release.tag} is ready. You have v${um.installedName}.")
                val notes = plainNotes(release.notes)
                if (notes.isNotEmpty()) Text(notes, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
                val s = um.status
                if (s is UpdateStatus.Downloading) LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton(enabled = !busy, onClick = { um.install(release) }) { Text("Install") } },
        dismissButton = {
            Row {
                TextButton(enabled = !busy, onClick = { um.prompt = null }) { Text("Later") }
                TextButton(enabled = !busy, onClick = { um.skip(release) }) { Text("Skip") }
            }
        },
    )
}

@Composable
fun UpdatesCard(onHistory: () -> Unit) {
    val ctx = LocalContext.current
    val um = ctx.andropcApp.updates
    val s = ctx.appSettings
    val status = um.status
    val busy = status is UpdateStatus.Checking || status is UpdateStatus.Downloading || status is UpdateStatus.Installing

    SettingsCard("Updates") {
        Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(statusLine(status, um.installedName), fontWeight = FontWeight.Medium)
            if (status is UpdateStatus.Downloading) LinearProgressIndicator(progress = { status.progress }, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (status is UpdateStatus.Available || status is UpdateStatus.NeedsPermission) {
                    val r = (status as? UpdateStatus.Available)?.release ?: (status as UpdateStatus.NeedsPermission).release
                    Button(enabled = !busy, onClick = { um.install(r) }) { Text("Install ${r.tag}") }
                }
                OutlinedButton(enabled = !busy, onClick = { um.check(manual = true) }) { Text("Check now") }
            }
        }
        SettingRow("Check on launch", "Checks GitHub Releases at most every 6 hours. Only update checks use internet.", s.updateAuto) { s.updateAuto = it }
        Row(
            Modifier.fillMaxWidth().clickable(onClick = onHistory).padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Version history", fontWeight = FontWeight.Medium)
                Text("View published releases or roll back.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
            }
            Icon(Icons.Rounded.ChevronRight, null)
        }
    }
}

@Composable
fun BackupCard() {
    val ctx = LocalContext.current
    val s = ctx.appSettings
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            val ok = Backup.writeToUri(ctx, uri, s)
            Toast.makeText(ctx, if (ok) "Backup saved" else "Could not save backup", Toast.LENGTH_SHORT).show()
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val ok = Backup.readFromUri(ctx, uri, s)
            Toast.makeText(ctx, if (ok) "Settings restored" else "Invalid backup file", Toast.LENGTH_SHORT).show()
        }
    }
    SettingsCard("Backup") {
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = { exportLauncher.launch("andropc-backup.json") }, modifier = Modifier.weight(1f)) {
                Text("Back up")
            }
            OutlinedButton(onClick = { importLauncher.launch(arrayOf("application/json")) }, modifier = Modifier.weight(1f)) {
                Text("Restore")
            }
        }
    }
}

@Composable
fun VersionHistoryScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val um = ctx.andropcApp.updates
    var rollbackTarget by remember { mutableStateOf<ReleaseInfo?>(null) }

    LaunchedEffect(Unit) { if (um.releases.isEmpty()) um.check(manual = true) }

    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
            Text("Version history", style = MaterialTheme.typography.titleMedium)
        }
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            um.releases.forEach { rel ->
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("${rel.tag} · ${rel.publishedAt}", fontWeight = FontWeight.SemiBold)
                        when {
                            um.isSame(rel.tag) -> Text("Installed", color = StatusGreen, fontSize = 12.sp)
                            um.isNewer(rel.tag) -> Button(onClick = { um.install(rel) }) { Text("Install") }
                            else -> OutlinedButton(onClick = { rollbackTarget = rel }) { Text("Rollback") }
                        }
                    }
                    val notes = plainNotes(rel.notes)
                    if (notes.isNotEmpty()) Text(notes, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
                }
            }
            if (um.releases.isEmpty()) {
                Text("No releases found yet on GitHub ($RELEASE_WORKFLOW_URL).", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
            }
        }
    }

    rollbackTarget?.let { rel ->
        AlertDialog(
            onDismissRequest = { rollbackTarget = null },
            title = { Text("Roll back to ${rel.tag}") },
            text = { Text("Android prevents installing an older APK over a newer one. Download ${rel.apkName} to Downloads, uninstall AndroPC, then open the downloaded APK.") },
            confirmButton = {
                TextButton(onClick = {
                    um.downloadToDownloads(rel)
                    um.uninstallSelf()
                    rollbackTarget = null
                }) { Text("Download & Uninstall") }
            },
            dismissButton = { TextButton(onClick = { rollbackTarget = null }) { Text("Cancel") } },
        )
    }
}
