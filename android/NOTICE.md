# Notice for the Android viewer

CokacRemote Viewer for Android is part of CokacRemote and has the same license,
[AGPL-3.0](../LICENSE). See also the repository's [NOTICE.md](../NOTICE.md).

It uses work from:

- **CokacRemote Viewer for macOS** (<https://github.com/kstost/cokactail-viewer>, AGPL-3.0).
  The approach is taken from it: show the host's own web viewer, watch the page's
  `viewer` and `connection` elements, and stand in for `navigator.clipboard`. The code here
  was written anew for Android.
- **The CokacRemote icon** (`web/icon.svg` of this repository), redrawn as the launcher icon.
- **Gradle Wrapper** 9.9.4 (<https://github.com/gradle/gradle>, Apache License 2.0):
  `gradlew`, `gradlew.bat` and `gradle/wrapper/gradle-wrapper.jar`, unmodified. They build
  the app and are not in it.

The app contains these libraries, all under the Apache License 2.0: AndroidX WebKit and the
AndroidX libraries it depends on, and the Kotlin standard library.
