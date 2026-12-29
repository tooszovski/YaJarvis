#!/usr/bin/env python3
"""Build gate of the fixed reply bank (YJ-162). Offline, standard library only.

check <android-root>
    Refuses the build unless all of these hold:
    - audio/voice-bank/manifest.json has the pinned SHA-256 and the exact reviewed id set, format and totals;
    - audio/src/main/assets holds only reply-bank/, and reply-bank/ holds exactly one regular file <id>.pcm per
      manifest id, with the exact byte count (frames * 2) and the exact SHA-256 (no missing, changed or extra file);
    - domain/src/main/kotlin/ReplyBankRegistry.kt equals the text that generate-registry gives for the manifest;
    - NOTICE.md still names the original eSpeak creator, the generator commit and the finite-bank statement.

generate-registry <android-root>
    Writes ReplyBankRegistry.kt from the pinned manifest. It never reads or changes an asset.

The gate never downloads, never runs the generator and never changes an asset, the manifest or the receipt.
"""
import hashlib
import json
import os
import re
import stat
import sys

MANIFEST_SHA256 = "8ced5b7bd68b6fe2491f1d1f4a4e9f4887339485a98da8b2b8b17a60eb15ebca"
FORMAT = "PCM16LE mono 24000"
MAX_FRAMES = 288000  # ReplyAudio.MAX_SAMPLES: 12 s at 24 kHz.
TOTAL_FRAMES = 5943093
TOTAL_BYTES = 11886186

MANIFEST_REL = "audio/voice-bank/manifest.json"
NOTICE_REL = "audio/voice-bank/NOTICE.md"
ASSETS_REL = "audio/src/main/assets"
BANK_DIR = "reply-bank"
REGISTRY_REL = "domain/src/main/kotlin/ReplyBankRegistry.kt"

ID_RE = re.compile(r"^[a-z0-9]+(-[a-z0-9]+)*$")
HEX_RE = re.compile(r"^[0-9a-f]{64}$")
NOTICE_TERMS = ("Jonathan Duddington", "does not synthesize arbitrary text")


class GateError(Exception):
    pass


def expected_ids():
    """The exact 164 ids of the reviewed bank. ReplyBank.EXPECTED_IDS in Kotlin pins the same set."""
    ids = {f"hour-{h:02d}" for h in range(24)}
    ids |= {f"minute-{n:02d}" for n in range(1, 60)}
    ids |= {f"second-{n:02d}" for n in range(1, 60)}
    ids |= {f"second-acc-{n:02d}" for n in (1, 21, 31, 41, 51)}
    ids |= {"minute-acc-01"}
    ids |= {
        "exactly", "timer-status", "timer-propose", "confirm-screen", "timer-started",
        "timer-end-expired", "timer-end-cancelled", "timer-end-stopped", "cancel-proposal",
        "timer-already-expired", "no-timer", "timer-busy", "proposal-expired", "not-supported",
        "not-executed", "repeat-command",
    }
    return ids


def _no_duplicates(pairs):
    seen = {}
    for key, value in pairs:
        if key in seen:
            raise GateError(f"manifest: duplicate key {key!r}")
        seen[key] = value
    return seen


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as stream:
        while True:
            block = stream.read(65536)
            if not block:
                break
            digest.update(block)
    return digest.hexdigest()


def load_manifest(path, pin, ids, totals):
    """Reads the manifest once, checks the pin on those bytes and returns (entries, engine_commit)."""
    with open(path, "rb") as stream:
        data = stream.read()
    digest = hashlib.sha256(data).hexdigest()
    if digest != pin:
        raise GateError(f"manifest: SHA-256 {digest} is not the pinned {pin}")
    try:
        manifest = json.loads(data.decode("utf-8"), object_pairs_hook=_no_duplicates)
    except (UnicodeDecodeError, ValueError) as error:
        raise GateError(f"manifest: not valid JSON ({error})")
    if manifest.get("format") != FORMAT:
        raise GateError("manifest: format is not " + FORMAT)
    if manifest.get("failed_ids") != []:
        raise GateError("manifest: failed_ids is not empty")
    commit = manifest.get("engine_commit")
    if not isinstance(commit, str) or not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise GateError("manifest: engine_commit is not a full commit id")
    entries = manifest.get("entries")
    if not isinstance(entries, list) or not entries:
        raise GateError("manifest: no entries")
    out = []
    seen = set()
    for entry in entries:
        if not isinstance(entry, dict):
            raise GateError("manifest: entry is not an object")
        clip_id = entry.get("id")
        sha = entry.get("pcm_sha256")
        frames = entry.get("frames")
        if not isinstance(clip_id, str) or not ID_RE.match(clip_id):
            raise GateError(f"manifest: invalid id {clip_id!r}")
        if clip_id in seen:
            raise GateError(f"manifest: duplicate id {clip_id}")
        seen.add(clip_id)
        if not isinstance(sha, str) or not HEX_RE.match(sha):
            raise GateError(f"manifest: invalid pcm_sha256 for {clip_id}")
        if type(frames) is not int or not 1 <= frames <= MAX_FRAMES:
            raise GateError(f"manifest: invalid frames for {clip_id}")
        out.append((clip_id, sha, frames))
    if seen != ids:
        missing = sorted(ids - seen)
        extra = sorted(seen - ids)
        raise GateError(f"manifest: id set differs (missing {missing}, extra {extra})")
    if totals is not None:
        frames_total = sum(frames for _, _, frames in out)
        if (frames_total, frames_total * 2) != totals:
            raise GateError(f"manifest: totals {frames_total} frames are not the reviewed {totals[0]}")
    return out, commit


def render_registry(entries, manifest_sha):
    lines = [
        "// GENERATED by android/audio/voice-bank/bank_gate.py generate-registry from manifest.json. Do not edit.",
        f"// Manifest SHA-256: {manifest_sha}",
        "package local.yajarvis.voice",
        "",
        "/** The reviewed reply bank clips (YJ-162). bank_gate.py check refuses a registry that differs from the "
        "manifest. */",
        "internal object ReplyBankRegistry {",
        f'    const val MANIFEST_SHA256 = "{manifest_sha}"',
        "",
        "    val CLIPS: List<ReplyClip> = listOf(",
    ]
    for clip_id, sha, frames in entries:
        lines.append(f'        ReplyClip("{clip_id}", "{sha}", {frames}),')
    lines += ["    )", "}"]
    return "\n".join(lines) + "\n"


def _regular(path):
    """True for a regular file that is not a symbolic link."""
    try:
        mode = os.lstat(path).st_mode
    except FileNotFoundError:
        return False
    return stat.S_ISREG(mode)


def check_assets(assets, entries):
    errors = []
    if not os.path.isdir(assets) or os.path.islink(assets):
        return [f"assets: {assets} is not a directory"]
    top = sorted(os.listdir(assets))
    if top != [BANK_DIR]:
        errors.append(f"assets: the audio assets must hold only {BANK_DIR}/, found {top}")
    bank = os.path.join(assets, BANK_DIR)
    if not os.path.isdir(bank) or os.path.islink(bank):
        return errors + [f"assets: {BANK_DIR}/ is not a directory"]
    expected = {f"{clip_id}.pcm": (sha, frames) for clip_id, sha, frames in entries}
    present = set(os.listdir(bank))
    for name in sorted(present - set(expected)):
        errors.append(f"assets: extra file {BANK_DIR}/{name}")
    for name in sorted(set(expected) - present):
        errors.append(f"assets: missing file {BANK_DIR}/{name}")
    for name in sorted(present & set(expected)):
        path = os.path.join(bank, name)
        sha, frames = expected[name]
        if not _regular(path):
            errors.append(f"assets: {BANK_DIR}/{name} is not a regular file")
            continue
        size = os.lstat(path).st_size
        if size != frames * 2:
            errors.append(f"assets: {BANK_DIR}/{name} has {size} bytes, expected {frames * 2}")
            continue
        if sha256_file(path) != sha:
            errors.append(f"assets: {BANK_DIR}/{name} SHA-256 differs from the manifest")
    return errors


def check_notice(path, commit):
    if not _regular(path):
        return ["notice: NOTICE.md is missing"]
    with open(path, encoding="utf-8") as stream:
        text = stream.read()
    return [f"notice: NOTICE.md does not contain {term!r}" for term in (commit,) + NOTICE_TERMS if term not in text]


def check(root, pin=MANIFEST_SHA256, ids=None, totals=(TOTAL_FRAMES, TOTAL_BYTES)):
    """Returns the list of errors; empty means the gate passes."""
    ids = expected_ids() if ids is None else ids
    try:
        entries, commit = load_manifest(os.path.join(root, MANIFEST_REL), pin, ids, totals)
    except (GateError, OSError) as error:
        return [str(error)]
    errors = check_assets(os.path.join(root, ASSETS_REL), entries)
    registry = os.path.join(root, REGISTRY_REL)
    if not _regular(registry):
        errors.append("registry: ReplyBankRegistry.kt is missing; run generate-registry")
    else:
        with open(registry, encoding="utf-8", newline="") as stream:
            if stream.read() != render_registry(entries, pin):
                errors.append("registry: ReplyBankRegistry.kt differs from the manifest; run generate-registry")
    errors += check_notice(os.path.join(root, NOTICE_REL), commit)
    return errors


def generate(root, pin=MANIFEST_SHA256, ids=None, totals=(TOTAL_FRAMES, TOTAL_BYTES)):
    ids = expected_ids() if ids is None else ids
    entries, _ = load_manifest(os.path.join(root, MANIFEST_REL), pin, ids, totals)
    with open(os.path.join(root, REGISTRY_REL), "w", encoding="utf-8", newline="") as stream:
        stream.write(render_registry(entries, pin))


def main(argv):
    if len(argv) != 3 or argv[1] not in ("check", "generate-registry"):
        print("usage: bank_gate.py check|generate-registry <android-root>", file=sys.stderr)
        return 2
    root = argv[2]
    if argv[1] == "generate-registry":
        try:
            generate(root)
        except (GateError, OSError) as error:
            print(f"bank_gate: {error}", file=sys.stderr)
            return 1
        print("bank_gate: wrote " + REGISTRY_REL)
        return 0
    errors = check(root)
    for error in errors:
        print(f"bank_gate: {error}", file=sys.stderr)
    if errors:
        return 1
    print(f"bank_gate: {len(expected_ids())} reply clips verified against manifest {MANIFEST_SHA256[:12]}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
