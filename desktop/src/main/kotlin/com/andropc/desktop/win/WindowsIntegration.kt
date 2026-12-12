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
}
