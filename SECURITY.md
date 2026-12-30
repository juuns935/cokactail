# Security Policy

## Security Model

CokacRemote is designed around peer-to-peer, end-to-end encrypted remote access:

- **Tailscale mode (default)**: All signaling and media run directly over your private Tailscale WireGuard tailnet via Tailscale Serve HTTPS (`7443`) and WebRTC DTLS/SRTP, with no third-party relay servers and no CokacRemote account.
- **Nothing listens on any other network**: the web and control service listens on the loopback address only and is reached through Tailscale Serve, whose requests are checked to come from the Tailscale process. The media socket of each session is tied to the Tailscale network interface (`IP_BOUND_IF`), so macOS does not deliver to it anything that arrives on Wi-Fi, Ethernet or another VPN, and packets whose source is not a Tailscale address are dropped as well. If the socket cannot be tied to that interface, the session is refused rather than opened on all interfaces. Requests arriving through Tailscale Funnel are refused.
- **Remote password**: Every remote connection must enter a host password before it can view the screen, send input, use the clipboard, or transfer files. Set it on the host from the footer of the CokacRemote hub window, from the menu bar, or with `cokacremote password`; until one is set, remote access is refused.
  - The host stores only an Argon2id verifier (64 MiB, 3 passes), never the password, in `settings.json`. Passwords are 8 to 1024 bytes.
  - A successful login issues a random 256-bit session token that lives only in the page's memory, is bound to the caller's tailnet address, expires after 2 minutes without contact or 12 hours in total, and is revoked on logout. Reloading the page or opening another tab asks for the password again.
  - Changing the password closes every remote session. An upload still on its way ends with its sign-in, and what had arrived is removed. A download that has started goes on to its end. Five wrong passwords from one address start an increasing wait (up to 64 seconds); 25 across all addresses apply the wait to everyone.
  - Without a password, tailnet peers can still read `GET /api/device` (device name, type, LAN interface addresses used for Wake-on-LAN) use `/api/control-state` (which only reports or ends the caller's own sessions), and `POST /api/wake` (which makes this host send a Wake-on-LAN packet on its own LAN, to any MAC address; it accepts 20 a minute from one address). Other CokacRemote hosts need these for peer discovery, reverse control, and relayed wake. The static web UI files are also served without a password.
  - **Direct Mode is disabled**, because it would carry the password over plain HTTP. No setting, command or request turns it on. The description below applies to upstream TailRemote builds only.
- **Direct Mode (LAN / VPN)**: Serves the web UI, authentication, and signaling over plain HTTP (no built-in TLS) using a host-generated access token, per-IP rate limiting, and `HttpOnly`/`SameSite` session cookies, with WebRTC DTLS/SRTP for media and data. Because HTTP authentication and WebRTC signaling are unencrypted, an active or passive attacker on an untrusted LAN can intercept the access token or session cookie, or perform a man-in-the-middle attack on signaling SDP (including DTLS fingerprints). Use Direct Mode only on a trusted private LAN or inside an encrypted VPN/mesh tunnel, and never expose the Direct Mode port to the public internet or untrusted networks.
- **Nothing runs as root**: the host is an ordinary app of the logged-in user. Versions up to 1.4.8 could install a root daemon (Remote Unlock) and a root copy of the host for the login window; this version removes both when it starts, and says so if it could not. Their old log, if any, stays in `/Library/Logs/CokacRemote` (delete it with `sudo rm -r /Library/Logs/CokacRemote`).

## Passwords Saved in the Android Viewer

The Android viewer app can keep the remote password on the tablet. This is off until its user turns it on, and changes nothing on the host: a saved password is entered in the same sign-in page and meets the same check and limits. While it is off, a password manager set up on the tablet can offer to save the password, as in a browser; what follows does not apply to that.

- **Encrypted**: with an AES-256-GCM key in the Android Keystore that cannot be exported and works once for each time the user confirms with a fingerprint or the screen lock. A tablet without a screen lock cannot save a password. Taking the screen lock off destroys the key.
- **One host each**: a password is saved only after the host accepted it, for that exact `https` origin (name and port), and is given only to a page of that origin. Links and redirects to other addresses do not open in the app.
- **Not retried**: it is entered at most once for each time the sign-in page opens, and only after a confirmation. If the host answers that it is wrong, it is deleted.
- **Not copied**: it is left out of Android's backups and transfers to another device, and is not written to logs.
- **Limits**: whoever knows the tablet's screen lock can use the saved password, and with it the host. While it is being entered, or waits for the confirmation that saves it, the password is in the memory of the app and the page, as one that is typed is. A debug build, which is what the *Android Viewer* workflow makes, lets a computer that the tablet allows to debug it look into that memory.

## Access Log

The host keeps a record of who reached it and when, so that sign-in attempts you did not make are visible. Read it with `cokacremote log [N]`, or directly at `~/Library/Logs/CokacRemote/access.log` (also in Console.app under Log Reports) or, on Windows, `%ProgramData%\CokacRemote\Logs\access.log`.

- **Recorded**: the host starting; each sign-in that worked (`login-ok`) or failed (`login-failed`); attempts refused while too many wrong passwords are being counted (`login-blocked`) or because no password is set (`login-refused`); sign-outs; password changes; connections that passed the password check but could not be started (`session-failed`, with the reason); and each remote session starting and ending, with its length and, when it was closed because the sign-in ended, the reason. Sign-ins to an [Android device opened through this Mac](#an-android-device-opened-through-a-mac) are there too, with its name (`tablet=...`), and turning that on and off. Each line has the local time and the other device's tailnet address, and for sessions its Tailscale name.
- **Never recorded**: passwords (right or wrong), session tokens, anything shown on the screen or typed, clipboard contents, and file names.
- **Storage**: a text file readable only by your user (`0600`, in a `0700` folder). Nothing in it is ever deleted: when the file reaches about 1 MB it is set aside in the same folder under a name that carries the time (`access.log.20261220-213005-123`) and a new one is started. The files set aside stay until you remove them yourself, and `cokacremote log` reads back through them. On Windows the folder has the same private permissions as the settings file next to it. Nothing is sent anywhere.
- **Repeated attempts are counted, not listed**: a sign-in attempt that fails or is refused can be made without limit by any device on the tailnet, so only the first from an address is written at once; while they continue, one line a minute gives their number (`login-blocked peer=... repeated=412 within=60s`). Otherwise such attempts could make the log grow without limit. Sign-ins that worked, sign-outs and sessions are always written one by one.
- **Limits**: someone with access to your user account on the host can read, edit or delete the file, so it is evidence against remote intruders, not against a compromised host. Requests that never try to sign in, such as a peer listing this device, are not recorded.

## Platform Coverage

Everything above describes the macOS host. The Linux host of upstream TailRemote is not part of this project.

### Android

The [Android host](android/host/README.md) shows the screen and takes no input, clipboard or files. The remote password, the limits on wrong passwords and the session tokens are the same code as on macOS. What differs:

- **It serves HTTPS itself**, on TCP 7443, as the Tailscale app for Android cannot do it for another app. The web service and the media socket are both tied to the network interface of Tailscale (`SO_BINDTODEVICE`), so Android's kernel gives them nothing that arrives on Wi-Fi, mobile data or another VPN. If that fails, or while Tailscale is off, nothing listens. An interface counts as Tailscale's only if it also has an address of Tailscale's own IPv6 range. Requests whose source is not a Tailscale address are refused as well.
- **Which address it is opened under is checked**: a request has to name the device's own Tailscale IP address or one that you entered in the app, and an action has to come from a page of that same address. A proxy cannot name the other device's address: `X-Forwarded-For` is ignored.
- **Its certificate is its own.** The key is made in the Android Keystore and cannot be read out, not even by the app. No authority vouches for it, so a browser warns; compare the fingerprint with the one in the app before you enter the password, or [open the device through a Mac](#an-android-device-opened-through-a-mac).
- **Nothing without a password but the page itself**: the routes for peer discovery, reverse control and relayed wake do not exist there.
- **What runs**: nothing until you start it on the device, and Android asks then. While it runs there is a note that names the address of the viewer and has a button to stop, unless notifications were refused; the app shows the same. With `appops set … PROJECT_MEDIA allow` Android no longer asks, and the screen stays shared while the device is locked: whoever has the remote password can then see the lock screen and what appears on it.
- **Input is not read**: what a viewer sends on the input channel is dropped in the native code, unless it asks for a new picture.
- **Access log**: in the app's private storage, shown under *Who connected*. It has the same entries, without the names of devices, and says when Android no longer accepted the consent to share the screen (`sharing-failed`) and why the app ended while it was in use (`app-ended`, with the reason and the time that Android gives). At about 1 MB it is set aside, and the one set aside before is deleted. Removing the app removes both.

### An Android device opened through a Mac

The Mac host can open one Android device under the Mac's own name, `https://<mac>.<tailnet>.ts.net:7444`, so that browsers need not trust the certificate that the device made itself. This is off until you turn it on in the menu bar.

- **One device, which you have accepted**: when it is turned on, you compare the fingerprint that the Mac received with the one that the app on the device shows. The Mac keeps the device's public key and checks it for every connection before it sends anything; with another key it sends nothing and the page says why. A renewed certificate has the same key. A request cannot choose where it goes.
- **Reached like the Mac host itself**: it listens on the loopback address only, takes requests only from the Tailscale process, refuses those from Tailscale Funnel or for another address, and an action has to come from a page of exactly this address and port. The Mac checks that in place of the device, which sees its own address. Whoever may reach this port of the Mac can therefore reach the sign-in page of the device, also if the access rules of your tailnet keep them from the device itself.
- **Two sign-ins under one name**: cookies do not belong to a port. None is passed on in either direction, so the device gets neither those of the Mac host nor those of other services on this Mac, and the sign-ins to both hosts hold side by side.
- **The page is the Mac's own**: browsers and password managers let a page read and fill in what they keep for its name. The Mac therefore serves its own copy of the web viewer, passes on only `/api/`, and marks every answer of the device as data, so that nothing from the device runs under the Mac's name. Whatever the device answers, that page asks for no password but the remote password of the device, and names the device. It treats the device as one that can only be watched, so it sends no keys, clipboard or files there and takes none from it.
- **All viewers have one address**: the device sees that of the Mac, and it ignores headers that name another one, as anyone on the tailnet could send them to it. Five wrong passwords from one viewer thus make everyone who comes through the Mac wait, up to about a minute after each further one; whoever opens the device directly has to wait only after 25, as they would for wrong passwords from anywhere. A session token, too, is bound to the address of the Mac and not to that of the viewer. The access log of the Mac has the viewer's own address, the one on the device that of the Mac.
- **What the Mac sees**: the password and the session token pass through its memory, and are neither logged nor stored. Picture and sound do not pass through it.
- **Saved passwords**: the Android viewer app keeps them for one address and port. A password manager that goes by the name alone may offer the password of the Mac here too. The Mac therefore compares every password with its own current one before passing it on. If they are the same, the device gets a random one instead, and the answer is that to any wrong password. The device itself can tell the two apart, so passwords of the Mac could be tried here as on the Mac's own page, and the same limit holds: from the fifth sign-in on, each less than ten minutes after the one before, a viewer waits, 2 seconds at first and up to about a minute. Sign-ins that the device accepts count too, as its word is not taken for that. The device needs a password other than that of the Mac. What a password manager keeps for other services under the Mac's name CokacRemote does not know: that would reach the device. The page says whose password it wants and sends nothing until you confirm.
- **Tailscale Serve**: the route is added only if nothing uses the port, and only that route is removed when this is turned off, or when another program on this Mac has taken the port it leads to. Tailscale keeps routes when a program ends, and any program on this Mac can listen where this one leads, so it goes with CokacRemote: before CokacRemote quits, and if it crashes, by a second process that waits for that, usually within a second. A program that was waiting for such a crash can still get what viewers send in that moment. The route can stay if the second process ended too, as in a power failure, if Tailscale cannot be reached for the minute after the end, or if the crash came while the route was being added. The next start then uses it again, or removes it if another program has the port. The route of the Mac host itself, on 7443, stays while CokacRemote is not running.

### Windows

The Windows host has the same remote password, limits on wrong passwords, session tokens, Tailscale-only access and access log. `windows/tests/test_password_gate.cpp` asks for the API routes the way another device would, without the password, and no package is made unless every one refuses, apart from the three named above that need none. What differs:

- **Media socket**: Windows has no `IP_BOUND_IF`. The socket is bound to this PC's Tailscale address instead of to all addresses, and a session is refused if that address is gone. Packets whose source is not a Tailscale address are dropped as on macOS.
- **Local programs**: the panel and the command line reach the host with a key in `%ProgramData%\CokacRemote`, which only your account, administrators and SYSTEM can read. A program running in your account can read it too, and could change the remote password.
- **Remote unlock (off by default)**: a box in setup that installs a Windows service and runs the whole host as SYSTEM, so that the lock screen and administrator (UAC) prompts can be controlled. [windows/README.md](windows/README.md#remote-unlock) lists what runs. The remote password and Tailscale still protect it, but a flaw in the host then gives away the whole PC rather than your account. Because of the key above, a program running in your account could also use the host to confirm an administrator prompt, so UAC no longer holds such a program back. Leave it off unless you need it, and if you use it, choose a long password that is used nowhere else.
- **Firewall**: setup adds a rule that lets in UDP for `CokacRemote.exe`. No TCP port is opened.
- **Unsigned**: the packages are not code-signed, so Windows cannot tell you who made them. Compare them with `SHA256SUMS.txt` of the workflow run they came from.

## Releases, Updates & Privacy

- CokacRemote has no update feed: the host never contacts an update server. macOS builds are published as GitHub releases of `https://github.com/kstost/cokactail`, signed with a Developer ID certificate and notarized by Apple, with SHA-256 checksums in `SHA256SUMS.txt` and the git tag they were built from.
- CokacRemote collects zero telemetry, analytics, or user data. All video, audio, and input stays peer-to-peer on your own network.

## Reporting a Vulnerability

Please do not report security vulnerabilities through public issues. Use **[GitHub Private Vulnerability Reporting](https://github.com/kstost/cokactail/security/advisories/new)** on this repository, and include a clear description, the impact, and steps to reproduce. Do not attach memory dumps to public issues; they can contain clipboard contents or session data.

If the problem also exists in upstream TailRemote, please report it there as well: `https://github.com/LewisOrton/tailremote/security`.

## Security Acknowledgments (upstream TailRemote)

Thanks to the following community members for responsibly reporting security improvements:

- **v2.3.0**: @ATTILA-KRB, @BenjaminJornet, @gavinmcfall, @imateusdev, @Laertees, @Liam-G, @sancri430-dev, @stilwellj1983, @sudoBrandino
