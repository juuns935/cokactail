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

- **Recorded**: the host starting; each sign-in that worked (`login-ok`) or failed (`login-failed`); attempts refused while too many wrong passwords are being counted (`login-blocked`) or because no password is set (`login-refused`); sign-outs; password changes; connections that passed the password check but could not be started (`session-failed`, with the reason); and each remote session starting and ending, with its length and, when it was closed because the sign-in ended, the reason. Each line has the local time and the other device's tailnet address, and for sessions its Tailscale name.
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
- **An authority of its own vouches for it.** You install its root certificate on each device you connect from. Compare the fingerprint with the one in the app before you do. Every key is made in the Android Keystore and cannot be read out, not even by the app; there is no copy and no way to make one.
  - **It can vouch for this device alone.** Below the root is an issuer that signs the server's certificates. Both are limited to servers with the addresses you entered and the device's own Tailscale IP address (X.509 name constraints). Chrome on Android disregards that in a root that you installed yourself, but not in an issuer. So the app deletes the key of the root as soon as it has signed the issuer: nothing can be signed with it any more, and whoever got hold of the tablet's keys could pose as the tablet and as nobody else. A constraint on a name covers the names below it as well, so do not enter a bare domain.
  - **The server's certificate** is valid for 396 days. The app makes the next one a month before that ends.
  - **The root never changes by itself.** The app asks before an address or a new certificate makes the installed one useless. It is valid for ten years. Nothing can revoke it earlier: if you no longer trust the tablet, remove the certificate from your devices.
- **The viewer app** does not use Android's list of authorities for such a host, and adds nothing to it. When neither Android nor anything you accepted vouches for a host, it closes the connection, asks the host for its certificates only, and shows you the fingerprint of the root. If you accept, that holds for this one address. If the host then shows a certificate that does not come from that root, is not for that address or has expired, or if it suddenly has one that Android verifies, the app closes the page, says why and sends no password. A host that Android has verified once, such as a Mac behind `tailscale serve`, is refused without a question when its certificate is not valid.
- **Nothing without a password but the page itself**: the routes for peer discovery, reverse control and relayed wake do not exist there.
- **What runs**: nothing until you start it on the device, and Android asks then. While it runs there is a note that names the address of the viewer and has a button to stop, unless notifications were refused; the app shows the same. With `appops set … PROJECT_MEDIA allow` Android no longer asks, and the screen stays shared while the device is locked: whoever has the remote password can then see the lock screen and what appears on it.
- **Input is not read**: what a viewer sends on the input channel is dropped in the native code, unless it asks for a new picture.
- **Access log**: in the app's private storage, shown under *Who connected*. It has the same entries, without the names of devices. At about 1 MB it is set aside, and the one set aside before is deleted. Removing the app removes both.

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
