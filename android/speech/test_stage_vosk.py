"""Red/green tests of stage_vosk.py. Synthetic fixtures only, all in temporary directories.

Run: python3 -I speech/test_stage_vosk.py   (from android/; :speech:testVoskStaging runs it).
Every output goes to a TemporaryDirectory. The fixture ELF is a hand-built header set. Only the
opt-in RealInputTests read the real reviewed inputs (YAJARVIS_VOSK_SOURCE, YAJARVIS_VOSK_RECEIPT),
read-only; no real file is created or changed.
"""
import copy
import errno
import hashlib
import io
import json
import os
import pathlib
import struct
import subprocess
import sys
import tarfile
import tempfile
import unittest

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import stage_vosk as stage  # noqa: E402

ROOT = f'vosk-api-{stage.COMMIT}/'
JAVA = ROOT + 'android/lib/src/main/java/org/vosk/'
NATIVES = ('vosk_model_new', 'vosk_recognizer_accept_waveform_s')
WAKE_EXPORTS = ('vosk_model_find_word', 'vosk_recognizer_result')
EXPORTS = NATIVES + WAKE_EXPORTS
COPYING = b'fixture Apache license text\n'
LIBVOSK = ('package org.vosk;\npublic class LibVosk {\n'
           '    public static native Pointer vosk_model_new(String path);\n'
           '    public static native boolean vosk_recognizer_accept_waveform_s(Pointer r, short[] d, int n);\n'
           '}\n').encode()
HEADER = ('/** Check if a word can be recognized by the model\n'
          ' * int vosk_model_find_word(VoskModel *model, const char *word); (a comment does not count)\n'
          ' */\n'
          'int vosk_model_find_word(VoskModel *model, const char *word);\n'
          '\n'
          'const char *vosk_recognizer_result(VoskRecognizer *recognizer);\n').encode()


def sha(data):
    return hashlib.sha256(data).hexdigest()


def make_tar(members):
    """members: list of (name, bytes or None for a symlink)."""
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode='w:gz', format=tarfile.PAX_FORMAT) as tar:
        for name, data in members:
            info = tarfile.TarInfo(name)
            info.mtime = 0
            if data is None:
                info.type = tarfile.SYMTYPE
                info.linkname = '../../etc/passwd'
                tar.addfile(info)
            else:
                info.size = len(data)
                tar.addfile(info, io.BytesIO(data))
    return buf.getvalue()


def source_members(libvosk=LIBVOSK, header=HEADER):
    members = [(ROOT + 'COPYING', COPYING), (ROOT + 'src/vosk_api.h', header)]
    for name in stage.JAVA_NAMES:
        members.append((JAVA + name + '.java', libvosk if name == 'LibVosk' else f'// {name}\n'.encode()))
    return members


def make_elf(exports=EXPORTS, needed=('libc.so', 'liblog.so'), soname='libvosk.so', align=0x4000,
             machine=183, etype=3, api=21, ndk='r28c', build='13676358', stack_flags=6, relro=True,
             textrel=False, rpath=None, payload=b''):
    """Minimal ELF64 AArch64 shared object: PT_LOAD/NOTE/GNU_STACK/GNU_RELRO, .dynsym, .dynamic."""
    desc = struct.pack('<i', api) + ndk.encode().ljust(64, b'\0') + build.encode().ljust(64, b'\0')
    note = struct.pack('<III', 8, len(desc), 1) + b'Android\0' + desc
    dynstr = bytearray(b'\0')

    def add(s):
        off = len(dynstr)
        dynstr.extend(s.encode() + b'\0')
        return off
    dynsym = bytes(24) + b''.join(struct.pack('<IBBHQQ', add(n), 0x12, 0, 7, 0x1000, 4) for n in exports)
    dyn = [(1, add(n)) for n in needed]
    if soname is not None:
        dyn.append((14, add(soname)))
    if textrel:
        dyn.append((22, 0))
    if rpath is not None:  # (DT_RPATH 15 or DT_RUNPATH 29, path)
        dyn.append((rpath[0], add(rpath[1])))
    dynamic = b''.join(struct.pack('<qQ', t, v) for t, v in dyn + [(0, 0)])
    shstr = b'\0.note\0.dynstr\0.dynsym\0.dynamic\0.shstrtab\0'
    phdrs = [(1, 5, align), (4, 4, 4), (0x6474e551, stack_flags, 16)]
    if relro:
        phdrs.append((0x6474e552, 4, 1))
    off = 64 + 56 * len(phdrs)
    blobs = {}
    for name, blob in (('note', note), ('dynstr', bytes(dynstr)), ('dynsym', dynsym), ('dynamic', dynamic),
                       ('shstrtab', shstr), ('payload', payload)):
        blobs[name] = (off, blob)
        off += len(blob)
    shoff = (off + 7) & ~7
    out = bytearray(struct.pack('<4sBBBBB7sHHIQQQIHHHHHH', b'\x7fELF', 2, 1, 1, 0, 0, bytes(7), etype, machine,
                                1, 0, 64, shoff, 0, 64, 56, len(phdrs), 64, 6, 5))
    for p_type, flags, p_align in phdrs:
        o, size = (blobs['note'][0], len(note)) if p_type == 4 else (0, 0)
        out += struct.pack('<IIQQQQQQ', p_type, flags, o, 0, 0, size, size, p_align)
    for name in ('note', 'dynstr', 'dynsym', 'dynamic', 'shstrtab', 'payload'):
        out += blobs[name][1]
    out += bytes(shoff - len(out))

    def sh(name, sh_type, key, link=0, entsize=0):
        o, blob = blobs[key]
        return struct.pack('<IIQQQQIIQQ', shstr.index(name.encode() + b'\0'), sh_type, 2, 0, o, len(blob),
                           link, 0, 8, entsize)
    out += bytes(64)
    out += sh('.note', 7, 'note')
    out += sh('.dynstr', 3, 'dynstr')
    out += sh('.dynsym', 11, 'dynsym', link=2, entsize=24)
    out += sh('.dynamic', 6, 'dynamic', link=2, entsize=16)
    out += sh('.shstrtab', 3, 'shstrtab')
    return bytes(out)


class Fixture:
    """A synthetic native bundle in the YJ-013 layout, plus a matching synthetic source archive."""

    def __init__(self, base):
        self.base = pathlib.Path(base)
        self.archive = self.base / 'vosk-api.tar.gz'
        self.archive.write_bytes(make_tar(source_members()))
        self.bundle = self.base / 'bundle'
        self.notices = {
            'notices/Vosk-APACHE-2.0.txt': COPYING, 'notices/Kaldi-COPYING.txt': b'kaldi\n',
            'notices/OpenFst-COPYING.txt': b'openfst\n', 'notices/OpenBLAS-LICENSE.txt': b'openblas\n',
            'notices/CLAPACK-COPYING.txt': b'clapack\n', 'notices/CLAPACK-f2c-NOTICE.txt': b'f2c\n',
            'notices/Android-NDK-r28c-NOTICE.txt': b'ndk\n',
        }
        self.evidence = {'link_map_sha256': b'map\n', 'toolchain_evidence_sha256': b'clang\n'}
        self.library = make_elf()
        self.write()

    def write(self, receipt=None):
        for rel, data in self.notices.items():
            self.put(rel, data)
        for key, data in self.evidence.items():
            self.put(stage.EVIDENCE[key], data)
        self.put(stage.LIBRARY, self.library)
        self.receipt = receipt if receipt is not None else self.record()
        self.put('receipt.json', json.dumps(self.receipt, indent=1).encode())

    def put(self, rel, data):
        p = self.bundle / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_bytes(data)

    def record(self):
        return {
            'format': 1, 'build_kind': 'own-source', 'source_repository': stage.SOURCE_REPOSITORY,
            'source_commit': stage.COMMIT, 'source_sha256': stage.SOURCE_SHA, 'abi': 'arm64-v8a', 'api': 21,
            'library_sha256': sha(self.library), 'library_bytes': len(self.library),
            'ndk_revision': stage.NDK_REVISION, 'ndk_sha256': stage.NDK_SHA256, 'ndk_sha1': stage.NDK_SHA1,
            'ndk_archive_bytes': stage.NDK_ARCHIVE_BYTES,
            'dependency_sources': {n: {'commit': c, 'repository': r, 'source_sha256': s}
                                   for n, (r, c, s) in stage.DEPENDENCIES.items()},
            'notice_files': {rel: sha(d) for rel, d in self.notices.items()},
            'link_map_sha256': sha(self.evidence['link_map_sha256']),
            'toolchain_evidence_sha256': sha(self.evidence['toolchain_evidence_sha256']),
            'maven_native_reproduction': False, 'runtime_tested': False, 'publication_authorized': False,
            'validation': {
                'api': 21, 'declared_vosk_c_api_count': 2, 'dynamic_dependencies': ['liblog.so', 'libc.so'],
                'elf_class': 64, 'exported_vosk_c_api_count': 2, 'load_alignment_bytes': 16384, 'load_segments': 1,
                'machine': 'AArch64', 'no_rpath_runpath_textrel': True, 'soname': 'libvosk.so',
                'strong_undefined_imports_resolved_in_api21': 3, 'weak_import_note': 'fixture',
                'weak_import_origin': 'fixture', 'weak_undefined_imports_missing_from_api21': ['memfd_create'],
            },
        }

    def lock(self):
        """A reviewed lock for this fixture, as the real lock is for the YJ-013 bundle."""
        record = self.record()
        return {'receipt_sha256': sha(self.receipt_path().read_bytes()), 'library_sha256': sha(self.library),
                'library_bytes': len(self.library), 'link_map_sha256': record['link_map_sha256'],
                'toolchain_evidence_sha256': record['toolchain_evidence_sha256'],
                'notice_files': record['notice_files']}

    def receipt_path(self):
        return self.bundle / 'receipt.json'

    def run(self, receipt_sha=None, library_sha=None):
        out = self.base / 'out'
        return stage.native(self.archive, self.receipt_path(),
                            receipt_sha if receipt_sha is not None else sha(self.receipt_path().read_bytes()),
                            library_sha if library_sha is not None else sha(self.library),
                            out / 'jni', out / 'assets')


class StageTestCase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix='yajarvis-vosk-stage-test.')
        self.saved = stage.SOURCE_SHA, stage.REVIEWED
        self.fx = Fixture(self.tmp.name)
        stage.SOURCE_SHA = sha(self.fx.archive.read_bytes())  # the fixture archive replaces the pin
        self.fx.write()  # the receipt names the patched pin
        stage.REVIEWED = self.fx.lock()  # the fixture lock replaces the reviewed lock

    def tearDown(self):
        stage.SOURCE_SHA, stage.REVIEWED = self.saved
        self.tmp.cleanup()

    def fails(self, pattern, **kw):
        with self.assertRaisesRegex(stage.StageError, pattern):
            self.fx.run(**kw)

    def mutate(self, edit, relock=True):
        """Writes an edited receipt. With relock, the lock follows the receipt digest, so the
        structural check (not the receipt digest) must catch the edit."""
        record = copy.deepcopy(self.fx.record())
        edit(record)
        self.fx.write(record)
        if relock:
            stage.REVIEWED = dict(stage.REVIEWED, receipt_sha256=sha(self.fx.receipt_path().read_bytes()))


class SourceTests(StageTestCase):
    def test_green_stages_exact_java_and_license(self):
        java, assets = pathlib.Path(self.tmp.name) / 'j', pathlib.Path(self.tmp.name) / 'a'
        stage.source(self.fx.archive, java, assets)
        self.assertEqual(sorted(p.name for p in (java / 'org/vosk').iterdir()),
                         sorted(n + '.java' for n in stage.JAVA_NAMES))
        self.assertEqual((java / 'org/vosk/LibVosk.java').read_bytes(), LIBVOSK)
        self.assertEqual((assets / 'VOSK-LICENSE.txt').read_bytes(), COPYING)

    def test_missing_and_changed_archive(self):
        p = pathlib.Path(self.tmp.name)
        with self.assertRaises(FileNotFoundError):
            stage.source(p / 'missing', p / 'j', p / 'a')
        (p / 'changed').write_bytes(self.fx.archive.read_bytes() + b'x')
        with self.assertRaisesRegex(stage.StageError, 'hash mismatch'):
            stage.source(p / 'changed', p / 'j', p / 'a')

    def check_archive(self, members, pattern):
        p = pathlib.Path(self.tmp.name) / 'bad.tar.gz'
        p.write_bytes(make_tar(members))
        stage.SOURCE_SHA = sha(p.read_bytes())
        with self.assertRaisesRegex(stage.StageError, pattern):
            stage.read_source(p)

    def test_missing_duplicate_symlink_and_unparsable_members(self):
        members = source_members()
        self.check_archive(members[:-1], 'missing source member')
        self.check_archive(members + [members[1]], 'duplicate source member')
        self.check_archive([(n, None if n.endswith('Model.java') else d) for n, d in members], 'not a regular file')
        self.check_archive(source_members(libvosk=b'class LibVosk {}'), 'JNA natives')
        self.check_archive([m for m in source_members() if not m[0].endswith('vosk_api.h')],
                           'missing source member: src/vosk_api.h')

    def test_wake_c_prototypes_must_be_exact(self):
        p = pathlib.Path(self.tmp.name) / 'ok.tar.gz'
        p.write_bytes(make_tar(source_members()))
        stage.SOURCE_SHA = sha(p.read_bytes())
        _, _, required = stage.read_source(p)
        self.assertEqual(sorted(required), sorted(EXPORTS))
        find = 'int vosk_model_find_word(VoskModel *model, const char *word);\n'
        result = 'const char *vosk_recognizer_result(VoskRecognizer *recognizer);\n'
        cases = [
            (HEADER.replace(find.encode(), b''), 'vosk_model_find_word'),
            (HEADER.replace(find.encode(), b'long vosk_model_find_word(VoskModel *model, const char *word);\n'),
             'vosk_model_find_word'),
            (HEADER.replace(find.encode(), b'int vosk_model_find_word(VoskModel *model, char *word);\n'),
             'vosk_model_find_word'),
            (HEADER.replace(find.encode(), b'int vosk_model_find_word(VoskModel *model, const wchar_t *word);\n'),
             'vosk_model_find_word'),
            (HEADER + find.encode(), 'vosk_model_find_word'),
            (HEADER.replace(result.encode(), b'char *vosk_recognizer_result(VoskRecognizer *recognizer);\n'),
             'vosk_recognizer_result'),
            (HEADER.replace(result.encode(), b''), 'vosk_recognizer_result'),
            (b'\xff' + HEADER, 'not UTF-8'),
        ]
        for header, pattern in cases:
            with self.subTest(pattern=pattern, header=header[-80:]):
                self.check_archive(source_members(header=header), pattern)

    def test_header_is_not_staged(self):
        java, assets = pathlib.Path(self.tmp.name) / 'j', pathlib.Path(self.tmp.name) / 'a'
        stage.source(self.fx.archive, java, assets)
        staged = [p.name for p in java.rglob('*') if p.is_file()] + [p.name for p in assets.rglob('*') if p.is_file()]
        self.assertNotIn('vosk_api.h', staged)


class NativeTests(StageTestCase):
    def test_green_stages_library_notices_and_receipt(self):
        self.fx.run()
        out = pathlib.Path(self.tmp.name) / 'out'
        self.assertEqual((out / 'jni/arm64-v8a/libvosk.so').read_bytes(), self.fx.library)
        staged = {p.relative_to(out / 'assets/vosk-native').as_posix(): p.read_bytes()
                  for p in (out / 'assets/vosk-native/notices').rglob('*') if p.is_file()}
        self.assertEqual(staged, self.fx.notices)
        self.assertEqual((out / 'assets/vosk-native/receipt.json').read_bytes(), self.fx.receipt_path().read_bytes())
        self.assertEqual(sorted(p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file()),
                         sorted(['jni/arm64-v8a/libvosk.so', 'assets/vosk-native/receipt.json'] +
                                [f'assets/vosk-native/{r}' for r in self.fx.notices]))

    def test_independent_hashes_are_mandatory(self):
        self.fails('independent receipt', receipt_sha='')
        self.fails('independent libvosk', library_sha='')
        self.fails('independent receipt', receipt_sha='A' * 64)
        self.fails('receipt SHA-256 is not the reviewed lock', receipt_sha='0' * 64)
        self.fails('libvosk.so SHA-256 is not the reviewed lock', library_sha='0' * 64)

    def test_reviewed_lock_binds_receipt_and_library(self):
        # A caller value that equals the file but not the lock fails: the caller cannot select a bundle.
        self.fx.receipt_path().write_bytes(self.fx.receipt_path().read_bytes() + b'\n')
        self.fails('receipt SHA-256 is not the reviewed lock')
        self.fx.write()
        other = make_elf(payload=b'other build')
        self.fx.put(stage.LIBRARY, other)
        self.fails('libvosk.so SHA-256 is not the reviewed lock', library_sha=sha(other))
        # The caller passes the locked value, but the file differs from it.
        self.fails('native hash mismatch')
        self.fx.write()
        self.fx.receipt_path().write_bytes(self.fx.receipt_path().read_bytes() + b' ')
        self.fails('receipt hash mismatch', receipt_sha=stage.REVIEWED['receipt_sha256'])

    def test_library_size_must_match_the_receipt(self):
        # Even a lock and a receipt that agree cannot name a size other than the real file size.
        size = len(self.fx.library) + 1
        self.mutate(lambda r: r.update(library_bytes=size))
        stage.REVIEWED = dict(stage.REVIEWED, library_bytes=size)
        self.fails('native size mismatch')

    def test_real_lock_rejects_the_fixture(self):
        stage.REVIEWED = self.saved[1]
        self.assertEqual(stage.REVIEWED['receipt_sha256'],
                         'b5cf6437b8afe195afa8ff36d2041751fef12c36485ad28a8ee553c2cb15b61d')
        self.assertEqual(stage.REVIEWED['library_sha256'],
                         'b2f94d58bd516cf2dabaaef136c09d506dd2d6cc527a91f72f5926f25b624ead')
        self.assertEqual(len(stage.REVIEWED['notice_files']), 14)
        self.fails('not the reviewed lock')
        self.fails('receipt hash mismatch', receipt_sha=stage.REVIEWED['receipt_sha256'],
                   library_sha=stage.REVIEWED['library_sha256'])

    def test_missing_inputs(self):
        self.fx.receipt_path().unlink()
        self.fails('missing receipt', receipt_sha=stage.REVIEWED['receipt_sha256'])
        self.fx.write()
        (self.fx.bundle / stage.LIBRARY).unlink()
        self.fails('missing bundle file')
        self.fx.write()
        (self.fx.bundle / stage.EVIDENCE['link_map_sha256']).unlink()
        self.fails('missing bundle file: evidence/libvosk.link.map')

    def test_receipt_fields(self):
        cases = [
            (lambda r: r.update(format=2), 'format mismatch'),
            (lambda r: r.update(api=True), 'api mismatch'),
            (lambda r: r.update(api=30), 'api mismatch'),
            (lambda r: r.update(abi='x86_64'), 'abi mismatch'),
            (lambda r: r.update(build_kind='maven'), 'build_kind mismatch'),
            (lambda r: r.update(source_repository='other/vosk-api'), 'source_repository mismatch'),
            (lambda r: r.update(source_commit='0' * 40), 'source_commit mismatch'),
            (lambda r: r.update(source_sha256='0' * 64), 'source_sha256 mismatch'),
            (lambda r: r.update(ndk_revision='27.3.13750724'), 'ndk_revision mismatch'),
            (lambda r: r.update(ndk_sha256='0' * 64), 'ndk_sha256 mismatch'),
            (lambda r: r.update(ndk_sha1='0' * 40), 'ndk_sha1 mismatch'),
            (lambda r: r.update(ndk_archive_bytes=1), 'ndk_archive_bytes mismatch'),
            (lambda r: r.update(maven_native_reproduction=True), 'maven_native_reproduction mismatch'),
            (lambda r: r.update(publication_authorized=True), 'publication_authorized mismatch'),
            (lambda r: r.update(runtime_tested=0), 'runtime_tested mismatch'),
            (lambda r: r.update(library_sha256='0' * 64), 'library_sha256 \\(reviewed lock\\)'),
            (lambda r: r.update(library_bytes=r['library_bytes'] + 1), 'library_bytes'),
            (lambda r: r.update(link_map_sha256='0' * 64), 'link_map_sha256 \\(reviewed lock\\)'),
            (lambda r: r.update(toolchain_evidence_sha256='X'), 'lowercase SHA-256'),
            (lambda r: r.update(label='x'), 'unknown'),
            (lambda r: r.pop('validation'), 'missing'),
            (lambda r: r['dependency_sources'].pop('kaldi'), 'exactly'),
            (lambda r: r['dependency_sources']['OpenBLAS'].update(commit='0' * 40), 'OpenBLAS mismatch'),
            (lambda r: r['dependency_sources']['openfst'].update(source_sha256='0' * 64), 'openfst mismatch'),
            (lambda r: r['dependency_sources']['clapack'].update(repository='x/clapack'), 'clapack mismatch'),
            (lambda r: r['dependency_sources']['kaldi'].update(archive_sha256='0' * 64), 'kaldi mismatch'),
            (lambda r: r['notice_files'].pop('notices/CLAPACK-f2c-NOTICE.txt'), 'differ from the reviewed lock'),
            (lambda r: r['notice_files'].pop('notices/Kaldi-COPYING.txt'), 'no notice Kaldi-'),
            (lambda r: r['notice_files'].pop('notices/Vosk-APACHE-2.0.txt'), 'no notice Vosk-'),
            (lambda r: r['notice_files'].update({'notices/Extra.txt': '0' * 64}), 'differ from the reviewed lock'),
            (lambda r: r['notice_files'].update({'../x': '0' * 64}), 'not a flat notices/ file'),
            (lambda r: r['notice_files'].update({'notices/sub/x': '0' * 64}), 'not a flat notices/ file'),
            (lambda r: r['notice_files'].update({'NOTICES/x': '0' * 64}), 'not a flat notices/ file'),
            (lambda r: r['validation'].pop('soname'), 'validation keys differ'),
            (lambda r: r['validation'].update(load_alignment_bytes=4096), 'load_alignment_bytes mismatch'),
            (lambda r: r['validation'].update(weak_undefined_imports_missing_from_api21=['memfd_create', 'x']),
             'weak_undefined_imports_missing_from_api21 mismatch'),
            (lambda r: r['validation'].update(weak_undefined_imports_missing_from_api21=[]),
             'weak_undefined_imports_missing_from_api21 mismatch'),
            (lambda r: r['validation'].update(dynamic_dependencies=['libc.so', 'libc++_shared.so']),
             'outside the allowlist'),
            (lambda r: r['validation'].update(dynamic_dependencies=['libc.so']), 'differ from the ELF'),
            (lambda r: r['validation'].update(load_segments=4), 'load_segments differ from the ELF'),
            (lambda r: r['validation'].update(exported_vosk_c_api_count=1), 'exported count mismatch'),
            (lambda r: r['validation'].update(no_rpath_runpath_textrel=False), 'no_rpath_runpath_textrel mismatch'),
        ]
        for edit, pattern in cases:
            with self.subTest(pattern=pattern):
                self.mutate(edit)
                self.fails(pattern)

    def test_receipt_syntax(self):
        for data, pattern in ((b'[1]', 'not a JSON object'), (b'{"format": 1, "format": 1}', 'duplicate'),
                              (b'\xff', 'not JSON')):
            with self.subTest(pattern=pattern):
                self.fx.receipt_path().write_bytes(data)
                stage.REVIEWED = dict(stage.REVIEWED, receipt_sha256=sha(data))
                self.fails(pattern)

    def test_notice_tree(self):
        self.fx.put('notices/Extra-LICENSE.txt', b'x')
        self.fails('unlisted')
        (self.fx.bundle / 'notices/Extra-LICENSE.txt').unlink()
        self.fx.put('notices/sub/Nested.txt', b'x')
        self.fails('unlisted')
        (self.fx.bundle / 'notices/sub/Nested.txt').unlink()
        (self.fx.bundle / 'notices/sub').rmdir()
        (self.fx.bundle / 'notices/OpenFst-COPYING.txt').unlink()
        self.fails('missing .*OpenFst-COPYING')
        self.fx.write()
        self.fx.put('notices/Kaldi-COPYING.txt', b'changed\n')
        self.fails('notice hash mismatch: notices/Kaldi-COPYING.txt')
        self.fx.notices['notices/Vosk-APACHE-2.0.txt'] = b'not the source license\n'
        self.fx.write()
        stage.REVIEWED = self.fx.lock()
        self.fails('differs from the source archive')

    def test_evidence(self):
        for key, rel in stage.EVIDENCE.items():
            with self.subTest(rel=rel):
                self.fx.write()
                self.fx.put(rel, b'changed\n')
                self.fails(f'evidence hash mismatch: {rel}')

    def test_symlinks_are_rejected(self):
        lib = self.fx.bundle / stage.LIBRARY
        real = pathlib.Path(self.tmp.name) / 'elsewhere.so'
        real.write_bytes(self.fx.library)
        lib.unlink()
        lib.symlink_to(real)
        self.fails('symlink in bundle path')
        lib.unlink()
        self.fx.write()
        notice = self.fx.bundle / 'notices/CLAPACK-f2c-NOTICE.txt'
        notice.unlink()
        notice.symlink_to(self.fx.bundle / 'notices/Kaldi-COPYING.txt')
        self.fails('symlink in bundle')
        notice.unlink()
        self.fx.write()
        evidence = self.fx.bundle / 'evidence'
        moved = pathlib.Path(self.tmp.name) / 'evidence-elsewhere'
        evidence.rename(moved)
        evidence.symlink_to(moved)
        self.fails('symlink in bundle path: evidence/')
        evidence.unlink()
        moved.rename(evidence)
        receipt = self.fx.receipt_path()
        moved = pathlib.Path(self.tmp.name) / 'receipt.json'
        receipt.rename(moved)
        receipt.symlink_to(moved)
        self.fails('symlink')

    def check_library(self, data, pattern):
        self.fx.library = data
        self.fx.write()
        stage.REVIEWED = self.fx.lock()  # a lock for this library, so the ELF gate must catch it
        self.fails(pattern)

    def test_elf_gates(self):
        cases = [
            (b'not an ELF library', 'not ELF64'),
            (make_elf(machine=62), 'not AArch64'),
            (make_elf(etype=2), 'not a shared object'),
            (make_elf(align=0x1000), '16 KiB'),
            (make_elf(stack_flags=7), 'executable stack'),
            (make_elf(relro=False), 'GNU_RELRO'),
            (make_elf(api=30), 'NDK ABI note mismatch: api=30'),
            (make_elf(ndk='r27d', build='13750724'), 'NDK ABI note mismatch'),
            (make_elf(exports=tuple(n for n in EXPORTS if n != 'vosk_recognizer_accept_waveform_s')),
             'does not export: vosk_recognizer_accept_waveform_s$'),
            (make_elf(exports=NATIVES + ('vosk_recognizer_result',)), 'does not export: vosk_model_find_word$'),
            (make_elf(exports=NATIVES + ('vosk_model_find_word',)), 'does not export: vosk_recognizer_result$'),
            (make_elf(needed=('libc.so', 'libc++_shared.so')), 'DT_NEEDED: libc\\+\\+_shared.so'),
            (make_elf(soname='libother.so'), 'SONAME'),
            (make_elf(textrel=True), 'text relocations'),
            (make_elf(rpath=(15, '$ORIGIN')), 'DT_RPATH or DT_RUNPATH'),
            (make_elf(rpath=(29, '$ORIGIN/lib')), 'DT_RPATH or DT_RUNPATH'),
            (make_elf(payload=b'/Users/someone/build\0'), 'private host path'),
            (make_elf()[:200], 'invalid program headers'),
        ]
        for data, pattern in cases:
            with self.subTest(pattern=pattern):
                self.check_library(data, pattern)


def snapshot(root):
    """Everything under root without following symlinks: {rel: bytes | 'dir' | ('link', target)}."""
    root = pathlib.Path(root)
    found = {}
    for dirpath, dirnames, filenames in os.walk(root, followlinks=False):
        for name in dirnames + filenames:
            p = pathlib.Path(dirpath) / name
            rel = p.relative_to(root).as_posix()
            if p.is_symlink():
                found[rel] = ('link', os.readlink(p))
            elif p.is_dir():
                found[rel] = 'dir'
            else:
                found[rel] = p.read_bytes()
    return found


def put(path, data=b'foreign\n'):
    path = pathlib.Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


class CliTests(StageTestCase):
    def test_failure_removes_stale_generated_outputs_only(self):
        # The subprocess uses the real lock, so the stale files carry real layout names.
        p = pathlib.Path(self.tmp.name)
        outs = [p / 'jni', p / 'assets']
        put(outs[0] / 'arm64-v8a/libvosk.so', b'old library')
        put(outs[1] / 'vosk-native/receipt.json', b'old receipt')
        put(outs[1] / 'vosk-native/notices/Kaldi-COPYING.txt', b'old notice')
        result = subprocess.run([sys.executable, '-I', str(HERE / 'stage_vosk.py'), 'native', str(self.fx.archive),
                                 str(self.fx.receipt_path()), '', '', *map(str, outs)],
                                capture_output=True, check=False)
        self.assertNotEqual(0, result.returncode)
        self.assertIn(b'staging failed', result.stderr)
        for out in outs:
            self.assertTrue(out.is_dir())  # the caller directory stays
            self.assertEqual(snapshot(out), {})

    def test_output_inside_an_input_is_refused(self):
        receipt = self.fx.receipt_path().read_bytes()
        for outs in ([self.fx.bundle / 'notices', self.fx.base / 'a'], [self.fx.base / 'j', self.fx.base],
                     [self.fx.base / 'x', self.fx.base / 'x/y']):
            with self.subTest(outs=outs):
                result = subprocess.run([sys.executable, '-I', str(HERE / 'stage_vosk.py'), 'native',
                                         str(self.fx.archive), str(self.fx.receipt_path()), '0' * 64, '0' * 64,
                                         *map(str, outs)], capture_output=True, check=False)
                self.assertNotEqual(0, result.returncode)
                self.assertIn(b'overlap', result.stderr)
                self.assertEqual(self.fx.receipt_path().read_bytes(), receipt)
                self.assertEqual({p.name for p in (self.fx.bundle / 'notices').iterdir()},
                                 {rel.split('/')[1] for rel in self.fx.notices})

    def test_real_pins_reject_the_fixture_archive(self):
        stage.SOURCE_SHA = self.saved[0]
        p = pathlib.Path(self.tmp.name)
        result = subprocess.run([sys.executable, '-I', str(HERE / 'stage_vosk.py'), 'source', str(self.fx.archive),
                                 str(p / 'j'), str(p / 'a')], capture_output=True, check=False)
        self.assertNotEqual(0, result.returncode)
        self.assertIn(b'source archive hash mismatch', result.stderr)
        self.assertEqual(snapshot(p / 'j'), {})
        self.assertEqual(snapshot(p / 'a'), {})

    def test_usage(self):
        result = subprocess.run([sys.executable, '-I', str(HERE / 'stage_vosk.py'), 'native', 'x'],
                                capture_output=True, check=False)
        self.assertNotEqual(0, result.returncode)


class OutputTests(StageTestCase):
    """Output ownership. Every path is inside the TemporaryDirectory of the test, except the
    read-only check_outputs calls on the script, working and home directories."""

    def setUp(self):
        super().setUp()
        self.base = pathlib.Path(self.tmp.name)
        self.jni, self.assets = self.base / 'out/jni', self.base / 'out/assets'

    def main(self, mode, *outs, hashes=None):
        """Runs the CLI in this process (so the fixture lock applies). Returns the error or None."""
        args = [str(self.fx.archive)]
        if mode == 'native':
            args += [str(self.fx.receipt_path())]
            args += hashes or [sha(self.fx.receipt_path().read_bytes()), sha(self.fx.library)]
        try:
            stage.main([mode, *args, *map(str, outs)])
        except SystemExit as e:
            return str(e.code)
        return None

    def generated(self):
        self.assertIsNone(self.main('native', self.jni, self.assets))
        return snapshot(self.jni), snapshot(self.assets)

    def test_main_success_source_and_native_and_rerun(self):
        java, license_dir = self.base / 'java', self.base / 'license'
        for _ in range(2):  # the second run replaces its own previous output
            self.assertIsNone(self.main('source', java, license_dir))
            self.assertEqual({k for k, v in snapshot(java).items() if v != 'dir'},
                             {f'org/vosk/{n}.java' for n in stage.JAVA_NAMES})
            self.assertEqual(snapshot(license_dir), {'VOSK-LICENSE.txt': COPYING})
            jni, assets = self.generated()
            self.assertEqual(jni, {'arm64-v8a': 'dir', 'arm64-v8a/libvosk.so': self.fx.library})
            expected = {f'vosk-native/{rel}': data for rel, data in self.fx.notices.items()}
            expected.update({'vosk-native': 'dir', 'vosk-native/notices': 'dir',
                             'vosk-native/receipt.json': self.fx.receipt_path().read_bytes()})
            self.assertEqual(assets, expected)

    def test_two_preexisting_foreign_directories_are_untouched(self):
        docs, photos = self.base / 'docs', self.base / 'photos'
        put(docs / 'notes.txt')
        put(docs / 'deep/nested/plan.txt')
        put(photos / 'arm64-v8a/other.so')
        before = snapshot(self.base)
        for mode in ('native', 'source'):
            with self.subTest(mode=mode):
                self.assertRegex(self.main(mode, docs, photos), 'did not write')
                self.assertRegex(self.main(mode, self.jni, photos), 'did not write')
                self.assertEqual(snapshot(self.base), before)

    def test_nested_and_typed_foreign_entries_are_refused(self):
        outside = self.base / 'victim.so'
        outside.write_bytes(b'victim')
        cases = [  # (output, relative path, how): put a file, replace the library, or link it
            ('jni', 'arm64-v8a/other.so', 'put'),
            ('jni', 'arm64-v8a/libvosk.so/inner', 'replace'),
            ('assets', 'vosk-native/notices/sub/Nested.txt', 'put'),
            ('assets', 'vosk-native/extra.txt', 'put'),
            ('assets', '.DS_Store', 'put'),
            ('jni', 'arm64-v8a/libvosk.so', 'link'),
        ]
        for index, (which, rel, how) in enumerate(cases):
            with self.subTest(rel=rel, how=how):
                jni, assets = self.base / f'case{index}/jni', self.base / f'case{index}/assets'
                self.assertIsNone(self.main('native', jni, assets))
                target = (jni if which == 'jni' else assets) / rel
                if how == 'replace':
                    (jni / 'arm64-v8a/libvosk.so').unlink()
                    put(target)
                elif how == 'link':
                    target.unlink()
                    target.symlink_to(outside)
                else:
                    put(target)
                before = snapshot(self.base)
                self.assertRegex(self.main('native', jni, assets), 'did not write')
                self.assertEqual(snapshot(self.base), before)
                self.assertEqual(outside.read_bytes(), b'victim')

    def test_both_outputs_are_checked_before_any_change(self):
        jni, assets = self.generated()
        put(self.assets / 'foreign.txt')
        self.assertRegex(self.main('native', self.jni, self.assets), 'did not write')
        self.assertEqual(snapshot(self.jni), jni)  # the valid first output keeps its old library
        (self.assets / 'foreign.txt').unlink()
        put(self.jni / 'foreign.txt')
        self.assertRegex(self.main('native', self.jni, self.assets), 'did not write')
        self.assertEqual(snapshot(self.assets), assets)

    def test_unsafe_output_paths_are_refused_without_change(self):
        b = str(self.base)
        cases = [
            ('', 'empty'), ('.', 'not absolute'), ('relative/out', 'not absolute'), ('/', 'root directory'),
            ('//', 'root directory'), (f'{b}/./x', r'\. or \.\.'), (f'{b}/x/../y', r'\. or \.\.'),
            ('/yajarvis-stage-test-missing-top', 'top-level'), (str(self.fx.archive), 'not a directory'),
            (f'{self.fx.archive}/x', 'not a directory'), (b, 'overlaps the input'),
            (str(self.fx.bundle), 'overlaps the input'), (str(self.fx.bundle / 'notices'), 'overlaps the input'),
        ]
        before = snapshot(self.base)
        for path, pattern in cases:
            for outs in ((path, self.assets), (self.jni, path)):
                with self.subTest(outs=outs):
                    self.assertRegex(self.main('native', *outs), pattern)
                    self.assertEqual(snapshot(self.base), before)
        self.assertRegex(self.main('native', self.jni, self.jni), 'overlap')
        self.assertRegex(self.main('native', self.base / 'x', self.base / 'x/y'), 'overlap')
        self.assertEqual(snapshot(self.base), before)

    def test_ancestors_of_protected_directories_are_refused(self):
        # check_outputs only reads; these are real directories, so no stage runs on them.
        safe_out = str(self.assets)
        inputs = (self.fx.archive, self.fx.receipt_path(), '0' * 64, '0' * 64)
        for path in (stage.HERE, os.path.dirname(stage.HERE), os.getcwd(), os.path.expanduser('~')):
            with self.subTest(path=path):
                with self.assertRaisesRegex(stage.StageError, 'contains|did not write|top-level|root|overlaps'):
                    stage.check_outputs('native', inputs, (os.path.realpath(path), safe_out))

    def test_symlinked_output_and_ancestor_are_refused(self):
        real = self.base / 'real'
        put(real / 'arm64-v8a/libvosk.so', b'victim')
        link = self.base / 'link'
        link.symlink_to(real)
        before = snapshot(self.base)
        self.assertRegex(self.main('native', link, self.assets), 'output is a symlink')
        self.assertRegex(self.main('native', link / 'jni', self.assets), 'symlink in output path')
        self.assertRegex(self.main('native', self.jni, link / 'a/b'), 'symlink in output path')
        self.assertEqual(snapshot(self.base), before)

    def test_case_alias_is_one_directory(self):
        # Name keys fold case on every file system (conservative), so this check runs everywhere.
        self.assertTrue(stage.related(stage.Place(f'{self.base}/Out'), stage.Place(f'{self.base}/out/x')))
        probe = self.base / 'CaseProbe'
        probe.mkdir()
        if not (self.base / 'caseprobe').exists():
            self.skipTest('case-sensitive file system')
        before = snapshot(self.base)
        bundle_alias = self.base / self.fx.bundle.name.upper()
        for outs in ((self.base / 'Out', self.base / 'out'), (bundle_alias, self.assets),
                     (self.jni, bundle_alias / 'notices'), (self.base / 'VOSK-API.TAR.GZ', self.assets)):
            with self.subTest(outs=outs):
                self.assertRegex(self.main('native', *outs), 'overlap|not a directory')
                self.assertEqual(snapshot(self.base), before)
        self.assertIsNone(self.main('native', self.jni, self.base / 'JNI-other'))  # distinct names stage

    def test_stale_generated_outputs_are_cleared_on_failure(self):
        self.generated()
        # Fails before the bundle is read: the old library and receipt must still go.
        self.assertRegex(self.main('native', self.jni, self.assets, hashes=['0' * 64, sha(self.fx.library)]),
                         'not the reviewed lock')
        for out in (self.jni, self.assets):
            self.assertTrue(out.is_dir())
            self.assertEqual(snapshot(out), {})
        # Fails late, at the evidence check.
        self.generated()
        self.fx.put(stage.EVIDENCE['link_map_sha256'], b'changed\n')
        self.assertRegex(self.main('native', self.jni, self.assets), 'evidence hash mismatch')
        self.assertEqual((snapshot(self.jni), snapshot(self.assets)), ({}, {}))

    def test_partial_write_is_removed(self):
        real, calls = stage.write_files, []

        def failing(fd, files):
            if calls:
                raise OSError(errno.ENOSPC, 'no space (test)')
            calls.append(1)
            real(fd, files)
        stage.write_files = failing
        try:
            self.assertRegex(self.main('native', self.jni, self.assets), 'no space')
        finally:
            stage.write_files = real
        self.assertEqual((snapshot(self.jni), snapshot(self.assets)), ({}, {}))

    def test_output_changed_after_the_check_is_refused(self):
        inputs = (self.fx.archive, self.fx.receipt_path(), sha(self.fx.receipt_path().read_bytes()),
                  sha(self.fx.library))
        self.jni.mkdir(parents=True)
        self.assets.mkdir()
        victim = self.base / 'victim'
        put(victim / 'arm64-v8a/libvosk.so', b'victim')
        # The output becomes a symlink to a foreign directory between the check and the change.
        plan = stage.check_outputs('native', inputs, (self.jni, self.assets))
        self.jni.rmdir()
        self.jni.symlink_to(victim)
        with self.assertRaisesRegex(stage.StageError, 'without following a symlink'):
            stage.write_outputs(plan, lambda: stage.native_files(*inputs))
        self.assertEqual(snapshot(victim), {'arm64-v8a': 'dir', 'arm64-v8a/libvosk.so': b'victim'})
        # The output is replaced by another directory.
        self.jni.unlink()
        self.jni.mkdir()
        plan = stage.check_outputs('native', inputs, (self.jni, self.assets))
        self.jni.rename(self.base / 'moved')
        self.jni.mkdir()
        with self.assertRaisesRegex(stage.StageError, 'changed after the check'):
            stage.write_outputs(plan, lambda: stage.native_files(*inputs))


@unittest.skipUnless(os.environ.get('YAJARVIS_VOSK_SOURCE') and os.environ.get('YAJARVIS_VOSK_RECEIPT'),
                     'set YAJARVIS_VOSK_SOURCE and YAJARVIS_VOSK_RECEIPT to stage the real reviewed inputs')
class RealInputTests(unittest.TestCase):
    """Stages the real reviewed inputs with the real lock. The inputs are only read; the outputs go
    to a TemporaryDirectory. The test checks that no input file changed (size and mtime)."""

    def test_real_reviewed_bundle(self):
        archive = pathlib.Path(os.environ['YAJARVIS_VOSK_SOURCE'])
        receipt = pathlib.Path(os.environ['YAJARVIS_VOSK_RECEIPT'])

        def inputs_state():
            files = [archive, *sorted(p for p in receipt.parent.rglob('*') if p.is_file())]
            return {str(p): (p.lstat().st_size, p.lstat().st_mtime_ns) for p in files}
        before = inputs_state()
        with tempfile.TemporaryDirectory(prefix='yajarvis-vosk-stage-real.') as tmp:
            out = pathlib.Path(tmp)
            stage.main(['source', str(archive), str(out / 'java'), str(out / 'license')])
            stage.main(['native', str(archive), str(receipt), stage.REVIEWED['receipt_sha256'],
                        stage.REVIEWED['library_sha256'], str(out / 'jni'), str(out / 'assets')])
            library = (out / 'jni/arm64-v8a/libvosk.so').read_bytes()
            self.assertEqual(sha(library), stage.REVIEWED['library_sha256'])
            self.assertEqual(len(library), stage.REVIEWED['library_bytes'])
            assets = {k: v for k, v in snapshot(out / 'assets').items() if v != 'dir'}
            self.assertEqual(sha(assets.pop('vosk-native/receipt.json')), stage.REVIEWED['receipt_sha256'])
            self.assertEqual({k.removeprefix('vosk-native/'): sha(v) for k, v in assets.items()},
                             stage.REVIEWED['notice_files'])
            self.assertEqual(snapshot(out / 'license')['VOSK-LICENSE.txt'],
                             assets['vosk-native/notices/Vosk-APACHE-2.0.txt'])
        self.assertEqual(inputs_state(), before)


if __name__ == '__main__':
    unittest.main()
