# Notice for the Android apps

CokacRemote Viewer and CokacRemote Host for Android are part of CokacRemote and have the same license,
[AGPL-3.0](../LICENSE). See also the repository's [NOTICE.md](../NOTICE.md).

The viewer uses work from:

- **CokacRemote Viewer for macOS** (<https://github.com/kstost/cokactail-viewer>, AGPL-3.0).
  The approach is taken from it: show the host's own web viewer, watch the page's
  `viewer` and `connection` elements, and stand in for `navigator.clipboard`. The code here
  was written anew for Android.
- **The CokacRemote icon** (`web/icon.svg` of this repository), redrawn as the launcher icon.
- **Gradle Wrapper** 9.9.4 (<https://github.com/gradle/gradle>, Apache License 2.0):
  `gradlew`, `gradlew.bat` and `gradle/wrapper/gradle-wrapper.jar`, unmodified. They build
  the apps and are not in them.

The viewer contains these libraries, all under the Apache License 2.0: AndroidX WebKit and the
AndroidX libraries it depends on, and the Kotlin standard library.

The host contains the web viewer, `tailrtc/`, `shared/auth/` and `shared/TailOpus.c` of this
repository, Mbed TLS 3.6 (Apache License 2.0), Argon2 (Apache License 2.0 or CC0) and the Kotlin
standard library (Apache License 2.0). Their notices are in
[THIRD_PARTY_LICENSES.md](../THIRD_PARTY_LICENSES.md). Its icon is that of CokacRemote as well.
JUnit, the AndroidX test libraries and `org.json` are used by the tests only.
