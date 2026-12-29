# CokacRemote Host for Android

Shows the screen of an Android tablet or phone in a browser, or in the
[viewer app](../README.md), over Tailscale. **View only**: this version takes no taps, keys,
clipboard or files. It needs no root.

It needs Android 13 or later and [Tailscale](https://tailscale.com) signed in on the device. Its kernel
has to let an app tie its sockets to one network: Linux does since 5.7, and so do late versions of
Android's 4.19 and 5.4 kernels. On a device with an older one the app says *Operation not permitted*
and does not listen.

## Use

1. Open the app, enter a remote password and press *Save*. Until there is one, the host does not start.
2. If you will open the device under a name, enter it as well, for example
   `my-tablet.tailnet.ts.net`. The device's own Tailscale IP address always works; any other
   address that is not in the list is refused. Without a port, 7443 is meant. Do this before the
   next step: the certificate of the device is made for the addresses that are there then.
3. Press *Start sharing the screen* and allow what Android asks for. Without the permission to
   record there is no sound; the microphone is never used.
4. Once on each device you connect from, [install the certificate](#install-the-certificate).
5. There, open the address that the app shows and enter the password.

While the screen is shared, Android shows a note that says who is watching and has a *Stop* button,
unless you refused notifications. The app itself shows the same.
*Who connected* in the app shows the last lines of the access log.

**Without the question.** Android asks each time the sharing starts, and newer versions end it when the
device is locked. A computer with `adb` can allow it for good, also while the device is locked:

```sh
adb shell appops set io.github.juuns935.cokacremote.host PROJECT_MEDIA allow    # and "default" to undo it
```

## Install the certificate

No public authority vouches for a device in your own network, so this one brings an authority of its own.
Install its certificate once on each device you connect from. The app renews the server's certificate
every year without any of them noticing.

**Send it.** While the screen is shared, or any time after it was once, press *Send the certificate*
(인증서 보내기) and pick an app. *Tailscale* sends it straight to another device of yours, if
[Taildrop](https://tailscale.com/kb/1106/taildrop) is on in your tailnet. The file is `CokacRemote.crt`.
There is nothing secret in it.

**Compare the fingerprint** before you trust the file, all the more if it came by mail or a messenger:
whoever changed it on the way could pose as your device. The app shows the SHA-256 fingerprint; the steps
below say where to find that of the file. Colons and capital letters make no difference.

| Device | Install | Remove |
|---|---|---|
| **Mac** (Safari, Chrome) | 1. In Terminal: `shasum -a 256 ~/Downloads/CokacRemote.crt`, and compare.<br>2. Open *Keychain Access* (키체인 접근) with Spotlight, choose the *login* (로그인) keychain and drag the file into its list.<br>3. Double-click *CokacRemote …* there, open *Trust* (신뢰), set *When using this certificate* (이 인증서 사용 시) to *Always Trust* (항상 신뢰), close the window and enter your Mac password. | Delete it in Keychain Access. |
| **Windows 11** (Edge, Chrome) | 1. In Terminal, in the folder of the file: `certutil -hashfile CokacRemote.crt SHA256`, and compare.<br>2. Double-click the file, *Install Certificate* (인증서 설치), *Current User* (현재 사용자).<br>3. *Place all certificates in the following store* (모든 인증서를 다음 저장소에 저장), *Browse* (찾아보기), *Trusted Root Certification Authorities* (신뢰할 수 있는 루트 인증 기관), *Finish* (마침), and *Yes* (예) to the warning. | Run `certmgr.msc`, open *Trusted Root Certification Authorities*, *Certificates* (인증서), and delete it there. |
| **iPhone, iPad** (Safari, Chrome) | 1. Open the file from Mail or Files. Within eight minutes, open Settings, *Profile Downloaded* (프로필이 다운로드됨).<br>2. *More Details* (추가 세부사항) shows the certificate. Compare its SHA-256 fingerprint. If you do not find it, use a file that came by Tailscale, or by AirDrop from a Mac on which you compared it. Then *Install* (설치).<br>3. Settings, *General* (일반), *About* (정보), *Certificate Trust Settings* (인증서 신뢰 설정): turn it on. | Settings, *General*, *VPN & Device Management* (VPN 및 기기 관리), the profile, *Remove Profile*. |
| **Android** (Chrome) | 1. Settings, *Security & privacy* (보안 및 개인 정보 보호), *More security & privacy* (기타 보안 및 개인 정보 보호), *Encryption & credentials* (암호화 및 사용자 인증 정보), *Install a certificate* (인증서 설치), *CA certificate* (CA 인증서), *Install anyway* (계속 설치), and pick the file. Samsung calls it *More security settings*, *Install from device storage*.<br>2. *Trusted credentials* (신뢰할 수 있는 사용자 인증 정보), *User* (사용자), the certificate: compare its SHA-256 fingerprint, and if it differs, remove it at once. | In the same place, *Uninstall* (제거). |
| **Android** ([viewer app](../README.md)) | Nothing. Connect, compare the fingerprint it shows with the one in the app here, and press *The same, connect* (같음, 연결). | On its first screen, with the address of the host in the field: *Forget the certificate of this host* (이 호스트의 인증서 지우기). |

Android warns that somebody may watch the network once any such certificate is installed. This one can vouch
for the addresses of this device only, see [SECURITY.md](../../SECURITY.md#android).

**When it has to be installed again**, and the old one removed:

- An address is added that the certificate is not for. The app says so before it saves. To take an address
  out changes nothing for the others.
- The device gets another Tailscale IP address and you open it under that. Its name goes on working. The app
  says which address is missing; press *Make a new certificate* (새 인증서 만들기).
- The app is removed or its storage is cleared. The keys are gone then, and there is no copy of them.
- After ten years. The app shows the day. *Make a new certificate* starts the next ten.

**What of this was tried**, on 29 December 2026, with certificates made by the code of this app:

| | Tried | From the documentation only |
|---|---|---|
| Mac | macOS 27's own check and Chrome 159 accept the host with the certificate and refuse other names and addresses, macOS also with the server's certificates of later years. The certificate was handed to them directly, not through the keychain. | The steps in Keychain Access, Safari |
| Windows | Windows 11 and Windows Server 2025 on GitHub's machines: Edge, Chrome and Windows itself open the host with the certificate and refuse it without, and refuse other names and addresses. `certutil` shows the fingerprint of the app. It was installed by a command, for the whole computer. | The steps with the mouse |
| iPhone, iPad | Nothing | All of it. Their check is the one of macOS |
| Android, Chrome | On emulators with Android 16 and 17, in English and Korean: all steps in Settings, the fingerprint there, and Chrome 133 and 145 as on Windows | The names on a Samsung device |
| Android, viewer app | On emulators with Android 16, 16 QPR2 and 17: all of it, also a renewed and a wrong certificate | |

## Known limits

- One viewer at a time. A new one takes the place of the one before, which is told so.
- After a restart, or when Android has ended the app, sharing has to be started on the device again.
- While the screen is off, the viewer keeps the last picture and says that the screen is off. The host
  cannot turn the screen on.
- **Sound**: only that of apps which allow it, and only what Android counts as media, games or
  undescribed. Calls, alarms, notifications and protected films are missing. The device goes on playing it.
- Protected windows, such as those of banking apps, are black.
- Tailscale has to give the device an IPv4 and an IPv6 address, which it does by default. That is how the
  app tells it from other VPNs and phone networks, some of which use the same IPv4 range.
- The browser reaches the host by IPv4 only.

How it is protected is in [SECURITY.md](../../SECURITY.md#android).

## Build

With JDK 17 or 21 and the Android SDK, on macOS or Linux. Gradle fetches the NDK and CMake, and
`tailrtc/scripts/build_mbedtls_min.sh` the source of Mbed TLS.

```sh
cd android
./gradlew :host:assembleDebug                    # host/build/outputs/apk/debug/host-debug.apk
./gradlew :host:testDebugUnitTest :host:lintDebug
./gradlew :host:connectedDebugAndroidTest        # on an emulator: takes about ten minutes
```

The tests on the emulator bring their own VPN with addresses of Tailscale, so the app is tested as it
is installed. Do not run them on a device that uses Tailscale: they take its place. The C tests of
`tailrtc` and of the password check run there too, see `run-c-tests.sh`.

The app's identity is set in one place, `hostApplicationId` in `../gradle.properties`.

| File | Role |
|---|---|
| `HostActivity.kt`, `HostSettings.kt` | Password, addresses, start and stop |
| `HostService.kt` | Lives while the screen is shared; follows Tailscale; the note |
| `Tailnet.kt` | Which interface is Tailscale's, which address is allowed |
| `HostServer.kt`, `Http.kt` | HTTPS on that interface |
| `Identity.kt`, `../../certificate/Certificate.kt` | The keys in Android's keystore and their certificates |
| `CertificateFile.kt` | Hands the certificate to the app that it is sent with |
| `HostRoutes.kt`, `AccessLog.kt` | Who gets what, and what is written down about it |
| `Viewing.kt` | The session of a viewer: when to draw, encode and end |
| `ScreenCapture.kt`, `VideoEncoder.kt`, `AudioCapture.kt` | Picture and sound |
| `Native.kt`, `cpp/` | `tailrtc`, `shared/auth` and `shared/TailOpus.c`, as on a Mac or Windows |
