#!/usr/bin/env python3
"""Exact packaged local reply-bank output verification. No extraction, network or audio execution."""
import hashlib
import json
import pathlib
import re
import sys
import zipfile
from collections import Counter

MANIFEST_SHA = "8ced5b7bd68b6fe2491f1d1f4a4e9f4887339485a98da8b2b8b17a60eb15ebca"
PREFIX = "assets/reply-bank/"
NOTICE_NAME = "assets/REPLY-BANK-NOTICE.txt"
MAX_CLIP_BYTES = 576000


def sha(data):
    return hashlib.sha256(data).hexdigest()


def checked_bank(root, pin=MANIFEST_SHA):
    manifest = root / "audio/voice-bank/manifest.json"
    source_notice = root / "audio/voice-bank/NOTICE.md"
    packaged_notice = root / "app/src/main/assets/REPLY-BANK-NOTICE.txt"
    b = manifest.read_bytes()
    if sha(b) != pin:
        raise ValueError("reply bank manifest differs from reviewed pin")
    m = json.loads(b)
    if m.get("format") != "PCM16LE mono 24000" or m.get("failed_ids") != []:
        raise ValueError("unexpected reply bank format")
    files = {}
    for x in m["entries"]:
        i, h, f = x["id"], x["pcm_sha256"], x["frames"]
        if not isinstance(i, str) or re.fullmatch(r"[a-z0-9]+(?:-[a-z0-9]+)*", i) is None:
            raise ValueError("invalid reply ID")
        if not isinstance(h, str) or re.fullmatch(r"[a-f0-9]{64}", h) is None:
            raise ValueError("invalid reply digest")
        if type(f) is not int or not 0 < f * 2 <= MAX_CLIP_BYTES:
            raise ValueError("invalid reply size")
        p = PREFIX + i + ".pcm"
        if p in files:
            raise ValueError("duplicate reply ID")
        files[p] = (h, f * 2)
    if len(files) != 164 or sum(s for _, s in files.values()) != 11886186:
        raise ValueError("unexpected reply bank totals")
    n = source_notice.read_bytes()
    if packaged_notice.is_symlink() or packaged_notice.read_bytes() != n:
        raise ValueError("source and app reply notices differ")
    return files, n


def check_zip(apk, files, notice):
    with zipfile.ZipFile(apk) as z:
        counts = Counter(z.namelist())
        actual = {name for name in counts if name.startswith(PREFIX)}
        if actual != set(files):
            raise ValueError("reply bank missing or extra APK entry")
        if any(name.lower().endswith(".pcm") and name not in files for name in counts):
            raise ValueError("unexpected PCM asset outside reviewed reply bank")
        if counts[NOTICE_NAME] != 1 or z.getinfo(NOTICE_NAME).file_size != len(notice) or z.read(NOTICE_NAME) != notice:
            raise ValueError("missing, changed or duplicate reply bank APK notice")
        for path, (digest, size) in files.items():
            if counts[path] != 1 or z.getinfo(path).file_size != size:
                raise ValueError("duplicate or changed reply size: " + path)
            with z.open(path) as f:
                b = f.read(size + 1)
            if len(b) != size or sha(b) != digest:
                raise ValueError("changed reply PCM: " + path)
        # Do not distribute any eSpeak source executable, library or its original voice/phoneme/dictionary data.
        forbidden = ("libespeak", "espeak-ng-data", "espeak-data", "/phondata", "/phonindex", "/phontab", "/ru_dict")
        if any(any(token in n.lower() for token in forbidden) or
               re.search(r"(?:^|/)espeak(?:-ng)?(?:$|[./])", n.lower()) for n in counts):
            raise ValueError("unexpected eSpeak engine or source data in APK")


def main():
    if len(sys.argv) != 3:
        return 2
    try:
        files, notice = checked_bank(pathlib.Path(sys.argv[2]))
        check_zip(sys.argv[1], files, notice)
        print("APK reply bank: 164 exact PCM assets and matching attribution")
    except (OSError, ValueError, KeyError, TypeError, zipfile.BadZipFile) as e:
        print(f"reply bank APK: {e}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
