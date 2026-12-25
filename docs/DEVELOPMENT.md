# Development, Packaging & Testing

This document covers building CokacRemote from source, signing/notarizing macOS releases, and running end-to-end tests.

---

## Build from Source

### macOS
Requires Xcode Command Line Tools (Swift 5.10+) and CMake on Apple Silicon or Intel (macOS 13.0+):

```sh
./tailrtc/scripts/build_mbedtls_min.sh
./macos/install.sh
open ~/Applications/CokacRemote.app
```

This builds `CokacRemote.app`, installs it to `~/Applications/CokacRemote.app`, and symlinks the CLI to `/opt/homebrew/bin/cokacremote` or `~/.local/bin/cokacremote`.

To build for Intel from Apple Silicon, run `ARCH=x86_64 ./macos/build.sh`.
This builds a separate Mbed TLS under `tailrtc/.deps/mbedtls-min-x86_64`
unless you supply a matching `TAILRTC_MBEDTLS_PREFIX`. Copy
`macos/.build/CokacRemote.app` to the Intel Mac before building another architecture.

Settings are persisted in `~/Library/Application Support/CokacRemote/settings.json`.

#### Keep permissions across updates
macOS remembers Screen Recording and Accessibility for the app's code signature. An ad hoc signature is tied to one exact build, so macOS asks again after each update, and `macos/build.sh` prints a warning. Sign every build with the same identity to keep the permissions:

1. Use a `Developer ID Application` or `Apple Development` certificate, or create a self-signed one in Keychain Access: Certificate Assistant > Create a Certificate, type "Code Signing". It does not need to be trusted. Override the defaults to give it a long validity: a new self-signed certificate is a new identity, so replacing or losing it means approving the permissions again.
2. Save its name in the git-ignored `scripts/signing.env`, or pass it as an environment variable:

```sh
SIGN_IDENTITY="CokacRemote Local Signing"
```

`scripts/make-dmg.sh` shares this file and accepts only a `Developer ID Application` certificate, so if you make releases, use that one for local builds too. Protect the private key: an app signed with it can take over CokacRemote's permissions.

macOS asks one last time when you switch from an ad hoc build, or from a build with another signer. If the old entry is on but has no effect, remove it in System Settings and add the app again.

### Windows

See [windows/README.md](../windows/README.md#command-line-build). `.github/workflows/build-windows.yml` builds, tests and packages the host for every change to it.

---

## Merging a TailRemote release

This fork renamed TailRemote's files and identifiers, so a plain `git merge` of a TailRemote tag conflicts almost everywhere. `scripts/import-tailremote.sh` commits the release with this fork's names first, on top of the previous import; merging that commit only brings what TailRemote changed since.

```sh
git fetch https://github.com/LewisOrton/tailremote.git refs/tags/vX.Y.Z:refs/tailremote/vX.Y.Z
previous=$(git log -1 --grep='^Import TailRemote' --format=%H)
git merge "$(scripts/import-tailremote.sh refs/tailremote/vX.Y.Z "$previous")"
```

Look at more than the conflicts: new TailRemote code can announce the host on the LAN, turn on Direct Network, contact an update server, or add a request without the `X-CokacRemote-Session` header, and all of that merges silently.

---

## Releasing (macOS)

A release is a signed, notarized DMG built from a commit and tagged. It needs a `Developer ID Application` certificate in the keychain and an Apple ID with an app-specific password for notarization.

```sh
# 1. Raise the version (both keys) in macos/Packaging/Info.plist and commit.
# 2. On a Mac, in a clean checkout of that commit:
scripts/make-dmg.sh
```

`scripts/make-dmg.sh` checks that the tree is committed and the version is new, finds the certificate, sets up the notarization profile the first time (it asks for the Apple ID and stores the credentials in the keychain; the choice is remembered in the git-ignored `scripts/signing.env`), runs the tests, then builds, signs, notarizes and staples through `macos/release.sh`. It verifies that the license files are inside the app, writes `SHA256SUMS.txt` and release notes to `macos/dist/`, and tags the commit `cokacremote-v<version>`.

It does not push or publish. It ends by printing the two commands that do: pushing the commit with its tag, and creating the GitHub release with the DMG attached. Because the program is under AGPL-3.0, publish the tag together with the binary: the tag is the binary's source.

Options: `SKIP_TESTS=1`, `ALLOW_SAME_VERSION=1` (rebuild an already tagged version from its commit), `ALLOW_DIRTY=1` (trial build with uncommitted changes, never tagged), `NO_TAG=1`.

---

## End-to-End Tests

With a virtual display active on macOS, run the visual input fixture on the host:

```sh
swift tests/e2e/input-fixture.swift
```

On the viewer machine (Chrome + Node.js 22+):

```sh
HEADED=1 node tests/e2e/viewer.mjs "$HOST_URL/display/virtual" --fixture
```
