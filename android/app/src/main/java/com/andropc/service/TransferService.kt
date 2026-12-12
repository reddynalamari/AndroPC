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
import com.andropc.net.IncomingOffer
import com.andropc.net.TransferProgress
import java.util.concurrent.atomic.AtomicInteger

object OfferNotifier {
    private const val OFFERS_CHANNEL = "andropc_offers"
    private const val PROGRESS_CHANNEL = "andropc_transfers"
    private val nextClipId = AtomicInteger(50_000)

    fun offerNotifId(transferId: String): Int = 60_000 + (transferId.hashCode() and 0x7FFF)

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(PROGRESS_CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(PROGRESS_CHANNEL, "AndroPC Transfers", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Background transfer progress"
                }
            )
        }
        if (nm.getNotificationChannel(OFFERS_CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(OFFERS_CHANNEL, "Incoming Files & Text", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Alerts with Accept/Decline actions for incoming files and copied text"
                }
            )
        }
    }

    fun showIncomingOffer(context: Context, offer: IncomingOffer) {
        ensureChannels(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val nid = offerNotifId(offer.transferId)

        val openIntent = PendingIntent.getActivity(
            context,
            nid,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val acceptIntent = PendingIntent.getBroadcast(
            context,
            nid + 1,
            Intent(context, TransferActionReceiver::class.java)
                .setAction(TransferActionReceiver.ACTION_ACCEPT)
                .putExtra(TransferActionReceiver.EXTRA_TRANSFER_ID, offer.transferId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val declineIntent = PendingIntent.getBroadcast(
            context,
            nid + 2,
            Intent(context, TransferActionReceiver::class.java)
                .setAction(TransferActionReceiver.ACTION_DECLINE)
                .putExtra(TransferActionReceiver.EXTRA_TRANSFER_ID, offer.transferId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val notif = Notification.Builder(context, OFFERS_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Incoming from ${offer.peer.deviceName}")
            .setContentText("${offer.fileCount} file(s) · ${SecurityUtils.formatBytes(offer.totalBytes)} (${offer.firstFileName})")
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .addAction(Notification.Action.Builder(null, "Accept", acceptIntent).build())
            .addAction(Notification.Action.Builder(null, "Decline", declineIntent).build())
            .build()

        nm.notify(nid, notif)
    }

    fun dismissOffer(context: Context, transferId: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.cancel(offerNotifId(transferId))
    }

    fun showClipboardReceived(context: Context, fromName: String, text: String) {
        ensureChannels(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val nid = nextClipId.incrementAndGet()
        val copyIntent = PendingIntent.getBroadcast(
            context,
            nid,
            Intent(context, TransferActionReceiver::class.java)
                .setAction(TransferActionReceiver.ACTION_COPY_CLIPBOARD)
                .putExtra(TransferActionReceiver.EXTRA_CLIPBOARD_TEXT, text.take(4096))
                .putExtra(TransferActionReceiver.EXTRA_NOTIF_ID, nid),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val openIntent = PendingIntent.getActivity(
            context,
            nid + 1,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notif = Notification.Builder(context, OFFERS_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("Text from $fromName")
            .setContentText(text.take(140))
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .addAction(Notification.Action.Builder(null, "Copy", copyIntent).build())
            .build()
        nm.notify(nid, notif)
    }

    fun showProgressNotification(context: Context, p: TransferProgress) {
        ensureChannels(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (p.status == "completed" || p.status == "failed" || p.status == "cancelled") {
            val title = when (p.status) {
                "completed" -> if (p.direction == "receiving") "Saved from ${p.peerName}" else "Sent to ${p.peerName}"
                "cancelled" -> "Transfer cancelled"
                else -> "Transfer failed · ${p.peerName}"
            }
            val doneNotif = Notification.Builder(context, OFFERS_CHANNEL)
                .setSmallIcon(if (p.status == "completed") android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
                .setContentTitle(title)
                .setContentText(p.error.ifEmpty { p.currentFile })
                .setAutoCancel(true)
                .build()
            nm.notify(49_503, doneNotif)
            // Restore idle foreground notification
            val idle = TransferService.buildForegroundNotification(
                context,
                "Ready on Wi-Fi",
                "Listening on port ${context.andropcApp.transferEngine.listenPort}",
                null,
                null,
            )
            nm.notify(TransferService.NOTIF_ID, idle)
            return
        }

        val title = "${if (p.direction == "sending") "Sending to" else "Receiving from"} ${p.peerName}"
        val body = if (p.status == "active" && p.totalBytes > 0L) {
            val pct = ((p.bytesDone * 100L) / p.totalBytes).toInt().coerceIn(0, 100)
            "${p.currentFile} ($pct% · ${SecurityUtils.formatBytes(p.speedBps.toLong())}/s)"
        } else {
            p.currentFile.ifEmpty { "Connecting…" }
        }
        val pctVal = if (p.status == "active" && p.totalBytes > 0L) ((p.bytesDone * 100L) / p.totalBytes).toInt() else null
        nm.notify(
            TransferService.NOTIF_ID,
            TransferService.buildForegroundNotification(context, title, body, pctVal, p.transferId),
        )
    }
}

class TransferService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        OfferNotifier.ensureChannels(this)
        val notif = buildForegroundNotification(
            this,
            "Ready on Wi-Fi",
            "Listening on port ${andropcApp.transferEngine.listenPort}",
            null,
            null,
        )
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        return START_STICKY
    }

    companion object {
        const val CHANNEL_ID = "andropc_transfers"
        const val NOTIF_ID = 49502
        const val ACTION_STOP = "com.andropc.STOP_SERVICE"

        fun buildForegroundNotification(
            context: Context,
            title: String,
            body: String,
            progressPct: Int?,
            activeTransferId: String?,
        ): Notification {
            val openIntent = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val stopIntent = PendingIntent.getService(
                context, 1,
                Intent(context, TransferService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE,
            )
            val b = Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentTitle(title)
                .setContentText(body)
                .setContentIntent(openIntent)
                .setOngoing(true)
            if (activeTransferId != null) {
                val cancelIntent = PendingIntent.getBroadcast(
                    context,
                    2,
                    Intent(context, TransferActionReceiver::class.java)
                        .setAction(TransferActionReceiver.ACTION_CANCEL_TRANSFER)
                        .putExtra(TransferActionReceiver.EXTRA_TRANSFER_ID, activeTransferId),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                b.addAction(Notification.Action.Builder(null, "Cancel", cancelIntent).build())
            } else {
                b.addAction(Notification.Action.Builder(null, "Stop", stopIntent).build())
            }
            if (progressPct != null) {
                b.setProgress(100, progressPct, false)
            }
            return b.build()
        }

        fun ensureStarted(context: Context) {
            val i = Intent(context, TransferService::class.java)
            context.startForegroundService(i)
        }
    }
}
