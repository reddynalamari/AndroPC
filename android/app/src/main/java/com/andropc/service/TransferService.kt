package com.andropc.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.andropc.MainActivity
import com.andropc.R
import com.andropc.andropcApp
import com.andropc.data.SecurityUtils
import com.andropc.net.IncomingOffer
import com.andropc.net.PendingPullRequest
import com.andropc.net.PendingSearchRequest
import com.andropc.net.TransferProgress
import io.github.d4viddf.hyperisland_kit.HyperIslandNotification
import io.github.d4viddf.hyperisland_kit.HyperPicture
import io.github.d4viddf.hyperisland_kit.models.ImageTextInfoLeft
import io.github.d4viddf.hyperisland_kit.models.PicInfo
import io.github.d4viddf.hyperisland_kit.models.TextInfo
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

object OfferNotifier {
    private const val OFFERS_CHANNEL = "andropc_offers"
    private const val PROGRESS_CHANNEL = "andropc_transfers"
    private const val ACTIVE_TRANSFER_CHANNEL = "andropc_active_transfers_v2"
    private val nextClipId = AtomicInteger(50_000)
    private val lastProgressPostMs = AtomicLong(0L)
    private var lastTransferId: String = ""
    private var lastFileIndex: Int = -1
    private var lastStatus: String = ""

    fun offerNotifId(transferId: String): Int = 60_000 + ((transferId.hashCode() and 0x1FFF) * 4)
    fun searchNotifId(requestId: String): Int = 70_000 + ((requestId.hashCode() and 0x1FFF) * 4)
    fun pullNotifId(requestId: String): Int = 80_000 + ((requestId.hashCode() and 0x1FFF) * 4)

    fun isXiaomiFamily(): Boolean {
        val m = Build.MANUFACTURER.lowercase()
        val b = Build.BRAND.lowercase()
        return m.contains("xiaomi") || b.contains("xiaomi") || b.contains("redmi") || b.contains("poco")
    }

    fun hyperIslandStatus(context: Context): String {
        val nm = context.getSystemService(NotificationManager::class.java)
        val notifOk = nm?.areNotificationsEnabled() ?: true
        if (!notifOk) return "Notifications are blocked — enable them to see status bar & island stats."
        val promotedOk = if (Build.VERSION.SDK_INT >= 36) {
            runCatching { nm?.canPostPromotedNotifications() == true }.getOrDefault(false)
        } else null
        if (isXiaomiFamily()) {
            val supported = runCatching { HyperIslandNotification.isSupported(context) }.getOrDefault(false)
            return if (supported) {
                "Xiaomi HyperIsland active (Dynamic Island + status bar live stats)."
            } else {
                "Xiaomi HyperIsland waiting for permission — enable Live / Focus notifications for AndroPC in System Settings."
            }
        }
        return if (promotedOk == true) {
            "Android Live Updates active in status bar."
        } else {
            "Status bar live progress notifications enabled."
        }
    }

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(PROGRESS_CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(PROGRESS_CHANNEL, "AndroPC Background Listener", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Keeps Wi-Fi file sharing ready"
                }
            )
        }
        if (nm.getNotificationChannel(ACTIVE_TRANSFER_CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(ACTIVE_TRANSFER_CHANNEL, "Live Transfer Progress", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Shows live transfer speed, percentage, status bar progress, and Xiaomi HyperIsland updates"
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
            )
        }
        if (nm.getNotificationChannel(OFFERS_CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(OFFERS_CHANNEL, "Incoming Files & Approvals", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Alerts with Accept/Decline actions for incoming files, remote search, and copied text"
                }
            )
        }
    }

    private fun formatEta(bytesDone: Long, totalBytes: Long, speedBps: Double): String {
        if (speedBps <= 1024.0 || totalBytes <= bytesDone) return ""
        val sec = ((totalBytes - bytesDone) / speedBps).toLong().coerceAtLeast(1L)
        return when {
            sec < 60 -> " · ~${sec}s left"
            sec < 3600 -> " · ~${sec / 60}m ${sec % 60}s left"
            else -> " · ~${sec / 3600}h ${(sec % 3600) / 60}m left"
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

    fun showSearchRequest(context: Context, req: PendingSearchRequest) {
        ensureChannels(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val nid = searchNotifId(req.requestId)
        val openIntent = PendingIntent.getActivity(
            context,
            nid,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val allowIntent = PendingIntent.getBroadcast(
            context,
            nid + 1,
            Intent(context, TransferActionReceiver::class.java)
                .setAction(TransferActionReceiver.ACTION_ALLOW_SEARCH)
                .putExtra(TransferActionReceiver.EXTRA_REQUEST_ID, req.requestId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val denyIntent = PendingIntent.getBroadcast(
            context,
            nid + 2,
            Intent(context, TransferActionReceiver::class.java)
                .setAction(TransferActionReceiver.ACTION_DENY_SEARCH)
                .putExtra(TransferActionReceiver.EXTRA_REQUEST_ID, req.requestId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val body = "Query: \"${req.query}\" · Scope: ${req.scopeLabel}"
        val notif = NotificationCompat.Builder(context, OFFERS_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle("${req.peer.deviceName} wants to search your phone")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setContentIntent(openIntent)
            .setTimeoutAfter(60_000L)
            .setAutoCancel(true)
            .addAction(0, "Allow Once", allowIntent)
            .addAction(0, "Deny", denyIntent)
            .build()
        nm.notify(nid, notif)
    }

    fun dismissSearchRequest(context: Context, requestId: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.cancel(searchNotifId(requestId))
    }

    fun showPullRequest(context: Context, req: PendingPullRequest) {
        ensureChannels(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val nid = pullNotifId(req.requestId)
        val openIntent = PendingIntent.getActivity(
            context,
            nid,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val allowIntent = PendingIntent.getBroadcast(
            context,
            nid + 1,
            Intent(context, TransferActionReceiver::class.java)
                .setAction(TransferActionReceiver.ACTION_ALLOW_PULL)
                .putExtra(TransferActionReceiver.EXTRA_REQUEST_ID, req.requestId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val denyIntent = PendingIntent.getBroadcast(
            context,
            nid + 2,
            Intent(context, TransferActionReceiver::class.java)
                .setAction(TransferActionReceiver.ACTION_DENY_PULL)
                .putExtra(TransferActionReceiver.EXTRA_REQUEST_ID, req.requestId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val first = req.items.firstOrNull()?.name ?: "file"
        val summary = "${req.items.size} file(s) · ${SecurityUtils.formatBytes(req.totalBytes)} ($first)"
        val notif = NotificationCompat.Builder(context, OFFERS_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("${req.peer.deviceName} requests to download")
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setContentIntent(openIntent)
            .setTimeoutAfter(60_000L)
            .setAutoCancel(true)
            .addAction(0, "Allow Send", allowIntent)
            .addAction(0, "Deny", denyIntent)
            .build()
        nm.notify(nid, notif)
    }

    fun dismissPullRequest(context: Context, requestId: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.cancel(pullNotifId(requestId))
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
            lastTransferId = ""
            lastFileIndex = -1
            lastStatus = ""
            lastProgressPostMs.set(0L)
            nm.cancel(TransferService.ACTIVE_PROGRESS_NOTIF_ID)

            val title = when (p.status) {
                "completed" -> if (p.direction == "receiving") "Saved from ${p.peerName}" else "Sent to ${p.peerName}"
                "cancelled" -> "Transfer cancelled"
                else -> "Transfer failed · ${p.peerName}"
            }
            val speedSummary = if (p.status == "completed" && p.speedBps > 1.0 && p.totalBytes > 0L) {
                "${p.currentFile} · ${SecurityUtils.formatBytes(p.totalBytes)} at ${SecurityUtils.formatBytes(p.speedBps.toLong())}/s"
            } else {
                p.error.ifEmpty { p.currentFile }
            }
            val doneBuilder = NotificationCompat.Builder(context, OFFERS_CHANNEL)
                .setSmallIcon(if (p.status == "completed") android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
                .setContentTitle(title)
                .setContentText(speedSummary)
                .setStyle(NotificationCompat.BigTextStyle().bigText(speedSummary))
                .setAutoCancel(true)
            runCatching {
                if (isXiaomiFamily() || HyperIslandNotification.isSupported(context)) {
                    val pic = HyperPicture("andropc_done", context, R.drawable.ic_launcher_foreground)
                    val hyper = HyperIslandNotification.Builder(context, "andropc_transfer", title)
                        .setTimeout(5000L)
                        .setEnableFloat(true)
                        .setBaseInfo(
                            title = title,
                            content = speedSummary,
                            subTitle = p.peerName,
                            pictureKey = "andropc_done",
                        )
                        .setBigIslandInfo(
                            left = ImageTextInfoLeft(
                                type = 1,
                                picInfo = PicInfo(type = 1, pic = "andropc_done"),
                                textInfo = TextInfo(
                                    title = if (p.status == "completed") "Done" else p.status.replaceFirstChar { it.uppercase() },
                                    content = SecurityUtils.formatBytes(p.totalBytes),
                                ),
                            ),
                        )
                        .setSmallIsland("andropc_done")
                        .addPicture(pic)
                    doneBuilder.addExtras(hyper.buildResourceBundle())
                    doneBuilder.addExtras(Bundle().apply { putString("miui.focus.param", hyper.buildJsonParam()) })
                }
            }
            nm.notify(49_503, doneBuilder.build())
            return
        }

        val now = System.currentTimeMillis()
        val stateChanged = p.transferId != lastTransferId || p.fileIndex != lastFileIndex || p.status != lastStatus
        val prevPost = lastProgressPostMs.get()
        if (!stateChanged && now - prevPost < 250L) {
            return
        }
        lastTransferId = p.transferId
        lastFileIndex = p.fileIndex
        lastStatus = p.status
        lastProgressPostMs.set(now)

        val isSending = p.direction == "sending"
        val dirLabel = if (isSending) "Sending to" else "Receiving from"
        val pct = if (p.totalBytes > 0L) ((p.bytesDone * 100L) / p.totalBytes).toInt().coerceIn(0, 100) else 0
        val speedStr = if (p.speedBps > 1.0) "${SecurityUtils.formatBytes(p.speedBps.toLong())}/s" else "Connecting…"
        val eta = if (p.status == "active") formatEta(p.bytesDone, p.totalBytes, p.speedBps) else ""
        val bytesLine = "${SecurityUtils.formatBytes(p.bytesDone)} / ${SecurityUtils.formatBytes(p.totalBytes)}"

        val title = if (p.status == "pending_approval") {
            "Waiting for ${p.peerName} to accept"
        } else {
            "$dirLabel ${p.peerName} · $pct%"
        }
        val shortLine = if (p.status == "active") {
            "${p.currentFile} (${p.fileIndex}/${p.fileCount}) · $speedStr$eta"
        } else {
            "${p.fileCount} file(s) · ${SecurityUtils.formatBytes(p.totalBytes)}"
        }
        val expandedLine = "$shortLine\n$bytesLine"

        val openIntent = PendingIntent.getActivity(
            context,
            49_504,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val cancelIntent = PendingIntent.getBroadcast(
            context,
            49_505,
            Intent(context, TransferActionReceiver::class.java)
                .setAction(TransferActionReceiver.ACTION_CANCEL_TRANSFER)
                .putExtra(TransferActionReceiver.EXTRA_TRANSFER_ID, p.transferId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val nb = NotificationCompat.Builder(context, ACTIVE_TRANSFER_CHANNEL)
            .setSmallIcon(if (isSending) android.R.drawable.stat_sys_upload else android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(shortLine)
            .setSubText("$pct% · $speedStr")
            .setStyle(
                if (Build.VERSION.SDK_INT >= 36 && p.status == "active") {
                    NotificationCompat.ProgressStyle()
                        .setStyledByProgress(true)
                        .setProgress(pct)
                        .addProgressSegment(
                            NotificationCompat.ProgressStyle.Segment(100).setColor(Color.parseColor("#00C896"))
                        )
                } else {
                    NotificationCompat.BigTextStyle().bigText(expandedLine)
                }
            )
            .setProgress(100, pct, p.status == "pending_approval")
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(true)
            .setContentIntent(openIntent)
            .addAction(0, "Cancel", cancelIntent)

        runCatching {
            nb.setRequestPromotedOngoing(true)
        }

        // Xiaomi HyperOS / HyperOS 3+ HyperIsland (Xiaomi 17 Dynamic Island) integration
        runCatching {
            if (HyperIslandNotification.isSupported(context)) {
                val picKey = "andropc_app"
                val appPic = HyperPicture(picKey, context, R.drawable.ic_launcher_foreground)
                val islandRightText = if (p.status == "active") "$pct% · $speedStr" else "Pending"
                val hyper = HyperIslandNotification.Builder(context, "andropc_transfer", "$pct% · $speedStr")
                    .setEnableFloat(stateChanged && (p.fileIndex <= 1))
                    .setShowNotification(true)
                    .setBaseInfo(
                        title = title,
                        content = shortLine,
                        subTitle = "${p.fileIndex}/${p.fileCount} · $bytesLine",
                        extraTitle = if (p.status == "active") "$pct%" else "",
                        pictureKey = picKey,
                    )
                    .setProgressBar(
                        progress = pct,
                        color = "#00C896",
                        colorEnd = "#6C63FF",
                    )
                    .setSmallIslandCircularProgress(
                        pictureKey = picKey,
                        progress = pct,
                        color = "#00C896",
                        colorUnReach = "#334155",
                        isCCW = false,
                    )
                    .setBigIslandInfo(
                        left = ImageTextInfoLeft(
                            type = 1,
                            picInfo = PicInfo(type = 1, pic = picKey),
                            textInfo = TextInfo(
                                title = if (isSending) "Sending" else "Receiving",
                                content = p.currentFile.ifEmpty { p.peerName },
                            ),
                        ),
                        right = io.github.d4viddf.hyperisland_kit.models.ImageTextInfoRight(
                            type = 1,
                            picInfo = PicInfo(type = 1, pic = picKey),
                            textInfo = TextInfo(
                                title = islandRightText,
                                content = bytesLine,
                                showHighlightColor = true,
                            ),
                        ),
                    )
                    .addPicture(appPic)
                nb.addExtras(hyper.buildResourceBundle())
                nb.addExtras(Bundle().apply { putString("miui.focus.param", hyper.buildJsonParam()) })
            }
        }

        nm.notify(TransferService.ACTIVE_PROGRESS_NOTIF_ID, nb.build())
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
        const val ACTIVE_PROGRESS_NOTIF_ID = 49504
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
