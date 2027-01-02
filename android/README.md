# MuseDive for Android — source

Android port of [MuseDive for iPhone](https://github.com/notef-neighbor/musedive-iphone)
by notef and neighbors. User documentation is in [../ANDROID.md](../ANDROID.md);
this file is for building and reading the code.

## Licence and provenance

Apache License 2.0, same as upstream — see [../LICENSE](../LICENSE) and keep
[../NOTICE](../NOTICE) with any redistribution. The NOTICE credits matter here
too: the pairing and bridge protocols descend from the Muse Gadget SDK
(Meta Platforms, Apache 2.0) via upstream, and upstream itself adapted parts of
ESP32 iPhone Agent (Henry Yuan, MIT). This port is new Java code written against
upstream's documented and observable behaviour — protocol constants, framing,
command names and status strings match upstream exactly because interoperability
requires it; no upstream files, binaries or artwork were copied. The launcher
icon and the pixel avatar are drawn for this port - the avatar deliberately so:
upstream fetches the SDK's Jollybot drawing at build time and its own
THIRD_PARTY_NOTICES.md puts that asset outside Apache-2.0, so PixelAvatar has
four original characters drawn for this port (Bubble Diver, Jelly, Whale
Submarine, Robo Diver; pickable in the app, Robo Diver by default and as the
fixed launcher icon), and the upstream drawing code was not read for them. The one library is ZXing core; see [THIRD_PARTY.md](THIRD_PARTY.md).

Independent community project. No affiliation with Meta, Apple or Google.

## Shape of the code

Java 11, **one library dependency**, minSdk 30, target/compile 34,
package `io.github.papilion.musedive`. No Kotlin, no AndroidX, no OkHttp, no
CameraX: own JSON, own RFC 6455 WebSocket over SSLSocket, pure-Java X25519 (the
platform one needs API 33), AES-256-GCM from `javax.crypto` (upstream Noise is Noise_XX_25519_AESGCM_SHA256), Camera2
directly, programmatic Views. The exception is ZXing core 3.5.3 (pure Java, no
transitive dependencies, Apache-2.0) for the pairing QR - a QR decoder is not
something to hand-roll. That restraint is not asceticism for its own sake — it
keeps the whole app auditable and lets it build with `javac`, the SDK tools and
one pinned jar.

```
app/src/main/java/io/github/papilion/musedive/
  core/      JSON, shared types, armed state
  protocol/  crypto, Noise, Muse bridge, pairing record/session, voice notes,
             realtime call wire shapes (pure JVM, unit-tested)
  phone/     accessibility service, command controller, ADVPILOT 1 plans
  app/       activity, QR scan, waiting foreground service, QS tile, relay,
             overlay bubble, pixel avatar
  voice/     realtime call (24 kHz half-duplex), 16 kHz recorder (upstream
             end-of-turn rules), voice-note talk controller
  ble/       BLE pairing peripheral (GATT server + advertising)
```

Code holds no `R` references: resources are named only from the manifest and
XML. That is what makes the Gradle-free build below possible.

## Build

### Gradle (what CI does)

Needs JDK 17 and Gradle 8.7+ (AGP 8.5.2). There is deliberately no wrapper jar
in the repo; CI pins Gradle 8.7 with `gradle/actions/setup-gradle`.

```sh
cd android
gradle testDebugUnitTest
gradle assembleRelease
```

Signing comes from the environment, never the repo. With
`MUSEDIVE_KEYSTORE` (a keystore kept **outside** the repo) and
`MUSEDIVE_KEYSTORE_PASSWORD` set — optionally `MUSEDIVE_KEY_ALIAS`
(default `musedive-release`) and `MUSEDIVE_KEY_PASSWORD` (default the
store password) — the release build gets that fixed key, so the next
version updates in place and keeps the pairing. With neither set it falls
back to debug signing; half-configured signing fails the build rather than
silently shipping the wrong signature. **The canonical release APK is the
local fixed-key build.** CI (`.github/workflows/android.yml`) builds and
tests on `android/**` changes; until the repository carries the signing
secrets (`MUSEDIVE_KEYSTORE_BASE64`, `MUSEDIVE_KEYSTORE_PASSWORD`,
`MUSEDIVE_KEY_ALIAS`, `MUSEDIVE_KEY_PASSWORD`) and the workflow passes them
through, its APK is debug-signed and cannot update a fixed-key install, so
do not publish it as the release. Never commit a keystore or a password;
`.gitignore` covers the usual spellings, but that is a net, not permission.
Moving from a debug-signed install (v0.1.2 and earlier) to the fixed key
needs one delete-and-reinstall, pairing included; see ../ANDROID.md.

### Without Gradle

```sh
cd android
./build-local.sh            # or ./build-local.sh /path/to/out.apk
```

`javac -> d8 -> aapt2 compile/link -> zipalign -> apksigner`. Same signing
rule as Gradle: `MUSEDIVE_KEYSTORE` + `MUSEDIVE_KEYSTORE_PASSWORD` for the
fixed release key (passwords reach apksigner via the environment, never
argv), debug fallback with neither set.
Finds tools in `$MUSEDIVE_TOOLS`, then `$ANDROID_HOME` + `$JAVA_HOME`.
Version code/name live in both `app/build.gradle` and `build-local.sh` — keep
them in step, and the ZXing version too: the jar is not in the repo, so the
script fetches it once from Maven Central into `.deps/` (gitignored, or
`$MUSEDIVE_DEPS`) and checks its pinned SHA256 on every build. Offline with no
cached jar is an error that says so.

## Things to know before changing it

- **Armed is the whole safety model.** Commands run only while the user has the
  app waiting, the persistent notification is up the entire time, and stop
  disarms before it disconnects. Do not add a path that acts while not armed
  (the in-app plan/click tests are the exception, because the user just pressed
  them, and they say so on screen).
- **Protocol constants are not style.** BLE UUIDs, 0xFE chunk framing, status
  strings, command names/timeouts, allowed server hosts and the voice
  end-of-turn thresholds match upstream. Change them only with upstream.
- **No secrets in logs.** Tokens pass through memory and KeyStore-sealed
  storage only, with one deliberate exception: the user, in the app UI,
  confirming a credential warning and picking a file, can export the
  current pairing as the same JSON the import paths accept
  (`protocol/PairingExport.java`). No gadget command can reach it, and
  remote commands cannot operate MuseDive's own package, so there is no
  remote path to the button. Keep it that way.
- **Foreground-service types** are `dataSync|microphone`, claimed dynamically:
  Android refuses a microphone FGS without the runtime permission, so a service
  started before the grant is dataSync only and starting a call or a voice note
  re-claims the mask first. `camera.capture` is a screenshot and the QR camera
  only ever runs on its own screen, so there is no camera type. Android 15 caps
  dataSync at 6 h/day; that is documented, not worked around.
- **PilotService owns voice and the bubble**, and every phone command goes
  through its `executeCommand` (Muse connection, relay, in-app tests;
  `device.health` exempt). That is what makes WORKING + bubble touch-through
  cover exactly the span the hands are moving, in a finally, and what makes
  stop hang a call up from any surface. Do not add a second door to
  `PhoneController.handle`, and do not let the call and the voice note open the
  microphone at once.
- **Realtime voice admission is the server's.** A call is its own voice-only
  Noise connection - no control stream, no `link.register`, `app_id=hatch-web`
  on the upgrade query - and a 404 or other refusal is shown as it came, with
  the voice note named as the path that still works. No retry, no other path,
  no bypass (meta/muse-gadget-sdk#310).
- **BLE name:** Android advertises the adapter name or none, so pairing
  temporarily renames the adapter to `MG-and` and restores it. If you find a
  cleaner way that the official app accepts, take it.
- Not ported, on purpose: ESP32 AdvLink board, widgets/Live Activities,
  screenshot gallery and history screens. See ../ANDROID.md for the replacements.
- **Nothing here has run on a phone yet.** Compilation, unit tests and protocol
  comparison are the current state; ANDROID.md lists what that leaves open,
  realtime call, QR camera and overlay included.
