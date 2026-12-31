# CokacRemote

A peer-to-peer remote desktop host for **macOS** and, unreleased, **Windows**. You open the host's address in a browser on another device of your Tailscale network, enter the host's password, and control the desktop.

CokacRemote is a modified version of **[TailRemote](https://github.com/LewisOrton/tailremote)** by Lewis Orton, modified starting 19 December 2026 and distributed under the same license (AGPL-3.0); see [NOTICE.md](NOTICE.md). It is not the official TailRemote and is not endorsed by its author. The media engine (TailRTC), HTTP server (TailHTTP) and the native macOS host are upstream work; see the [changelog](CHANGELOG.md) for the upstream history this fork is based on (v2.3.1).

## What this fork changes

- **A remote password is required.** Every remote connection must enter a password set on the host before it can see the screen, send input, use the clipboard or transfer files. Until one is set, remote access is refused. Details and limits are in [SECURITY.md](SECURITY.md).
- **An access log.** Sign-ins that worked or failed, and remote sessions starting and ending, are recorded on the host and shown by `cokacremote log`. It never contains passwords or anything shown or typed.
- **Tailscale only.** Direct Network (LAN / other VPN) mode is disabled, because it would carry the password over plain HTTP.
- **No auto-update.** The host never contacts an update server. New versions are published as [releases](https://github.com/kstost/cokactail/releases) of this repository.
- **Locale packs are served by the host** instead of a CDN.
- **No Linux host.** Upstream's is not part of this fork.
- **On Windows, no SYSTEM service unless you ask for it.** Controlling the lock screen and administrator prompts needs one; the box in setup is off.
- **Renamed** (app, command `cokacremote`, bundle identifier `com.cokacdir.cokacremote`) so it does not collide with, or pass for, the original.

Upstream's native iOS, Android and Steam apps are not expected to work with this fork, since they do not know the password step. Use a browser.

For macOS there is also **[CokacRemote Viewer](https://github.com/kstost/cokactail-viewer)**, a small separate app that opens the host's web viewer in its own window and sends every key, including system shortcuts, to the remote desktop.

## Download

A signed and notarized macOS build (Apple Silicon, macOS 13 or later) is attached to each [release](https://github.com/kstost/cokactail/releases). Open the DMG, drag CokacRemote to Applications, and continue with [Use](#use). Each release names the git tag it was built from; that tag is its source code.

For Windows 11 (x64) there is an unsigned installer and ZIP from each run of a GitHub Actions workflow, not a release; see [windows/README.md](windows/README.md).

## Build

```sh
# macOS (Swift 5.10+ / Xcode Command Line Tools)
./macos/install.sh
open ~/Applications/CokacRemote.app
```

```powershell
# Windows (CMake 3.24+ and the Visual Studio C++ Build Tools)
.\windows\build.ps1 -Architecture x64
```

See [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md) for signing and tests.

## Use

1. Install [Tailscale](https://tailscale.com) on the host and on the device you will connect from, signed in to the same tailnet.
2. Start CokacRemote on the host and set the remote password: use the control in the footer of the hub window, or run `cokacremote password`.
3. Open the address shown in the hub window (`https://<host>.<tailnet>.ts.net:7443`) in a browser on the other device and enter the password.

```sh
cokacremote start      # Start the host and print its address
cokacremote password   # Set or change the remote password
cokacremote log        # Show recent sign-ins and remote sessions
cokacremote status     # Address, displays, permissions, sessions and peers
cokacremote stop       # Stop the host
```

On a Mac the host starts when you log in, so a Mac that has just restarted can be reached only after someone has logged in at its keyboard. A Mac that is merely locked can be reached and unlocked remotely.

## Platform support

That is about the host, the computer you connect to:

| | macOS 13.0 or later | Windows 11, or Windows 10 version 1903 or later (x64) |
|---|---|---|
| Build | Apple Silicon: signed and notarized. Intel: [from source](docs/DEVELOPMENT.md#macos) | Unsigned, from GitHub Actions |
| Tested | Unit tests, and in use | Unit, HTTP and install tests on GitHub Actions; not yet in a remote session on a real PC |
| Remote password, Tailscale only, access log | Yes | Yes |
| Lock screen | Yes | Only with the optional SYSTEM service |

The device you connect from can be anything with a browser and Tailscale, including Windows, Linux, iOS and Android.

An Android tablet or phone can also be the host, to be watched and, if you allow it, controlled, best [under the address of a Mac](android/host/README.md#through-a-mac-without-the-warning): see [android/host](android/host/README.md). There is no release of it yet.

TailRemote, the project this is forked from, also has a Linux host. Its source was removed from this repository in 1.3.0; it is in upstream TailRemote, and in this repository's history up to the tag `cokacremote-v1.1.0`.

## Disclaimer

CokacRemote is provided free of charge, "AS IS", without warranty of any kind, either express or implied. The software may contain bugs, errors, security vulnerabilities, or other defects and is not guaranteed to operate correctly, reliably, or securely under all circumstances.

**Use this software entirely at your own risk.**

To the maximum extent permitted by applicable law, the developers and contributors shall not be held liable for any damages or losses arising from the use of or inability to use this software, including but not limited to data loss, data corruption, privacy breaches, unauthorized access, unintended remote actions, system failures, financial losses, business interruptions, or any other direct, indirect, incidental, or consequential damages.

Users are responsible for maintaining appropriate backups, implementing adequate security measures, and ensuring that the software is suitable for their intended use.

## License

[AGPL-3.0](LICENSE). Third-party notices are in [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md). If you run a modified version that others connect to, section 13 of the license requires you to offer them its source; the connection screen links to this repository for that purpose, so change that link if you fork this in turn.
