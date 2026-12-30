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
   address that is not in the list is refused. Without a port, 7443 is meant.
3. Press *Start sharing the screen* and allow what Android asks for. Without the permission to
   record there is no sound; the microphone is never used.
4. Open the address that the app shows and enter the password.

The browser warns about the certificate, because the device made it itself. If you have a Mac with
CokacRemote, [open the device through it](#through-a-mac-without-the-warning) instead. Otherwise, before you go on,
compare the SHA-256 fingerprint in the browser with the one in the app. The certificate is
renewed about once a year, always for the same key, and when the list of addresses changes. The
viewer app does not accept such a certificate yet.

While the screen is shared, Android shows a note that says who is watching and has a *Stop* button,
unless you refused notifications. The app itself shows the same.
*Who connected* in the app shows the last lines of the access log. When the app ended while
it shared the screen, the log says why after the next start (`app-ended`).

### Through a Mac, without the warning

A Mac that runs CokacRemote can open the device under its own address, for which it has a certificate
that every browser and the viewer app accept. Nothing has to be installed on the devices you view from,
and the list of addresses in step 2 above is not needed.

1. **On the Android device**: enter a remote password other than that of the Mac, press *Save* and then
   *Start sharing the screen*. Leave the app open. It shows the SHA-256 fingerprint of its certificate.
2. **On the Mac**: choose *Android Device…* from the CokacRemote menu in the menu bar and select the device.
   Compare the fingerprint with the one on the device and press *They Match, Turn On*. The Mac shows
   the address, for example `https://my-mac.tailnet.ts.net:7444`.
3. **On the device you view from**: open that address in a browser or the viewer app and enter the
   password of the Android device, not that of the Mac. The Mac never passes its own on, so the device
   would refuse it even if it had the same.

Steps 1 and 2 are needed once; after that only the sharing has to be started. The Mac asks for the
fingerprint again only if the app on the device was removed and installed anew: then turn this off in the
same menu item and set it up again. The yearly renewal of the certificate changes nothing.

- The Mac has to be on, with CokacRemote running. The page is the Mac's own, and the sign-in goes through
  it. The picture and the sound go straight from the device to the viewer, so both have to be on Tailscale.
- Keep CokacRemote on the Mac and on the device at the same version: the page of the one talks to the other.
- The port is 7444 unless you enter another one. A port that something else uses is refused. Turning this
  off or quitting CokacRemote removes its Tailscale Serve route; those on other ports, such as 443 and
  7443, are never changed. A second CokacRemote process, seen while this is on, does so after a crash.
- If the device is off, does not share its screen or shows another key, the page says which.
- The Android device sees the Mac as the viewer: its note and its *Who connected* list name the Mac.
  Who signed in is in the access log of the Mac. Five wrong passwords from one viewer make all that come through
  the Mac wait. See [SECURITY.md](../../SECURITY.md#an-android-device-opened-through-a-mac).

### Without the question

Android asks each time the sharing starts, and newer versions end it when the
device is locked. A computer with `adb` can allow it for good, also while the device is locked:

```sh
adb shell appops set io.github.juuns935.cokacremote.host PROJECT_MEDIA allow    # and "default" to undo it
```

## Known limits

- One viewer at a time. A new one takes the place of the one before, which is told so.
- After a restart, or when Android has ended the app, sharing has to be started on the device again.
- While the screen is off, the viewer keeps the last picture and says that the screen is off. The host
  cannot turn the screen on.
- **Sound**: only that of apps which allow it, and only what Android counts as media, games or
  undescribed. Calls, alarms, notifications and protected films are missing. The device goes on playing it.
- Protected windows, such as those of banking apps, are black. From Android 15 on, so is a window while it
  shows a field for a password, as some pages of the Settings app do and this app does while you change its own.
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
| `../../macos/Sources/CokacRemote/TabletRelay.swift` | The way through a Mac |
| `Tailnet.kt` | Which interface is Tailscale's, which address is allowed |
| `HostServer.kt`, `Http.kt` | HTTPS on that interface |
| `Identity.kt`, `Certificate.kt` | The key in Android's keystore and its certificate |
| `HostRoutes.kt`, `AccessLog.kt` | Who gets what, and what is written down about it |
| `Viewing.kt` | The session of a viewer: when to draw, encode and end |
| `ScreenCapture.kt`, `VideoEncoder.kt`, `AudioCapture.kt` | Picture and sound |
| `Native.kt`, `cpp/` | `tailrtc`, `shared/auth` and `shared/TailOpus.c`, as on a Mac or Windows |
