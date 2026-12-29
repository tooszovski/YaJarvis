"""Synthetic fixtures for the final reply bank APK structural gate."""
import hashlib
import importlib.util
import json
import pathlib
import tempfile
import unittest
import warnings
import zipfile

spec = importlib.util.spec_from_file_location("reply_bank_apk", pathlib.Path(__file__).with_name("reply_bank_apk.py"))
gate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gate)


class ReplyBankApkTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.apk = pathlib.Path(self.tmp.name) / "fixture.apk"
        self.clips = {"assets/reply-bank/clock.pcm": b"\x01\0\x02\0",
                      "assets/reply-bank/timer.pcm": b"\x03\0"}
        self.files = {name: (hashlib.sha256(data).hexdigest(), len(data)) for name, data in self.clips.items()}
        self.notice = b"source attribution"
        self.entries = [*self.clips.items(), (gate.NOTICE_NAME, self.notice), ("classes.dex", b"fixture")]

    def tearDown(self):
        self.tmp.cleanup()

    def write(self, entries):
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            with zipfile.ZipFile(self.apk, "w") as z:
                for name, data in entries:
                    z.writestr(name, data)

    def reject(self, entries):
        self.write(entries)
        with self.assertRaises(ValueError):
            gate.check_zip(self.apk, self.files, self.notice)

    def test_valid(self):
        self.write(self.entries)
        gate.check_zip(self.apk, self.files, self.notice)

    def test_missing(self):
        self.reject(self.entries[1:])

    def test_extra(self):
        self.reject(self.entries + [("assets/reply-bank/extra.pcm", b"x")])

    def test_duplicate(self):
        self.reject(self.entries + [self.entries[0]])

    def test_wrong_size(self):
        self.reject([(self.entries[0][0], b"x"), *self.entries[1:]])

    def test_wrong_hash(self):
        self.reject([(self.entries[0][0], b"xxxx"), *self.entries[1:]])

    def test_no_notice(self):
        self.reject([x for x in self.entries if x[0] != gate.NOTICE_NAME])

    def test_duplicate_notice(self):
        self.reject(self.entries + [(gate.NOTICE_NAME, self.notice)])

    def test_changed_notice(self):
        self.reject([(n, b"changed" if n == gate.NOTICE_NAME else b) for n, b in self.entries])

    def test_engine_and_data_rejected(self):
        for path in ("lib/arm64-v8a/libespeak-ng.so", "assets/espeak-ng-data/voice",
                     "assets/phondata", "assets/other/ru_dict", "assets/espeak-ng",
                     "assets/espeak-data/voices/ru", "assets/espeak-ng-data/voices/ru",
                     "assets/ESPEAK", "assets/espeak-ng-data"):
            with self.subTest(path=path):
                self.reject(self.entries + [(path, b"x")])

    def test_checked_bank_pin_totals_and_notices(self):
        root = pathlib.Path(self.tmp.name)
        manifest = root / "audio/voice-bank/manifest.json"
        source = manifest.parent / "NOTICE.md"
        packaged = root / "app/src/main/assets/REPLY-BANK-NOTICE.txt"
        manifest.parent.mkdir(parents=True)
        packaged.parent.mkdir(parents=True)
        source.write_bytes(self.notice)
        packaged.write_bytes(self.notice)
        entries = [{"id": f"clip-{i}", "pcm_sha256": "a" * 64, "frames": 36238} for i in range(164)]
        entries[-1]["frames"] += 61
        data = {"format": "PCM16LE mono 24000", "failed_ids": [], "entries": entries}
        def save():
            manifest.write_text(json.dumps(data))
            return gate.sha(manifest.read_bytes())
        pin = save()
        files, notice = gate.checked_bank(root, pin)
        self.assertEqual(164, len(files))
        self.assertEqual(11886186, sum(size for _, size in files.values()))
        self.assertEqual(self.notice, notice)
        with self.assertRaises(ValueError):
            gate.checked_bank(root, "0" * 64)
        entries[-1]["frames"] += 1
        with self.assertRaises(ValueError):
            gate.checked_bank(root, save())
        entries[-1]["frames"] -= 1
        pin = save()
        packaged.write_bytes(b"different")
        with self.assertRaises(ValueError):
            gate.checked_bank(root, pin)
        packaged.unlink()
        packaged.symlink_to(source)
        with self.assertRaises(ValueError):
            gate.checked_bank(root, pin)

    def test_unreviewed_pcm_rejected(self):
        self.reject(self.entries + [("assets/recording.pcm", b"x")])


if __name__ == "__main__":
    unittest.main()
