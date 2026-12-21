# Third-party components in the Android port

This covers what the Android port adds. Upstream's own
[../THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md) still governs the rest of
the repository — including its note that the Muse Gadget SDK's Jollybot avatar
is outside Apache-2.0, which is why this port draws its own avatar instead of
fetching or porting that one (see `PixelAvatar.java`).

## ZXing core 3.5.3

- **What:** `com.google.zxing:core:3.5.3`, the QR decoder behind the pairing
  QR scan. The app's only library dependency.
- **Licence:** Apache License 2.0. Copyright the ZXing authors.
  <https://github.com/zxing/zxing>, licence at
  <https://github.com/zxing/zxing/blob/master/LICENSE>. The full Apache-2.0
  text is already in this repository as [../LICENSE](../LICENSE).
- **Why it earns its place:** pure Java, no transitive dependencies, no Play
  services, so scanning works on a phone without Google's stack. Camera2 is
  platform, so there is no CameraX beside it.
- **How it is obtained:** not vendored. Gradle resolves it from Maven Central;
  `build-local.sh` fetches the same jar once into `.deps/` (gitignored, or
  `$MUSEDIVE_DEPS`) and checks a pinned SHA256 on every build, not only after a
  download:

  ```
  core-3.5.3.jar
  SHA256 8d8064c1636fdaef7189dd9055c7d59950a8940a12f2293956446ec3c109fd82
  ```

  That value was measured on the jar Maven Central serves, whose SHA1 matches
  the one Maven publishes beside it; Maven publishes no `.sha256`. A jar that
  was swapped on disk fails the build instead of joining the APK.
- **Changes:** none. Used unmodified, unshrunk, through its public API
  (`QRCodeReader`, `PlanarYUVLuminanceSource`, `HybridBinarizer`).

## Test only

JUnit 4.13.2 (Eclipse Public License 1.0) and its Hamcrest Core dependency
(BSD 3-Clause), `testImplementation` only. Neither is in the APK.

## Not third-party code, for the record

The realtime call, the bubble, the avatar and the QR screen are new code in this
port. Wire shapes and constants follow the Muse Gadget SDK
(`meta/muse-gadget-sdk`, Apache-2.0) and upstream's observable behaviour
because interoperability requires it; the files say which documents, and no
code, binaries or artwork were copied from either.
