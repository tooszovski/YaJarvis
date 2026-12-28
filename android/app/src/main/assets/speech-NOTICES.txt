# :speech third-party inventory

Inventory date: 2026-12-28. Sources: the cached Maven artifacts pinned in `INTEGRATION.md`, the model
archive pinned in `model/vosk-model-small-ru-0.22.lock`, and symbol strings in the native libraries.
This file records evidence only. It is not a license text. Copy the needed texts into the app
notice assets (`THIRD_PARTY.md` and the assets that `verify-apk` checks) in the integration change.

"Declared" means the artifact or its POM states the license. "Expected" means the component is
identified from symbols only; confirm the license and the exact revision from the upstream source.

| Component | Version | Shipped as | License | Evidence | License text in artifact | NOTICE file in artifact |
| --- | --- | --- | --- | --- | --- | --- |
| Vosk Android binding | 0.3.75 | `org.vosk.*` classes, `libvosk.so` (4 ABIs) | Apache-2.0, declared in POM | `vosk-android-0.3.75.pom` `<licenses>`; SCM `github.com/alphacep/vosk-api` | No | No |
| JNA | 5.18.1 | `com.sun.jna.*` classes, `libjnidispatch.so` (7 ABIs) | LGPL-2.1-or-later OR Apache-2.0, declared | `jna-5.18.1.pom`; `classes.jar!/META-INF/LICENSE` (SPDX line) | Yes: `META-INF/LICENSE`, `META-INF/AL2.0`, `META-INF/LGPL2.1` | No |
| libffi | Unknown | Embedded in `libjnidispatch.so` | Expected MIT | `ffi_prep_cif_var`, `ffi_type_*`, `LIBFFI_TMPDIR` strings | No | No |
| Kaldi | Unknown revision | Embedded in `libvosk.so` | Expected Apache-2.0 | `kaldi::` symbols, `compute-kaldi-pitch-feats` text | No | No |
| OpenFst | Unknown | Embedded in `libvosk.so` | Expected Apache-2.0 | 47 `fst::` symbol strings, "FST version" text | No | No |
| OpenBLAS | Unknown | Embedded in `libvosk.so` | Expected BSD-3-Clause | `OPENBLAS_NUM_THREADS` and "OpenBLAS : ..." messages | No | No |
| CLAPACK | Unknown | Embedded in `libvosk.so` | Expected BSD-style (netlib) | `CLAPACK`/`clapack` strings | No | No |
| LLVM libc++ / libunwind (NDK) | clang 19.0.1, NDK build `13624864` | Embedded in `libvosk.so` | Expected Apache-2.0 WITH LLVM-exception | `itanium_demangle` symbols, "libunwind:" messages, clang version string | No | No |
| vosk-model-small-ru-0.22 | 0.22, archive SHA-256 `961d5ff9…46d4` | App assets, copied to `noBackupFilesDir` | Apache-2.0 per the official model catalog (cited in the plan) | Catalog page; the archive `README` has WER lines only | No | No |

## Gaps (not invented here)

1. The Vosk AAR has no license file and no NOTICE file. The POM declares Apache-2.0 only.
2. The versions and revisions of Kaldi, OpenFst, OpenBLAS, CLAPACK and libffi inside the binaries are
   unknown. Their upstream NOTICE status was not checked: the supplied inputs do not contain it.
3. The model archive has no license file. The license comes from the catalog only, and a re-check of
   the catalog page timed out on 2026-12-28.
4. Vosk signature: BLOCKED. The SHA-256 pins match Maven Central, but the retrieved signer key is
   expired and the signature does not verify (see `INTEGRATION.md`).
