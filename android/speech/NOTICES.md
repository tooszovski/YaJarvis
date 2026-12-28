# :speech third-party inventory

## Vosk Java binding (source build)

The classes `org.vosk.LibVosk`, `LogLevel`, `Model`, `Recognizer`, `SpeakerModel` and
`TextProcessor` are compiled by this module from `vosk-api` commit
`625e44c62607a3b48fec6d72a30118448909e83f`, archive SHA-256
`053c62756fecdfdf39011b2ec5af9fbabfa3e33ac91bf3f8a11cb8f1d4b64d5c` (Apache-2.0). No Maven Vosk
artifact is used. The app packages the archive's `COPYING` byte for byte as `VOSK-LICENSE.txt`.

## Vosk native library (own source build)

`libvosk.so` for arm64-v8a comes from an own source build of the pinned sources (Vosk, Kaldi,
OpenFst, OpenBLAS, CLAPACK with libf2c) with Android NDK 28.2.13676358 for API 21. It is not a
reproduction of the Maven `com.alphacephei:vosk-android:0.3.75` binary, and it is not proven
reproducible. The build accepts only the bundle whose receipt, library, evidence and notice
digests are in the reviewed lock of `stage_vosk.py`. The app packages the 14 notice files of that
build byte for byte under `vosk-native/notices/` together with `vosk-native/receipt.json`:
Vosk (Apache-2.0 and the bundled SimpleJSON header), Kaldi, OpenFst (COPYING and AUTHORS),
OpenBLAS (with GotoBLAS, netlib LAPACK, LAPACKE and reference texts), CLAPACK with the f2c notice,
and the Android NDK r28c and NDK toolchain notices. The repository holds no native binary or
receipt.

The app also packages `OpenBLAS-file-NOTICES.txt`: the file-level OpenBLAS notices of the code in
this library, and `Kaldi-basic-filebuf-NOTICES.txt`: the libc++ license comment of Kaldi
`src/util/basic-filebuf.h` (see "Supplemental notices"). Behavior on a device is not tested; the
build has one optional weak import (`memfd_create`) that the API 21 stubs do not define.

## JNA 5.18.1

JNA is distributed under LGPL-2.1-or-later OR Apache-2.0. The app includes its LICENSE, AL2.0 and
LGPL2.1 texts. Evidence for the artifact, checked 2026-12-28:

- `jna-5.18.1.aar` SHA-256 `7f053e3ec99e14dd71259c82c1c8a02738d64a13c31226b2acc170f3060951e0`,
  pinned in `gradle/verification-metadata.xml`.
- OpenPGP `VALIDSIG FA7929F83AD44C4590F6CC6815C71C0A4E0B8EDD` on the aar, jar and pom. The same
  key signed JNA 5.5.0, 5.10.0 and 5.14.0. The key came from keyserver.ubuntu.com; the GitHub account
  publishes no key.
- GitHub tag `5.18.1` is commit `3c493c1642b1555d541755e0984c968ba6c0f540`. Its `dist/jna.jar` is
  byte-equal to the Maven jar (SHA-256 `260c4b1e22b1db9e110ee441c4f13ce115f841fa48c41d78750986214b395557`).
- The packaged arm64-v8a `libjnidispatch.so` has SHA-256
  `abc26e994517bcaa3309acdb0a27373864086c7569c89d3087b8626fada9ef06`. It is equal in the Maven AAR
  and in GitHub `dist/android-aarch64.jar`.

The JNA native library is a verified binary, not a source build. It includes libffi and GCC
runtime code: the app packages the libffi notices and the GCC runtime texts (see "Supplemental
notices"). Its exact producer toolchain is unknown (see "GCC runtime in JNA").

## Supplemental notices

The app packages ten notice files in addition to the bundle notices. `app/third_party_notices.py`
pins their SHA-256; every build (`:app:verifyThirdPartyNotices`) and `verify-apk` check the bytes,
and `verify-apk` also requires each one exactly once in the APK.

- Four generated notices (`PINNED`). `app/third-party-notices.json` is their inventory: every source
  path with its size, SHA-256 (and git blob for libffi), the excerpt length and, for OpenBLAS, the
  archive members built from it. The `generate` command rebuilds them from the upstream sources and
  compares them with the pins.
- Six notices copied from upstream (`RUNTIME`): five runtime-library notices and the Kaldi
  supplement. The inventory is `RUNTIME` in `app/third_party_notices.py`: URL at a fixed commit,
  SHA-256 of the complete upstream file, and the exact byte range `[offset, offset + bytes)` of the
  notice. The range is the complete file, its leading copyright and license comment (offset 0), or
  for Kaldi a trailing comment at a nonzero offset. The `generate-runtime` command checks the source
  SHA-256 and the range, cuts the notices again from the raw upstream files and compares them with
  the pins. `generate` does not produce them.

| Asset | SHA-256 | Bytes | Content |
|---|---|---|---|
| `libffi-LICENSE.txt` | `2c9c2acb9743e6b007b91350475308aee44691d96aa20eacef8e199988c8c388` | 1,132 | `native/libffi/LICENSE` of JNA, complete |
| `libffi-NOTICES.txt` | `b6ef57e1c139a1a0807bb490c74aebb4d786dec4f05cce3d04a968d69d022dc6` | 20,941 | leading copyright and permission comments of 13 libffi files |
| `OpenBLAS-file-NOTICES.txt` | `a2895d17b5aecf730ca854428c04081c7bf5b2713a69aceed7a7ad230b231a91` | 54,262 | leading notice comments of the OpenBLAS files in `libvosk.so` |
| `vosk-model-Apache-2.0.txt` | `cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30` | 11,358 | https://www.apache.org/licenses/LICENSE-2.0.txt |
| `GCC-COPYING3.txt` | `8ceb4b9ee5adedde47b31e975c1d90c73ad27b6b165a1dcd80c7c545eb65b903` | 35,147 | GCC `gcc-4.9/COPYING3` (GPL-3.0), complete |
| `GCC-COPYING.RUNTIME.txt` | `9d6b43ce4d8de0c878bf16b54d8e7a10d9bd42b75178153e3af6a815bdc90f74` | 3,324 | GCC `gcc-4.9/COPYING.RUNTIME` (Runtime Library Exception 3.1), complete |
| `GCC-libgcc2-NOTICE.txt` | `44379813010452ab7f31c1b5037aa1146312e65ab5312e502b105c4f751ca552` | 1,057 | leading comment of GCC `gcc-4.9/libgcc/libgcc2.c` |
| `GCC-aarch64-sync-cache-NOTICE.txt` | `30164d6effca537d2babe9400c76931eb4b55406c25caedfca2b62fb0683ed32` | 1,031 | leading comment of GCC `gcc-4.9/libgcc/config/aarch64/sync-cache.c` |
| `LLVM-libunwind-LICENSE.txt` | `b5efebcaca80879234098e52d1725e6d9eb8fb96a19fce625d39184b705f7b6d` | 16,706 | LLVM `libunwind/LICENSE.TXT`, complete |
| `Kaldi-basic-filebuf-NOTICES.txt` | `863c64dbf069746a29fc12a7da8ef731e0df73325d09197ef22b40918d0e586c` | 6,806 | trailing libc++ license comment of Kaldi `src/util/basic-filebuf.h` (lines 791-994) |

Each excerpt is the unchanged bytes of one range of its source file: the leading bytes, or for
Kaldi the trailing comment. The files hold no other source code. `.gitattributes` keeps their bytes
(one OpenBLAS header uses CRLF).

### libffi in JNA

- Inclusion: the `.symtab` of the packaged arm64-v8a `libjnidispatch.so` has the file symbols
  `closures.c`, `ffi.c`, `prep_cif.c`, `sysv.o`, `tramp.c` and `types.c`, and the binary defines
  `ffi_call`, `ffi_prep_cif`, `ffi_closure_alloc` and `ffi_tramp_*`. `verify-apk` checks these names.
- Source: JNA tag `5.18.1`, commit `3c493c1642b1555d541755e0984c968ba6c0f540`, `native/libffi`;
  `configure.ac` (git blob `7e8cd98a`) declares libffi 3.4.4. This is the version of the source tree.
  The binary is not rebuilt from it, so a byte match is not claimed.
- Retrieval, 2026-12-28: raw files of that commit from `raw.githubusercontent.com` over verified TLS.
  The git blob SHA-1 of each file equals the GitHub tree entry of the commit. `LICENSE`: git blob
  `75d1bce11f9118ccfd96b24a2e49af078da1b469`, SHA-256 `2c9c2acb…c388`.
- Files: `src/aarch64/ffi.c`, `src/aarch64/sysv.S`, `src/aarch64/internal.h`,
  `src/aarch64/ffitarget.h` (ARM Ltd.), `src/closures.c`, `src/prep_cif.c`, `src/types.c`,
  `src/tramp.c`, `include/ffi.h.in`, `include/ffi_common.h`, `include/tramp.h`, `include/ffi_cfi.h`.
- dlmalloc: `configure.ac` defines `FFI_MMAP_EXEC_WRIT` for `*-linux-android*`, and in that case
  `closures.c` includes `dlmalloc.c`. The binary has `open_temp_exec_file` and `LIBFFI_TMPDIR` of the
  same branch. The notice keeps lines 1-5 of `dlmalloc.c`: Doug Lea's public-domain statement. It is
  not a separate MIT component.
- The ELF also has GCC runtime code: see "GCC runtime in JNA".

### OpenBLAS file headers

- Scope: the link map of `libvosk.so` pulls 149 members of `libopenblas.a`. The build log maps each
  member to exactly one of 59 source files of the archive (SHA-256 `6e8c2b26…dafeeeae`, commit
  `0b678b19`). These files reach 105 files with `#include "..."`. This closure is textual: it also
  has headers that `#if` excludes on arm64, so it can list more files than the compiler read.
  `config.h`, `config_kernel.h` and `functable.h` are build outputs and `common_quad.h` is not in the
  archive; they are not covered.
- Result: 91 files hold one of 16 distinct notice comments; 14 files hold none. All files of the
  YJ-015 list are covered: `dgemm_kernel_4x8.S` (SHA-256 `88a5f9bf…f408`), `sgemm_kernel_16x4.S`,
  `axpy.S`, `dot.S` (2015); `sgemm_beta.S`, `dgemm_beta.S`, `sgemm_ncopy_4.S` (2016);
  `driver/others/openblas_env.c` (2011-2016); `sgemm_tcopy_16.S` (2019). No file in the closure has
  a copyright line outside its leading comment.
- `sgemm_tcopy_16.S` holds only "Copyright (c) 2019, The OpenBLAS Project / All rights reserved."
  without license terms. The project `LICENSE` (`vosk-native/notices/OpenBLAS-LICENSE.txt`) is the
  only license text for it.

### GCC runtime in JNA

- Inclusion: the packaged arm64-v8a `libjnidispatch.so` (SHA-256 `abc26e99…ef06`) has the
  `.comment` `GCC: (GNU) 4.9.x 20150123 (prerelease)`, the file symbols `libgcc2.c` and
  `sync-cache.c`, and two defined functions: `__clear_cache` (address `0x20000`, 4 bytes) and
  `__aarch64_sync_cache_range` (address `0x20004`, 124 bytes). This is static libgcc code, not an
  import. The `native/Makefile` of JNA commit `3c493c1` uses `aarch64-linux-android-gcc` with
  `-static-libgcc` and `-lgcc`.
- License: the leading comments of `libgcc2.c` (FSF 1989-2014) and `aarch64/sync-cache.c` (FSF
  2012-2014, contributed by ARM Ltd.) state GPL-3.0-or-later with the GCC Runtime Library Exception
  3.1. The app packages both comments, `COPYING3` and `COPYING.RUNTIME`.
- Source of the texts: Android GCC commit `3791dafeb2d58bc6c45753f4cdf0fa5431963cfa` (branch
  `ndk-r12-release`), `gcc-4.9/`. Its `BASE-VER` and `DATESTAMP` match the `.comment` string. The
  bytes come from Gitiles at that commit (URLs and SHA-256 in `RUNTIME`).
- Limit: this commit is a compatible source snapshot, not the proven compiler of the binary. The JNA
  Makefile names NDK r10e, its Android notes show r12b, and JNA publishes no Android build receipt.
  So the exact producer toolchain of the signed JNA binary is unknown. This is not a separate
  authenticity gap: the binary hash is bound to the signed AAR and to the GitHub tag distribution
  (see "JNA 5.18.1").
- Baseline: the packaged texts give the GPL-3.0-or-later terms and the Runtime Library Exception 3.1
  of this libgcc code. They do not prove that the JNA build was eligible for the exception, and they
  are not a legal clearance.

### NDK runtime libraries in `libvosk.so`

- Sysroot: `sysroot/NOTICE` of NDK 28.2.13676358 (archive SHA-256
  `dfb20d396df28ca02a8c708314b814a4d961dc9074f9a161932746f815aa552f`; member
  `android-ndk-r28c/toolchains/llvm/prebuilt/linux-x86_64/sysroot/NOTICE`) has 494,921 bytes and
  SHA-256 `2905ac5c59628352af990c748a8f4c3675a04f36eca7914612e3068661d2c6a6`. Its complete bytes
  occur in both packaged NDK notices: `vosk-native/notices/Android-NDK-r28c-NOTICE.txt` at byte
  offset 20,041 and `Android-NDK-r28c-TOOLCHAIN-NOTICE.txt` at byte offset 230,599. So no separate
  sysroot file is packaged. The link map shows the API 21 `crtbegin_so.o` and `crtend_so.o` of this
  sysroot. This check used the recorded extraction of the archive; it did not open the archive again.
- LLVM: the link map has `libc++_static.a`, `libc++abi.a`, `libunwind.a` and compiler-rt builtins of
  toolchain commit `97a699bf4812a18fb657c2779f5296a4ab2694d2`. `libcxx/LICENSE.TXT` and
  `compiler-rt/LICENSE.TXT` of that commit occur complete in the TOOLCHAIN notice.
  `libunwind/LICENSE.TXT` differs from text in that notice only in the component name, so its
  terms are present, but no section names libunwind. The app therefore packages it explicitly, from
  that commit, as `LLVM-libunwind-LICENSE.txt`.
- `libcxxabi/LICENSE.TXT` of that commit (16,706 bytes, SHA-256
  `e2b35be49f7284a45b7baca8fc7b3ab7440e7902392b2528a457816b5bb2a15c`) occurs as one complete byte
  sequence in `vosk-native/notices/Android-NDK-r28c-TOOLCHAIN-NOTICE.txt` at byte offset 144,473. So
  no separate libc++abi file is packaged.
- Limit: this is not a file-by-file review of the LLVM runtime sources.

### Kaldi `basic-filebuf.h` in `libvosk.so`

- Inclusion: the link map of `libvosk.so` (line 45,945) has `kaldi::basic_filebuf` in
  `kaldi-util.a(kaldi-io.o)`. The class comes from `src/util/basic-filebuf.h`, which adapts libc++
  code.
- Source: Kaldi `alphacep/kaldi` commit `8b7fecf92b329b7253d9d1cd97898c8b13f9aef3`, the source lock
  of the build (archive SHA-256 `7c2049449ccca915080e6516148b7cf68ee095c51274717b3b4de64f1395dfb4`).
  The file `src/util/basic-filebuf.h` has 35,565 bytes and SHA-256
  `5c658e1fdb4daad232b54845698481c3ed4cf80294b80b1fa9d9cbe2fc644774`.
- Notice: lines 791-994, byte offset 28,759, 6,806 bytes, to the end of the file. This trailing
  comment is the libc++ license: dual University of Illinois/NCSA and MIT, with the embedded
  CREDITS.TXT list. The bundle Kaldi notice does not hold it, so the app packages it without change
  as `Kaldi-basic-filebuf-NOTICES.txt` (SHA-256 `863c64db…586c`).

### Targeted source review of `libvosk.so` (YJ-021)

The independent YJ-021 review checked the Kaldi, OpenFst, CLAPACK/libf2c, Vosk and LLVM runtime
inputs of `libvosk.so` for notices that the packaged files do not hold. It found one concrete gap,
Kaldi `basic-filebuf.h`, now closed above. The packaged bundle notices and the supplemental notices
cover the other targeted items. The review was targeted, not exhaustive: it is not a file-by-file
review of every source file in the library.

## Model

The Vosk model is `vosk-model-small-ru-0.22`, pinned in `model/vosk-model-small-ru-0.22.lock`:
archive SHA-256 `961d5ff98a17f4aa6de69864d0aa71fa5bac682301d2b5d17a3f24c5c99a46d4`, 46,236,750 bytes,
and 14 files. The app packages all 14 files unchanged, also the original `README` (SHA-256
`b662517cacda14945e159538d6dd8faff23bd706e024c4fb338b6013c9939b9e`); `verify-apk` checks each one.
The archive and the README hold no license statement.

License: Apache-2.0, according to the official Vosk model catalog. Evidence, retrieved 2026-12-28 over
verified TLS: `models.md` of `alphacep/vosk-space` (front matter `permalink: /models`, the source of
https://alphacephei.com/vosk/models) at commit `f10f63bc6d751cf5c4198a7dc88515f40f2d7020`, git blob
`0168a44f07b2e9cac6cec6553befc2f27a9863e3`, SHA-256
`be3599963ee12a6424f194c50f5358e190a19f125a27611f77b590549d8e4915`. Line 53 lists
`vosk-model-small-ru-0.22` (45M, "Lightweight wideband model for Android/iOS and RPi") with the
license "Apache 2.0". A direct download of the live page did not complete, so its bytes are not
recorded. The app packages the Apache-2.0 text as `vosk-model-Apache-2.0.txt`. The catalog names no
copyright holder for the model, and none is stated here.

## Status and conditions

This inventory is a technical record, not a legal review or a release clearance. The targeted
native attribution gaps are closed by the packaged notices: libffi and the GCC runtime texts for
JNA, the OpenBLAS file headers, the NDK sysroot, LLVM libunwind and libc++abi, and Kaldi
`basic-filebuf.h`. The source inventory is targeted, not exhaustive. These limits stay:

- `libvosk.so` is an own source build that is not proven reproducible (`INTEGRATION.md` 2.4).
- The producer toolchain of the JNA binary is unknown, and the GCC texts are a terms baseline
  only: no proof of eligibility for the Runtime Library Exception, no legal clearance (see "GCC
  runtime in JNA").
- Behavior on a device is not tested. Device acceptance remains pending.

A private upload of the APK for the owner's own device test is permitted only when all of these
conditions are true:

1. The final review of this change set passed.
2. An independent check of the exact final APK passed: `verify-apk` on that APK file, with its
   SHA-256 recorded.
3. The upload meets the rights requirements of the YaOS terms
   (https://yandex.ru/legal/tv_mobile_agreement_smarttv/ru, section 7.3.3).
4. The preceding platform smoke test passed on the owner's device. The new APK's physical-device
   acceptance is a separate gate after private upload and installation; it is not evidence supplied
   by this host-only build.

The APK must not go to other people. A public release is a separate decision; this record does not
clear it.
