package com.andropc

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.andropc.crypto.CryptoIdentity
import com.andropc.data.AppSettings
import com.andropc.data.TrustedStore
import com.andropc.net.DiscoveryService
import com.andropc.net.TransferEngine
import com.andropc.service.OfferNotifier
import com.andropc.update.UpdateManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

class AndroPCApp : Application() {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    lateinit var settings: AppSettings
        private set
    lateinit var trustedStore: TrustedStore
        private set
    lateinit var transferEngine: TransferEngine
        private set
    lateinit var discovery: DiscoveryService
        private set
    lateinit var updates: UpdateManager
        private set

    override fun onCreate() {
        super.onCreate()
        settings = AppSettings(this)
        trustedStore = TrustedStore(this)
        val identityDir = File(filesDir, "identity")
        val identity = CryptoIdentity.loadOrCreate(identityDir)

        transferEngine = TransferEngine(
            context = this,
            settings = settings,
            store = trustedStore,
            identity = identity,
            onClipboardReceived = { dev, text ->
                appScope.launch(Dispatchers.Main.immediate) {
                    if (settings.autoCopyClipboard) {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("From ${dev.deviceName}", text))
                    }
                    OfferNotifier.showClipboardReceived(this@AndroPCApp, dev.deviceName, text)
                }
            },
            onTransferNotification = { p ->
                OfferNotifier.showProgressNotification(this@AndroPCApp, p)
            },
            onIncomingOffer = { offer ->
                OfferNotifier.showIncomingOffer(this@AndroPCApp, offer)
            },
            onOfferResolved = { tid ->
                OfferNotifier.dismissOffer(this@AndroPCApp, tid)
            },
            onSearchRequest = { req ->
                OfferNotifier.showSearchRequest(this@AndroPCApp, req)
            },
            onSearchResolved = { rid ->
                OfferNotifier.dismissSearchRequest(this@AndroPCApp, rid)
            },
            onPullRequest = { req ->
                OfferNotifier.showPullRequest(this@AndroPCApp, req)
            },
            onPullResolved = { rid ->
                OfferNotifier.dismissPullRequest(this@AndroPCApp, rid)
            },
        )
        transferEngine.startServer()

        discovery = DiscoveryService(
            context = this,
            identity = identity,
            settings = settings,
            getPort = { transferEngine.listenPort },
            isPairingOpen = { transferEngine.isPairingOpen() },
        )
        discovery.start()
        updates = UpdateManager(this)
    }

    fun rotateIdentityKeys() {
        val identityDir = File(filesDir, "identity")
        val fresh = CryptoIdentity.loadOrCreate(identityDir, rotate = true)
        transferEngine.stopServer()
        transferEngine.identity = fresh
        trustedStore.clearDevices()
        transferEngine.startServer()
    }
}

val Context.andropcApp: AndroPCApp get() = applicationContext as AndroPCApp
val Context.appSettings: AppSettings get() = andropcApp.settings
