package com.andropc.desktop.win

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.ptr.IntByReference
import java.awt.Desktop
import java.awt.Window
import java.io.File
import java.util.concurrent.TimeUnit

private interface DwmApi : Library {
    fun DwmSetWindowAttribute(hwnd: WinDef.HWND, dwAttribute: Int, pvAttribute: Pointer, cbAttribute: Int): Int

    companion object {
        val INSTANCE: DwmApi? by lazy {
            runCatching { Native.load("dwmapi", DwmApi::class.java) }.getOrNull()
        }
    }
}

object WindowsIntegration {
    const val FIREWALL_RULE_TCP = "AndroPC_TCP"
    const val FIREWALL_RULE_UDP = "AndroPC_UDP"

    fun setDarkTitlebar(window: Window, dark: Boolean) {
        if (!System.getProperty("os.name").lowercase().contains("win")) return
        runCatching {
            val hwndPtr = Native.getWindowPointer(window) ?: return
            val hwnd = WinDef.HWND(hwndPtr)
            val ref = IntByReference(if (dark) 1 else 0)
            DwmApi.INSTANCE?.let { dwm ->
                dwm.DwmSetWindowAttribute(hwnd, 20, ref.pointer, 4)
                dwm.DwmSetWindowAttribute(hwnd, 19, ref.pointer, 4)
            }
        }
    }

    fun isFirewallConfigured(): Boolean {
        if (!System.getProperty("os.name").lowercase().contains("win")) return true
        return runCatching {
            val proc = ProcessBuilder("netsh", "advfirewall", "firewall", "show", "rule", "name=$FIREWALL_RULE_TCP")
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText()
            proc.waitFor(4, TimeUnit.SECONDS)
            proc.exitValue() == 0 && out.contains(FIREWALL_RULE_TCP)
        }.getOrDefault(false)
    }

    fun configureFirewallElevated(): Pair<Boolean, String> {
        if (!System.getProperty("os.name").lowercase().contains("win")) {
            return false to "Only applicable on Windows"
        }
        return runCatching {
            val bat = File.createTempFile("andropc_fw_", ".bat")
            bat.writeText(
                """
                @echo off
                netsh advfirewall firewall delete rule name=$FIREWALL_RULE_TCP >NUL 2>&1
                netsh advfirewall firewall delete rule name=$FIREWALL_RULE_UDP >NUL 2>&1
                netsh advfirewall firewall add rule name=$FIREWALL_RULE_TCP dir=in action=allow protocol=TCP localport=49502-49510 profile=private,public
                if errorlevel 1 exit /b 1
                netsh advfirewall firewall add rule name=$FIREWALL_RULE_UDP dir=in action=allow protocol=UDP localport=49501 profile=private,public
                if errorlevel 1 exit /b 1
                exit /b 0
                """.trimIndent() + "\r\n",
                Charsets.UTF_8,
            )
            val batPath = bat.absolutePath.replace("'", "''")
            val proc = ProcessBuilder(
                "powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command",
                "Start-Process -FilePath 'cmd.exe' -ArgumentList @('/c', '$batPath') -Verb RunAs -WindowStyle Hidden -Wait",
            ).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            val finished = proc.waitFor(45, TimeUnit.SECONDS)
            bat.delete()
            if (finished && proc.exitValue() == 0 && isFirewallConfigured()) {
                true to "Firewall rules added (Private & Public Wi-Fi, TCP 49502-49510 + UDP 49501)."
            } else if (finished && proc.exitValue() == 0) {
                false to "Elevation ran, but rule check still returned false. ${out.take(120)}"
            } else {
                false to "UAC prompt was cancelled or failed."
            }
        }.getOrElse { false to (it.message ?: "Could not launch elevation") }
    }

    fun openInExplorer(file: File) {
        runCatching {
            if (System.getProperty("os.name").lowercase().contains("win")) {
                if (file.isFile) {
                    ProcessBuilder("explorer.exe", "/select,", file.absolutePath).start()
                } else {
                    file.mkdirs()
                    ProcessBuilder("explorer.exe", file.absolutePath).start()
                }
            } else if (Desktop.isDesktopSupported()) {
                Desktop.getDesktop().open(if (file.isFile) file.parentFile else file)
            }
        }
    }

    fun resolveExeForShell(): File? {
        if (!System.getProperty("os.name").lowercase().contains("win")) return null
        val cur = runCatching { ProcessHandle.current().info().command().orElse(null) }.getOrNull()?.let { File(it) }
        if (cur != null && cur.isFile && cur.name.equals("AndroPC.exe", ignoreCase = true)) {
            return cur
        }
        val localApp = System.getenv("LOCALAPPDATA") ?: ""
        val progFiles = System.getenv("ProgramFiles") ?: "C:\\Program Files"
        val candidates = listOf(
            File(localApp, "Programs\\AndroPC\\AndroPC.exe"),
            File(localApp, "AndroPC\\AndroPC.exe"),
            File(progFiles, "AndroPC\\AndroPC.exe"),
            File(localApp, "AndroPC\\app_bin\\AndroPC.exe"),
        )
        return candidates.firstOrNull { it.isFile }
    }

    fun isExplorerMenuRegistered(): Boolean {
        if (!System.getProperty("os.name").lowercase().contains("win")) return false
        val sendToLink = File(System.getenv("APPDATA") ?: "", "Microsoft\\Windows\\SendTo\\AndroPC.lnk")
        val regOk = runCatching {
            val proc = ProcessBuilder("reg", "query", "HKCU\\Software\\Classes\\*\\shell\\AndroPC")
                .redirectErrorStream(true)
                .start()
            proc.waitFor(3, TimeUnit.SECONDS)
            proc.exitValue() == 0
        }.getOrDefault(false)
        return sendToLink.exists() && regOk
    }

    fun setExplorerMenuRegistered(enable: Boolean): Pair<Boolean, String> {
        if (!System.getProperty("os.name").lowercase().contains("win")) {
            return false to "Windows only"
        }
        val sendToLink = File(System.getenv("APPDATA") ?: "", "Microsoft\\Windows\\SendTo\\AndroPC.lnk")
        return runCatching {
            if (!enable) {
                sendToLink.delete()
                for (key in listOf(
                    "HKCU\\Software\\Classes\\*\\shell\\AndroPC",
                    "HKCU\\Software\\Classes\\Directory\\shell\\AndroPC",
                )) {
                    ProcessBuilder("reg", "delete", key, "/f").redirectErrorStream(true).start().waitFor(4, TimeUnit.SECONDS)
                }
                return true to "Removed AndroPC from Windows Explorer SendTo and right-click menu."
            }

            val exe = resolveExeForShell()
                ?: return false to "Install/run the packaged AndroPC.exe first to register Explorer integration."
            val exePath = exe.absolutePath

            // 1. SendTo shortcut (%APPDATA%\Microsoft\Windows\SendTo\AndroPC.lnk)
            sendToLink.parentFile?.mkdirs()
            val psCmd = "\$ws = New-Object -ComObject WScript.Shell; \$sc = \$ws.CreateShortcut('${sendToLink.absolutePath.replace("'", "''")}'); \$sc.TargetPath = '${exePath.replace("'", "''")}'; \$sc.WorkingDirectory = '${exe.parentFile.absolutePath.replace("'", "''")}'; \$sc.IconLocation = '${exePath.replace("'", "''")},0'; \$sc.Description = 'Send via AndroPC'; \$sc.Save()"
            ProcessBuilder("powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", psCmd)
                .redirectErrorStream(true).start().waitFor(6, TimeUnit.SECONDS)

            // 2. Per-user Explorer right-click menu ("Send via AndroPC" on files & folders, no UAC needed)
            val cmdValue = "\"$exePath\" \"%1\""
            for (baseKey in listOf(
                "HKCU\\Software\\Classes\\*\\shell\\AndroPC",
                "HKCU\\Software\\Classes\\Directory\\shell\\AndroPC",
            )) {
                ProcessBuilder("reg", "add", baseKey, "/ve", "/t", "REG_SZ", "/d", "Send via AndroPC", "/f")
                    .redirectErrorStream(true).start().waitFor(3, TimeUnit.SECONDS)
                ProcessBuilder("reg", "add", baseKey, "/v", "Icon", "/t", "REG_SZ", "/d", "$exePath,0", "/f")
                    .redirectErrorStream(true).start().waitFor(3, TimeUnit.SECONDS)
                ProcessBuilder("reg", "add", baseKey, "/v", "MultiSelectModel", "/t", "REG_SZ", "/d", "Player", "/f")
                    .redirectErrorStream(true).start().waitFor(3, TimeUnit.SECONDS)
                ProcessBuilder("reg", "add", "$baseKey\\command", "/ve", "/t", "REG_SZ", "/d", cmdValue, "/f")
                    .redirectErrorStream(true).start().waitFor(3, TimeUnit.SECONDS)
            }
            true to "Added 'Send via AndroPC' (right-click -> Show more options & Send to)."
        }.getOrElse { false to (it.message ?: "Failed to update Explorer menu") }
    }
}
