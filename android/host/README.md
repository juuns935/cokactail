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

The browser warns about the certificate, because the device made it itself. Before you go on,
compare the SHA-256 fingerprint in the browser with the one in the app. The certificate is
renewed about once a year, always for the same key, and when the list of addresses changes. The
viewer app does not accept such a certificate yet.

While the screen is shared, Android shows a note that says who is watching and has a *Stop* button,
unless you refused notifications. The app itself shows the same.
*Who connected* in the app shows the last lines of the access log.

**Without the question.** Android asks each time the sharing starts, and newer versions end it when the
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
| `Identity.kt`, `Certificate.kt` | The key in Android's keystore and its certificate |
| `HostRoutes.kt`, `AccessLog.kt` | Who gets what, and what is written down about it |
| `Viewing.kt` | The session of a viewer: when to draw, encode and end |
| `ScreenCapture.kt`, `VideoEncoder.kt`, `AudioCapture.kt` | Picture and sound |
| `Native.kt`, `cpp/` | `tailrtc`, `shared/auth` and `shared/TailOpus.c`, as on a Mac or Windows |
