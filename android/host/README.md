# CokacRemote Host for Android

Shows the screen of an Android tablet or phone in a browser, or in the
[viewer app](../README.md), over Tailscale. Viewers can only watch until you
[allow them to control the device](#control) as well. It takes no clipboard or files. It needs no root.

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

### Control

This is off until you turn it on, also after an update from a version that could only show the screen.
It takes both of these:

1. **In the app**, turn on *Let viewers control this device*.
2. **In Android's settings**, under *Accessibility*, turn on *CokacRemote Host*. A button in the app leads
   there. Many devices list it under *Installed apps* or *Downloaded apps*.

Android may refuse the second step to an app that did not come from a store, with a message about a
*restricted setting*. Open *Settings › Apps › CokacRemote Host* then, choose *Allow restricted settings*
from the menu at the top right, and go through step 2 again. The menu has that entry only after Android has
refused once. With Android's Advanced Protection on, step 2 may not be possible at all.

Other accessibility services on the device stay as they are.

From then on whoever signs in with the remote password can do nearly everything on the device that you can
do yourself. Some of Android's own buttons, such as *Allow* in the question for a permission, take no touch
from a viewer, but the arrow keys and Enter can press them. To go back to watching only, turn off the switch
in the app. That works at once, also for a viewer who is connected. While one is, the note and the app say
that they can control the device.

| In the browser | On the device |
|---|---|
| Click, hold, drag | Tap, long press, drag |
| Wheel, or two fingers on a trackpad | Scroll |
| Letters | The text that the viewer's own keyboard layout or input method makes of them, such as Hangul |
| Enter, Backspace, Delete, Tab, arrows, Home, End, Page Up, Page Down | The same. Where nothing takes text, the arrows and Enter go from one thing on the screen to the next and choose it. |
| Control or Command with a letter | Control with that letter: A, C, X and V use the clipboard of the device, not that of the viewer |
| Escape | Back |
| ◁ ○ ▢ in the toolbar | Back, Home, recent apps |

On a touch screen a tap is a tap. Hold for a moment and then move to drag, and scroll with two fingers.
The keyboard button brings up a bar that has ◁ ○ ▢ as well. From a keyboard connected to an iPhone or iPad
the device gets the keys as on a US keyboard, not the text of the layout or input method chosen there; the
on-screen keyboard sends the text.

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
  The page of an older Mac host only lets you watch.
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
- **Control**: there is no pointer on the device, so nothing happens on hovering or on a right click, and there
  is no zooming with two fingers. Whoever touches the device itself ends what the viewer is dragging. The wheel
  moves a finger: over something that does not scroll, Android can take a long turn of it for a hold.
- After a restart, or when Android has ended the app, sharing has to be started on the device again.
- While the screen is off, the viewer keeps the last picture and says that the screen is off. The host
  cannot turn the screen on, and neither can someone who controls the device.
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
| `Control.kt`, `InputMessage.kt` | What a viewer sends, and whether it counts |
| `GestureMapper.kt`, `InputService.kt` | Touches made of it, and the accessibility service that does them |
| `ScreenCapture.kt`, `VideoEncoder.kt`, `AudioCapture.kt` | Picture and sound |
| `Native.kt`, `cpp/` | `tailrtc`, `shared/auth` and `shared/TailOpus.c`, as on a Mac or Windows |
