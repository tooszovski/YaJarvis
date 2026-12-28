# Third-party components

The panel's visual design was inspired by **dimap's [yapanel](https://github.com/dimap/yapanel-web)** (MIT, copyright 2026 dimap). The attribution remains in `jarvisd/ui/src/app.css`; its license is preserved in `LICENSES/yapanel-LICENSE`. See [CREDITS.md](CREDITS.md) for the authors and technical references used throughout the project.

- Lucide icons — ISC, https://github.com/lucide-icons/lucide; license preserved in `LICENSES/Lucide-LICENSE`.

- Manrope font — SIL Open Font License 1.1; upstream distribution https://github.com/google/fonts/tree/main/ofl/manrope.
- openWakeWord — Apache-2.0, https://github.com/dscripka/openWakeWord. `models/oww.bin` is a converted feature extractor; its upstream feature models originate from Google's speech embedding work. It is not a bundled openWakeWord wake-word classifier. The custom Jarvis classifier weights are `models/wake.bin` and `models/wake_oww.bin`; raw training recordings are excluded.
- YouTube player processing uses [yt-dlp/ejs](https://github.com/yt-dlp/ejs) at commit
  d48c6303a5a6455a42ef9e0b445149cadea51279 (Unlicense), Meriyah 6.1.4 (ISC)
  and Astring 1.9.0 (MIT). Their notices are in [LICENSES](LICENSES/).
  The bundled JavaScript uses the URL helper and browser shims from EJS.
  To regenerate it, copy `jarvis/modules/youtube/src/preprocess.ts` into the root
  of that EJS checkout as `jarvis-entry.ts`, run `npm ci`, then run the following
  command in the checkout and copy the output back into the module.

  `npx esbuild jarvis-entry.ts --bundle --minify --format=iife --global-name=JarvisEjs --target=es2020 --outfile=ejs.js`

The standard public OAuth identifiers used by upstream clients identify applications; they are not the author's account tokens or personal API keys. Each user must authenticate separately.

Rust dependency versions and sources are pinned in `jarvis/Cargo.lock`.
Voice input uses [Sonora](https://github.com/dignifiedquire/sonora) 0.3.0
for WebRTC echo cancellation and noise suppression (sonora-aec3, sonora-ns,
sonora-common-audio, sonora-fft and sonora-simd). The BSD-3-Clause notice
is included in [LICENSES/Sonora-LICENSE](LICENSES/Sonora-LICENSE).

The optional Rust ChatGPT module bundles Opus through `libopus_sys` (BSD-style;
full notice in `LICENSES/Opus-COPYING`) and uses webrtc-rs (MIT OR Apache-2.0).
The optional YouTube module also uses Opus and runs the player URL helper in
QuickJS through rquickjs (MIT). The QuickJS notice is in the license directory.
The optional Lua runtime uses Lua 5.4 through mlua (MIT).
The Rust VPN module includes separate REALITY attribution and TLS notices in
`jarvis/modules/vpn/THIRD-PARTY.md` and `RUSTLS-LICENSE-MIT.txt`.
Its REALITY TLS fork is vendored with upstream licenses in `jarvis/vendor/reality-tls`;
the Chrome 133 profile follows uTLS (BSD notice in `jarvis/modules/vpn/UTLS-LICENSE.txt`)
and uses RustCrypto ML-KEM (MIT OR Apache-2.0).

The experimental Android app in `android/` (local build only, device use pending) adds offline
speech recognition:

- Vosk (Apache-2.0): the Java binding is compiled from the source archive of commit
  `625e44c62607a3b48fec6d72a30118448909e83f` (SHA-256 `053c6275…4d5c`); its `COPYING` is packaged as
  `VOSK-LICENSE.txt`. `libvosk.so` (arm64-v8a) must come from the reviewed own source build of the
  pinned Vosk, Kaldi, OpenFst, OpenBLAS and CLAPACK/libf2c sources with NDK 28.2.13676358; the build
  checks its receipt, library, evidence and notices against a reviewed lock. That build's 14 notice
  files, including the Android NDK and NDK toolchain notices, are packaged under
  `vosk-native/notices/`. The file-level OpenBLAS notices of the linked code are packaged as
  `OpenBLAS-file-NOTICES.txt`. The complete NDK `sysroot/NOTICE` (bionic CRT objects) occurs byte for
  byte in both packaged NDK notices, and the LLVM libc++abi license in the NDK toolchain notice. The
  LLVM libunwind license of the NDK toolchain commit `97a699bf` is packaged explicitly as
  `LLVM-libunwind-LICENSE.txt`. Kaldi `src/util/basic-filebuf.h` (in `kaldi-io.o`) carries libc++
  code under the dual University of Illinois/NCSA and MIT license; its trailing license comment with
  the embedded CREDITS list is packaged as `Kaldi-basic-filebuf-NOTICES.txt`. No Maven Vosk artifact
  is used.
- JNA 5.18.1 (`net.java.dev.jna:jna`, Apache-2.0 OR LGPL-2.1-or-later) with `libjnidispatch.so`. Its
  license texts are packaged as `JNA-LICENSE.txt`, `JNA-AL2.0.txt` and `JNA-LGPL2.1.txt`. The AAR has a
  valid OpenPGP signature (FA7929F83AD44C4590F6CC6815C71C0A4E0B8EDD) and matches the GitHub tag
  distribution. `libjnidispatch.so` includes libffi (MIT-style, 3.4.4 source tree of JNA commit
  `3c493c1`): its LICENSE and the file notices, with the public-domain dlmalloc statement, are packaged
  as `libffi-LICENSE.txt` and `libffi-NOTICES.txt`. It also has static GCC 4.9.x runtime code
  (`__clear_cache` and `__aarch64_sync_cache_range` from libgcc; GPL-3.0-or-later with the GCC
  Runtime Library Exception 3.1). The license comments of `libgcc2.c` and `sync-cache.c`, `COPYING3`
  and `COPYING.RUNTIME` are packaged as `GCC-*.txt`, taken from the compatible Android GCC source
  snapshot `3791dafe`. The GCC commit that compiled the published binary is not established; the
  texts are a terms baseline, not proof of eligibility for the exception or a legal clearance.
- The Vosk model `vosk-model-small-ru-0.22` (Apache-2.0 per the official model catalog; the archive has
  no license file), pinned in `android/speech/model/vosk-model-small-ru-0.22.lock` and never committed.
  The Apache-2.0 text is packaged as `vosk-model-Apache-2.0.txt`.

The app is for the owner's own device; it is not cleared for distribution or public release. A
private upload for the owner's device test needs the final review, an independent check of the exact
final APK, the YaOS rights requirements and the owner's hardware gate. The evidence, the targeted
(not exhaustive) source inventory and these conditions are in
[android/speech/NOTICES.md](android/speech/NOTICES.md); the app packages that file as
`speech-NOTICES.txt`.

License texts for bundled fonts, model components and bundled dependencies are collected under `LICENSES/`. Release archives include these notices alongside the binaries.
