"""Local network (Wi-Fi / LAN / Hotspot) UDP discovery and IP enumeration."""

from __future__ import annotations

import ipaddress
import json
import socket
import struct
import threading
import time
from dataclasses import dataclass
from typing import Callable

from .version import DISCOVERY_MULTICAST, DISCOVERY_PORT, PROTOCOL_VERSION


@dataclass
class DiscoveredPeer:
    device_id: str
    device_name: str
    platform: str
    ip: str
    port: int
    cert_sha256: str
    pairing_open: bool
    last_seen: float


def get_local_ipv4_addresses() -> list[str]:
    """Return non-loopback local IPv4 addresses sorted with most likely LAN address first."""
    found: list[str] = []
    # Preferred primary route IP
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("192.0.2.1", 80))
            primary = s.getsockname()[0]
            if primary and not primary.startswith("127."):
                found.append(primary)
    except OSError:
        pass

    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith("127.") and not ip.startswith("169.254.") and ip not in found:
                found.append(ip)
    except OSError:
        pass

    # Deprioritize virtual adapters (VirtualBox .56.1, WSL/Docker 172.16-31, Tailscale 100.x) behind real Wi-Fi/LAN IPs
    primary_ip = found[0] if found else None

    def _rank(ip: str) -> tuple[int, str]:
        if ip == primary_ip and not ip.startswith("192.168.56."):
            return (0, ip)
        if ip.startswith("192.168.") and not ip.startswith("192.168.56."):
            return (1, ip)
        if ip.startswith("10."):
            return (2, ip)
        if ip.startswith("192.168.56.") or ip.startswith("172.") or ip.startswith("100."):
            return (4, ip)
        return (3, ip)

    return sorted(found, key=_rank)


class DiscoveryService:
    """Broadcasts presence beacons and listens for nearby AndroPC peers on the LAN."""

    def __init__(
        self,
        device_id: str,
        get_device_name: Callable[[], str],
        cert_sha256: str,
        get_transfer_port: Callable[[], int],
        is_pairing_open: Callable[[], bool],
        on_peers_updated: Callable[[list[DiscoveredPeer]], None] | None = None,
    ) -> None:
        self.device_id = device_id
        self.get_device_name = get_device_name
        self.cert_sha256 = cert_sha256
        self.get_transfer_port = get_transfer_port
        self.is_pairing_open = is_pairing_open
        self.on_peers_updated = on_peers_updated

        self._peers: dict[str, DiscoveredPeer] = {}
        self._lock = threading.Lock()
        self._stop = threading.Event()
        self._threads: list[threading.Thread] = []

    def start(self) -> None:
        self._stop.clear()
        t_recv = threading.Thread(target=self._listen_loop, name="andropc-disc-recv", daemon=True)
        t_send = threading.Thread(target=self._beacon_loop, name="andropc-disc-send", daemon=True)
        t_recv.start()
        t_send.start()
        self._threads = [t_recv, t_send]

    def stop(self) -> None:
        self._stop.set()

    def get_peers(self) -> list[DiscoveredPeer]:
        now = time.monotonic()
        with self._lock:
            stale = [k for k, p in self._peers.items() if now - p.last_seen > 10.0]
            for k in stale:
                del self._peers[k]
            return sorted(self._peers.values(), key=lambda p: p.device_name.lower())

    def send_beacon_now(self) -> None:
        payload = json.dumps(
            {
                "proto": "andropc",
                "v": PROTOCOL_VERSION,
                "id": self.device_id,
                "name": self.get_device_name(),
                "platform": "windows",
                "port": self.get_transfer_port(),
                "cert": self.cert_sha256,
                "pair": self.is_pairing_open(),
            },
            separators=(",", ":"),
        ).encode("utf-8")

        targets = [DISCOVERY_MULTICAST, "255.255.255.255"]
        for local_ip in get_local_ipv4_addresses():
            try:
                net = ipaddress.IPv4Network(f"{local_ip}/24", strict=False)
                bcast = str(net.broadcast_address)
                if bcast not in targets:
                    targets.append(bcast)
            except ValueError:
                pass

        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP) as sock:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 2)
            for target in targets:
                try:
                    sock.sendto(payload, (target, DISCOVERY_PORT))
                except OSError:
                    pass

    def _beacon_loop(self) -> None:
        while not self._stop.is_set():
            self.send_beacon_now()
            self._stop.wait(2.0)

    def _listen_loop(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
        try:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.bind(("", DISCOVERY_PORT))
            sock.settimeout(1.0)
            try:
                mreq = struct.pack("4s4s", socket.inet_aton(DISCOVERY_MULTICAST), socket.inet_aton("0.0.0.0"))
                sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, mreq)
            except OSError:
                pass

            while not self._stop.is_set():
                try:
                    data, addr = sock.recvfrom(4096)
                except socket.timeout:
                    self._prune_and_notify()
                    continue
                except OSError:
                    break
                self._handle_packet(data, addr[0])
        except OSError:
            pass
        finally:
            try:
                sock.close()
            except OSError:
                pass

    def _handle_packet(self, data: bytes, sender_ip: str) -> None:
        try:
            msg = json.loads(data.decode("utf-8"))
        except Exception:
            return
        if not isinstance(msg, dict) or msg.get("proto") != "andropc" or msg.get("v") != PROTOCOL_VERSION:
            return
        peer_id = msg.get("id")
        if not isinstance(peer_id, str) or not peer_id or peer_id == self.device_id:
            return
        port = msg.get("port")
        cert = msg.get("cert", "")
        name = msg.get("name", "Android Device")
        platform = msg.get("platform", "android")
        pair = bool(msg.get("pair", False))
        if not isinstance(port, int) or not (1024 <= port <= 65535) or not isinstance(cert, str) or len(cert) != 64:
            return

        peer = DiscoveredPeer(
            device_id=peer_id,
            device_name=str(name)[:64],
            platform=str(platform)[:24],
            ip=sender_ip,
            port=port,
            cert_sha256=cert.lower(),
            pairing_open=pair,
            last_seen=time.monotonic(),
        )
        with self._lock:
            self._peers[peer_id] = peer
        self._notify()

    def _prune_and_notify(self) -> None:
        now = time.monotonic()
        changed = False
        with self._lock:
            stale = [k for k, p in self._peers.items() if now - p.last_seen > 10.0]
            for k in stale:
                del self._peers[k]
                changed = True
        if changed:
            self._notify()

    def _notify(self) -> None:
        if self.on_peers_updated:
            self.on_peers_updated(self.get_peers())
