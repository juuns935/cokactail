# Changelog

All notable changes are documented in this file.
Each release section is the single source of truth for GitHub Release notes (extracted via `python3 scripts/extract-changelog.py <version>`).

## CokacRemote 1.4.10 (unreleased)

- **TailRemote v2.5.1**: everything TailRemote changed from v2.3.1 to v2.5.1 is in, except what this fork leaves out on purpose. The next eight entries describe it.
- **Binary control messages**: the web viewer and the host exchange keys, text, zoom, cursor and clipboard notices as binary frames. A viewer page left open from an earlier version must be reloaded.
- **Viewer**: H.265 is chosen automatically on iPhone and iPad, a picture that stands still is brought back, touch scrolling has momentum, and the picture size follows the window without a new connection. The list of sleeping devices is gone from its stream settings; the host's own window and `cokacremote wake` still wake them.
- **HDR without a switch**: a Mac display in HDR is shown in HDR when the browser can decode it and the screen it is shown on is HDR too, except with Data Saver on. The HDR setting is gone. Such a stream is H.265, also on a device for which H.264 would have been chosen, and the statistics say `H.265 HDR`.
- **Mac host**: HDR, 120 Hz virtual displays, input handled off the main thread, sound and picture on one clock, and steadier bitrate after quiet periods.
- **Sound and input on a fast network**: a large picture no longer makes the sound sent with it wait, and a lost input packet holds up the ones after it for less time. The Mac and Windows hosts also accept a pen with pressure, tilt and eraser, which the viewers of this fork do not send yet.
- **Typed text and input sources**: text from a phone keyboard is entered as key presses, as TailRemote does, only while the Mac's input source types Latin letters. With one such as Korean it is entered as text, so that it is not turned into Hangul.
- **Left out**: announcing the host on the local network, the fixed device ID that `GET /api/device` gives out without a password, Direct Network by default, update checks, Remote Unlock, the banner for the TailRemote iOS app, the Linux host, and the DMG compression that only macOS 14 and later can open.
- **The Windows host is back** for Windows 11 (x64), taken from TailRemote v2.5.1 with this fork's remote password, Tailscale-only access, access log and no updates. GitHub Actions makes an unsigned installer and a ZIP; there is no release yet. See [windows/README.md](windows/README.md).
  - The service that runs the host as SYSTEM, for the lock screen and administrator prompts, is installed only if its box in setup is ticked. TailRemote ticks it by default.
  - A test asks for the API routes without the password, and nothing is packaged unless they refuse.
  - The media socket, the access log and the time limit on requests to other hosts are the work of imsang27.
- **An upload ends with its sign-in**: signing out or changing the password while a file or folder was on its way did not stop it, and it was still saved. It is now refused, and what had arrived is removed.
- **Direct Network cannot be switched on, nor appear to be**: the host already refused to listen for it. `cokacremote direct on` now says so instead of saving the setting and printing addresses that did not work, and a settings file that has it on is read as off.
- **Wake requests without the password are limited**: other hosts pass a wake on to this one without its password. One address can now do that 20 times a minute, no longer without end.
- **Remote Unlock and remote access at the login window are removed**: nothing of CokacRemote runs as root any more. A locked Mac can still be unlocked remotely: open its address and type the account password. A Mac that has restarted can be reached only after someone has logged in at it. The menu item, the checkbox and `cokacremote login-window` are gone. If an earlier version had turned these on, this one removes the background service and the root-owned files the first time it starts, and says so if it could not.
- **Sound without short gaps**: sound packets over 480 bytes, as dense music makes them, were dropped. Packets of up to 1200 bytes are now sent.
- **A folder drop no longer loses files silently**: if part of a dropped folder cannot be read, the transfer is reported as failed.
- **A download that breaks off lets go of its file**: when the other side dropped the connection, this Mac sometimes kept the file open for up to five minutes. An upload dropped as it began could leave an empty file for as long.
- **Media keys are let go when the connection drops**: a volume, play or track key held at that moment stayed pressed on this Mac.
- **Caps Lock no longer holds up the host**: while an app that hangs is asked to switch the input source, the picture and the pointer keep going, and the keys typed meanwhile follow in order.
- **Korean/English key**: pressed on the connecting device, it switches this Mac between Korean and English, whatever the Caps Lock setting says. Until now it was entered as the Kana key of a Japanese keyboard. It still is if Korean is not among this Mac's input sources, or Japanese is. The Android viewer on a tablet set to Korean sends its right `Alt` as this key, but only to a Mac where it switches; elsewhere it stays the right Option key.
- **`⌘V` pressed on an Android device pastes what was copied there**: Chromium on Android does not tell a page that the `Meta` key is held. The viewer therefore did not see `⌘V` as a paste and did not send the device's clipboard first, so this Mac pasted its own.
- **Android viewer beside another app**: with another app in use on a second screen or in a split screen, the viewer did not notice that its user had left. Text copied there was then not pasted on this Mac, or was replaced by what this Mac copied. The viewer now leaves the device's clipboard alone meanwhile, and reads it again at the next paste.
- **The Android viewer can keep the remote password**: off until you turn it on. It saves the password of a host encrypted on the tablet and enters it after a fingerprint or the screen lock. Whoever can unlock the tablet can then control the host. See [SECURITY.md](SECURITY.md#passwords-saved-in-the-android-viewer).
- **The picture on an Android device no longer stops for seconds when much of it changes at once**: Chromium on Android makes its H.265 decoder for a small picture, and a single large frame ended it. The viewer then showed a still picture until it connected again. Such a frame now goes out as a key frame, for which Chromium makes a larger decoder. Other viewers get the same frames as before.
- **A host for Android**: a new app shares the screen of a tablet or phone over Tailscale, with the same remote password and an access log. Viewers can only watch until you allow more, and the web viewer says so. It takes no clipboard or files yet. It is built by GitHub Actions; there is no release yet. See [android/host](android/host/README.md).
- **An Android device can be controlled**: tap, hold, drag and scroll with a mouse, a trackpad or a touch screen, and type in any language with the keyboard of the viewer. The web viewer shows Back, Home and recent apps for it in place of the keys of a Mac. This is off until you turn on a switch in the app and the app's accessibility service in Android's settings, also after an update, and ends at once when you turn off either. Hovering, right clicks, clipboard and files are left out. Through a Mac, its host has to be of this version too. See [android/host](android/host/README.md#control).
- **An Android device under the address of a Mac**: with *Android Device…* in the menu bar, a Mac opens the Android host at its own address, on port 7444, so that no browser warns about a certificate and nothing has to be installed on the devices you view from. Off until you turn it on and have compared the fingerprint of the device. Picture and sound do not go through the Mac. See [android/host](android/host/README.md#through-a-mac-without-the-warning).
- **Android host**: it no longer ends when Android's keystore cannot make a key, says so instead, and does not replace its key when the keystore cannot read it for a moment. An IPv6 address, or an IPv4 address with a leading zero, is refused in the list of addresses, as neither works in a browser; a name that ends with a dot is the same name.
- **Android host**: the app closed itself when the first viewer came more than five minutes after the sharing had started, because Android accepts the consent to share the screen only that long. It now uses the consent at once and still captures nothing until someone watches. When the sharing cannot go on, or the device's encoder fails, the app stays open, and it and the viewer say what to do. Its window is no longer black for viewers, except while you type a password there, and the access log says why the app ended.
- **Mbed TLS 3.6.8**: the library that encrypts the connection to a viewer is updated from 3.6.4, with the fixes made since. One stops a cut-off first message from a viewer from being read past its end; another lets that message arrive in several pieces.

## CokacRemote 1.4.8 (2026-12-24)

- **Complete key events**: remote keys now carry the HID event that those of a real keyboard carry, with the key that was pressed when Fn turned it into another. macOS needs that to tell `fn⌃←` (window tiling) from `⌃Home`.
- **Force Quit works**: `⌥⌘⎋` now opens the Force Quit window of the remote Mac. macOS ignores it as a posted event, so it is entered through the HID system.
- **No key is dropped**: keys without a web name, such as Mission Control and brightness, are now passed on from the viewer app, and media keys work.

## CokacRemote 1.3.6 (2026-12-23)

- **Caps Lock switches the input source on this Mac**: on a Mac set to "Use the Caps Lock key to switch to and from ABC", Caps Lock pressed on the connecting device did nothing here, because macOS makes that switch only for a real keyboard. The host now asks the app being typed in to switch, as the Input menu does. No key is pressed for it, so it does not depend on the `⌃Space` shortcut. With the setting off, Caps Lock is passed on as before.

## CokacRemote 1.3.2 (2026-12-20)

- **Access log: nothing is deleted any more**: the log used to keep about 2 MB and drop older lines to make room. A full file is now set aside under a name that carries the time (`access.log.20261220-213005-123`) and kept until you remove it, and `cokacremote log` reads back through those files. The same holds for the login window's log.
- **Access log: repeated attempts are counted, not listed**: a sign-in attempt that failed or was refused used to add a line every time, with no limit, so a device on the tailnet could fill the log, and push earlier sign-ins out of it, without knowing the password. Such attempts are now written once and then counted, one line a minute (`repeated=412 within=60s`). Refused requests in the login window's log are counted the same way.

## CokacRemote 1.3.1 (2026-12-20)

- **Requests to other devices are bounded**: when the host asks another device on the tailnet what it is, or passes a wake request on to it, the reply is now limited to 64 KB and a few seconds in total, and a redirect is no longer followed. Before, one device on the tailnet could answer with an endless reply to use up the host's memory and keep the peer list from loading, or redirect the host's request to another address.
- **The login window copy is always the app itself**: if the installed app's path was a symbolic link, the link was copied into the root-only folder instead of the app, and its signature check, which follows links, still passed. The program run as root at the login window would then have stayed in a place that can be changed afterwards. The app behind a link is now what gets copied, and a copy in which the app, its `Contents` or its program is a link is refused.

## CokacRemote 1.3.0 (2026-12-20)

- **Remote access at the login window (macOS, experimental)**: a new option, off by default, makes the Mac reachable after a restart or a logout, before anyone has logged in. Connect with the usual address and remote password to see the login window, then log in with your account password. Turn it on from the menu bar icon (Allow Remote Access at the Login Window) or with `cokacremote login-window on`. It needs Remote Unlock on, FileVault off, and Tailscale running as a system daemon. Before login only the screen, keyboard and mouse are available. Turning it on takes an administrator's password. It runs a restricted, signature-checked copy of the host as root at the login window, and its sign-ins appear in `cokacremote log`; see [SECURITY.md](SECURITY.md). Not yet confirmed on a real Mac.
- **Media is tied to the Tailscale interface**: the UDP socket of a session used to listen on every network interface and drop packets by source address, which a device on the same Wi-Fi could forge to get its packets looked at (not to connect). It is now bound to the Tailscale interface, and a session is refused if that cannot be done.
- **Access log (macOS)**: connections that pass the password check but cannot be started are now recorded as `session-failed` with the reason.
- **macOS only: the Windows and Linux hosts were removed.** They were carried over from upstream and never verified here. Their sources, tests, packaging and the Windows build workflow are no longer in the repository; they remain in upstream TailRemote and in this repository's history up to `cokacremote-v1.1.0`. The web viewer still works from Windows, Linux and mobile browsers.

## CokacRemote 1.1.0 (2026-12-19)

- **Access log (macOS)**: the host now records sign-ins that worked or failed, sign-in attempts that were blocked for too many wrong passwords, sign-outs, password changes, and remote sessions starting and ending, with the time and the other device's tailnet address and name. Read it with `cokacremote log`, or open `~/Library/Logs/CokacRemote/access.log`. It never holds passwords, session tokens, screen or input content, or file names. The Windows and Linux hosts do not have it.
- Removed upstream's release workflow, which this repository cannot run; releases are made with `scripts/make-dmg.sh`.
- The Windows build workflow now runs only when started by hand, because Windows is not a supported platform.
- Removed the last places that still showed upstream's version number.

## CokacRemote 1.0.0 (2026-12-19)

The first release of CokacRemote, a fork of TailRemote v2.3.1. Version numbers start again at 1.0.0 and are unrelated to upstream's; release tags are named `cokacremote-v<version>`.

Everything below this section is the upstream TailRemote changelog, kept for history.

### Changes in this fork
- **Remote password required on all hosts**: macOS, Windows, and Linux hosts refuse remote screen, input, clipboard, and file access until the viewer enters a host password. Set it from the footer of the hub window on each host, or with `cokacremote password`. Verifiers are stored as Argon2id; sessions are bound to the caller's tailnet address, expire when idle, and are revoked on logout or password change. See [SECURITY.md](SECURITY.md).
- **Direct Network (LAN / VPN) mode disabled**: plain HTTP cannot carry the password safely, so the hub no longer shows the LAN / VPN tab and `direct on` / Linux `--direct` are refused.
- **No auto-update**: the hosts no longer contact an update server.
- **Locale packs served by the host** instead of a CDN.
- **Linux**: remote state-changing API requests must carry an `Origin` header, matching macOS and Windows.
- **Only macOS is verified.** The Windows and Linux hosts carry these changes but have not been checked by the maintainer; see the README.
- **Renamed to CokacRemote** (command `cokacremote`, identifier `com.cokacdir.cokacremote`), with links pointing at this repository and a source-code link on the connection screen. Settings from a TailRemote install are not carried over.

## v2.4.0 (2026-12-21)

> Native apps for iPad, Android, Desktop & Steam Deck: [tailremote.com/apps](https://tailremote.com/apps/) (feedback: [#179](https://github.com/LewisOrton/tailremote/issues/179)).

### Highlights
- **Ubuntu & Debian Linux support (`.deb`, amd64 / arm64) and broader Wayland desktop support**: Added `.deb` packages with in-app update support, `xdg-desktop-portal` + PipeWire capture and RemoteDesktop/EIS input for GNOME and KDE Plasma 6, Sway headless virtual displays, native portal virtual displays with dynamic resolution resizing, and runtime software H.264 fallback.
- **Map-like mobile touch gestures**: Added momentum pan and scroll inertia, rubber-band edge bounce, one-handed tap-and-drag thumb zoom with deferred single-tap clicks, velocity-based touch mouse-mode pointer acceleration, crisper click feedback, and faster PWA shell startup.
- **On-demand 120 Hz macOS virtual displays**: Enabled native 120 Hz virtual display mode on macOS hosts with capped HEVC PTS stepping.
- **Direct Network default when Tailscale is absent & persistent auth**: Automatically enables Direct Network on macOS, Windows, and Linux when Tailscale is not installed, persists Direct Network session cookies across restarts, and advertises `_tailremote._tcp` over mDNS for native apps.
- **Binary WebRTC DataChannel protocol**: Migrated all uplink and downlink DataChannel control and input frames across macOS, Windows, Linux, and Web to compact binary opcodes with zero JSON parsing on the DataChannel.
- **Leaner OTA & Linux packages**: Switched macOS OTA archives to ARM64 BCJ `.tar.xz` (macOS 14+) and enabled `-Oz` / `DT_RELR` / extreme xz compression for Linux packages.
- **Signed installer sizes**: macOS `595 KB` `.dmg` (`499 KB` ARM64 `.tar.xz` OTA), Windows `558 KB` EV-signed `setup.exe` (`695 KB` `.zip`), Linux `312 KB` amd64 `.deb` / `300 KB` arm64 `.deb` / `324 KB` Arch `.pkg.tar.zst`.

### Fixes
- **Windows Remote Unlock & panel reliability**: Guarded Windows Graphics Capture initialization with an SEH fallback to DXGI Desktop Duplication to prevent `0xc0000409` crashes under the SYSTEM service on Windows 10 (#233, #236), added Direct2D software render target fallback for blank white panels (#171), added cooldown expiry to tray bridge PID suppression (#216), and hardened updater drain, installer COM launch, and software NV12 buffer reuse.
- **Linux GPU, VA-API & panel fixes**: Aligned linear DMA-BUF strides for Intel `iHD` VA-VPP to eliminate diagonal skew on non-64-byte-aligned virtual display resolutions, honored required VA-API HEVC AMP flags on Intel Iris Xe (#187), selected the compositor's DRM render node on multi-GPU hosts (#221), fixed idle panel CPU spin (#230), enabled Linux text input injection for mobile keyboards (#185), added fractional scale rendering and CSD to the Wayland panel, and fixed portal reconnects and DMA-BUF-to-SHM PipeWire renegotiation.
- **macOS daemon, input & status fixes**: Auto-refreshed the privileged input daemon after app updates (#234), added ASCII hardware key mapping so mobile keyboards work on the macOS lock screen (#184), cached Screen Recording and Login Items status off the HTTP request path (#205), preferred renamed Tailscale machine names in My Devices (#173), and stabilized CoreGraphics display enumeration.
- **iOS, iPadOS & Web viewer fixes**: Enabled automatic H.265 selection with explicit `fmtp` level-id on iOS/iPadOS WebKit (#192, #198), added a two-stage stalled video presentation watchdog for iPad Safari PWAs (#193), preserved 1:1 scroll position on display panel refresh (#201), restored touch cursor scale after tapping (#202), and failed folder drops cleanly on read error instead of reporting partial uploads as success (#200).
- **Transport, audio & LAN pacing**: Unified the desktop Opus audio packet ceiling at 1200 bytes to eliminate stereo peak dropouts, expanded the TailRTC TX slab to 2048 slots, raised LAN path impairment thresholds and pacer burst headroom, paced hover settle retransmits past 60 Hz, and hardened SDP, SCTP, and session teardown paths.

## v2.3.2 (2026-12-19)

> Windows hotfix release (macOS remains on v2.3.1, Linux remains on v2.3.0). Native apps for iOS, Android & Steam: [tailremote.com/apps](https://tailremote.com/apps/).

### Fixes
- **Windows remote cursor visibility (#199)**: Kept the remote cursor visible when Windows reports touch-suppressed cursor state, runs without a physical mouse attached, or runs in Remote Unlock SYSTEM service mode.

## v2.3.1 (2026-12-19)

> macOS hotfix release (Windows and Linux remain on v2.3.0). Native apps for iOS, Android & Steam: [tailremote.com/apps](https://tailremote.com/apps/).

### Fixes
- **macOS Tailscale Serve 403 regression (#188)**: Accepted Mac App Store Tailscale code signatures alongside Developer ID builds in loopback proxy verification, and handled restricted kernel socket table lookups on macOS 27 so both Mac App Store and standalone Tailscale Serve connections work reliably.

## v2.3.0 (2026-12-19)

> Native apps for iOS, Android & Steam: [tailremote.com/apps](https://tailremote.com/apps/) (feedback: [#179](https://github.com/LewisOrton/tailremote/issues/179)).

### Highlights
- **Color-accurate wide-gamut & HDR10 streaming (ITU-T H.273 / CICP)**: Added native Display P3 wide-gamut streaming on macOS, opt-in 10-bit HDR10 (BT.2020 / PQ) streaming on Windows (#12), and accurate sRGB BT.709 VUI colorimetry signaling on Linux NVENC and VA-API encoders.
- **Cross-OS Swap Ctrl / Cmd & fullscreen system key lock**: Added an optional Swap Ctrl / Cmd toggle in Advanced & diagnostics for macOS <-> Windows/Linux workflows (#15), plus full system shortcut locking in fullscreen mode with automatic key release on exit.
- **Per-device multi-window coexistence & automatic takeover**: Multiple viewer windows on the same device now coexist cleanly, while connecting from a different device smoothly takes over the active session (#81).
- **In-app release notes & 8-language native copy polish**: macOS and Windows update prompts now show concise release notes before installing, alongside a full localization polish across all 8 non-English languages and updated READMEs.
- **Opus stereo audio & cross-platform trackpad magnify**: Negotiated stereo Opus audio end-to-end, followed Windows default playback device changes automatically, and added pinch-to-zoom magnify gesture handling on Windows and Linux hosts.
- **Signed installer sizes**: macOS `.dmg` `567 KB` (`550 KB` `.tar.xz` OTA), Windows `setup.exe` `542 KB`, Arch Linux `.pkg.tar.zst` `272 KB`.

### Fixes
- **Windows encoding, capture & Remote Unlock reliability**: Switched Windows MFT encoding to async callbacks with bounded teardown (#157), fixed 120 Hz WGC capture cadence and encoder shutdown crashes (#46, #60), added AMD AMF zero-frame hardware fallback and BT.709 SDR transfer, ran clipboard file reads and downloads in the active session user context under Remote Unlock (#65), and improved locked-session and virtual display driver diagnostics (#147, #148).
- **macOS Tailscale, appearance & app polish**: Preserved active Tailscale Serve routes across transient reconnects (#145), added a main menu so Command+Q quits from the Hub window (#168), aligned the macOS app icon padding to standard squircle bounds (#165), fixed light-mode status badge contrast (#143), restored virtual display modes cleanly after all viewers disconnect, and surfaced non-modal feedback for Launch at Login and Remote Unlock failures.
- **Linux VA-API & Tailscale reliability**: Selected 32x32 default HEVC CTU geometry for Intel Gen9 `EncSlice` VA-API (#117), isolated `tailscale status --json` stderr and logged `tailscale serve` errors (#163, #164), and preserved startup headless display ownership across mode changes.
- **Web & mobile viewer fixes**: Added manual Display Match/Restore controls on phone viewers (#128, #129), auto-resumed unexpectedly paused video on iPadOS/iOS (#149), probed H.264 Main levels in viewer offers (#139), fixed dual-stack ICE/DTLS handshakes for Firefox (#146), resolved `169.254.x.x` link-local Direct Network ICE candidates, and fixed Ctrl+Wheel routing, fractional wheel deltas, and disconnect input release.
- **Security hardening across hosts and transport**: Enforced per-boot loopback management capability keys, verified loopback Tailscale proxy peers on macOS and Linux, enforced macOS session route ownership and console-user validation in the privileged input daemon, hardened Windows service install paths, named pipes, WinHTTP redirects, and uninstaller env passing, stripped bidi control characters from uploaded filenames, and hardened TailRTC SDP, DTLS, SRTCP, and SCTP parsing.

## v2.2.0 (2026-12-17)

### Highlights
- **Phone-matched macOS virtual displays**: Create a dedicated macOS virtual display matched to your iPhone or Android screen aspect ratio straight from your phone browser, giving you a macOS desktop monitor fit to your phone.
- **1-click inline display switcher and iPad/mobile Match Screen polish**: Added a flat inline display switcher in the viewer toolbar for 2 to 4 displays (#28), streamlined the Display popover with aligned action controls, and added orientation-aware and standalone PWA stage matching for iPad and mobile viewers (#91, #92).
- **Default Chromium browser support**: Launch the frameless viewer in your default Chromium-based browser (such as Brave, Edge, Vivaldi, Arc, or Helium) across macOS, Windows, and Linux instead of forcing Chrome (#32).
- **Linux update notifications and 1-click terminal upgrade**: Added automatic update checks, a footer update pill, and a 1-click terminal upgrade launcher to the Linux Wayland panel.
- **Weak-network pacing, on-demand viewer locales, and leaner builds**: Improved low-RTT weak-network congestion pacing and playout delay, switched non-English viewer language packs to load on demand with local caching, simplified user-facing error copy across web, macOS, Windows, and Linux, rendered the app icon in the Windows installer header, and trimmed binary overhead across platforms.
- **Signed installer sizes**: macOS `.dmg` `541 KB` (`524 KB` `.tar.xz` OTA), Windows `setup.exe` `512 KB`, Arch Linux `.pkg.tar.zst` `262 KB`.

### Fixes
- **macOS auto-hide Dock reveal**: Preserve exact screen-edge pointer coordinates and deltas so the macOS auto-hide Dock reveals reliably from remote browsers (#39).
- **macOS display wake after unlock**: Keep the macOS user-activity power assertion alive across display wake and active remote sessions so unlocked displays do not immediately turn off again (#107).
- **macOS Tailscale detection and readiness**: Detect the Tailscale binary inside localized macOS application bundles (#82) and report a clear readiness error when Tailscale is running in userspace networking mode (#84).
- **iPad hardware keyboard shortcuts**: Release modifier-chord keys omitted by Apple browsers and restore stage focus so hardware keyboard shortcuts keep working (#88).
- **International keyboards and IME keys**: Sync the Wayland virtual keyboard keymap and active layout group with the Linux host (#73), map Korean Han/Eng (`Lang1` / `HangulMode`) to `VK_HANGUL` on Windows (#93), and map remaining IME, media, context menu, and `IntlHash` key codes across hosts.
- **Web viewer clipboard and foreground watchdog**: Restore the missing decoded-frame helper in the foreground watchdog (#65) and add HTTP and Safari clipboard sync fallbacks in the web viewer.
- **Windows virtual display and Remote Unlock diagnostics**: Detect when the virtual display driver is disabled in status and display creation (#67), report structured Remote Unlock setup failures including unconfigured stopped services (#69), and refresh secure desktop state cleanly after blocking capture reads.
- **Direct Network custom port visibility**: Keep the Direct Network port editor visible while Direct Network is disabled on macOS and Windows so you can configure a custom port before enabling it (#105).
- **Release, packaging, and security hardening**: Remove Arch package UFW hook mutations and pin `esbuild` across release builds (#56), document plain HTTP transport for LAN and VPN Direct Network mode in `SECURITY.md` (#61), and enforce fail-closed macOS Developer ID signing and notarization in release workflows (#62).

## v2.1.0 (2026-12-15)

### Highlights
- **Faster trans-Pacific WAN and Wi-Fi frame pacing**: Aligned Windows and macOS capture cadence with RTT-adaptive playout delay, PeakConstrainedVBR, and congestion pacing for smoother 60 fps browser streaming with zero freezes.
- **Windows Ctrl+Alt+Del (SAS) support**: Added a Ctrl+Alt+Del button in the viewer toolbar backed by the Windows Remote Unlock service (#24, #51).
- **Native file drag-and-drop and Linux Direct Network persistence**: Improved macOS/Windows drop-target handling and native drag injection, plus Linux Direct Network persistence, Wake-on-LAN relay, and XDG Omarchy theme support.
- **Linux system OpenSSL 3 and leaner binaries**: Switched Linux `tailrtc` builds to system OpenSSL 3 with leaner macOS, Windows, and Arch Linux packages.
- **Signed installer sizes**: macOS `.dmg` `540 KB` (`522 KB` `.tar.xz` OTA), Windows `setup.exe` `512 KB`, Arch Linux `.pkg.tar.zst` `258 KB`.

### Fixes
- **macOS self-updater bundle validation**: Resolve symlinks via `realpath` and verify bundle ID and app structure before replacing the installed app (#27), and fix menu bar update click handling (#19).
- **Linux Xwayland startup crash**: Added XKB lock indicator definitions to the Linux virtual keyboard keymap so `fcitx5` and Xwayland no longer crash on host startup (#30).
- **Windows lock screen and display switching**: Respawn the Windows capture thread on secure desktop switches (#33), preserve virtual display refresh rate across mode changes, and keep WebRTC sessions connected during display mode switches (#42).
- **Direct Network adapter ranking**: Prioritize physical LAN interfaces over virtual/host-only adapters on Windows and exclude `198.18.0.0/15` on macOS (#38).
- **Notch-aware Match Screen and display mode sync**: Use usable fullscreen viewport dimensions on notched MacBooks (#40) and prevent stale status refreshes from overwriting applied display modes.
- **Input and wake reliability**: Forward mouse Back/Forward side buttons instead of triggering browser navigation (#25), preserve physical key forwarding with active CJK IMEs (#26), and recover macOS capture cleanly after sleep/wake.
- **Release pipeline hardening**: Pin build tool and action versions and restrict release asset overwrites to drafts (#56).

## v2.0.0 (2026-12-12)

### Highlights
- **Native Linux / Omarchy (Arch Linux & Hyprland) host**: Pure-C11 host packaged as a `~293 KB` Arch `.pkg.tar.zst` with a native Wayland control panel, hardware VA-API (AMD & Intel) and NVENC H.264/HEVC encoding, PipeWire Opus stereo audio, virtual displays, Wayland drag-and-drop and clipboard sync, automatic DPMS display wake and sleep inhibit, Wake-on-LAN (`/api/wake`), and automatic `ufw` `tailscale0` rule setup on package install.
- **Cross-platform file drag-and-drop & clipboard polish**: Seamless file drag-and-drop, file-manager drop targeting, and clipboard sync across macOS, Windows, and Linux.
- **Streaming, TailHTTP & visual polish**: Streaming and latency improvements, TailHTTP static file and bundled web asset optimizations, automatic system and browser language detection across all 9 locales, updated 3D app icons, and mobile touch viewer refinements (one-handed mouse dock hold-and-slide drag, responsive dock scaling, grouped arrow keys, **Maxxing** and **Data Saver** stream modes, and compact WebRTC stats in **Copy for AI** diagnostics).
- **Reliability & updates**: Windows GPU-less VM software capture and H.264 fallback, more reliable automatic Windows Firewall setup across all network profiles, independent per-platform update version tracking, and improved Hub window stability across platforms.

## v1.2.2 (2026-12-10)

### Fixes
- **macOS launch crash fix**: Fixed an Objective-C runtime crash (`SIGABRT`) that could occur when opening or resizing the TailRemote Hub window in `v1.2.1`. Windows binaries are unchanged from the signed `v1.2.1` release.

## v1.2.1 (2026-12-10)

### Highlights
- **Both installers back under 500 KB**: Trimmed binary and packaging overhead across both platforms and added a strict `< 500 KB` CI size gate on every release.
- **Windows hardware encoder sharpness & bitrate control**: Improved NVIDIA NVENC, Intel Quick Sync, and AMD AMF rate control and post-scroll text refinement across 1080p, 1440p, and 4K.
- **High-RTT weak-network recovery**: Improved TailRTC congestion recovery, NACK/RTX pacing, and static-frame refinement on 150-240 ms links.

### Fixes
- **macOS Spaces & Mission Control shortcuts (#14)**: Preserved native CoreGraphics arrow and function key classification flags so `Ctrl+Arrow` switches Spaces and triggers Mission Control reliably from remote browsers.
- **Windows hybrid-GPU Remote Unlock Lock Screen (#16)**: Hardened secure desktop capture with cross-adapter DXGI output fallback and a safe secure-desktop fallback path on hybrid-GPU laptops running in SYSTEM service mode.

## v1.2.0 (2026-12-10)

### Highlights
- **Razor-sharp 1440p60 / 4K60 text clarity & weak-network recovery**: Overhauled TailRTC pacing, congestion recovery, and post-scroll refinement across macOS and Windows. Cuts 1440p60 HEVC full p99 latency by 85% (17.2 ms vs. 113.0 ms), cuts 4K60 HEVC CPU usage by 50%, snaps dense text sharp within half a second of stopping, and keeps high-RTT / lossy links crisp and responsive.
- **Wake-on-LAN & Tailnet relay wake**: Wake sleeping machines on your LAN directly from the macOS/Windows panel, browser viewer, or `tailremote wake` CLI, automatically relaying magic packets through any online peer on the same network.
- **Self-contained Windows `TailOpus` (128 kbps) & `MiniQr`**: Replaced third-party `libopus` and `qrcodegen` with zero-dependency in-tree encoders for cleaner 128 kbps stereo audio and a leaner Windows host.
- **Folder drag-and-drop & instant clipboard transfer**: Drop full folders recursively with independent transfer jobs, live progress queue, and immediate remote clipboard upload.
- **Windows HDR-to-SDR tone-mapping**: Automatically captures Windows HDR desktops in FP16 and tone-maps to BT.709 SDR so colors stay accurate instead of washed out.
- **Chrome-first frameless Connect**: Clicking Connect on macOS or Windows now prioritizes Chrome (`--app` frameless window) for the best WebRTC hardware HEVC experience, falling back cleanly to Edge, Brave, or the system browser.

### Fixes
- **Non-US keyboards & dead keys**: Inject Windows Set-1 hardware scan codes and forward dead keys accurately across international layouts.
- **Windows reliability**: Skip background Tailscale peer discovery in LAN-only mode (#8), fix WGC `FrameArrivedHandler` COM marshaling (#10), accept Tailscale `/subproc` in non-elevated Serve checks (#11), and fix Win10 WGC stalls and cross-GPU readback.
- **Web & mobile viewer**: Click-to-expand top bar, 120s auto-reconnect across host reboots, iPad Safari pinch-zoom and Magic Keyboard cursor fixes, Android Chrome tab-switcher zoom preservation, English-only diagnostic telemetry, and hardened viewer state transitions.
- **macOS virtual displays & viewport scaling**: Retry virtual display activation cleanly and cap ScreenCaptureKit capture size to the viewer's physical display resolution.
- **Release integrity**: Added SLSA build-provenance attestations and pinned all release workflow actions to immutable commit SHAs.

## v1.1.0 (2026-12-08)

### Highlights
- **Both installers under 500 KB**: Offloaded DTLS/SRTP crypto to native OS libraries (`CommonCrypto`/`Security.framework` on macOS, Windows CNG on Windows), trimmed DTLS client code and unused dependencies, bringing both signed installers below 500 KB (macOS notarized `.dmg` 474 KB, Windows EV-signed `setup.exe` 484 KB, `TailRemote.exe` under 1 MB).
- **10-byte binary input protocol**: Replaced JSON on the high-frequency mouse, wheel, and keyboard DataChannel hot path with fixed-size binary frames (-92% payload size).
- **Streamlined zero-JSON CLI**: Removed `--json`, `devices`, and `open` (run `tailremote` with no arguments to open the window). `tailremote status` now expands version, displays, active sessions, and Tailnet peers in one plain-text view, and `tailremote update` upgrades in place.

### Fixes
- **Android Chrome + Retina macOS**: Probe and upgrade HEVC `level-id` so Android Chrome no longer clamps Retina Mac capture down to 922x598.
- **Windows audio**: Auto-reopen WASAPI loopback on `AUDCLNT_E_DEVICE_INVALIDATED` (display wake / resolution switch) and keep web Sound button state in sync.
- **macOS**: Fixed background Tailscale peer refresh flicker in LAN-only Direct Network mode (#8).
- **Windows**: Fixed physical display adapter resolution via CCD on hybrid-GPU laptops (#7).
- **Windows**: Direct-launch the user's default browser via `AssocQueryStringW(ASSOCF_IS_PROTOCOL)` to avoid the Windows 11 "Select an app to open this 'https' link" prompt with Firefox and other non-Chromium browsers.
- **macOS & Windows**: Added a brief grace window on wake / network switch so transient Tailscale blips do not flash disconnect errors.
- **Web**: Stripped dangling `<link rel="modulepreload">` tags from release bundles (eliminating console 404s on load).

## v1.0.2 (2026-12-07)

### Highlights
- **Instant sharp Frame 0 & overhauled congestion control**: 12 Mbps LAN startup with crisp idle keyframes on macOS, 72% lower P95 queue delay, and eliminated 4K semi-idle bitrate starvation.
- **Native image & rich HTML clipboard**: Preserved images and rich HTML across macOS, Windows, and web viewer paste without breaking remote clipboard ownership.
- **One-click "Copy for AI" troubleshooting**: Concise plain-language error cards across macOS, Windows, and web with a sanitized diagnostic bundle referencing `SKILL.md`.

### Fixes
- **macOS & Web**: Fixed >4K Retina codec negotiation so high-DPI displays no longer fall back to 720p.
- **Windows**: Fixed Tailscale Serve 403 errors for non-admin users via Win32 SCM status checks and `net.selfIps`.
- **Windows**: Restored the fullscreen button in Chromium `--app=` standalone windows and replaced raster badges with crisp Direct2D vectors.
- **macOS**: Handled stale `/usr/local/bin/tailscale` wrapper scripts cleanly.

## v1.0.1 (2026-12-07)

### Highlights
- **Lower end-to-end latency**: Decoupled A/V sync, 1 ms Windows capture/pacing, and split hover mouse movement onto an unreliable unordered DataChannel (`PR-SCTP`) to eliminate head-of-line blocking on lossy Wi-Fi.
- **Smarter large-file transfer pacing**: Dynamically throttles HTTP file uploads (`HTTPTransferPacer`) when TailRTC GCC detects congestion during an active desktop session, restoring full speed once clear.
- **Native image & file paste**: Browser `paste` event now handles images (including TIFF) and Finder/Explorer file paste cleanly.

### Fixes
- **Web**: Instant sharp recovery when returning to a backgrounded browser tab or macOS fullscreen Space.
- **macOS**: Fixed bottom-bar updater layout bounce and refreshed `latest.json` before retrying failed updates.

## v1.0.0 (2026-12-06)

### Highlights
- **Custom pure-C WebRTC engine (`TailRTC`)**: Hardware-accelerated HEVC/H.264 video (`VideoToolbox`, NVENC, AMF, QuickSync), Opus audio, congestion control, and data channels with zero `libwebrtc` dependency.
- **Zero-framework native hosts**: Pure AppKit + `Network.framework` (`TailHTTP`) on macOS (signed & notarized `.dmg`), and pure Win32/Direct2D + Winsock2 (`TailHTTP`) on Windows (GlobalSign EV-signed installer).
- **In-session hot display switching & virtual displays**: Native HiDPI virtual displays on headless Macs, 1-click signed virtual display driver on Windows, and seamless display switching without reconnecting.
- **Desktop & touch viewer**: Frameless desktop app window, GPU local cursor and touch dock on phones/tablets, 3-zone drag-and-drop file transfer, and optional Lock Screen / UAC unlock helper.
- **CLI & AI agent ready**: `tailremote` CLI and `SKILL.md`.
