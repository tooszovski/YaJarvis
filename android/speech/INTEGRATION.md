# :speech integration

This file records how `:speech` builds Vosk from pinned sources and which inputs a device candidate
needs. No Maven Vosk artifact is used: not for the Java classes and not for `libvosk.so`
(`verifyNoMavenVosk` checks every resolved classpath). A private upload for the owner's device test
needs the conditions in `NOTICES.md` ("Status and conditions"): the final review, an independent
check of the exact final APK, the YaOS rights requirements and the owner's hardware gate. A public
binary release is a separate decision.

## 1. Java binding from source

`:speech:stageVoskSource` reads `-Pyajarvis.voskSource=<vosk-api.tar.gz>`. It accepts only the
archive of commit `625e44c62607a3b48fec6d72a30118448909e83f` with SHA-256
`053c62756fecdfdf39011b2ec5af9fbabfa3e33ac91bf3f8a11cb8f1d4b64d5c`. It takes exactly the six regular
files `android/lib/src/main/java/org/vosk/{LibVosk,LogLevel,Model,Recognizer,SpeakerModel,TextProcessor}.java`
and `COPYING`; a missing, duplicate or non-regular member fails. `org.vosk.android.*` (audio
services of the Maven AAR) is not staged. The Java files go to the generated Java sources of every
variant and are compiled with the module; `COPYING` becomes the APK asset `assets/VOSK-LICENSE.txt`.
The stage also reads `src/vosk_api.h` from the same archive and does not stage it. It requires the
exact prototypes of the two C calls of the wake path, `vosk_model_find_word` and
`vosk_recognizer_result`; a missing or changed prototype, or invalid UTF-8 in the header, fails.
Gradle stages into `speech/build/generated/vosk-source/java` and
`speech/build/generated/vosk-source/assets` (output rules in 2.5). JNA 5.18.1
stays an explicit dependency, pinned by SHA-256 (evidence in `NOTICES.md`). The build does not
download or vendor the source.

## 2. Native input: own-source build bundle

`:speech:stageVoskNative` packages `libvosk.so` only from the reviewed own-source bundle. All four
inputs are mandatory; any missing or mismatched input fails the task, and with it every AAR and APK
build:

| Property | Value |
| --- | --- |
| `yajarvis.voskSource` | the source archive of section 1 |
| `yajarvis.voskReceipt` | `<bundle>/receipt.json`; its directory is the bundle root |
| `yajarvis.voskReceiptSha256` | SHA-256 of the receipt file, supplied independently by the parent |
| `yajarvis.voskNativeSha256` | SHA-256 of `libvosk.so`, supplied independently by the parent |

### 2.1 Reviewed lock

`stage_vosk.py` holds the `REVIEWED` lock: the receipt SHA-256, the `libvosk.so` SHA-256 and size,
the link map and toolchain evidence SHA-256 and the 14 notice digests of the one bundle that passed
the independent review (YJ-013, GO for local integration on 2026-12-28; not a release or device
approval). The two caller values must equal the lock, and the files must equal the caller values.
A caller can therefore not select another bundle: a different build fails until a reviewed commit
changes the lock.

| Lock item | Value |
| --- | --- |
| receipt | `b5cf6437b8afe195afa8ff36d2041751fef12c36485ad28a8ee553c2cb15b61d` |
| `arm64-v8a/libvosk.so` | `b2f94d58bd516cf2dabaaef136c09d506dd2d6cc527a91f72f5926f25b624ead`, 10,042,200 bytes |
| `evidence/libvosk.link.map` | `34c9fc1944b921f08299437efb44d8f42e8df1fe21555f7b149a777b22f0e0d4` |
| `evidence/toolchain-versions.txt` | `69465138a5d2f69bf967db642839ea0a89a78dee55584b618f36c214a5834d43` |

### 2.2 Bundle layout and receipt

Bundle layout (the YJ-013 build output): `receipt.json`, `arm64-v8a/libvosk.so`, `notices/*` (flat,
no subdirectories), `evidence/libvosk.link.map` and `evidence/toolchain-versions.txt`. Other bundle
files (`README.md`, `recipe/`, `sources/`, other evidence) are not read and not packaged. Receipt
format 1, exact key set (values in angle brackets are bound by the lock):

```json
{
  "format": 1,
  "build_kind": "own-source",
  "source_repository": "alphacep/vosk-api",
  "source_commit": "625e44c62607a3b48fec6d72a30118448909e83f",
  "source_sha256": "053c62756fecdfdf39011b2ec5af9fbabfa3e33ac91bf3f8a11cb8f1d4b64d5c",
  "abi": "arm64-v8a",
  "api": 21,
  "library_sha256": "<lock>",
  "library_bytes": <lock>,
  "ndk_revision": "28.2.13676358",
  "ndk_sha256": "dfb20d396df28ca02a8c708314b814a4d961dc9074f9a161932746f815aa552f",
  "ndk_sha1": "a7b54a5de87fecd125a17d54f73c446199e72a64",
  "ndk_archive_bytes": 722261334,
  "dependency_sources": {
    "OpenBLAS": {"commit": "0b678b19dc03f2a999d6e038814c4c50b9640a4e", "repository": "xianyi/OpenBLAS", "source_sha256": "6e8c2b26954d7ee1b8afc3d58657a2fcad1cf45176690ddfd8c71844dafeeeae"},
    "clapack": {"commit": "f4e1647de96343fb20eea08a9d4f0e0d04c31c51", "repository": "alphacep/clapack", "source_sha256": "45a337a2df781b11c4605e92e91915ea065d6c88ab239196d03dc1ed91b5a169"},
    "kaldi": {"commit": "8b7fecf92b329b7253d9d1cd97898c8b13f9aef3", "repository": "alphacep/kaldi", "source_sha256": "7c2049449ccca915080e6516148b7cf68ee095c51274717b3b4de64f1395dfb4"},
    "openfst": {"commit": "18e94e63870ebcf79ebb42b7035cd3cb626ec090", "repository": "alphacep/openfst", "source_sha256": "6cd619276b8064f1d27e0f58433e7611d62739c1d65f2ef91a2a9e93e30ce312"}
  },
  "notice_files": {"notices/<name>": "<lock>", "...": "<lock>"},
  "link_map_sha256": "<lock>",
  "toolchain_evidence_sha256": "<lock>",
  "maven_native_reproduction": false,
  "runtime_tested": false,
  "publication_authorized": false,
  "validation": {"api": 21, "elf_class": 64, "machine": "AArch64", "load_alignment_bytes": 16384,
                 "load_segments": <n>, "soname": "libvosk.so", "dynamic_dependencies": [...],
                 "no_rpath_runpath_textrel": true, "declared_vosk_c_api_count": <n>,
                 "exported_vosk_c_api_count": <n>, "strong_undefined_imports_resolved_in_api21": <n>,
                 "weak_undefined_imports_missing_from_api21": ["memfd_create"],
                 "weak_import_origin": "...", "weak_import_note": "..."}
}
```

The stage (`stage_vosk.py native`) checks, and fails on the first problem:

1. The two caller SHA-256 values are lowercase hex and equal the lock; the receipt file and
   `libvosk.so` equal them; `library_sha256` and `library_bytes` equal the lock and the file.
2. Every pinned field above is exact, with its JSON type (`true` is not `1`). Unknown, missing or
   duplicate keys fail, also in `dependency_sources` and `validation`.
3. Paths are relative and match `[A-Za-z0-9_.+-]` segments without `.` or `..`. No path component
   may be a symlink; every file must be regular. Receipt and files are read once and the read bytes
   are hashed and copied.
4. `notice_files` keys are flat `notices/<name>` paths and equal the lock with the same digests. The
   names cover `Vosk-`, `Kaldi-`, `OpenFst-`, `OpenBLAS-`, `CLAPACK-` and `Android-NDK-`.
   `notices/` holds exactly these files, each with its SHA-256. `notices/Vosk-APACHE-2.0.txt` must
   equal the source archive `COPYING`.
5. `evidence/libvosk.link.map` and `evidence/toolchain-versions.txt` match `link_map_sha256` and
   `toolchain_evidence_sha256`. Evidence files are not packaged.
6. `validation`: the fixed values above; `dynamic_dependencies` inside the allowlist and equal to the
   ELF `DT_NEEDED`; `load_segments` equal to the ELF `PT_LOAD` count; exported count equal to
   declared count; the missing weak imports exactly `["memfd_create"]` (see 2.4).
7. ELF: ELF64 little-endian AArch64 shared object; every `PT_LOAD` aligned to 16 KiB;
   `PT_GNU_RELRO` present; `PT_GNU_STACK` present and not executable; the NDK ABI note
   (`.note.android.ident`) says API 21, NDK `r28c`, build `13676358`; SONAME `libvosk.so`;
   `DT_NEEDED` only `libc.so`, `libm.so`, `libdl.so`, `liblog.so`; no `DT_RPATH` and no
   `DT_RUNPATH` entry (checked in the ELF, not only taken from the receipt); no text relocations
   (`DT_TEXTREL` or `DF_TEXTREL`); every JNA native of the staged `LibVosk.java` is an exported
   function, and so are the two wake calls `vosk_model_find_word` and `vosk_recognizer_result`;
   no `/Users/`, `/home/`, `/root/`.
8. The two output directories follow the ownership rules of 2.5. They are checked before the
   inputs are read and before any change.

Gradle stages into `speech/build/generated/vosk-native/jni` (`arm64-v8a/libvosk.so`) and
`speech/build/generated/vosk-native/assets` (`vosk-native/notices/*`, `vosk-native/receipt.json`).
The APK then holds `lib/arm64-v8a/libvosk.so`, `assets/vosk-native/notices/*` and
`assets/vosk-native/receipt.json`. Never edit a receipt or a bundle to fit this contract.

### 2.3 Lock update (a new native build)

1. Get the new bundle and an independent review of it: source archives, notices, recipe, logs,
   link map and the ELF. Record the GO and its scope.
2. Compute the receipt, library, evidence and notice SHA-256 values independently of the receipt.
3. In one reviewed commit, change the `REVIEWED` block in `stage_vosk.py` and the table in 2.1. If
   the receipt shape, the pins or the known weak imports change, change the contract, this section
   and `test_stage_vosk.py` in the same commit. Do not remove a red test.
4. Run `:speech:testVoskStaging`, the APK build and `verify-apk` with the new inputs.

The lock is not a substitute for the review: it only binds the build to the reviewed bytes.

### 2.4 Known gaps of the reviewed build

- `memfd_create` is a weak undefined import from NDK r28c compiler-rt builtins and is absent from
  the API 21 stubs. It is optional for the loader; behavior on a device is not tested.
- The bundle recipe differs from the first YJ-013 recipe: CLAPACK was rebuilt for
  `aarch64-linux-android21` with PIC after a strict link failure, and `build-kaldi-corrected.sh`
  uses an undefined `$p`, so the documented clean rerun stops. The build is not proven
  reproducible; no second clean build exists.
- Three absolute OpenFst header paths of the temporary build environment remain in the binary
  (no user name or home path).
- The bundle notice set has no separate NDK sysroot (bionic CRT) notice; the complete
  `sysroot/NOTICE` occurs byte for byte in both packaged NDK notices, and so does
  `libcxxabi/LICENSE.TXT` in the TOOLCHAIN notice. No bundle notice names libunwind, and the bundle
  Kaldi notice does not hold the libc++ license comment of `src/util/basic-filebuf.h`. The app adds
  supplemental notices for libffi in JNA, the OpenBLAS file headers, the model license, the GCC
  runtime in JNA, LLVM libunwind and Kaldi `basic-filebuf.h` (`NOTICES.md`). The source inventory is
  targeted, not exhaustive. No publication; a private upload only on the conditions in `NOTICES.md`.

### 2.5 Output ownership (both `source` and `native`)

The output directories are caller paths, so the stage changes only entries at the exact layout
names below. This limits what it can change; it does not prove that a file at a layout name was
written by the stage (see the last sentence of this section). A caller that passes its own path
must give a dedicated output directory. The stage checks both outputs before the first change; if
one check fails, it changes nothing.

1. Each output is an absolute path without `.` or `..` components. It is not `/`, not a top-level
   directory, and does not contain the working directory, the home directory or `android/speech`.
2. The output is not a symlink, and no ancestor is a symlink. The one exception is a root-owned
   symlink directly in `/` (for example `/tmp` and `/var` on macOS); its target is walked by the
   same rules. Every existing component is a directory.
3. The outputs do not overlap each other, the source archive, the receipt or the bundle root:
   not the same path, not inside, not around. The comparison folds case and Unicode
   normalization (so `Out` and `out` overlap on every file system) and also compares
   `(device, inode)`, so case aliases and firmlinks of existing paths overlap too.
4. An existing output is empty or holds only the exact generated layout:
   - `source`: Java `org/vosk/{LibVosk,LogLevel,Model,Recognizer,SpeakerModel,TextProcessor}.java`;
     assets `VOSK-LICENSE.txt`;
   - `native`: JNI `arm64-v8a/libvosk.so`; assets `vosk-native/receipt.json` and
     `vosk-native/notices/<name>` for the 14 names of the reviewed lock.

   Any other entry (also nested, a symlink at a layout name, a directory at a file name, or
   `.DS_Store`) fails the stage. Remove it, or use an empty directory. After a lock change with new
   notice names, the old names are foreign: run `./gradlew :speech:clean` once.
5. The stage then removes the layout files and the empty layout directories, validates the
   inputs, and writes the new files with `O_CREAT|O_EXCL|O_NOFOLLOW`. On any failure it removes
   the layout files again, so no old library, receipt or partial output stays. It never removes
   the output directory itself or an entry outside the layout. No marker file is written, so
   nothing extra reaches the APK.

Limits (TOCTOU): the checks use paths. The changes use directory descriptors opened component by
component with `O_NOFOLLOW`, and the stage refuses an output whose `(device, inode)` changed after
the check. A symlink swapped in after the check therefore makes the stage fail; it cannot redirect
a removal or a write, and `unlink` of a swapped-in symlink removes only the link. A process with
write access to an output can still add or rename entries during the run: the stage then fails or
writes into the directory that it opened. It is not a defense against a hostile local user with
the same rights as the build; it protects against wrong or unsafe paths. A foreign file that a
user puts at an exact layout name counts as generated and is replaced.

## 3. Model archive is a required build input

Any build that packages `:speech` runs `:speech:stageVoskModel`. It reads
`../.local/models/vosk-model-small-ru-0.22.zip` relative to `android`, or the path in
`-Pyajarvis.voskModel=<path>`. A missing, changed or unsafe archive fails the build. The archive and
the generated assets are never committed and never downloaded by the build or the app.
Each local build and any future CI job must provide this file.

## 4. App wiring

- `app/build.gradle.kts`: `implementation(project(":speech"))`.
- The build targets arm64-v8a only. Confirm the Duo Max ABI before installation.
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
The official binding `org.vosk.LibVosk` (commit 625e44c, staged from source) declares it `boolean`, and JNA maps -1 to `true`.
The module binds this one call again through JNA direct mapping with an `int` return
(`VoskAccept`). Any code other than 0 or 1 gives `Unavailable`, and no result call follows.
The consumer rule keeps the native method name for R8. This mapping is tested on the JVM only.
The real -1 path and native behavior for short input are not proven on a device.

## 4a. Wake port wiring (diagnostic only)

- The app creates the port once per process: `VoskWake.recognition(context)`, through
  `AudioRuntime.probe(context) { wakeRecognition(context) }`. Creation opens nothing.
- Only `WakeRunner` (domain) calls the port, on the shared audio worker, under the process-wide
  `ReleaseGate`, inside the single microphone foreground service. The runner starts only after the
  evidence gate of `BackgroundMicProbe` (README, "Проверка слова «джарвис»").
- `open(cancelled)` runs before the recorder opens. It hashes all 14 model files again on every call
  (about 91 MB); that time counts inside the 30 s wake deadline. The runner passes a cancel callback
  that is true after a stop or after the deadline.
- `Refused` with a release other than `CONFIRMED`, a failed `session.release()`, or any failed
  recorder release closes the gate for the rest of the process.
- `accept` gets 1..1024 samples from one scratch buffer, which the runner clears after each call.
  Only `NO_MATCH`, `WAKE` or `FAILURE` leaves the port. No partial or final result, no transcript,
  no command, no playback, no network and no logging on this path.
- At `WAKE` the runner stops reading, checks the deadline, the permission, the recording health
  and the cancel again, then releases the recorder, then the recognizer and the model. It reports
  a detection only after a confirmed release and without a cancel; the probe drops a report of an
  old generation or a stopped run.
- Not proven: native word lookup, the grammar constructor, result shapes and false accept or false
  reject rates on a device. Native decoder memory cannot be erased.

## 5. Notices and APK gate

- `NOTICES.md` (packaged as `speech-NOTICES.txt`) records the source build, the JNA evidence, the
  supplemental notices with their inventory, the model license evidence and the conditions for a
  private upload. `THIRD_PARTY.md` lists the components.
- The ten supplemental notices `libffi-LICENSE.txt`, `libffi-NOTICES.txt`,
  `OpenBLAS-file-NOTICES.txt` and `vosk-model-Apache-2.0.txt` (`PINNED`, built by `generate`) and
  `GCC-COPYING3.txt`, `GCC-COPYING.RUNTIME.txt`, `GCC-libgcc2-NOTICE.txt`,
  `GCC-aarch64-sync-cache-NOTICE.txt`, `LLVM-libunwind-LICENSE.txt` and
  `Kaldi-basic-filebuf-NOTICES.txt` (`RUNTIME`: upstream URL, source SHA-256 and exact byte range
  `[offset, offset + bytes)`, cut by `generate-runtime`) have pinned SHA-256 values in
  `app/third_party_notices.py`. `:app:verifyThirdPartyNotices` checks
  them before every app build; `verify-apk` requires each one exactly once in the APK;
  `:app:testThirdPartyNotices` has the red tests for missing, changed and duplicate notices, and
  for an invalid or altered byte range.
- `generate` and `generate-runtime` are maintainer tools; the build does not run them. They check
  every input, the set of names and every pin before the first write. The `<out dir>` must be an
  absolute path to a new directory (the parent exists) or an empty one, so `src/main/assets` itself
  is refused. They create each file with `O_CREAT|O_EXCL|O_NOFOLLOW`, never overwrite, and
  refuse a symlink at the output or an ancestor (except a root-owned link directly in `/`, such as
  `/tmp` on macOS). On a failure they remove only the files that they created. Copy the result into
  `src/main/assets` by hand and review the diff; `:app:verifyThirdPartyNotices` then requires every
  pinned hash, so a partial copy fails the build.
- `verify-apk` needs `YAJARVIS_VOSK_SOURCE`, `YAJARVIS_VOSK_RECEIPT`, `YAJARVIS_VOSK_RECEIPT_SHA256`
  and `YAJARVIS_VOSK_SHA256` (the same values as the Gradle properties). It runs the same stage again
  into fresh paths under its own `mktemp -d` directory, and requires:
  - exactly one APK signer. The `catalog` build signs with the local Android debug key, which
    differs per machine, so the repository pins no certificate. Set
    `YAJARVIS_APK_SIGNER_SHA256` to the SHA-256 of the authorized local test signer to require it;
    without it, verify-apk prints the certificate and a warning. This is a test signer, not a
    release identity;
  - exactly `liblocal_command.so`, `libandroidx.graphics.path.so`, `libvosk.so` and
    `libjnidispatch.so`, all arm64-v8a; `libvosk.so` equal to the verified bundle and
    `libjnidispatch.so` equal to the pinned JNA hash;
  - 16 KiB `PT_LOAD` alignment of the three arm64 libraries and `zipalign -P 16`;
  - `assets/vosk-native/**` equal byte for byte to the verified notices and receipt;
    `assets/VOSK-LICENSE.txt` and `assets/vosk-native/notices/Vosk-APACHE-2.0.txt` equal to the
    source `COPYING`; the JNA texts and supplemental notices by SHA-256; the libffi symbols in
    `libjnidispatch.so`;
  - `org.vosk.LibVosk`, `Model`, `Recognizer` in the dex and no `org.vosk.android` class;
  - exactly one manifest `<queries>` with one intent and one action `TTS_SERVICE` (TTS
    diagnostic), and no other query, package or provider element in it.
- The model archive has no license file; its README stays in the packaged assets and the lock.
  The model license evidence (official catalog, Apache-2.0) is in `NOTICES.md`.

## 5a. Build checks

Host checks need only the source archive (no model, no native library, no device):

```sh
cd android
./gradlew --offline -Pyajarvis.voskSource=<vosk-api.tar.gz> :speech:hostCheck :app:verifyNoMavenVosk
```

- `testDebugUnitTest`, `testReleaseUnitTest`: the JVM tests compile against the source-built
  `org.vosk` classes. `VoskSourceBindingTest` checks that the classes come from this module, that
  `org.vosk.android` is absent and that `LibVosk` declares the 26 source natives. No test loads
  `libvosk`.
- `testVoskStaging`: `python3 -I speech/test_stage_vosk.py`, red/green cases of the source and native
  stage with synthetic archives, receipts and ELF files in temporary directories, and the output
  rules of 2.5. With `YAJARVIS_VOSK_SOURCE` and `YAJARVIS_VOSK_RECEIPT` in the environment it also
  stages the real reviewed inputs (read only) into a temporary directory; otherwise that case is
  skipped.
- `testStageVoskModel`: one valid case and 13 failure cases of the model staging.
- `verifyNoMavenVosk`: no `com.alphacephei` or `*vosk*` module in any resolved classpath.

`:speech:check` also runs lint. The lint model lists the staged assets and jniLibs, so `check` needs
the model archive and the native bundle, like an APK build. Without the bundle,
`:speech:assembleRelease` and `:app:assembleCatalog` fail at `:speech:stageVoskNative`.

## 6. Historical size (YJ-012 Maven AAR build, all ABIs; not this source build)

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
