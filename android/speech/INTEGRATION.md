# :speech integration

This file records how the `:speech` module is wired into the app and which evidence exists for its
binary inputs.

**Status:** sections 1, 2, 4 and 5 are applied in this source tree: `settings.gradle.kts`,
`gradle/verification-metadata.xml`, `app/build.gradle.kts`, the app notice assets, `verify-apk` and
`THIRD_PARTY.md`. No ABI filter is set: the device ABI is not verified. The Vosk signature is not
verified (section 2a). Binary release and device installation stay blocked.

## 1. Build inclusion

`settings.gradle.kts`:

```kotlin
include(":app", ":domain", ":audio", ":native-integration", ":speech")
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

## 2a. Vosk signature: not verified, BLOCKED

The SHA-256 of `vosk-android-0.3.75.aar` matches Maven Central. That shows only that this file is the
file Central serves. It is not a signature check.

GnuPG could not check the signature `vosk-android-0.3.75.aar.asc`. Status lines (`gpg --status-fd 1
--verify`, with the retrieved public key of 4A454BDCD9D47FE2 imported into an empty keyring):

```text
[GNUPG:] NEWSIG
[GNUPG:] KEYEXPIRED 1699364604
[GNUPG:] KEY_CONSIDERED BD81E366B50708218FABB1DEBBC8CD3EE461F718 3
[GNUPG:] ERRSIG 4A454BDCD9D47FE2 1 10 00 1765227125 9 -
[GNUPG:] NO_PUBKEY 4A454BDCD9D47FE2
```

- `KEYEXPIRED 1699364604`: the retrieved key expired on 2023-11-07T13:43:24Z.
- `KEY_CONSIDERED … 3`: GnuPG did not select the key (no usable subkey).
- `ERRSIG … 1765227125 9 -` and `NO_PUBKEY`: no usable public key, so no check ran. The signature
  packet was made on 2025-12-08T20:52:05Z (issuer 4A454BDCD9D47FE2, RSA, SHA-512), 25 months after
  the expiry of the retrieved key.
- In the retrieved key, subkey 4A454BDCD9D47FE2 (created 2021-11-07T13:43:24Z) has the capability
  flag `e` only.
- There is no `VALIDSIG`, no `GOODSIG` and no `BADSIG`.

The result is: verification is unavailable. It is **not** a demonstrated mismatch and it is **not** a
verified signature. Do not describe it as either.

Owner rule: a Vosk binary is acceptable only with a verified signature, or as a build from source. A
matching SHA-256 is not enough. Until one of these exists, do not install, attach or distribute an APK
or AAR that contains the current Maven `libvosk.so`. Local host builds and tests only.

Independent provenance of the native `libvosk.so` (source revision, build recipe, embedded component
versions) and its NOTICE status are also unresolved. The upstream report is
https://github.com/alphacep/vosk-api/issues/2072.

## 3. Model archive is a required build input

Any build that packages `:speech` runs `:speech:stageVoskModel`. It reads
`../.local/models/vosk-model-small-ru-0.22.zip` relative to `android`, or the path in
`-Pyajarvis.voskModel=<path>`. A missing, changed or unsafe archive fails the build. The archive and
the generated assets are never committed and never downloaded by the build or the app.
Each local build and any future CI job must provide this file.

## 4. App wiring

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
- Cancellation stops staging within one 64 KiB buffer, one file fsync, or one native call, plus the
  time to delete the partial copy.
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
- `THIRD_PARTY.md` lists the components. The app packages `speech/NOTICES.md` as
  `speech-NOTICES.txt` and the three JNA texts; `verify-apk` checks them. The set is not complete
  for a binary release (see the gaps in `NOTICES.md`).
- `verify-apk` accepts exactly `liblocal_command.so` (arm64-v8a), `libandroidx.graphics.path.so`,
  `libvosk.so` and `libjnidispatch.so` for the four packaged ABIs, each by its pinned SHA-256. It also
  requires 16 KiB `PT_LOAD` alignment of the arm64-v8a `liblocal_command.so`, `libvosk.so` and
  `libjnidispatch.so`.
- The model archive has no license file; keep its README in the packaged assets.

## 5a. Build checks

`:speech:check` runs `:speech:testStageVoskModel`. It writes deterministic synthetic archives into
`speech/build/tmp/stageVoskModelFixtures` and checks one valid case and 13 failure cases of the
staging code. It needs no model archive and no network.

## 6. Size

Measured on the host build of YJ-012 (all four ABIs, no ABI filter):

| Item | Bytes |
| --- | --- |
| Model archive | 46,236,750 |
| Extracted model, 14 files | 91,289,240 |
| Model assets in the release AAR, compressed | 46,220,444 |
| Model files in the catalog APK, stored | 46,219,591 |
| `libvosk.so` + `libjnidispatch.so`, arm64-v8a | 10,219,320 |
| `libvosk.so`, all four ABIs | 39,761,100 |
| Release AAR of `:speech` | 46,256,465 |
| Catalog APK | 105,504,238 |

The catalog APK of the base before speech was 18,651,475 bytes. An arm64-v8a-only APK is about
30 MB smaller; this is calculated, not built. The first run also writes 91,289,240 bytes to
`noBackupFilesDir/vosk`.
