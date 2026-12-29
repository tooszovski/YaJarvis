# Reproducing the fixed reply bank offline

This is a maintainer-only source build. It never runs during Gradle builds or on Android, does not require or use an external speech service, and installs nothing. The pinned source/legacy archive digests and toolchain versions are in RECEIPT.md and build-inputs.txt. Use an isolated directory; verify archive contents and hash before extraction.

1. Place the exact source archive at a temporary path and verify the published pinned SHA256. Extract it safely (the source includes one relative link from `src/include/espeak/speak_lib.h` to the existing header in `../espeak-ng`).
2. Use a verified CMake 3.31.12 host toolchain, clang, and the build flags from build-inputs.txt. Build only `espeak-ng-bin` and do not run the general dictionary target. An isolated working directory with no network fetch is sufficient.

```sh
cmake -S "$SOURCE" -B "$WORK/host-build" -G 'Unix Makefiles' \
  -DCMAKE_BUILD_TYPE=Release -DCMAKE_OSX_ARCHITECTURES=arm64 \
  -DBUILD_SHARED_LIBS=OFF -DBUILD_NVDA_ADDON=OFF -DENABLE_TESTS=OFF \
  -DWITH_COVERAGE=OFF -DWITH_FUZZER=OFF -DUSE_MBROLA=OFF \
  -DUSE_LIBSONIC=OFF -DUSE_LIBPCAUDIO=OFF -DUSE_KLATT=OFF \
  -DUSE_SPEECHPLAYER=OFF -DUSE_ASYNC=OFF -DUSE_EMOJI=OFF \
  -DEXTRA_ru=OFF -DESPEAK_BUILD_MANPAGES=OFF -DESPEAK_COMPAT=OFF \
  -DCOMPILE_INTONATIONS=ON -DFETCHCONTENT_FULLY_DISCONNECTED=ON
cmake --build "$WORK/host-build" --target espeak-ng-bin --parallel 2
B="$WORK/host-build"; E="$B/src/espeak-ng"
export ESPEAK_DATA_PATH="$B"
"$E" --compile-intonations
"$E" --compile-phonemes
mkdir -p "$B/dictsource"
cp "$SOURCE/dictsource/ru_rules" "$SOURCE/dictsource/ru_list" "$B/dictsource/"
(cd "$B/dictsource" && "$E" --compile=ru)
```

3. For the separate waveform audit only, copy the generated `espeak-ng-data` and `phsource` into `$WORK/legacy-wave-audit`. Use exact `legacy-wave-mutation.json` to check each original WAV SHA256, zero its PCM `data` chunk while retaining all RIFF headers, verify the resulting SHA256 and recompile phoneme data with `"$E" --path="$WORK/legacy-wave-audit" --compile-phonemes`. The original host data is not changed. The same check was repeated against the earlier archive and recorded in legacy-early-audit.json.
4. Copy the committed generate-bank.py into `$WORK`; place the pinned legacy archive at `$WORK/legacy-1.47.11.tar.gz`. It renders all 164 fixed phrases twice and converts them deterministically to 24 kHz PCM. It refuses the bank if any original and audit WAV pair differ. No self-updater, provider call or automatic downloads are involved. The original generated bank is reviewed by digest; reproducing with another host toolchain need not be bit-identical and must not silently update those pins.
5. Verify the exact manifest and assets using bank_gate.py. Changes to the fixed bank require separate review and explicit pin update. Generated output is the only binary speech content distributed with the app; no host executables, source code, third-party phoneme samples or voice packs are copied into the APK.

For physical acceptance the device owner should enable local replies on the foreground screen and check output on the Duo Max; desktop synthesis and host tests do not establish actual Android audio playback or naturalness.
