"""Package Compose Desktop app-image into a single self-installing, self-updating, auto-launching Windows EXE."""

from __future__ import annotations

import datetime as dt
import os
import re
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

CS_TEMPLATE = r'''
using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.IO.Compression;
using System.Reflection;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

[assembly: AssemblyTitle("AndroPC")]
[assembly: AssemblyDescription("AndroPC - Encrypted Wi-Fi File Transfer")]
[assembly: AssemblyCompany("Shashidhar Reddy")]
[assembly: AssemblyProduct("AndroPC")]
[assembly: AssemblyCopyright("Copyright 2026 Shashidhar Reddy (Apache 2.0)")]
[assembly: AssemblyVersion("__ASM_VER__")]
[assembly: AssemblyFileVersion("__ASM_VER__")]

namespace AndroPCBootstrap {
    internal static class Program {
        private static string ReadEmbeddedVersion() {
            var asm = Assembly.GetExecutingAssembly();
            using (var s = asm.GetManifestResourceStream("AndroPC.version.txt"))
            using (var r = new StreamReader(s)) {
                return r.ReadToEnd().Trim();
            }
        }

        private static void StopExistingInstances() {
            int selfPid = Process.GetCurrentProcess().Id;
            foreach (var proc in Process.GetProcesses()) {
                try {
                    if (proc.Id == selfPid) continue;
                    string n = proc.ProcessName;
                    if (string.Equals(n, "AndroPC", StringComparison.OrdinalIgnoreCase) ||
                        n.StartsWith("AndroPC-v", StringComparison.OrdinalIgnoreCase)) {
                        try {
                            proc.CloseMainWindow();
                            if (!proc.WaitForExit(2500)) {
                                proc.Kill();
                                proc.WaitForExit(2000);
                            }
                        } catch {
                            try { proc.Kill(); proc.WaitForExit(2000); } catch {}
                        }
                    }
                } catch {}
            }
        }

        private static void CreateShortcut(string shortcutPath, string targetExe, string workDir) {
            try {
                Type shellType = Type.GetTypeFromProgID("WScript.Shell");
                if (shellType == null) return;
                dynamic shell = Activator.CreateInstance(shellType);
                dynamic sc = shell.CreateShortcut(shortcutPath);
                sc.TargetPath = targetExe;
                sc.WorkingDirectory = workDir;
                sc.IconLocation = targetExe + ",0";
                sc.Description = "AndroPC - Encrypted Wi-Fi File Transfer";
                sc.Save();
            } catch {}
        }

        private static void InstallOrUpdate(string appBinDir, string installedExe, string verFile, string embeddedVer) {
            string parentDir = Path.GetDirectoryName(appBinDir);
            Directory.CreateDirectory(parentDir);
            string stagingDir = Path.Combine(parentDir, "app_bin_staging");
            if (Directory.Exists(stagingDir)) Directory.Delete(stagingDir, true);
            Directory.CreateDirectory(stagingDir);

            var asm = Assembly.GetExecutingAssembly();
            using (var resStream = asm.GetManifestResourceStream("AndroPC.payload.zip"))
            using (var archive = new ZipArchive(resStream, ZipArchiveMode.Read)) {
                archive.ExtractToDirectory(stagingDir);
            }
            File.WriteAllText(Path.Combine(stagingDir, "version.txt"), embeddedVer);

            StopExistingInstances();
            Thread.Sleep(250);

            for (int attempt = 0; attempt < 6; attempt++) {
                try {
                    if (Directory.Exists(appBinDir)) Directory.Delete(appBinDir, true);
                    break;
                } catch {
                    Thread.Sleep(400);
                }
            }
            if (Directory.Exists(appBinDir)) {
                string oldDir = Path.Combine(parentDir, "app_bin_old_" + DateTime.UtcNow.Ticks);
                Directory.Move(appBinDir, oldDir);
                try { Directory.Delete(oldDir, true); } catch {}
            }
            Directory.Move(stagingDir, appBinDir);

            string desktop = Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory);
            string startMenu = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Programs), "AndroPC");
            string sendTo = Environment.GetFolderPath(Environment.SpecialFolder.SendTo);
            Directory.CreateDirectory(startMenu);
            CreateShortcut(Path.Combine(desktop, "AndroPC.lnk"), installedExe, appBinDir);
            CreateShortcut(Path.Combine(startMenu, "AndroPC.lnk"), installedExe, appBinDir);
            CreateShortcut(Path.Combine(sendTo, "AndroPC.lnk"), installedExe, appBinDir);
        }

        private static string BuildForwardArgs(string[] args) {
            var list = new System.Collections.Generic.List<string>();
            foreach (var a in args) {
                if (string.Equals(a, "--update", StringComparison.OrdinalIgnoreCase)) continue;
                list.Add("\"" + a.Replace("\"", "\\\"") + "\"");
            }
            return string.Join(" ", list);
        }

        [STAThread]
        static void Main(string[] args) {
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);

            bool forceUpdate = false;
            foreach (var a in args) {
                if (string.Equals(a, "--update", StringComparison.OrdinalIgnoreCase)) forceUpdate = true;
            }
            string forwardArgs = BuildForwardArgs(args);

            string localApp = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            string dataDir = Path.Combine(localApp, "AndroPC");
            string appBinDir = Path.Combine(dataDir, "app_bin");
            string installedExe = Path.Combine(appBinDir, "AndroPC.exe");
            string verFile = Path.Combine(appBinDir, "version.txt");

            string embeddedVer = ReadEmbeddedVersion();
            string installedVer = File.Exists(verFile) ? File.ReadAllText(verFile).Trim() : "";

            if (!forceUpdate && File.Exists(installedExe) && string.Equals(installedVer, embeddedVer, StringComparison.Ordinal)) {
                Process.Start(new ProcessStartInfo(installedExe, forwardArgs) { WorkingDirectory = appBinDir, UseShellExecute = true });
                return;
            }

            bool isUpdate = File.Exists(installedExe);
            string displayVer = embeddedVer.Split('|')[0];

            var form = new Form {
                Text = "AndroPC",
                FormBorderStyle = FormBorderStyle.FixedDialog,
                StartPosition = FormStartPosition.CenterScreen,
                MaximizeBox = false,
                MinimizeBox = false,
                ControlBox = false,
                ClientSize = new Size(420, 130),
                BackColor = Color.FromArgb(17, 17, 20),
                ForeColor = Color.FromArgb(245, 245, 247),
            };
            var lbl = new Label {
                Text = (isUpdate ? "Updating AndroPC to v" : "Installing AndroPC v") + displayVer + "...",
                Font = new Font("Segoe UI", 11f, FontStyle.Bold),
                AutoSize = false,
                Bounds = new Rectangle(24, 24, 372, 28),
            };
            var sub = new Label {
                Text = "Extracting encrypted transfer engine and launching app...",
                Font = new Font("Segoe UI", 9f),
                ForeColor = Color.FromArgb(150, 150, 160),
                AutoSize = false,
                Bounds = new Rectangle(24, 52, 372, 22),
            };
            var bar = new ProgressBar {
                Style = ProgressBarStyle.Marquee,
                MarqueeAnimationSpeed = 25,
                Bounds = new Rectangle(24, 84, 372, 18),
            };
            form.Controls.Add(lbl);
            form.Controls.Add(sub);
            form.Controls.Add(bar);

            Exception failure = null;
            form.Shown += async (s, e) => {
                await Task.Run(() => {
                    try {
                        InstallOrUpdate(appBinDir, installedExe, verFile, embeddedVer);
                    } catch (Exception ex) {
                        failure = ex;
                    }
                });
                form.Close();
            };

            Application.Run(form);

            if (failure != null) {
                MessageBox.Show("Could not install/update AndroPC:\n\n" + failure.Message, "AndroPC Setup", MessageBoxButtons.OK, MessageBoxIcon.Error);
                return;
            }
            if (File.Exists(installedExe)) {
                Process.Start(new ProcessStartInfo(installedExe, forwardArgs) { WorkingDirectory = appBinDir, UseShellExecute = true });
            }
        }
    }
}
'''


def find_csc() -> Path:
    candidates = [
        Path(r"C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe"),
        Path(r"C:\Windows\Microsoft.NET\Framework\v4.0.30319\csc.exe"),
    ]
    for c in candidates:
        if c.exists():
            return c
    raise FileNotFoundError("Could not find .NET Framework csc.exe")


def main() -> None:
    desktop_root = Path(__file__).resolve().parent.parent
    app_dir = desktop_root / "build" / "compose" / "binaries" / "main" / "app" / "AndroPC"
    if not (app_dir / "AndroPC.exe").exists():
        raise SystemExit(f"Missing app-image at {app_dir}. Run gradlew createDistributable first.")

    proto = (desktop_root / "src" / "main" / "kotlin" / "com" / "andropc" / "desktop" / "net" / "Protocol.kt").read_text(encoding="utf-8")
    m = re.search(r'const val APP_VERSION = "([^"]+)"', proto)
    app_ver = os.environ.get("REL_VERSION") or (m.group(1) if m else "0.1.0")
    parts = [int(x) for x in re.findall(r"\d+", app_ver)][:3]
    while len(parts) < 3:
        parts.append(0)
    asm_ver = f"{parts[0]}.{parts[1]}.{parts[2]}.0"

    build_tag = dt.datetime.now(dt.timezone.utc).strftime("%Y%m%d%H%M%S")
    full_ver = f"{app_ver}|{build_tag}"

    out_dir = desktop_root / "build" / "exe_out"
    out_dir.mkdir(parents=True, exist_ok=True)
    out_name = os.environ.get("EXE_NAME", f"AndroPC-v{app_ver}-win64.exe")
    out_exe = out_dir / out_name

    icon_path = desktop_root / "src" / "main" / "resources" / "icon.ico"
    csc = find_csc()

    with tempfile.TemporaryDirectory() as td:
        tdir = Path(td)
        zip_path = tdir / "payload.zip"
        with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
            for item in app_dir.rglob("*"):
                if item.is_file():
                    zf.write(item, item.relative_to(app_dir).as_posix())

        ver_path = tdir / "version.txt"
        ver_path.write_text(full_ver, encoding="utf-8")

        cs_path = tdir / "Bootstrap.cs"
        cs_path.write_text(CS_TEMPLATE.replace("__ASM_VER__", asm_ver), encoding="utf-8")

        cmd = [
            str(csc),
            "/nologo",
            "/optimize+",
            "/target:winexe",
            f"/out:{out_exe}",
            f"/win32icon:{icon_path}",
            f"/resource:{zip_path},AndroPC.payload.zip",
            f"/resource:{ver_path},AndroPC.version.txt",
            "/reference:System.dll",
            "/reference:System.Drawing.dll",
            "/reference:System.Windows.Forms.dll",
            "/reference:System.IO.Compression.dll",
            "/reference:System.IO.Compression.FileSystem.dll",
            str(cs_path),
        ]
        res = subprocess.run(cmd, capture_output=True, text=True)
        if res.returncode != 0:
            print(res.stdout)
            print(res.stderr)
            raise SystemExit(res.returncode)

    print(f"Built self-updating Windows EXE: {out_exe} ({out_exe.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
