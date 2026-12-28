"""Red/green tests of third_party_notices.py. Synthetic fixtures in temporary directories, plus
read-only checks of the committed notices against the pins.

Run: python3 -I app/test_third_party_notices.py   (from android/; :app:testThirdPartyNotices runs it).
"""
import copy
import hashlib
import io
import json
import os
import pathlib
import sys
import tarfile
import tempfile
import unittest
import warnings
import zipfile

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import third_party_notices as tpn  # noqa: E402

ROOT = 'OpenBLAS-fixture/'
FFI_HEAD = b'/* Copyright (c) 2012 Fixture Ltd.\n\nPermission is hereby granted. */\n'
FFI_C = FFI_HEAD + b'int ffi_fixture(void) { return 1; }\n'
LICENSE = b'libffi fixture license\n'
BLAS_HEAD = b'/* Copyright (c) 2015, The Fixture Project */\r\n/* All rights reserved. */\r\n'
KERNEL = BLAS_HEAD + b'\r\n#define ASSEMBLER\r\n'
PLAIN = b'#define PLAIN 1\n'
APACHE = b'fixture Apache text\n'


def sha(data):
    return hashlib.sha256(data).hexdigest()


def make_tar(files):
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode='w:gz') as tar:
        for name, data in files.items():
            info = tarfile.TarInfo(ROOT + name)
            info.size = len(data)
            tar.addfile(info, io.BytesIO(data))
    return buf.getvalue()


def entry(path, data, head, **extra):
    return dict(path=path, sha256=sha(data), bytes=len(data), excerpt_bytes=len(head),
                excerpt_sha256=sha(head) if head else None, **extra)


class Fixture:
    """A complete inventory with its sources, Apache text and pins in a temporary directory."""

    def __init__(self, tmp):
        self.tmp = pathlib.Path(tmp)
        self.ffi = self.tmp / 'jna'
        (self.ffi / 'native/libffi/src').mkdir(parents=True)
        (self.ffi / 'native/libffi/LICENSE').write_bytes(LICENSE)
        (self.ffi / 'native/libffi/src/ffi.c').write_bytes(FFI_C)
        self.tar = self.tmp / 'OpenBLAS.tar.gz'
        self.tar.write_bytes(make_tar({'kernel/axpy.S': KERNEL, 'plain.h': PLAIN}))
        self.apache = self.tmp / 'apache.txt'
        self.apache.write_bytes(APACHE)
        self.inventory = {
            'format': 1,
            'libffi': {
                'component': 'fixture libffi', 'binary_sha256': '0' * 64, 'repository': 'fixture',
                'tag': 't', 'commit': 'c', 'source_version': 'v',
                'license': {'path': 'native/libffi/LICENSE', 'git_blob': tpn.git_blob(LICENSE),
                            'sha256': sha(LICENSE), 'bytes': len(LICENSE)},
                'files': [entry('native/libffi/src/ffi.c', FFI_C, FFI_HEAD, git_blob=tpn.git_blob(FFI_C))],
            },
            'OpenBLAS': {
                'component': 'fixture OpenBLAS', 'repository': 'fixture', 'commit': 'c',
                'archive_sha256': sha(self.tar.read_bytes()), 'archive_root': ROOT, 'linked_members': 2,
                'files': [entry('kernel/axpy.S', KERNEL, BLAS_HEAD, compiled_as=['saxpy_k.o', 'daxpy_k.o']),
                          entry('plain.h', PLAIN, b'', compiled_as=[])],
            },
        }
        self.write_inventory()
        self.out = self.tmp / 'out'

    def write_inventory(self):
        self.inventory_path = self.tmp / 'inventory.json'
        self.inventory_path.write_text(json.dumps(self.inventory))


def rendered(fx):
    """The bytes of the fixture notices from the pure render, as the maintainer learns them. Writes nothing."""
    return tpn.render(fx.inventory_path, fx.ffi, fx.tar, fx.apache)


def tree(path):
    """{relative path: bytes, or 'link -> target', or 'dir'} of every entry under path (no symlink follow)."""
    result = {}

    def visit(directory, prefix):
        for e in sorted(os.scandir(directory), key=lambda e: e.name):
            rel = prefix + e.name
            if e.is_symlink():
                result[rel] = 'link -> ' + os.readlink(e.path)
            elif e.is_dir(follow_symlinks=False):
                result[rel] = 'dir'
                visit(e.path, rel + '/')
            else:
                result[rel] = pathlib.Path(e.path).read_bytes()

    visit(path, '')
    return result


class GenerateTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix='yajarvis-notices-test.')
        self.tmp = pathlib.Path(self._tmp.name)
        self.fx = Fixture(self._tmp.name)
        self.outputs = rendered(self.fx)
        self.pins = {name: sha(data) for name, data in self.outputs.items()}
        self.before = tree(self.tmp)  # the fixture inputs only: render wrote nothing
        self.runs = 0

    def tearDown(self):
        self._tmp.cleanup()

    def fresh(self):
        """A new output path in the fixture directory; it does not exist yet."""
        self.runs += 1
        return self.tmp / f'out-{self.runs}'

    def run_generate(self, out=None):
        out = self.fresh() if out is None else out
        return tpn.generate(self.fx.inventory_path, self.fx.ffi, self.fx.tar, self.fx.apache, out,
                            pinned=self.pins)

    def assert_unchanged(self):
        self.assertEqual(tree(self.tmp), self.before)

    def test_render_writes_nothing(self):
        self.assertEqual(set(self.outputs), set(tpn.PINNED))
        self.assertEqual(tree(self.tmp), self.before)

    def test_green_output_holds_exact_headers_and_no_code(self):
        dest = self.fresh()
        out = self.run_generate(dest)
        self.assertEqual(set(out), set(tpn.PINNED))
        self.assertEqual(tree(dest), out)  # exactly the four files, nothing else
        self.assertEqual(out['libffi-LICENSE.txt'], LICENSE)
        self.assertEqual(out['vosk-model-Apache-2.0.txt'], APACHE)
        self.assertIn(FFI_HEAD, out['libffi-NOTICES.txt'])
        self.assertNotIn(b'ffi_fixture', out['libffi-NOTICES.txt'])
        blas = out['OpenBLAS-file-NOTICES.txt']
        self.assertIn(BLAS_HEAD, blas)  # CRLF preserved
        self.assertNotIn(b'ASSEMBLER', blas)
        self.assertIn(b'saxpy_k.o, daxpy_k.o', blas)
        self.assertIn(b'  plain.h\n', blas)
        # Deterministic: a second run into another fresh directory gives the same bytes.
        again = self.fresh()
        self.assertEqual(out, self.run_generate(again))
        self.assertEqual(tree(again), out)

    def test_green_existing_empty_directory(self):
        dest = self.fresh()
        dest.mkdir()
        self.assertEqual(tree(dest), {})
        self.run_generate(dest)
        self.assertEqual(tree(dest), self.outputs)

    def test_red_pin_mismatch_writes_nothing(self):
        self.pins['OpenBLAS-file-NOTICES.txt'] = '0' * 64
        dest = self.fresh()
        with self.assertRaisesRegex(tpn.NoticeError, 'differ from the pins: OpenBLAS-file-NOTICES.txt'):
            self.run_generate(dest)
        self.assertFalse(os.path.lexists(dest))
        dest.mkdir()  # an existing empty destination stays empty
        with self.assertRaisesRegex(tpn.NoticeError, 'differ from the pins'):
            self.run_generate(dest)
        self.assertEqual(tree(dest), {})

    def test_red_pinned_name_set_differs(self):
        for case in ('missing', 'extra'):
            with self.subTest(case=case):
                pins = dict(self.pins)
                if case == 'missing':
                    del pins['vosk-model-Apache-2.0.txt']
                else:
                    pins['GCC-COPYING3.txt'] = '0' * 64
                dest = self.fresh()
                with self.assertRaisesRegex(tpn.NoticeError, 'differ from the pinned names'):
                    tpn.generate(self.fx.inventory_path, self.fx.ffi, self.fx.tar, self.fx.apache, dest,
                                 pinned=pins)
                self.assertFalse(os.path.lexists(dest))
        self.assert_unchanged()

    def test_red_existing_content_is_not_touched(self):
        cases = {
            'unrelated file': {'keep.txt': b'user data\n'},
            'pinned file, same bytes': {'libffi-LICENSE.txt': self.outputs['libffi-LICENSE.txt']},
            'pinned file, other bytes': {'libffi-NOTICES.txt': b'old\n'},
        }
        for case, files in cases.items():
            with self.subTest(case=case):
                dest = self.fresh()
                dest.mkdir()
                for name, data in files.items():
                    (dest / name).write_bytes(data)
                with self.assertRaisesRegex(tpn.NoticeError, 'is not empty'):
                    self.run_generate(dest)
                self.assertEqual(tree(dest), files)

    def test_red_symlink_output_ancestor_or_entry(self):
        real = self.tmp / 'real'
        real.mkdir()
        (self.tmp / 'link-dir').symlink_to(real, target_is_directory=True)
        cases = {
            'output is a symlink to an empty directory': (self.tmp / 'link-dir', 'output is a symlink'),
            'output under a symlinked ancestor': (self.tmp / 'link-dir' / 'out', 'symlink in output path'),
            'dangling symlink as output': (self.tmp / 'dangling', 'output is a symlink'),
        }
        (self.tmp / 'dangling').symlink_to(self.tmp / 'nowhere')
        for case, (dest, message) in cases.items():
            with self.subTest(case=case):
                before = tree(self.tmp)
                with self.assertRaisesRegex(tpn.NoticeError, message):
                    self.run_generate(dest)
                self.assertEqual(tree(self.tmp), before)
        self.assertEqual(tree(real), {})
        self.assertFalse(os.path.lexists(self.tmp / 'nowhere'))

    def test_red_symlink_at_a_notice_name(self):
        dest = self.fresh()
        dest.mkdir()
        target = self.tmp / 'victim.txt'
        target.write_bytes(b'victim\n')
        (dest / 'libffi-LICENSE.txt').symlink_to(target)
        with self.assertRaisesRegex(tpn.NoticeError, 'is not empty'):
            self.run_generate(dest)
        self.assertEqual(target.read_bytes(), b'victim\n')
        self.assertEqual(tree(dest), {'libffi-LICENSE.txt': 'link -> ' + str(target)})

    def test_red_unsafe_output_path(self):
        cases = {
            'relative': ('out-relative', 'not absolute'),
            'dot-dot': (f'{self.tmp}/jna/../out-dotdot', r'\. or \.\. component'),
            'missing parent': (self.tmp / 'no-parent' / 'out', 'parent directory does not exist'),
            'file as output': (self.fx.apache, 'not a directory'),
            'root': ('/', 'root directory'),
        }
        for case, (dest, message) in cases.items():
            with self.subTest(case=case):
                with self.assertRaisesRegex(tpn.NoticeError, message):
                    self.run_generate(dest)
        self.assertFalse(os.path.lexists('out-relative'))
        self.assert_unchanged()

    def test_red_unsafe_or_unknown_name(self):
        dest = self.fresh()
        for name in ('../escape.txt', 'sub/notice.txt', '.hidden', 'unknown.txt', ''):
            with self.subTest(name=name):
                with self.assertRaisesRegex(tpn.NoticeError, 'unsafe or unknown notice name'):
                    tpn.write_fresh(dest, {name: b'x'})
        self.assertFalse(os.path.lexists(dest))

    def test_red_failed_write_removes_only_own_files(self):
        dest = self.fresh()
        dest.mkdir()
        # The second file fails during write (not bytes); both created files are removed again.
        with warnings.catch_warnings(), self.assertRaises(TypeError):
            warnings.simplefilter('ignore', ResourceWarning)
            tpn.write_fresh(dest, {'GCC-COPYING3.txt': b'first\n', 'LLVM-libunwind-LICENSE.txt': object()})
        self.assertEqual(tree(dest), {})

    def test_red_changed_source_byte(self):
        (self.fx.ffi / 'native/libffi/src/ffi.c').write_bytes(FFI_C.replace(b'2012', b'2013'))
        with self.assertRaisesRegex(tpn.NoticeError, 'ffi.c: size or SHA-256'):
            self.run_generate()

    def test_red_git_blob_mismatch(self):
        self.fx.inventory['libffi']['files'][0]['git_blob'] = '0' * 40
        self.fx.write_inventory()
        with self.assertRaisesRegex(tpn.NoticeError, 'git blob'):
            self.run_generate()

    def test_red_missing_libffi_file(self):
        (self.fx.ffi / 'native/libffi/LICENSE').unlink()
        with self.assertRaisesRegex(tpn.NoticeError, 'missing libffi source'):
            self.run_generate()

    def test_red_excerpt_mismatch(self):
        self.fx.inventory['OpenBLAS']['files'][0]['excerpt_bytes'] -= 2
        self.fx.write_inventory()
        with self.assertRaisesRegex(tpn.NoticeError, 'excerpt SHA-256'):
            self.run_generate()

    def test_red_archive_hash(self):
        self.fx.tar.write_bytes(make_tar({'kernel/axpy.S': KERNEL, 'plain.h': PLAIN + b'\n'}))
        with self.assertRaisesRegex(tpn.NoticeError, 'archive SHA-256'):
            self.run_generate()

    def test_red_missing_archive_member(self):
        self.fx.inventory['OpenBLAS']['files'].append(entry('gone.h', PLAIN, b'', compiled_as=[]))
        self.fx.write_inventory()
        with self.assertRaisesRegex(tpn.NoticeError, 'missing OpenBLAS source'):
            self.run_generate()

    def test_red_output_differs_from_pin(self):
        self.pins['OpenBLAS-file-NOTICES.txt'] = '0' * 64
        with self.assertRaisesRegex(tpn.NoticeError, 'differ from the pins: OpenBLAS-file-NOTICES.txt'):
            self.run_generate()


class RuntimeGenerateTest(unittest.TestCase):
    """generate-runtime: synthetic upstream files with the real RUNTIME names and URLs."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix='yajarvis-notices-test.')
        self.tmp = pathlib.Path(self._tmp.name)
        self.upstream = self.tmp / 'upstream'
        self.upstream.mkdir()
        self.out = self.tmp / 'out'
        self.runtime = {}
        self.expected = {}
        for name, real in tpn.RUNTIME.items():
            head = f'/* {name} notice */\r\n'.encode()
            # A slice entry (nonzero real offset) gets code before and after its notice.
            before = b'int code_before_the_notice;\n' if real['offset'] else b''
            after = b'int code_not_in_the_notice;\n' if real['header_only'] else b''
            data = before + head + after
            (self.upstream / tpn.upstream_name(real)).write_bytes(data)
            self.expected[name] = head
            self.runtime[name] = dict(real, offset=len(before), bytes=len(head), sha256=sha(head),
                                      source_sha256=sha(data))
            if 'source_bytes' in real:
                self.runtime[name]['source_bytes'] = len(data)
        self.slice = 'Kaldi-basic-filebuf-NOTICES.txt'
        self.assertGreater(self.runtime[self.slice]['offset'], 0)

    def tearDown(self):
        self._tmp.cleanup()

    def run_generate(self, out=None):
        return tpn.generate_runtime(self.upstream, self.out if out is None else out, runtime=self.runtime)

    def test_green_exact_header_or_whole_file(self):
        self.assertEqual(tpn.render_runtime(self.upstream, self.runtime), self.expected)
        self.assertFalse(os.path.lexists(self.out))  # render writes nothing
        self.assertEqual(self.run_generate(), self.expected)
        self.assertEqual(tree(self.out), self.expected)

    def test_second_run_needs_a_fresh_directory(self):
        self.run_generate()
        with self.assertRaisesRegex(tpn.NoticeError, 'is not empty'):
            self.run_generate()  # the same, pinned bytes are not overwritten either
        self.assertEqual(tree(self.out), self.expected)
        again = self.tmp / 'out-again'
        self.assertEqual(self.run_generate(again), self.expected)  # deterministic
        self.assertEqual(tree(again), self.expected)

    def test_red_symlink_output_or_ancestor(self):
        real = self.tmp / 'real'
        real.mkdir()
        (self.tmp / 'link').symlink_to(real, target_is_directory=True)
        for dest, message in ((self.tmp / 'link', 'output is a symlink'),
                              (self.tmp / 'link' / 'out', 'symlink in output path')):
            with self.subTest(dest=dest):
                with self.assertRaisesRegex(tpn.NoticeError, message):
                    self.run_generate(dest)
        self.assertEqual(tree(real), {})

    def test_red_existing_unrelated_content(self):
        self.out.mkdir()
        (self.out / 'keep.txt').write_bytes(b'user data\n')
        with self.assertRaisesRegex(tpn.NoticeError, 'is not empty'):
            self.run_generate()
        self.assertEqual(tree(self.out), {'keep.txt': b'user data\n'})

    def test_red_header_longer_than_upstream(self):
        name = 'GCC-libgcc2-NOTICE.txt'
        source = self.upstream / tpn.upstream_name(self.runtime[name])
        self.runtime[name]['bytes'] = len(source.read_bytes()) + 1
        with self.assertRaisesRegex(tpn.NoticeError, 'shorter than the pinned notice'):
            self.run_generate()
        self.assertFalse(os.path.lexists(self.out))

    def test_red_missing_or_changed_upstream_file(self):
        for name, entry in self.runtime.items():
            source = self.upstream / tpn.upstream_name(entry)
            data = source.read_bytes()
            with self.subTest(case='missing', name=name):
                source.unlink()
                with self.assertRaisesRegex(tpn.NoticeError, 'missing upstream file'):
                    self.run_generate()
            with self.subTest(case='changed', name=name):
                source.write_bytes(data.replace(b'\r\n', b'\n'))
                with self.assertRaisesRegex(tpn.NoticeError, 'SHA-256 differs from https://'):
                    self.run_generate()
            source.write_bytes(data)
        self.assertFalse(self.out.exists())  # nothing written on failure

    def test_red_output_differs_from_pin(self):
        self.runtime['GCC-libgcc2-NOTICE.txt']['bytes'] -= 1
        with self.assertRaisesRegex(tpn.NoticeError, 'differ from the pins: GCC-libgcc2-NOTICE.txt'):
            self.run_generate()
        self.assertFalse(self.out.exists())

    def test_red_whole_file_cut(self):
        self.runtime['GCC-COPYING3.txt']['bytes'] -= 1
        with self.assertRaisesRegex(tpn.NoticeError, 'COPYING3: a whole-file notice'):
            self.run_generate()

    def test_green_slice_holds_no_code(self):
        out = tpn.render_runtime(self.upstream, self.runtime)[self.slice]
        self.assertEqual(out, self.expected[self.slice])
        self.assertNotIn(b'code_before', out)
        self.assertNotIn(b'code_not_in', out)

    def test_red_invalid_range(self):
        size = self.runtime[self.slice]['source_bytes']
        cases = {
            'negative offset': ({'offset': -1}, 'invalid notice range'),
            'zero bytes': ({'bytes': 0}, 'invalid notice range'),
            'negative bytes': ({'bytes': -5}, 'invalid notice range'),
            'float offset': ({'offset': 1.0}, 'invalid notice range'),
            'bool offset': ({'offset': True}, 'invalid notice range'),
            'string bytes': ({'bytes': '10'}, 'invalid notice range'),
            'past the end': ({'offset': size - 1, 'bytes': 2}, 'shorter than the pinned notice'),
            'offset at the end': ({'offset': size}, 'shorter than the pinned notice'),
            'whole file as a part': ({'offset': 0, 'bytes': size}, 'a part notice must be a strict part of the file'),
            'source size differs': ({'source_bytes': size + 1}, r'size \d+ differs from the inventory'),
        }
        for case, (change, message) in cases.items():
            with self.subTest(case=case):
                runtime = copy.deepcopy(self.runtime)
                runtime[self.slice].update(change)
                with self.assertRaisesRegex(tpn.NoticeError, 'basic-filebuf.h: ' + message):
                    tpn.generate_runtime(self.upstream, self.out, runtime=runtime)
                self.assertFalse(os.path.lexists(self.out))
        # A whole-file notice must start at offset 0.
        self.runtime['GCC-COPYING3.txt']['offset'] = 1
        with self.assertRaisesRegex(tpn.NoticeError, 'COPYING3: a whole-file notice'):
            self.run_generate()
        self.assertFalse(os.path.lexists(self.out))

    def test_red_altered_offset(self):
        for delta in (-1, 1):
            with self.subTest(delta=delta):
                runtime = copy.deepcopy(self.runtime)
                runtime[self.slice]['offset'] += delta
                with self.assertRaisesRegex(tpn.NoticeError,
                                            'differ from the pins: Kaldi-basic-filebuf-NOTICES.txt'):
                    tpn.generate_runtime(self.upstream, self.out, runtime=runtime)
                self.assertFalse(os.path.lexists(self.out))

    def test_red_source_changed_outside_the_slice(self):
        # The notice bytes stay equal; the whole-source digest still fails.
        source = self.upstream / tpn.upstream_name(self.runtime[self.slice])
        source.write_bytes(source.read_bytes().replace(b'code_before', b'code_BEFORE'))
        with self.assertRaisesRegex(tpn.NoticeError, 'basic-filebuf.h: SHA-256 differs from https://'):
            self.run_generate()
        self.assertFalse(os.path.lexists(self.out))


class CheckTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix='yajarvis-notices-test.')
        self.tmp = pathlib.Path(self._tmp.name)
        self.files = {name: f'notice {name}\r\n'.encode() for name in [*tpn.PINNED, *tpn.RUNTIME]}
        self.pins = {name: sha(self.files[name]) for name in tpn.PINNED}
        self.runtime = {name: dict(tpn.RUNTIME[name], sha256=sha(self.files[name])) for name in tpn.RUNTIME}
        self.assets = self.tmp / 'assets'
        self.assets.mkdir()
        for name, data in self.files.items():
            (self.assets / name).write_bytes(data)
        self.inventory = self.tmp / 'inventory.json'
        self.inventory.write_bytes(b'{"format": 1}\n')
        self.inventory_sha = sha(self.inventory.read_bytes())

    def tearDown(self):
        self._tmp.cleanup()

    def check_assets(self):
        tpn.check_assets(self.assets, self.inventory, pinned=self.pins, inventory_sha256=self.inventory_sha,
                         runtime=self.runtime)

    def check_apk(self, apk):
        tpn.check_apk(apk, pinned=self.pins, runtime=self.runtime)

    def apk(self, files, extra=()):
        path = self.tmp / 'app.apk'
        with zipfile.ZipFile(path, 'w') as z:
            for name, data in [*files.items(), *extra]:
                z.writestr(name, data)
        return path

    def test_green_assets(self):
        self.check_assets()

    def test_red_missing_asset(self):
        for name in self.files:
            with self.subTest(name=name):
                data = (self.assets / name).read_bytes()
                (self.assets / name).unlink()
                with self.assertRaisesRegex(tpn.NoticeError, f'missing notice {name}'):
                    self.check_assets()
                (self.assets / name).write_bytes(data)

    def test_red_changed_asset(self):
        for name in self.files:
            with self.subTest(name=name):
                data = (self.assets / name).read_bytes()
                (self.assets / name).write_bytes(data.replace(b'\r\n', b'\n'))  # line-ending change only
                with self.assertRaisesRegex(tpn.NoticeError, f'changed notice {name}'):
                    self.check_assets()
                (self.assets / name).write_bytes(data)

    def test_red_symlink_asset(self):
        name = 'libffi-LICENSE.txt'
        target = self.tmp / 'elsewhere.txt'
        target.write_bytes(self.files[name])
        (self.assets / name).unlink()
        (self.assets / name).symlink_to(target)
        with self.assertRaisesRegex(tpn.NoticeError, 'missing notice'):
            self.check_assets()

    def test_red_changed_inventory(self):
        self.inventory.write_bytes(b'{"format": 2}\n')
        with self.assertRaisesRegex(tpn.NoticeError, 'third-party-notices.json'):
            self.check_assets()

    def test_green_apk(self):
        apk = self.apk({'assets/' + n: d for n, d in self.files.items()} | {'classes.dex': b'dex'})
        self.check_apk(apk)

    def test_red_apk_missing_and_changed(self):
        for name in self.files:
            with self.subTest(case='missing', name=name):
                files = {'assets/' + n: d for n, d in self.files.items() if n != name}
                with self.assertRaisesRegex(tpn.NoticeError, f'missing notice assets/{name}'):
                    self.check_apk(self.apk(files))
            with self.subTest(case='changed', name=name):
                files = {'assets/' + n: d + (b'x' if n == name else b'') for n, d in self.files.items()}
                with self.assertRaisesRegex(tpn.NoticeError, f'changed notice assets/{name}'):
                    self.check_apk(self.apk(files))

    def test_red_kaldi_notice_missing_or_changed(self):
        name = 'Kaldi-basic-filebuf-NOTICES.txt'
        self.assertEqual(len(self.files), 10)
        data = (self.assets / name).read_bytes()
        (self.assets / name).unlink()
        with self.assertRaisesRegex(tpn.NoticeError, f'missing notice {name}'):
            self.check_assets()
        (self.assets / name).write_bytes(data[:-1])
        with self.assertRaisesRegex(tpn.NoticeError, f'changed notice {name}'):
            self.check_assets()
        (self.assets / name).write_bytes(data)
        self.check_assets()
        files = {'assets/' + n: d for n, d in self.files.items()}
        with self.assertRaisesRegex(tpn.NoticeError, f'missing notice assets/{name}'):
            self.check_apk(self.apk({k: v for k, v in files.items() if k != 'assets/' + name}))
        with self.assertRaisesRegex(tpn.NoticeError, f'changed notice assets/{name}'):
            self.check_apk(self.apk(files | {'assets/' + name: data + b'\n'}))

    def test_red_apk_duplicate_entry(self):
        files = {'assets/' + n: d for n, d in self.files.items()}
        for name in self.files:
            for copy_bytes in (self.files[name], b'other text\n'):
                with self.subTest(name=name, same=copy_bytes == self.files[name]), \
                        warnings.catch_warnings():
                    warnings.simplefilter('ignore', UserWarning)  # zipfile: "Duplicate name"
                    apk = self.apk(files, extra=[('assets/' + name, copy_bytes)])
                    with self.assertRaisesRegex(tpn.NoticeError, f'duplicate notice assets/{name}'):
                        self.check_apk(apk)

    def test_red_name_pinned_twice(self):
        with self.assertRaisesRegex(tpn.NoticeError, 'pinned twice'):
            tpn.all_pins(self.pins, {'libffi-LICENSE.txt': {'sha256': '0' * 64}})

    def test_cli_exit_codes(self):
        self.assertEqual(tpn.main(['check-apk', str(self.tmp / 'absent.apk')]), 1)
        self.assertEqual(tpn.main(['generate-runtime', str(self.tmp / 'absent'), str(self.tmp / 'out')]), 1)
        self.assertFalse((self.tmp / 'out').exists())
        (self.tmp / 'link').symlink_to(self.assets, target_is_directory=True)
        self.assertEqual(tpn.main(['generate', *(str(self.tmp / 'absent'),) * 4, str(self.tmp / 'link')]), 1)
        self.check_assets()  # missing inputs fail before any output step; the assets stay unchanged
        self.assertEqual(tpn.main(['unknown']), 2)


class CommittedNoticesTest(unittest.TestCase):
    """The committed notices and inventory equal the pins (read only)."""

    def test_committed_assets_match_pins(self):
        tpn.check_assets(HERE / 'src/main/assets', HERE / 'third-party-notices.json')

    def test_pins_cover_the_expected_notices(self):
        self.assertEqual(set(tpn.PINNED), {'libffi-LICENSE.txt', 'libffi-NOTICES.txt',
                                           'OpenBLAS-file-NOTICES.txt', 'vosk-model-Apache-2.0.txt'})
        self.assertEqual(set(tpn.RUNTIME), {'GCC-COPYING3.txt', 'GCC-COPYING.RUNTIME.txt', 'GCC-libgcc2-NOTICE.txt',
                                            'GCC-aarch64-sync-cache-NOTICE.txt', 'LLVM-libunwind-LICENSE.txt',
                                            'Kaldi-basic-filebuf-NOTICES.txt'})
        self.assertEqual(len(tpn.all_pins()), 10)
        self.assertTrue(all(len(v) == 64 and int(v, 16) >= 0 for v in tpn.all_pins().values()))

    def test_runtime_inventory_is_consistent_with_the_committed_bytes(self):
        assets = HERE / 'src/main/assets'
        self.assertEqual(len({tpn.upstream_name(e) for e in tpn.RUNTIME.values()}), len(tpn.RUNTIME))
        for name, e in tpn.RUNTIME.items():
            with self.subTest(name=name):
                data = (assets / name).read_bytes()
                self.assertEqual((len(data), sha(data)), (e['bytes'], e['sha256']))
                # A whole file equals its upstream file; a part is a strict part of it.
                self.assertEqual(e['sha256'] == e['source_sha256'], not e['header_only'])
                if name.startswith('Kaldi-'):
                    self.assertEqual(e['url'], f'https://github.com/alphacep/kaldi/blob/{tpn.KALDI_COMMIT}/'
                                               'src/util/basic-filebuf.h')
                    continue
                self.assertEqual(e['offset'], 0)
                commit = tpn.LLVM_COMMIT if name.startswith('LLVM-') else tpn.GCC_SNAPSHOT
                self.assertTrue(e['url'].startswith('https://android.googlesource.com/toolchain/'))
                self.assertIn(f'/+/{commit}/', e['url'])
                if e['header_only']:
                    self.assertTrue(data.rstrip().endswith(b'*/'), name)
                    self.assertIn(b'GCC Runtime Library Exception', data)

    def test_kaldi_slice_is_the_reviewed_trailing_comment(self):
        e = tpn.RUNTIME['Kaldi-basic-filebuf-NOTICES.txt']
        self.assertEqual((tpn.KALDI_COMMIT, tpn.KALDI_ARCHIVE_SHA256, e['archive_sha256']),
                         ('8b7fecf92b329b7253d9d1cd97898c8b13f9aef3',
                          '7c2049449ccca915080e6516148b7cf68ee095c51274717b3b4de64f1395dfb4',
                          '7c2049449ccca915080e6516148b7cf68ee095c51274717b3b4de64f1395dfb4'))
        self.assertEqual((e['offset'], e['bytes'], e['source_bytes'], e['source_sha256']),
                         (28759, 6806, 35565, '5c658e1fdb4daad232b54845698481c3ed4cf80294b80b1fa9d9cbe2fc644774'))
        self.assertTrue(e['header_only'])
        self.assertEqual(e['offset'] + e['bytes'], e['source_bytes'])  # the trailing comment, to the end
        self.assertEqual(tpn.notice_range('basic-filebuf.h', e, e['source_bytes']), (28759, 35565))
        data = (HERE / 'src/main/assets/Kaldi-basic-filebuf-NOTICES.txt').read_bytes()
        self.assertTrue(data.startswith(b'/*') and data.rstrip().endswith(b'*/'))
        for text in (b'libc++ License', b'University of Illinois/NCSA', b'MIT license',
                     b'CREDITS.TXT (included below)', b'N: Howard Hinnant'):
            self.assertIn(text, data)

    def test_packaged_speech_notices_equal_the_source(self):
        self.assertEqual((HERE / 'src/main/assets/speech-NOTICES.txt').read_bytes(),
                         (HERE.parent / 'speech/NOTICES.md').read_bytes())

    def test_inventory_covers_the_reviewed_files(self):
        inv = json.loads((HERE / 'third-party-notices.json').read_bytes())
        self.assertEqual(inv['libffi']['commit'], '3c493c1642b1555d541755e0984c968ba6c0f540')
        ffi = {f['path'].removeprefix('native/libffi/') for f in inv['libffi']['files']}
        for path in ('src/aarch64/ffi.c', 'src/aarch64/sysv.S', 'src/closures.c', 'src/prep_cif.c',
                     'src/types.c', 'src/tramp.c', 'src/dlmalloc.c'):
            self.assertIn(path, ffi)
        blas = {f['path']: f for f in inv['OpenBLAS']['files']}
        self.assertEqual(inv['OpenBLAS']['archive_sha256'],
                         '6e8c2b26954d7ee1b8afc3d58657a2fcad1cf45176690ddfd8c71844dafeeeae')
        for path in ('kernel/arm64/dgemm_kernel_4x8.S', 'kernel/arm64/sgemm_kernel_16x4.S', 'kernel/arm64/axpy.S',
                     'kernel/arm64/dot.S', 'kernel/arm64/sgemm_beta.S', 'kernel/arm64/dgemm_beta.S',
                     'kernel/arm64/sgemm_ncopy_4.S', 'driver/others/openblas_env.c',
                     'kernel/arm64/sgemm_tcopy_16.S'):
            self.assertTrue(blas[path]['excerpt_bytes'] > 0 and blas[path]['compiled_as'], path)
        self.assertEqual(blas['kernel/arm64/dgemm_kernel_4x8.S']['sha256'],
                         '88a5f9bffa8fd372aae5b86ffa94e08acc8363afaf2087a68cdc057f9143f408')
        members = {m for f in blas.values() for m in f['compiled_as']}
        self.assertEqual(len(members), inv['OpenBLAS']['linked_members'])


if __name__ == '__main__':
    unittest.main(verbosity=2)
