package com.andropc.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.andropc.MainActivity
import com.andropc.andropcApp
import com.andropc.data.SecurityUtils
import com.andropc.net.TransferProgress

class TransferService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        ensureChannel()
        val notif = buildNotification("Ready on Wi-Fi", "Waiting for encrypted transfers on port ${andropcApp.transferEngine.listenPort}", null)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        return START_STICKY
    }

    fun updateNotification(p: TransferProgress) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val title = when (p.status) {
            "completed" -> "Transfer complete · ${p.peerName}"
            "failed" -> "Transfer failed · ${p.peerName}"
            "cancelled" -> "Transfer cancelled"
            "pending_approval" -> "Waiting for approval · ${p.peerName}"
            else -> "${if (p.direction == "sending") "Sending to" else "Receiving from"} ${p.peerName}"
        }
        val body = if (p.status == "active" && p.totalBytes > 0L) {
            val pct = ((p.bytesDone * 100L) / p.totalBytes).toInt().coerceIn(0, 100)
            "${p.currentFile} ($pct% · ${SecurityUtils.formatBytes(p.speedBps.toLong())}/s)"
        } else {
            p.error.ifEmpty { p.currentFile.ifEmpty { "Ready" } }
        }
        val pctVal = if (p.status == "active" && p.totalBytes > 0L) ((p.bytesDone * 100L) / p.totalBytes).toInt() else null
        nm.notify(NOTIF_ID, buildNotification(title, body, pctVal))
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "AndroPC Transfers", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shows background file transfer progress"
                }
            )
        }
    }

    private fun buildNotification(title: String, body: String, progressPct: Int?): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, TransferService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val b = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stopIntent).build())
        if (progressPct != null) {
            b.setProgress(100, progressPct, false)
        }
        return b.build()
    }

    companion object {
        private const val CHANNEL_ID = "andropc_transfers"
        private const val NOTIF_ID = 49502
        const val ACTION_STOP = "com.andropc.STOP_SERVICE"

        fun ensureStarted(context: Context) {
            val i = Intent(context, TransferService::class.java)
            context.startForegroundService(i)
        }
    }
}
