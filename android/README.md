# CokacRemote Viewer for Android

Controls a computer that runs a CokacRemote host from an Android tablet. The app shows the web
viewer that the host itself serves, so it follows the host's version, and adds what a browser
tab cannot do on a tablet. The other way round, to see the screen of a tablet from elsewhere, there is the
[host app](host/README.md).

| | Browser on the tablet | This app |
|---|---|---|
| With a keyboard and trackpad attached | Stays in the touch layout | Opens the desktop layout, and typing goes to the host as keys |
| `Meta+Tab`, `Alt+Tab`, `Meta` | Only in Chrome's full screen, Android 16 QPR2 or later | While the remote screen is in front, Android 16 QPR2 or later |
| Korean/English key, Mac host | Not if the keyboard sends it as the right `Alt` | Switches the Mac's input source |
| Address | Typed or bookmarked | The last five are kept |
| Host's password | Up to the browser's password manager | Kept if you turn that on, behind a fingerprint or the screen lock |

It needs Android 13 or later, [Tailscale](https://tailscale.com) signed in on the tablet, and a
host with its password set.

## Use

1. Turn Tailscale on and open the app.
2. Enter the host's address, for example `my-mac.your-tailnet.ts.net`. `https://` and `:7443` can
   be left out; any other port has to be typed.
3. Enter the host's password. The host asks again each time you connect, and after the app has been
   in the background for a few minutes. The app can enter it for you: see *Saved passwords*.

The first time, Android explains how to leave full screen. Keys reach the host once you confirm that note.

To disconnect, use the back gesture and confirm.

**Saved passwords.** Turn on *Save the password of a host* on the first screen, connect, and enter the
password. Once the host has accepted it, the tablet asks for a fingerprint or its screen lock and saves it.
From then on the same confirmation enters it. This needs a screen lock on the tablet. If you cancel, type the
password as before; the tablet then asks whether to save what you typed. If the screen goes off or you go
straight to another app while it asks, it asks again when you are back. A saved password that the host
refuses is deleted, so after changing it on the host you type the new one once. Turning the box off deletes
every saved password; so does taking the screen lock off, and the password of a host goes when its address
leaves the last five. Whoever can unlock the tablet can then control the host. How they are protected is in
[SECURITY.md](../SECURITY.md#passwords-saved-in-the-android-viewer).

**A tablet as the host.** The [host app](host/README.md) for Android vouches for itself, with a certificate that
Android cannot verify. The first time you connect, this app shows its fingerprint. Compare it with the one in the
host app, and press *The same, connect* if they are the same. This is asked once for each address, also when the
host renews its certificate every year. If the host shows another certificate later, the app does not connect and
says so. After you have made a new certificate on the host, press *Forget the certificate of this host* and connect again.

**Layout.** *Automatic* opens the desktop layout if a keyboard and a mouse or trackpad are attached when
you connect. Attaching them later changes nothing until the next connection. The desktop layout has no
on-screen keyboard.

**Command keys for a Mac.** If the tablet keeps the `Meta` key for itself, turn on *Swap Ctrl / Cmd* in
the viewer's settings panel, under *Advanced*: `Ctrl+C` then arrives as `⌘C`. Only the desktop layout
offers it.

**Korean/English key.** It switches a Mac between Korean and English if the Mac's input sources include
Korean and not Japanese, and its host is as new as this app. Many keyboards have this key in place of the
right `Alt`. So on a tablet set to Korean the right `Alt` is the Korean/English key for such a Mac, and
not the right Option key. Any other Mac gets Caps Lock for the key, which switches its input source if
"Use the Caps Lock key to switch to and from ABC" is on in its keyboard settings, and the right `Alt`
stays Option there. Connect again after changing the Mac's input sources. On some keyboards the key is
one that Android uses to switch its own keyboard language; then it reaches the app only while system
shortcuts go to the host.

## Known limits

- Some shortcuts always stay with the tablet: Home, Recents, `Meta+H`, `Meta+Enter`, those for its
  windows (`Meta` with `[`, `]`, `=` or `-`, and `Meta+Ctrl` with an arrow, `[`, `]`, `D` or `W`) and the
  power button. For a Mac, *Swap Ctrl / Cmd* gets most of them through: `Ctrl+-` arrives as `⌘-`.
- While system shortcuts go to the host, Android shows a note whenever `Esc` is pressed and closes
  the app when `Esc` is held. The check box on the first screen turns this off.
- On Android 17 the sound of the host stops while the app is not on the screen.
- When memory runs short, Android can close the page or the whole app, even while it is in use. The page
  is opened again and asks for the password, or for the confirmation that enters the saved one.
- A download stops if the app is closed before it finishes.
- Only text goes between the clipboards of the tablet and the host, not pictures.
- Files can be received, but the web viewer has no button to choose a file to send.

## Build

The viewer has no native code; the [host app](host/README.md) beside it does. With JDK 17 or 21 and the Android SDK:

```sh
cd android
./gradlew :viewer:assembleDebug                     # viewer/build/outputs/apk/debug/viewer-debug.apk
./gradlew :viewer:testDebugUnitTest :viewer:lintDebug
./gradlew :viewer:connectedDebugAndroidTest         # needs a device or an emulator
node --test viewer/src/test/js/*.test.mjs           # the script put into the page
```

The *Android Apps* workflow does the same for each pull request, on tablet emulators with Android
16, 16 QPR2 and 17, and keeps the debug APKs with its run.

The app targets Android 17 without asking for its local network permission, because a host is reached
over Tailscale only.

A debug APK is signed with a key made on the machine that built it. Android refuses to install one
over another from a different machine: uninstall the old one first. A release needs one fixed key,
which this repository does not have yet.

The app's identity is set in one place, `viewerApplicationId` in `gradle.properties`.

| File | Role |
|---|---|
| `HostAddress.kt` | What counts as a host's address, and the list of recent ones |
| `HostPage.kt` | The page of one host: what may load, keys, clipboard |
| `HostCertificate.kt`, `KnownHosts.kt` | Whether a host that vouches for itself is the one the user accepted |
| `Downloads.kt` | Saves a file of the host to Downloads |
| `MainActivity.kt` | The first screen, full screen, keyboard capture, errors, the confirmation for saved passwords |
| `SavedPasswords.kt` | Encrypts the passwords of hosts and keeps them |
| `assets/bridge.js` | Runs in the page before the page's own scripts |
