package com.andropc.service

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.andropc.andropcApp

class TransferActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val nm = context.getSystemService(NotificationManager::class.java)
        when (intent.action) {
            ACTION_ACCEPT -> {
                val tid = intent.getStringExtra(EXTRA_TRANSFER_ID) ?: return
                context.andropcApp.transferEngine.respondToOffer(tid, accept = true)
                nm?.cancel(OfferNotifier.offerNotifId(tid))
            }
            ACTION_DECLINE -> {
                val tid = intent.getStringExtra(EXTRA_TRANSFER_ID) ?: return
                context.andropcApp.transferEngine.respondToOffer(tid, accept = false)
                nm?.cancel(OfferNotifier.offerNotifId(tid))
            }
            ACTION_CANCEL_TRANSFER -> {
                val tid = intent.getStringExtra(EXTRA_TRANSFER_ID) ?: return
                context.andropcApp.transferEngine.cancelTransfer(tid)
            }
            ACTION_ALLOW_SEARCH -> {
                val rid = intent.getStringExtra(EXTRA_REQUEST_ID) ?: return
                context.andropcApp.transferEngine.respondToSearch(rid, allow = true)
                nm?.cancel(OfferNotifier.searchNotifId(rid))
            }
            ACTION_DENY_SEARCH -> {
                val rid = intent.getStringExtra(EXTRA_REQUEST_ID) ?: return
                context.andropcApp.transferEngine.respondToSearch(rid, allow = false)
                nm?.cancel(OfferNotifier.searchNotifId(rid))
            }
            ACTION_ALLOW_PULL -> {
                val rid = intent.getStringExtra(EXTRA_REQUEST_ID) ?: return
                context.andropcApp.transferEngine.respondToPull(rid, allow = true)
                nm?.cancel(OfferNotifier.pullNotifId(rid))
            }
            ACTION_DENY_PULL -> {
                val rid = intent.getStringExtra(EXTRA_REQUEST_ID) ?: return
                context.andropcApp.transferEngine.respondToPull(rid, allow = false)
                nm?.cancel(OfferNotifier.pullNotifId(rid))
            }
            ACTION_COPY_CLIPBOARD -> {
                val text = intent.getStringExtra(EXTRA_CLIPBOARD_TEXT) ?: return
                val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, 0)
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("AndroPC", text))
                Toast.makeText(context, "Copied to clipboard", Toast.LENGTH_SHORT).show()
                if (notifId != 0) nm?.cancel(notifId)
            }
        }
    }

    companion object {
        const val ACTION_ACCEPT = "com.andropc.ACTION_ACCEPT"
        const val ACTION_DECLINE = "com.andropc.ACTION_DECLINE"
        const val ACTION_CANCEL_TRANSFER = "com.andropc.ACTION_CANCEL_TRANSFER"
        const val ACTION_COPY_CLIPBOARD = "com.andropc.ACTION_COPY_CLIPBOARD"
        const val ACTION_ALLOW_SEARCH = "com.andropc.ACTION_ALLOW_SEARCH"
        const val ACTION_DENY_SEARCH = "com.andropc.ACTION_DENY_SEARCH"
        const val ACTION_ALLOW_PULL = "com.andropc.ACTION_ALLOW_PULL"
        const val ACTION_DENY_PULL = "com.andropc.ACTION_DENY_PULL"
        const val EXTRA_TRANSFER_ID = "transfer_id"
        const val EXTRA_REQUEST_ID = "request_id"
        const val EXTRA_CLIPBOARD_TEXT = "clipboard_text"
        const val EXTRA_NOTIF_ID = "notif_id"
    }
}
