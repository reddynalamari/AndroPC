# Contributing to AndroPC

Thanks for helping improve AndroPC! For usage instructions, see [README.md](README.md).

## Project Structure

- `desktop/` — Windows desktop application (Kotlin, Jetpack Compose Desktop, Material 3, ZXing, `jpackage` / WiX `.exe`)
- `android/` — Android application (Kotlin, Jetpack Compose, Material 3, CameraX, ZXing)
- `.github/workflows/` — Automated CI (`ci.yml`) and dual-platform Release (`release.yml`)

## Building Locally

### Windows (`.exe`)

Requires **JDK 17+** and **Python 3**:

```powershell
cd desktop
.\gradlew.bat test createDistributable
python scripts/package_win_exe.py
```

The single Windows executable is written to `desktop/build/exe_out/`.

### Android (`.apk`)

Requires **JDK 17+** and **Android SDK 34**:

```powershell
cd android
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

The debug APK is written to `android/app/build/outputs/apk/debug/`.

## Security Guidelines

- Do not weaken TLS version checks, certificate pinning, HMAC verification, or filename/path sanitization.
- Do not commit keystores (`*.jks`), `.env` files, private keys, or built binaries.
- Report security issues privately via the repository's **Security → Report a vulnerability** tab.

## License

By contributing, you agree your contributions are licensed under the [Apache License 2.0](LICENSE).
