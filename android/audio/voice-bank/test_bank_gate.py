#!/usr/bin/env python3
"""Red/green tests of bank_gate.py with synthetic fixtures in temporary directories. No real asset is read or changed."""
import hashlib
import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import bank_gate  # noqa: E402

COMMIT = "dd0b123d39750baf8935893ee0b63220ddaa4abb"
IDS = {"hour-00", "minute-acc-01", "timer-status"}


def pcm(seed, frames):
    """Synthetic non-zero PCM16LE bytes. Not speech."""
    return bytes(((seed + i) % 251) + 1 for i in range(frames * 2))


class Fixture:
    def __init__(self, root):
        self.root = root
        self.clips = {clip_id: pcm(n, 10 + n) for n, clip_id in enumerate(sorted(IDS))}
        self.write_manifest(self.manifest_dict())
        bank = os.path.join(root, bank_gate.ASSETS_REL, bank_gate.BANK_DIR)
        os.makedirs(bank)
        for clip_id, data in self.clips.items():
            with open(os.path.join(bank, clip_id + ".pcm"), "wb") as stream:
                stream.write(data)
        os.makedirs(os.path.dirname(os.path.join(root, bank_gate.REGISTRY_REL)))
        with open(os.path.join(root, bank_gate.NOTICE_REL), "w", encoding="utf-8") as stream:
            stream.write(f"Original eSpeak by Jonathan Duddington. Commit {COMMIT}. "
                         "The bank does not synthesize arbitrary text.\n")
        bank_gate.generate(root, pin=self.pin, ids=IDS, totals=None)

    def manifest_dict(self):
        entries = [
            {"id": clip_id, "pcm_sha256": hashlib.sha256(data).hexdigest(), "frames": len(data) // 2}
            for clip_id, data in sorted(self.clips.items())
        ]
        return {"engine_commit": COMMIT, "format": bank_gate.FORMAT, "entries": entries, "failed_ids": []}

    def write_manifest(self, manifest, raw=None):
        path = os.path.join(self.root, bank_gate.MANIFEST_REL)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        data = raw if raw is not None else json.dumps(manifest, ensure_ascii=False, indent=2).encode("utf-8")
        with open(path, "wb") as stream:
            stream.write(data)
        self.pin = hashlib.sha256(data).hexdigest()

    def asset(self, name):
        return os.path.join(self.root, bank_gate.ASSETS_REL, bank_gate.BANK_DIR, name)

    def check(self, pin=None):
        return bank_gate.check(self.root, pin=pin or self.pin, ids=IDS, totals=None)


class BankGateTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="yajarvis-bank-gate-")
        self.fx = Fixture(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def assertRefused(self, fragment):
        errors = self.fx.check()
        self.assertTrue(any(fragment in e for e in errors), f"{fragment!r} not in {errors}")

    def test_green_fixture_passes(self):
        self.assertEqual([], self.fx.check())

    def test_expected_ids_are_the_exact_reviewed_set(self):
        ids = bank_gate.expected_ids()
        self.assertEqual(164, len(ids))
        for clip_id in ("hour-00", "hour-23", "minute-01", "minute-59", "second-59", "second-acc-51",
                        "minute-acc-01", "exactly", "timer-end-stopped", "repeat-command"):
            self.assertIn(clip_id, ids)
        for clip_id in ("minute-00", "second-00", "second-acc-11", "minute-acc-21", "hour-24"):
            self.assertNotIn(clip_id, ids)

    def test_missing_asset_is_refused(self):
        os.remove(self.fx.asset("hour-00.pcm"))
        self.assertRefused("missing file reply-bank/hour-00.pcm")

    def test_tampered_byte_is_refused(self):
        path = self.fx.asset("timer-status.pcm")
        with open(path, "r+b") as stream:
            first = stream.read(1)
            stream.seek(0)
            stream.write(bytes([first[0] ^ 1]))
        self.assertRefused("SHA-256 differs")

    def test_truncated_and_extended_assets_are_refused(self):
        with open(self.fx.asset("hour-00.pcm"), "ab") as stream:
            stream.write(b"\x00\x00")
        path = self.fx.asset("timer-status.pcm")
        with open(path, "rb") as stream:
            data = stream.read()
        with open(path, "wb") as stream:
            stream.write(data[:-2])
        errors = self.fx.check()
        self.assertTrue(any("hour-00.pcm has" in e for e in errors), errors)
        self.assertTrue(any("timer-status.pcm has" in e for e in errors), errors)

    def test_extra_asset_file_is_refused(self):
        with open(self.fx.asset("minute-00.pcm"), "wb") as stream:
            stream.write(b"\x01\x00")
        self.assertRefused("extra file reply-bank/minute-00.pcm")

    def test_hidden_extra_file_is_refused(self):
        with open(self.fx.asset(".DS_Store"), "wb") as stream:
            stream.write(b"x")
        self.assertRefused("extra file reply-bank/.DS_Store")

    def test_other_asset_directory_is_refused(self):
        os.makedirs(os.path.join(self.fx.root, bank_gate.ASSETS_REL, "model"))
        self.assertRefused("must hold only reply-bank/")

    def test_symlink_asset_is_refused(self):
        path = self.fx.asset("hour-00.pcm")
        target = os.path.join(self.fx.root, "outside.pcm")
        os.replace(path, target)
        os.symlink(target, path)
        self.assertRefused("is not a regular file")

    def test_manifest_pin_mismatch_is_refused(self):
        errors = self.fx.check(pin="0" * 64)
        self.assertEqual(1, len(errors))
        self.assertIn("is not the pinned", errors[0])

    def test_manifest_id_set_mismatch_is_refused(self):
        manifest = self.fx.manifest_dict()
        manifest["entries"] = manifest["entries"][:-1]
        self.fx.write_manifest(manifest)
        self.assertRefused("id set differs")

    def test_manifest_duplicate_id_is_refused(self):
        manifest = self.fx.manifest_dict()
        manifest["entries"].append(dict(manifest["entries"][0]))
        self.fx.write_manifest(manifest)
        self.assertRefused("duplicate id")

    def test_manifest_duplicate_key_is_refused(self):
        raw = ('{"format": "%s", "format": "%s", "entries": [], "failed_ids": []}'
               % (bank_gate.FORMAT, bank_gate.FORMAT)).encode("utf-8")
        self.fx.write_manifest(None, raw=raw)
        self.assertRefused("duplicate key")

    def test_manifest_path_like_id_is_refused(self):
        manifest = self.fx.manifest_dict()
        manifest["entries"][0]["id"] = "../hour-00"
        self.fx.write_manifest(manifest)
        self.assertRefused("invalid id")

    def test_manifest_failed_ids_or_format_is_refused(self):
        manifest = self.fx.manifest_dict()
        manifest["failed_ids"] = ["hour-00"]
        self.fx.write_manifest(manifest)
        self.assertRefused("failed_ids")
        manifest = self.fx.manifest_dict()
        manifest["format"] = "PCM16LE mono 22050"
        self.fx.write_manifest(manifest)
        self.assertRefused("format")

    def test_manifest_oversized_clip_is_refused(self):
        manifest = self.fx.manifest_dict()
        manifest["entries"][0]["frames"] = bank_gate.MAX_FRAMES + 1
        self.fx.write_manifest(manifest)
        self.assertRefused("invalid frames")

    def test_totals_are_pinned(self):
        errors = bank_gate.check(self.fx.root, pin=self.fx.pin, ids=IDS, totals=(1, 2))
        self.assertTrue(any("totals" in e for e in errors), errors)

    def test_registry_drift_is_refused(self):
        path = os.path.join(self.fx.root, bank_gate.REGISTRY_REL)
        with open(path, encoding="utf-8") as stream:
            text = stream.read()
        clip_id = "timer-status"
        frames = len(self.fx.clips[clip_id]) // 2
        with open(path, "w", encoding="utf-8") as stream:
            stream.write(text.replace(f"{frames}),", f"{frames + 1}),"))
        self.assertRefused("registry: ReplyBankRegistry.kt differs")
        os.remove(path)
        self.assertRefused("registry: ReplyBankRegistry.kt is missing")

    def test_registry_text_holds_every_entry_once(self):
        with open(os.path.join(self.fx.root, bank_gate.REGISTRY_REL), encoding="utf-8") as stream:
            text = stream.read()
        self.assertTrue(text.startswith("// GENERATED by android/audio/voice-bank/bank_gate.py"))
        self.assertIn(f'const val MANIFEST_SHA256 = "{self.fx.pin}"', text)
        for clip_id, data in self.fx.clips.items():
            line = f'ReplyClip("{clip_id}", "{hashlib.sha256(data).hexdigest()}", {len(data) // 2}),'
            self.assertEqual(1, text.count(line))

    def test_notice_attribution_is_required(self):
        path = os.path.join(self.fx.root, bank_gate.NOTICE_REL)
        with open(path, "w", encoding="utf-8") as stream:
            stream.write("Generated speech.\n")
        errors = self.fx.check()
        self.assertTrue(any("Jonathan Duddington" in e for e in errors), errors)
        self.assertTrue(any(COMMIT in e for e in errors), errors)
        self.assertTrue(any("arbitrary text" in e for e in errors), errors)

    def test_cli_usage_is_strict(self):
        self.assertEqual(2, bank_gate.main(["bank_gate.py"]))
        self.assertEqual(2, bank_gate.main(["bank_gate.py", "fetch", self.fx.root]))


if __name__ == "__main__":
    unittest.main()
