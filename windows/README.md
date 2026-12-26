# Windows host

For 64-bit (x64) Windows 11 and Windows 10 version 1903 or later. There is no release. The installer and the ZIP are made by the [Build Windows](https://github.com/juuns935/cokactail/actions/workflows/build-windows.yml) workflow: open a run that passed, signed in to GitHub, and download `CokacRemote-<version>-windows-x64-unsigned` at the bottom of its page. `SHA256SUMS.txt` inside holds the checksums.

1. Install [Tailscale](https://tailscale.com), connect it to your tailnet and enable HTTPS for the tailnet.
2. Run `CokacRemote-<version>-windows-x64-setup.exe`, or extract the ZIP and run `CokacRemote.exe`.
3. Set the remote password in the footer of the panel or with `cokacremote password`. Until one is set, no other device gets in.
4. Open the HTTPS address shown in the panel in a browser on another device of the tailnet.

The tray menu opens the panel or quits the host. `cokacremote log` shows recent sign-ins and remote sessions, and `cokacremote status` what the host is doing.

- **Not signed.** Windows SmartScreen warns about the installer; "More info", then "Run anyway" starts it. Smart App Control, where it is on, blocks unsigned programs and offers no such choice.
- **Not together with TailRemote.** Both use the same ports. Uninstall TailRemote first.
- **Windows N** editions need the Media Feature Pack (Settings, Optional features).
- **After uninstalling**, the settings with the password verifier and the access log stay in `%ProgramData%\CokacRemote`, and Tailscale keeps forwarding the address until `tailscale serve --https=7443 off`.

## Remote unlock

Setup has a box, "Allow remote unlock & UAC control". It is **off unless you tick it**. Without it nothing of CokacRemote runs as SYSTEM and no service is installed: the host is an ordinary program of your account that starts when you sign in, and it cannot show or control the lock screen or administrator (UAC) prompts.

With it, these run with SYSTEM rights, the highest there are:

- `CokacRemote.exe --service`, the Windows service `CokacRemote`, from the start of the PC, before anyone signs in.
- `CokacRemote.exe --host`, started by the service: all of the host, that is the web service, screen capture, sound, keyboard and mouse. It takes on your account's rights to read and write files for transfers and the clipboard.

The service also sets the Windows policy that lets services send Ctrl+Alt+Del (`SoftwareSASGeneration`), if it is not set to anything yet, and removing the service leaves it.

The remote password, the limits on wrong passwords, Tailscale only and the access log apply just as without it. What it adds to the risk is in [SECURITY.md](../SECURITY.md#windows).

To change it later, use the switch in the settings of the installed panel (not of one started from the ZIP), or run setup again with `/VERYSILENT --remote-unlock` or `/VERYSILENT --no-remote-unlock`. Setup over an earlier version keeps what is there.

## What has been tested

For every change GitHub Actions builds the host on Windows Server 2025 and runs the unit tests, the HTTP contract tests, `test_password_gate`, which asks for the API routes without the password, and `smoke_install.ps1`, which installs, updates and uninstalls the package with and without remote unlock. Only then are the packages uploaded.

Not tested there, since it has no Tailscale, sound or graphics hardware: a remote session on a real Windows 11 PC, hardware encoding, sound, typing Korean, the lock screen, and virtual displays.

## Command-line build

Use PowerShell, CMake 3.24+, Visual Studio 2022 C++ Build Tools with the target architecture and a recent Windows 10/11 SDK. The IDE is optional. The build script verifies downloaded SDKs and headers and writes intermediate files under LocalAppData/CokacRemoteBuild.

```powershell
.\windows\build.ps1 -Architecture x64
```

No MSYS2, MinGW, or FFmpeg toolchain is required - hardware encoding uses native Windows Media Foundation directly with zero third-party DLLs, and media transport uses the in-tree C TailRTC core.

The host advertises hardware H.265 (HEVC Main Level 5.2) alongside H.264 when a low-latency hardware HEVC encoder is verified at startup, and selects the requested or preferred codec at session startup. It samples encoders available on the capture adapter, tests other adapters when the local choices miss the frame deadline, and falls back to H.264 (with software Media Foundation as last resort) when hardware HEVC is unavailable. The browser can receive WASAPI loopback audio via TailOpus (in-tree RFC 6716 CELT encoder). Encoder availability depends on the GPU driver and installed media components. Windows N editions require the appropriate media components. Desktop Duplication provides the main capture path. The optional monitor/window capture fallback uses Windows Graphics Capture interop available from Windows 10 version 1903. In Display, choose a supported physical resolution or match the viewer's pixel dimensions. Windows keeps the current DPI scaling. Restore returns to the original mode, and closing the last viewer restores temporary changes after a three-second grace period. Virtual displays are supported via 1-click guided installation of the open-source Windows Virtual Display Driver (downloaded from its GitHub release, with SHA-256 verification).

## Tests

Pass `-UnitTests` (or `-Tests`) when building to compile the Windows CTest unit test suite, then run `ctest` from the build directory:

```powershell
.\windows\build.ps1 -Architecture x64 -UnitTests
ctest --test-dir "$env:LOCALAPPDATA\CokacRemoteBuild\build-x64" -C Release --output-on-failure
```

Pass `-HttpTests` to build `cokacremote-http-test.exe` for the raw TCP HTTP contract suite in `tests/windows/test_http_contract.py`.

To make the installer and the ZIP in `dist\`, run `.\windows\release.ps1`. `windows\tests\smoke_install.ps1 -Setup <setup.exe> -Screenshots <folder>` installs and uninstalls one for real; run it elevated, on a PC without CokacRemote.

To run the native Win32 panel UI smoke test in an interactive Windows session, run `tests/gui/windows_ui_smoke.ps1`.
