<div align="center">

# AndroPC

### Fast, encrypted file and clipboard sharing between Windows PC and Android over Wi-Fi.
Scan the QR code on your PC with the built-in Android scanner to verify certificates and connect in seconds — no cloud, no accounts, no cables.

[![Latest release](https://img.shields.io/github/v/release/reddynalamari/AndroPC?style=for-the-badge&color=6C63FF&label=release)](https://github.com/reddynalamari/AndroPC/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/reddynalamari/AndroPC/total?style=for-the-badge&color=00C896)](https://github.com/reddynalamari/AndroPC/releases)
![Windows 10+](https://img.shields.io/badge/Windows-10%2B-0EA5E9?style=for-the-badge&logo=windows&logoColor=white)
![Android 9+](https://img.shields.io/badge/Android-9%2B-3DDC84?style=for-the-badge&logo=android&logoColor=white)
[![License](https://img.shields.io/github/license/reddynalamari/AndroPC?style=for-the-badge)](LICENSE)

[**Download**](https://github.com/reddynalamari/AndroPC/releases/latest) · [Features](#features) · [Quick start](#quick-start) · [Security architecture](#security-and-privacy) · [Updates](#updates) · [Troubleshooting](#troubleshooting)

</div>

---

## What it is

**AndroPC** lets you send files, entire folders, and clipboard text between your **Windows PC** (`.exe`) and **Android phone** (`.apk`) over local Wi-Fi, mobile hotspot, or USB tethering.

Both apps speak the same TLS-encrypted wire protocol with pinned device certificates and per-file SHA-256 verification.

## Features

| Area | What you get |
|---|---|
| **QR instant pairing** | Windows displays a high-contrast QR code encoding its LAN IP, port, certificate fingerprint, and one-time 6-digit PIN. Android's built-in CameraX + ZXing scanner pairs and verifies in one scan. |
| **Native Desktop & Mobile UI** | Both Windows (`Kotlin + Compose Desktop`) and Android (`Kotlin + Jetpack Compose`) share a Material 3 AMOLED/Dark/Light UI with 5 accent colors and zero flicker. |
| **PC → Android** | Native Windows Explorer drag-and-drop for files or whole folders, file/folder picker, clipboard push, and real-time speed/progress. |
| **Android → PC** | Pick files, photos/videos, or folders, or share straight from any app via the Android Share Sheet (`Send with AndroPC`). |
| **Clipboard & snippets** | Send links, code, or text snippets securely in either direction with 1-click Copy. |
| **Themes & polish** | AMOLED Black, Dark, Light, and System themes with 5 accent colors (plus Material You dynamic colors on Android 12+). |
| **Verified updates** | Both apps check GitHub Releases over HTTPS and verify `SHA256SUMS.txt` before installing an update. |

## Quick start

1. Download **AndroPC-vX.Y.Z-win64.exe** on Windows and **AndroPC-vX.Y.Z.apk** on Android (Android 9+) from the [latest release](https://github.com/reddynalamari/AndroPC/releases/latest).
2. Make sure your PC and phone are on the same Wi-Fi network (or connect your PC to your phone's hotspot).
3. Open **AndroPC** on Windows — on first launch it displays a **Pairing QR Code** (you can reopen it anytime from **Devices & Pairing → Show Pairing QR**).
4. Open **AndroPC** on Android, tap **Scan PC QR Code**, and point the camera at the QR code on your PC screen.
5. Done! Drag & drop files onto the Windows window or pick files on Android to transfer at full Wi-Fi speed.

## Security and privacy

AndroPC is designed for untrusted or shared Wi-Fi networks as well as home LANs:

- **End-to-end TLS encryption:** All pairing, metadata, clipboard pushes, and file bytes travel over TLS 1.2/1.3 (`ECDHE` + `AES-GCM`/`ChaCha20`).
- **Certificate pinning + QR MITM protection:** Each device generates a persistent ECDSA P-256 X.509 certificate. Scanning the PC QR code pins the PC's exact SHA-256 certificate fingerprint immediately, preventing man-in-the-middle impersonation.
- **Mutual HMAC authentication:** Pairing derives a 256-bit shared key (`sharedKey`). Every subsequent session performs bidirectional `HMAC-SHA256` challenge-response verification before any file offer or clipboard message is accepted.
- **PIN rate-limiting:** Manual 6-digit PIN pairing locks out for 60 seconds after 5 failed attempts, and the raw PIN is never sent over the wire.
- **Per-file SHA-256 integrity:** Files stream into temporary staging (`*.andropc_part` on Windows, `MediaStore` pending entries on Android 10+) and are only committed after exact byte-count and SHA-256 verification.
- **Path traversal & reserved-name protection:** Untrusted filenames and relative folder paths are strictly sanitized against `..`, absolute paths, drive letters, control characters, and Windows reserved device names (`CON`, `NUL`, `COM1`, etc.).
- **Zero cloud, zero telemetry:** No accounts, no ads, no tracking. The only internet connection is an optional user-controlled check to GitHub Releases for app updates.

### Verify a download

Compare your downloaded `.exe` or `.apk` against `SHA256SUMS.txt` on the release page:

```powershell
certutil -hashfile AndroPC-v0.1.0-win64.exe SHA256
```

```bash
sha256sum AndroPC-v0.1.0.apk
```

### Android Permissions

| Permission | Why |
|---|---|
| `INTERNET`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE` | Local LAN file transfers, UDP peer discovery, and optional GitHub Releases update checks. |
| `CAMERA` | Used solely by the built-in QR scanner to read the pairing QR code on your PC. |
| `FOREGROUND_SERVICE_DATA_SYNC`, `POST_NOTIFICATIONS` | Keep large file transfers running reliably in the background with a progress notification. |
| `REQUEST_INSTALL_PACKAGES`, `REQUEST_DELETE_PACKAGES` | Hand a SHA-256-verified update APK you chose to Android's installer. |

## Updates

Both Windows and Android apps support checking [GitHub Releases](https://github.com/reddynalamari/AndroPC/releases) from **Settings → Updates**. Every update is checked against `SHA256SUMS.txt` before installation and refused if the checksum is missing or does not match.

## Troubleshooting

| Problem | Try this |
|---|---|
| Phone cannot connect to PC after scanning QR | Ensure PC and phone are on the same Wi-Fi (not Guest isolation), or click **Settings → Allow in Windows Firewall** on PC. |
| PC does not appear under Nearby PCs | Some routers block UDP broadcast. Use **Scan PC QR Code** or **Add IP** with the IP & port shown on PC. |
| Where are received files saved? | Windows: `%USERPROFILE%\Downloads\AndroPC` (changeable in Settings). Android: `Downloads/AndroPC`. |
| Windows SmartScreen warning | New open-source executables without an EV code-signing certificate may trigger SmartScreen on first run. Verify `SHA256SUMS.txt` and choose *More info → Run anyway*. |

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md).

## License

Licensed under the [Apache License 2.0](LICENSE). See [NOTICE](NOTICE). Built by **Shashidhar Reddy**.
