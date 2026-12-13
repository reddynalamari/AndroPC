package com.andropc.desktop.net

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import com.andropc.desktop.crypto.DeviceIdentity
import com.andropc.desktop.data.ConfigStore
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoveredPeer(
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val ip: String,
    val port: Int,
    val certSha256: String,
    val pairingOpen: Boolean,
    val lastSeenMs: Long,
)

class DiscoveryService(
    private val identity: DeviceIdentity,
    private val store: ConfigStore,
    private val getPort: () -> Int,
    private val isPairingOpen: () -> Boolean,
) {
    var peers: List<DiscoveredPeer> by mutableStateOf(emptyList())
        private set

    private val peerMap = ConcurrentHashMap<String, DiscoveredPeer>()
    private val running = AtomicBoolean(false)

    fun start() {
        if (!running.compareAndSet(false, true)) return
        Thread(::listenLoop, "andropc-disc-recv").apply { isDaemon = true; start() }
        Thread(::beaconLoop, "andropc-disc-send").apply { isDaemon = true; start() }
    }

    fun stop() {
        running.set(false)
        Thread({ sendBeaconOnce(bye = true) }, "andropc-disc-bye").apply { isDaemon = true; start() }
    }

    fun scanNow() {
        Thread({ sendBeaconOnce(bye = false) }, "andropc-disc-poke").apply { isDaemon = true; start() }
    }

    fun removePeer(deviceId: String) {
        if (peerMap.remove(deviceId) != null) publishPeers()
    }

    fun localIpv4Addresses(): List<String> {
        val found = mutableListOf<String>()
        // Primary outbound route IP (works even offline with default gateway)
        runCatching {
            DatagramSocket().use { s ->
                s.connect(InetAddress.getByName("192.0.2.1"), 80)
                val ip = s.localAddress?.hostAddress
                if (!ip.isNullOrBlank() && !ip.startsWith("127.") && !ip.startsWith("169.254.")) {
                    found.add(ip)
                }
            }
        }
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val dname = iface.displayName.lowercase()
                val isVirt = dname.contains("virtualbox") || dname.contains("vmware") ||
                    dname.contains("hyper-v") || dname.contains("wsl") || dname.contains("vethernet")
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (!ip.startsWith("169.254.") && !isVirt && ip !in found) {
                            found.add(ip)
                        }
                    }
                }
            }
        }
        val primary = found.firstOrNull()
        return found.sortedWith(compareBy<String> { ip ->
            when {
                ip == primary && !ip.startsWith("192.168.56.") -> 0
                ip.startsWith("192.168.") && !ip.startsWith("192.168.56.") -> 1
                ip.startsWith("10.") -> 2
                ip.startsWith("192.168.56.") || ip.startsWith("172.") || ip.startsWith("100.") -> 4
                else -> 3
            }
        }.thenBy { it })
    }

    private fun sendBeaconOnce(bye: Boolean = false) {
        val json = JSONObject().apply {
            put("proto", "andropc")
            put("v", ProtocolConstants.PROTOCOL_VERSION)
            put("id", identity.deviceId)
            put("name", store.config.deviceName)
            put("platform", "windows")
            put("port", getPort())
            put("cert", identity.certSha256)
            put("pair", isPairingOpen())
            if (bye) put("bye", true)
        }.toString().toByteArray(StandardCharsets.UTF_8)

        runCatching {
            MulticastSocket().use { sock ->
                sock.broadcast = true
                sock.timeToLive = 2
                val targets = mutableListOf(
                    InetAddress.getByName(ProtocolConstants.DISCOVERY_MULTICAST),
                    InetAddress.getByName("255.255.255.255"),
                )
                for (ip in localIpv4Addresses()) {
                    val parts = ip.split('.')
                    if (parts.size == 4) {
                        runCatching {
                            val bcast = InetAddress.getByName("${parts[0]}.${parts[1]}.${parts[2]}.255")
                            if (bcast !in targets) targets.add(bcast)
                        }
                    }
                }
                for (t in targets) {
                    runCatching {
                        sock.send(DatagramPacket(json, json.size, t, ProtocolConstants.DISCOVERY_PORT))
                    }
                }
            }
        }
    }

    private fun beaconLoop() {
        while (running.get()) {
            sendBeaconOnce(bye = false)
            try {
                Thread.sleep(1500L)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun listenLoop() {
        while (running.get()) {
            val res = runCatching {
                val sock = MulticastSocket(null)
                sock.reuseAddress = true
                sock.bind(InetSocketAddress(ProtocolConstants.DISCOVERY_PORT))
                sock.soTimeout = 1000
                runCatching {
                    sock.joinGroup(InetAddress.getByName(ProtocolConstants.DISCOVERY_MULTICAST))
                }
                val buf = ByteArray(4096)
                sock.use { s ->
                    while (running.get()) {
                        val pkt = DatagramPacket(buf, buf.size)
                        try {
                            s.receive(pkt)
                            val raw = String(pkt.data, pkt.offset, pkt.length, StandardCharsets.UTF_8)
                            val senderIp = pkt.address?.hostAddress ?: continue
                            handlePacket(raw, senderIp)
                            pruneStale()
                        } catch (_: SocketTimeoutException) {
                            pruneStale()
                        }
                    }
                }
            }
            if (res.isFailure && running.get()) {
                runCatching { Thread.sleep(2000L) }
            }
        }
    }

    private fun handlePacket(raw: String, senderIp: String) {
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return
        if (o.optString("proto") != "andropc") return
        if (o.optInt("v", -1) != ProtocolConstants.PROTOCOL_VERSION) return
        val id = o.optString("id", "")
        if (id.isEmpty() || id == identity.deviceId) return
        if (o.optBoolean("bye", false)) {
            if (peerMap.remove(id) != null) publishPeers()
            return
        }
        val port = o.optInt("port", -1)
        val cert = o.optString("cert", "").lowercase()
        if (port !in 1024..65535 || cert.length != 64) return

        val peer = DiscoveredPeer(
            deviceId = id,
            deviceName = o.optString("name", "Android Device").take(64),
            platform = o.optString("platform", "android").take(24),
            ip = senderIp,
            port = port,
            certSha256 = cert,
            pairingOpen = o.optBoolean("pair", false),
            lastSeenMs = System.currentTimeMillis(),
        )
        peerMap[id] = peer
        publishPeers()
    }

    private fun pruneStale() {
        val now = System.currentTimeMillis()
        var changed = false
        val it = peerMap.entries.iterator()
        while (it.hasNext()) {
            if (now - it.next().value.lastSeenMs > 5_500L) {
                it.remove()
                changed = true
            }
        }
        if (changed) publishPeers()
    }

    private fun publishPeers() {
        val now = System.currentTimeMillis()
        val next = peerMap.values
            .filter { now - it.lastSeenMs <= 5_500L }
            .sortedBy { it.deviceName.lowercase() }
        // Only mutate Compose state when something meaningfully changed (prevents useless recompositions)
        if (next.map { Triple(it.deviceId, it.ip, it.pairingOpen) } !=
            peers.map { Triple(it.deviceId, it.ip, it.pairingOpen) }
        ) {
            Snapshot.withMutableSnapshot { peers = next }
        }
    }
}
