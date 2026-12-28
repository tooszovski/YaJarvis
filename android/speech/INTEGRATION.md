# :speech integration

The `:speech` module is delivered without shared-file edits. The integration owner applies the
changes below in a separate change. They were applied temporarily to run the module checks and
then restored.

**Status (YJ-011):** sections 1, 2, 4 and 5 are applied in the integration change: `settings.gradle.kts`,
`gradle/verification-metadata.xml`, `app/build.gradle.kts`, the app notice assets, `verify-apk` and
`THIRD_PARTY.md`. No ABI filter is set: the device ABI is not verified. The Vosk signature stays BLOCKED.

## 1. Build inclusion

`settings.gradle.kts`:

```kotlin
include(":app", ":domain", ":audio", ":speech")
```

## 2. Dependency verification

Add to `gradle/verification-metadata.xml` under `<components>`:

```xml
<component group="com.alphacephei" name="vosk-android" version="0.3.75">
   <artifact name="vosk-android-0.3.75.aar">
      <sha256 value="ab2f8b91ac8051561aa325546b35fed9a68b36b8121bac5c6fb927525c4adfad" origin="Maven Central"/>
   </artifact>
   <artifact name="vosk-android-0.3.75.module">
      <sha256 value="4d80e117a2bfc68e94ecd39e3bd64d010cf6a7c439cbed97e0cce999b37a1615" origin="Maven Central"/>
   </artifact>
   <artifact name="vosk-android-0.3.75.pom">
      <sha256 value="7cc7e139a6a37efa114da9184eaf8aea126d438f0cf6e57e74437ca906d662d0" origin="Maven Central"/>
   </artifact>
</component>
<component group="net.java.dev.jna" name="jna" version="5.18.1">
   <artifact name="jna-5.18.1.aar">
      <sha256 value="7f053e3ec99e14dd71259c82c1c8a02738d64a13c31226b2acc170f3060951e0" origin="Maven Central"/>
   </artifact>
   <artifact name="jna-5.18.1.pom">
      <sha256 value="98b62ae6ff280d747fb359fc42e48fed113d45bc3729a823dc30b8308a806645" origin="Maven Central"/>
   </artifact>
</component>
```

Provenance (2026-12-28): SHA-1 of each file matches the `.sha1` on Maven Central; the AAR SHA-256
also matches Central's `.sha256` and the `.module` file. JNA PGP signature is good (key
FA7929F83AD44C4590F6CC6815C71C0A4E0B8EDD).

**Vosk signature: BLOCKED.** The SHA-256 matches Maven Central. The retrieved signer key
(key ID 4A454BDCD9D47FE2) is expired and the signature does not verify. Do not claim PGP
verification. The owner decision on device use is pending. Until then, use the module for host
integration and unit tests only.

## 3. Model archive is a required build input

Any build that packages `:speech` runs `:speech:stageVoskModel`. It reads
`../.local/models/vosk-model-small-ru-0.22.zip` relative to `android-kotlin`, or the path in
`-Pyajarvis.voskModel=<path>`. A missing, changed or unsafe archive fails the build. The archive and
the generated assets are never committed and never downloaded by the build or the app.
`./local-build` and CI must provide this file before the app depends on `:speech`.

## 4. App wiring (separate task)

- `app/build.gradle.kts`: `implementation(project(":speech"))`.
- Decision for the owner: `defaultConfig { ndk { abiFilters += "arm64-v8a" } }` removes about
  30 MB of other-ABI Vosk libraries. Confirm the Duo Max ABI first.
- Create the recognizer once per process: `VoskSpeech.recognizer(context)`. Call `prepare` and
  `decode` only on the audio worker, one call at a time. Never on the main thread.
- Pass PCM from the capture buffer as `SpeechInput(buffer, count, 16_000, 1)`. Clear the buffer after
  `decode` returns. The three-second capture limit (48,000 samples) is inside the 80,000 bound.
- Keep manual text input as the fallback for `NoSpeech`, `Unavailable` and `Cancelled`, but only
  when the release is `CONFIRMED`.

### Contract (changed in YJ-005-SPEECH-FIX)

| Call | Returns | Caller rule |
| --- | --- | --- |
| `prepare(cancelled)` | `Preparation`: `PREPARED`, `CANCELLED`, `UNAVAILABLE`, `BLOCKED` | Call before capture. It opens no microphone, focus or native model. `PREPARED` means the files are staged; native loading is not proven. |
| `decode(input, cancelled)` | `Decoded(transcript, release)` | Use `transcript` only when `release == CONFIRMED`. |
| `SpeechRelease.CONFIRMED` | All native resources of the call are released, or none were opened | Normal path. |
| `SpeechRelease.FAILED` | A recognizer or model close threw | Close the process-wide `ReleaseGate`. Start no other audio operation until process exit. The transcript never holds text. |
| `SpeechRelease.BLOCKED` | An earlier release failed; the call opened nothing | Same as `FAILED`. |

- Both calls never throw. A cancel callback that throws counts as a cancel request.
- `decode` attempts the recognizer close, then the model close, also when the first close fails.
  It returns only after both attempts.
- A cancel request that arrives during the last native call or during the release gives `Cancelled`.
  The late text is dropped. The runner must still drop stale completions by operation id.
- Cancellation stops staging within one 64 KiB buffer, one file fsync, or one native call.
  A native call in progress (model open, accept, result, free) is not interrupted.
- Each decode opens and closes its own native model. There is no model cache.

### Native accept return code

The official C API returns 1, 0 or -1 (native exception) from `vosk_recognizer_accept_waveform_s`.
The official binding `org.vosk.LibVosk` 0.3.75 declares it `boolean`, and JNA maps -1 to `true`.
The module binds this one call again through JNA direct mapping with an `int` return
(`VoskAccept`). Any code other than 0 or 1 gives `Unavailable`, and no result call follows.
The consumer rule keeps the native method name for R8. This mapping is tested on the JVM only.
The real -1 path and native behavior for short input are not proven on a device.

## 5. Notices and APK gate

- Inventory with evidence and gaps: `speech/NOTICES.md`. It covers Vosk, JNA, the model and the
  libraries embedded in `libvosk.so` (Kaldi, OpenFst, OpenBLAS, CLAPACK, LLVM libc++/libunwind)
  and in `libjnidispatch.so` (libffi).
- Add the notices to `THIRD_PARTY.md` and to the notice assets that `verify-apk` checks.
- `verify-apk` accepts only `liblocal_command.so` and `libandroidx.graphics.path.so` now. Add
  `libvosk.so` and `libjnidispatch.so` for the chosen ABI, compared with the pinned AAR contents.
- The model archive has no license file; keep its README in the packaged assets.

## 5a. Build checks

`:speech:check` runs `:speech:testStageVoskModel`. It writes deterministic synthetic archives into
`speech/build/tmp/stageVoskModelFixtures` and checks one valid case and 13 failure cases of the
staging code. It needs no model archive and no network.

## 6. Size

| Item | Bytes |
| --- | --- |
| Model archive | 46,236,750 |
| Extracted model, 14 files | 91,289,240 |
| Model assets in AAR, compressed | 46,220,446 |
| `libvosk.so` + `libjnidispatch.so`, arm64-v8a | 10,219,320 |
| `libvosk.so`, all four ABIs | 39,761,100 |
| Release AAR of `:speech` | 46,250,029 |

Estimated APK growth: about 57 MB with arm64-v8a only, about 87 MB with all ABIs. The first run also
writes 91,289,240 bytes to `noBackupFilesDir/vosk`. Measure the real APK at integration.
