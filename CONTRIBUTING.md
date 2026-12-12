# Contributing to AndroPC

Thanks for helping improve AndroPC! For usage instructions, see [README.md](README.md).

## Project Structure

- `windows/` — Windows desktop application (Python 3.12, CustomTkinter, `cryptography`, `qrcode`, PyInstaller)
- `android/` — Android application (Kotlin, Jetpack Compose, Material 3, CameraX, ZXing)
- `.github/workflows/` — Automated CI (`ci.yml`) and dual-platform Release (`release.yml`)

## Building Locally

### Windows (`.exe`)

Requires **Python 3.12**:

```powershell
cd windows
pip install -r requirements.txt pyinstaller pytest
$env:PYTHONPATH = "$PWD"
python -m pytest tests -v
python -c "from pathlib import Path; from andropc.icons import ensure_app_assets; ensure_app_assets(Path('assets'))"
pyinstaller --noconfirm --clean andropc.spec
```

The standalone executable is written to `windows/dist/AndroPC-win64.exe`.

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
