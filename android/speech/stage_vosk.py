#!/usr/bin/env python3
"""Stage the pinned Vosk Java source and the reviewed own-source native build.

Run with `python3 -I`. Standard library only. Nothing is downloaded.

  source <vosk-api.tar.gz> <java-out> <assets-out>
  native <vosk-api.tar.gz> <receipt.json> <receipt-sha256> <libvosk-sha256> <jni-out> <assets-out>

Output directories are owned fail-closed (INTEGRATION.md, section 2.5). Both are checked before any
change: absolute, no symlink, no overlap with each other or an input (also by case and by inode),
and empty or holding only files of the exact layout that this script writes. Only those files
are removed, before the run and again on any failure; the output directory itself and any other
content are never removed. The receipt contract and the lock update procedure are in
INTEGRATION.md, section 2.
"""
import errno
import hashlib
import io
import json
import os
import pathlib
import re
import stat
import struct
import sys
import tarfile
import unicodedata

COMMIT = '625e44c62607a3b48fec6d72a30118448909e83f'
SOURCE_REPOSITORY = 'alphacep/vosk-api'
SOURCE_SHA = '053c62756fecdfdf39011b2ec5af9fbabfa3e33ac91bf3f8a11cb8f1d4b64d5c'
JAVA_NAMES = ('LibVosk', 'LogLevel', 'Model', 'Recognizer', 'SpeakerModel', 'TextProcessor')

# Source locks of the native build (source-lock.tsv and source-archives.sha256 of YJ-013).
DEPENDENCIES = {
    'OpenBLAS': ('xianyi/OpenBLAS', '0b678b19dc03f2a999d6e038814c4c50b9640a4e',
                 '6e8c2b26954d7ee1b8afc3d58657a2fcad1cf45176690ddfd8c71844dafeeeae'),
    'clapack': ('alphacep/clapack', 'f4e1647de96343fb20eea08a9d4f0e0d04c31c51',
                '45a337a2df781b11c4605e92e91915ea065d6c88ab239196d03dc1ed91b5a169'),
    'openfst': ('alphacep/openfst', '18e94e63870ebcf79ebb42b7035cd3cb626ec090',
                '6cd619276b8064f1d27e0f58433e7611d62739c1d65f2ef91a2a9e93e30ce312'),
    'kaldi': ('alphacep/kaldi', '8b7fecf92b329b7253d9d1cd97898c8b13f9aef3',
              '7c2049449ccca915080e6516148b7cf68ee095c51274717b3b4de64f1395dfb4'),
}
ABI = 'arm64-v8a'
API = 21
NDK_REVISION = '28.2.13676358'
NDK_SHA256 = 'dfb20d396df28ca02a8c708314b814a4d961dc9074f9a161932746f815aa552f'
NDK_SHA1 = 'a7b54a5de87fecd125a17d54f73c446199e72a64'
NDK_ARCHIVE_BYTES = 722261334
# Values of the NDK ABI note (.note.android.ident) that the r28c crtbegin_so.o writes.
NDK_NOTE_VERSION = 'r28c'
NDK_NOTE_BUILD = '13676358'

# Reviewed lock. These are the digests of the one own-source build that passed the independent
# review (independent review passed for local integration, 2026-12-28). The receipt, the library, the
# evidence files and the notices must equal them; the two caller values must equal them too.
# Change this block only in a reviewed commit after a new independent review (INTEGRATION.md 2.3).
REVIEWED = {
    'receipt_sha256': 'b5cf6437b8afe195afa8ff36d2041751fef12c36485ad28a8ee553c2cb15b61d',
    'library_sha256': 'b2f94d58bd516cf2dabaaef136c09d506dd2d6cc527a91f72f5926f25b624ead',
    'library_bytes': 10042200,
    'link_map_sha256': '34c9fc1944b921f08299437efb44d8f42e8df1fe21555f7b149a777b22f0e0d4',
    'toolchain_evidence_sha256': '69465138a5d2f69bf967db642839ea0a89a78dee55584b618f36c214a5834d43',
    'notice_files': {
        'notices/Android-NDK-r28c-NOTICE.txt': 'faf0dc52cf6ce9ab09a04b0c074a378dd2565ee1ed9bc1179d83793bcdba012e',
        'notices/Android-NDK-r28c-TOOLCHAIN-NOTICE.txt':
            '789714a9076571c580cf531bdcebec776a4d889c12c3c1108adafc6e4338710a',
        'notices/CLAPACK-COPYING.txt': '23014869214a231525b38c39fdb5f82364fa24154ac80fdcab2a79671460fd09',
        'notices/CLAPACK-f2c-NOTICE.txt': '44561c447e91203ddc747beeca5cc2794d95ee982c17c578670e4f0408bc3904',
        'notices/Kaldi-COPYING.txt': '3fd3dd523b1717f1fb2ae40896df943d767fa5e664e46156c2dba7094f0d7172',
        'notices/OpenBLAS-GotoBLAS-LICENSE.txt': '38d9eb2e3d49d73fa12b18729a112fa949f7887c3ff12be23a02c0c97d9fb5b8',
        'notices/OpenBLAS-LICENSE.txt': '190b5a9c8d9723fe958ad33916bd7346d96fab3c5ea90832bb02d854f620fcff',
        'notices/OpenBLAS-netlib-LAPACK-LICENSE.txt':
            'd56bd4441b999b80c88df04faf0d8b3d7d3b2bd781cf91242c4188e8a6d0f8be',
        'notices/OpenBLAS-netlib-LAPACKE-LICENSE.txt':
            '871f415ebd2fd06c7ab8cc3c0016aa2d26b918622345116e2d0c740b688d4843',
        'notices/OpenBLAS-reference-LICENSE.txt': 'c1ceeff23f242ddac805ba9d332f58b559454ec00447e65540c0e818f7de69da',
        'notices/OpenFst-AUTHORS.txt': '43f2391d54a1b711ead93f27e1cbca4d38bf66de9aff05b4e00d957e3acac09a',
        'notices/OpenFst-COPYING.txt': 'dd0c6c9378a98b6a0e96b559b285c8506434fe2691eeeef151e8a8c1c492778e',
        'notices/Vosk-APACHE-2.0.txt': 'bb618af833c817ab01c1564bd3ec75ba4b4f9cf30910a4a2168e30a674ee8cc6',
        'notices/Vosk-bundled-SimpleJSON.h': '0f829ed9c5faed9067899fec4056ec361312e71c83db143da7146efc399dbd02',
    },
}

# Bundle layout of the YJ-013 build output.
LIBRARY = 'arm64-v8a/libvosk.so'
NOTICES = 'notices'
VOSK_NOTICE = 'notices/Vosk-APACHE-2.0.txt'
REQUIRED_NOTICE_PREFIXES = ('Vosk-', 'Kaldi-', 'OpenFst-', 'OpenBLAS-', 'CLAPACK-', 'Android-NDK-')
EVIDENCE = {'link_map_sha256': 'evidence/libvosk.link.map',
            'toolchain_evidence_sha256': 'evidence/toolchain-versions.txt'}
RECEIPT_KEYS = {'format', 'build_kind', 'source_repository', 'source_commit', 'source_sha256', 'abi', 'api',
                'library_sha256', 'library_bytes', 'ndk_revision', 'ndk_sha256', 'ndk_sha1', 'ndk_archive_bytes',
                'dependency_sources', 'notice_files', 'link_map_sha256', 'toolchain_evidence_sha256',
                'maven_native_reproduction', 'runtime_tested', 'publication_authorized', 'validation'}
VALIDATION_KEYS = {'api', 'declared_vosk_c_api_count', 'dynamic_dependencies', 'elf_class',
                   'exported_vosk_c_api_count', 'load_alignment_bytes', 'load_segments', 'machine',
                   'no_rpath_runpath_textrel', 'soname', 'strong_undefined_imports_resolved_in_api21',
                   'weak_import_note', 'weak_import_origin', 'weak_undefined_imports_missing_from_api21'}
# The one known gap of the reviewed build: an optional weak import from NDK compiler-rt builtins.
KNOWN_WEAK_MISSING = ['memfd_create']
ALLOWED_NEEDED = {'libc.so', 'libm.so', 'libdl.so', 'liblog.so'}
PRIVATE_PATHS = (b'/Users/', b'/home/', b'/root/')
ASSET_ROOT = 'vosk-native'

SAFE_PATH = re.compile(r'[A-Za-z0-9_.+-]+(/[A-Za-z0-9_.+-]+)*')
FLAT_NOTICE = re.compile(r'notices/[A-Za-z0-9_.+-]+')
HEX64 = re.compile(r'[0-9a-f]{64}')
NATIVE_DECL = re.compile(r'^\s*public\s+static\s+native\s+[\w.\[\]]+\s+(vosk_\w+)\s*\(', re.M)
# C calls that the wake path binds by name outside LibVosk.java (speech/.../vosk/WakeNatives.kt).
# The pinned C header must declare each with exactly this prototype, and the library must export it.
C_HEADER = 'src/vosk_api.h'
WAKE_C_DECLS = {
    'vosk_model_find_word': re.compile(
        r'^\s*int\s+vosk_model_find_word\s*\(\s*VoskModel\s*\*\s*\w*\s*,\s*const\s+char\s*\*\s*\w*\s*\)\s*;', re.M),
    'vosk_recognizer_result': re.compile(
        r'^\s*const\s+char\s*\*\s*vosk_recognizer_result\s*\(\s*VoskRecognizer\s*\*\s*\w*\s*\)\s*;', re.M),
}


class StageError(ValueError):
    pass


def digest(data):
    return hashlib.sha256(data).hexdigest()


def hex64(value, what):
    if not isinstance(value, str) or not HEX64.fullmatch(value):
        raise StageError(f'{what} must be a lowercase SHA-256')
    return value


def safe(rel):
    return isinstance(rel, str) and SAFE_PATH.fullmatch(rel) is not None and \
        all(part not in ('.', '..') for part in rel.split('/'))


# ----------------------------------------------------------------------------- source

def read_source(archive):
    """Returns ({java name: bytes}, COPYING bytes, [required export names]) of the pinned archive.

    The required exports are the JNA natives of LibVosk.java plus the wake C calls, whose exact
    prototypes the pinned C header must declare. The header is read only; it is not staged."""
    data = pathlib.Path(archive).read_bytes()
    if digest(data) != SOURCE_SHA:
        raise StageError('source archive hash mismatch')
    root = f'vosk-api-{COMMIT}/'
    wanted = {root + 'COPYING': 'COPYING', root + C_HEADER: C_HEADER}
    wanted.update({f'{root}android/lib/src/main/java/org/vosk/{n}.java': n + '.java' for n in JAVA_NAMES})
    found = {}
    with tarfile.open(fileobj=io.BytesIO(data), mode='r:gz') as tar:
        for member in tar.getmembers():
            if member.name not in wanted:
                continue
            if not member.isfile():
                raise StageError('source member is not a regular file: ' + member.name)
            if wanted[member.name] in found:
                raise StageError('duplicate source member: ' + member.name)
            found[wanted[member.name]] = tar.extractfile(member).read()
    missing = sorted(set(wanted.values()) - set(found))
    if missing:
        raise StageError('missing source member: ' + ', '.join(missing))
    copying = found.pop('COPYING')
    try:
        header = found.pop(C_HEADER).decode('utf-8')
    except UnicodeDecodeError:
        raise StageError(f'{C_HEADER} is not UTF-8') from None
    natives = NATIVE_DECL.findall(found['LibVosk.java'].decode('utf-8'))
    if not natives or len(set(natives)) != len(natives):
        raise StageError('cannot read the JNA natives of LibVosk.java')
    for name, decl in sorted(WAKE_C_DECLS.items()):
        if len(decl.findall(header)) != 1:
            raise StageError(f'{C_HEADER} does not declare the exact prototype of {name}')
    return found, copying, natives + [n for n in sorted(WAKE_C_DECLS) if n not in natives]


def source_files(archive):
    """Returns the files of the two source outputs: ({rel: bytes} Java, {rel: bytes} assets)."""
    java, copying, _ = read_source(archive)
    return ({f'org/vosk/{name}': content for name, content in java.items()},
            {'VOSK-LICENSE.txt': copying})


def source(archive, java_out, assets_out):
    stage('source', (archive,), (java_out, assets_out))


# ----------------------------------------------------------------------------- bundle files

def read_bundle_file(root, rel):
    """Reads root/rel. Rejects unsafe paths, symlinks in any component and non-regular files."""
    if not safe(rel):
        raise StageError(f'unsafe bundle path: {rel!r}')
    current = root
    for part in rel.split('/'):
        current = current / part
        try:
            mode = os.lstat(current).st_mode
        except FileNotFoundError:
            raise StageError(f'missing bundle file: {rel}') from None
        if stat.S_ISLNK(mode):
            raise StageError(f'symlink in bundle path: {rel}')
    if not stat.S_ISREG(mode):
        raise StageError(f'not a regular file: {rel}')
    fd = os.open(current, os.O_RDONLY | getattr(os, 'O_NOFOLLOW', 0))
    with os.fdopen(fd, 'rb') as f:
        return f.read()


def list_tree(root, rel):
    """Lists regular files under root/rel. Rejects symlinks and special files."""
    base = root / rel
    if os.path.islink(base) or not base.is_dir():
        raise StageError(f'missing bundle directory: {rel}')
    files = set()
    for dirpath, dirnames, filenames in os.walk(base, followlinks=False):
        for name in dirnames + filenames:
            p = pathlib.Path(dirpath) / name
            mode = os.lstat(p).st_mode
            if stat.S_ISLNK(mode):
                raise StageError(f'symlink in bundle: {p.relative_to(root)}')
            if stat.S_ISREG(mode):
                files.add(p.relative_to(base).as_posix())
            elif not stat.S_ISDIR(mode):
                raise StageError(f'special file in bundle: {p.relative_to(root)}')
    return files


# ----------------------------------------------------------------------------- receipt

def no_duplicates(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise StageError(f'duplicate receipt key: {key}')
        result[key] = value
    return result


def exact(value, expected, what):
    """Equal value and equal JSON type (so true is not 1)."""
    if type(value) is not type(expected) or value != expected:
        raise StageError(f'{what} mismatch: {value!r} != {expected!r}')


def read_receipt(data):
    try:
        record = json.loads(data.decode('utf-8'), object_pairs_hook=no_duplicates)
    except (UnicodeDecodeError, json.JSONDecodeError) as e:
        raise StageError(f'receipt is not JSON: {e}') from None
    if not isinstance(record, dict):
        raise StageError('receipt is not a JSON object')
    if set(record) != RECEIPT_KEYS:
        raise StageError('receipt keys differ: missing %s, unknown %s' % (
            sorted(RECEIPT_KEYS - set(record)), sorted(set(record) - RECEIPT_KEYS)))
    expect = {'format': 1, 'build_kind': 'own-source', 'source_repository': SOURCE_REPOSITORY,
              'source_commit': COMMIT, 'source_sha256': SOURCE_SHA, 'abi': ABI, 'api': API,
              'ndk_revision': NDK_REVISION, 'ndk_sha256': NDK_SHA256, 'ndk_sha1': NDK_SHA1,
              'ndk_archive_bytes': NDK_ARCHIVE_BYTES, 'maven_native_reproduction': False,
              'runtime_tested': False, 'publication_authorized': False}
    for key, value in expect.items():
        exact(record[key], value, f'receipt {key}')
    for key in ('library_sha256', 'link_map_sha256', 'toolchain_evidence_sha256'):
        hex64(record[key], f'receipt {key}')
        exact(record[key], REVIEWED[key], f'receipt {key} (reviewed lock)')
    exact(record['library_bytes'], REVIEWED['library_bytes'], 'receipt library_bytes (reviewed lock)')

    deps = record['dependency_sources']
    if not isinstance(deps, dict) or set(deps) != set(DEPENDENCIES):
        raise StageError('receipt dependency_sources must name exactly ' + ', '.join(sorted(DEPENDENCIES)))
    for name, (repository, commit, sha) in DEPENDENCIES.items():
        if deps[name] != {'commit': commit, 'repository': repository, 'source_sha256': sha}:
            raise StageError(f'receipt dependency_sources {name} mismatch')

    notices = record['notice_files']
    if not isinstance(notices, dict) or not notices:
        raise StageError('receipt notice_files must be a non-empty object')
    for rel, sha in notices.items():
        if not safe(rel) or not FLAT_NOTICE.fullmatch(rel):
            raise StageError(f'notice path is not a flat notices/ file: {rel!r}')
        hex64(sha, f'notice {rel}')
    for prefix in REQUIRED_NOTICE_PREFIXES:
        if not any(rel.startswith(NOTICES + '/' + prefix) for rel in notices):
            raise StageError(f'receipt lists no notice {prefix}*')
    if VOSK_NOTICE not in notices:
        raise StageError(f'receipt lists no notice {VOSK_NOTICE}')
    if notices != REVIEWED['notice_files']:
        raise StageError('receipt notice_files differ from the reviewed lock: %s' % sorted(
            set(notices.items()) ^ set(REVIEWED['notice_files'].items())))

    v = record['validation']
    if not isinstance(v, dict) or set(v) != VALIDATION_KEYS:
        raise StageError('receipt validation keys differ')
    for key, value in (('api', API), ('elf_class', 64), ('machine', 'AArch64'), ('load_alignment_bytes', 0x4000),
                       ('soname', 'libvosk.so'), ('no_rpath_runpath_textrel', True),
                       ('weak_undefined_imports_missing_from_api21', KNOWN_WEAK_MISSING)):
        exact(v[key], value, f'receipt validation {key}')
    deps = v['dynamic_dependencies']
    if not isinstance(deps, list) or not set(deps) <= ALLOWED_NEEDED or len(set(deps)) != len(deps):
        raise StageError('receipt validation dynamic_dependencies outside the allowlist')
    for key in ('declared_vosk_c_api_count', 'exported_vosk_c_api_count', 'load_segments',
                'strong_undefined_imports_resolved_in_api21'):
        if type(v[key]) is not int or v[key] <= 0:
            raise StageError(f'receipt validation {key} must be a positive integer')
    exact(v['exported_vosk_c_api_count'], v['declared_vosk_c_api_count'], 'receipt validation exported count')
    return record


# ----------------------------------------------------------------------------- ELF

def check_elf(data, natives):
    """Checks the ELF gates. Returns the DT_NEEDED list and the PT_LOAD count."""
    try:
        return _check_elf(data, natives)
    except (struct.error, IndexError, UnicodeDecodeError):
        raise StageError('truncated or malformed ELF') from None


def _cstr(table, offset):
    end = table.index(b'\0', offset)
    return table[offset:end].decode('ascii')


def _check_elf(data, natives):
    if len(data) < 64 or data[:6] != b'\x7fELF\x02\x01':
        raise StageError('native library is not ELF64 little endian')
    e_type, e_machine = struct.unpack_from('<HH', data, 16)
    if e_machine != 183:
        raise StageError('native library is not AArch64')
    if e_type != 3:
        raise StageError('native library is not a shared object')
    phoff, shoff = struct.unpack_from('<QQ', data, 32)
    phsize, phnum, shsize, shnum, shstrndx = struct.unpack_from('<HHHHH', data, 54)
    if phsize < 56 or not phnum or phoff + phsize * phnum > len(data):
        raise StageError('invalid program headers')
    if shsize < 64 or not shnum or shoff + shsize * shnum > len(data):
        raise StageError('invalid section headers')

    loads, stack, relro, notes = [], [], False, []
    for i in range(phnum):
        p_type, p_flags, p_offset = struct.unpack_from('<IIQ', data, phoff + i * phsize)
        p_filesz = struct.unpack_from('<Q', data, phoff + i * phsize + 32)[0]
        p_align = struct.unpack_from('<Q', data, phoff + i * phsize + 48)[0]
        if p_type == 1:
            loads.append(p_align)
        elif p_type == 4:
            if p_offset + p_filesz > len(data):
                raise StageError('invalid note segment')
            notes.append(data[p_offset:p_offset + p_filesz])
        elif p_type == 0x6474e551:
            stack.append(p_flags)
        elif p_type == 0x6474e552:
            relro = True
    if not loads or any(a != 0x4000 for a in loads):
        raise StageError('native library is not 16 KiB aligned')
    if len(stack) != 1 or stack[0] & 1:
        raise StageError('native library has no PT_GNU_STACK or an executable stack')
    if not relro:
        raise StageError('native library has no PT_GNU_RELRO')

    ident = []
    for blob in notes:
        pos = 0
        while pos + 12 <= len(blob):
            namesz, descsz, n_type = struct.unpack_from('<III', blob, pos)
            name_end = pos + 12 + namesz
            desc = pos + 12 + ((namesz + 3) & ~3)
            if desc + descsz > len(blob):
                raise StageError('invalid note')
            if blob[pos + 12:name_end] == b'Android\0' and n_type == 1:
                ident.append(blob[desc:desc + descsz])
            pos = desc + ((descsz + 3) & ~3)
    if len(ident) != 1 or len(ident[0]) < 132:
        raise StageError('native library has no NDK ABI note')
    api = struct.unpack_from('<i', ident[0], 0)[0]
    version = ident[0][4:68].split(b'\0')[0].decode('ascii')
    build = ident[0][68:132].split(b'\0')[0].decode('ascii')
    if (api, version, build) != (API, NDK_NOTE_VERSION, NDK_NOTE_BUILD):
        raise StageError(f'NDK ABI note mismatch: api={api} ndk={version} build={build}')

    sections = [struct.unpack_from('<IIQQQQIIQQ', data, shoff + i * shsize) for i in range(shnum)]

    def body(index):
        _, _, _, _, off, size, *_ = sections[index]
        if off + size > len(data):
            raise StageError('invalid section')
        return data[off:off + size]

    dynsym = [s for s in sections if s[1] == 11]
    dynamic = [s for s in sections if s[1] == 6]
    if len(dynsym) != 1 or len(dynamic) != 1:
        raise StageError('native library needs one .dynsym and one .dynamic')
    exported = set()
    symbols = body(sections.index(dynsym[0]))
    strings = body(dynsym[0][6])
    for pos in range(0, len(symbols) - 23, 24):
        st_name, st_info, st_other, st_shndx = struct.unpack_from('<IBBH', symbols, pos)
        if st_shndx != 0 and st_info >> 4 in (1, 2) and st_info & 0xf == 2 and st_other & 3 in (0, 3):
            exported.add(_cstr(strings, st_name))
    missing = sorted(set(natives) - exported)
    if missing:
        raise StageError('native library does not export: ' + ', '.join(missing))

    entries = body(sections.index(dynamic[0]))
    strings = body(dynamic[0][6])
    needed, soname = [], []
    for pos in range(0, len(entries) - 15, 16):
        tag, value = struct.unpack_from('<qQ', entries, pos)
        if tag == 0:
            break
        if tag == 1:
            needed.append(_cstr(strings, value))
        elif tag == 14:
            soname.append(_cstr(strings, value))
        elif tag in (15, 29):
            raise StageError('native library has DT_RPATH or DT_RUNPATH')
        elif tag == 22 or (tag == 30 and value & 4):
            raise StageError('native library has text relocations')
    if soname != ['libvosk.so']:
        raise StageError(f'native SONAME is {soname}')
    extra = sorted(set(needed) - ALLOWED_NEEDED)
    if extra:
        raise StageError('unexpected DT_NEEDED: ' + ', '.join(extra))
    for marker in PRIVATE_PATHS:
        if marker in data:
            raise StageError('native library contains a private host path')
    return {'needed': needed, 'load_segments': len(loads)}


# ----------------------------------------------------------------------------- native

def native(archive, receipt, receipt_sha, library_sha, jni_out, assets_out):
    stage('native', (archive, receipt, receipt_sha, library_sha), (jni_out, assets_out))


def native_files(archive, receipt, receipt_sha, library_sha):
    """Validates the bundle. Returns the files of the two native outputs: (jni, assets)."""
    hex64(receipt_sha, 'independent receipt SHA-256')
    hex64(library_sha, 'independent libvosk.so SHA-256')
    if receipt_sha != REVIEWED['receipt_sha256']:
        raise StageError('independent receipt SHA-256 is not the reviewed lock')
    if library_sha != REVIEWED['library_sha256']:
        raise StageError('independent libvosk.so SHA-256 is not the reviewed lock')
    _, copying, natives = read_source(archive)
    receipt = pathlib.Path(receipt)
    if receipt.is_symlink() or not receipt.is_file():
        raise StageError('missing receipt or receipt is a symlink')
    root = receipt.parent.resolve()
    receipt_bytes = read_bundle_file(root, receipt.name)
    if digest(receipt_bytes) != receipt_sha:
        raise StageError('receipt hash mismatch')
    record = read_receipt(receipt_bytes)

    library = read_bundle_file(root, LIBRARY)
    if digest(library) != library_sha:
        raise StageError('native hash mismatch')
    if record['library_sha256'] != library_sha:
        raise StageError('receipt library_sha256 mismatch')
    if len(library) != record['library_bytes']:
        raise StageError('native size mismatch')
    elf = check_elf(library, natives)
    validation = record['validation']
    if sorted(validation['dynamic_dependencies']) != sorted(elf['needed']):
        raise StageError('receipt validation dynamic_dependencies differ from the ELF')
    if validation['load_segments'] != elf['load_segments']:
        raise StageError('receipt validation load_segments differ from the ELF')

    listed = record['notice_files']
    present = {f'{NOTICES}/{rel}' for rel in list_tree(root, NOTICES)}
    if present != set(listed):
        raise StageError('notices/ differs from the receipt: unlisted %s, missing %s' % (
            sorted(present - set(listed)), sorted(set(listed) - present)))
    notices = {}
    for rel, sha in sorted(listed.items()):
        content = read_bundle_file(root, rel)
        if digest(content) != sha:
            raise StageError(f'notice hash mismatch: {rel}')
        notices[rel] = content
    if notices[VOSK_NOTICE] != copying:
        raise StageError(f'{VOSK_NOTICE} differs from the source archive COPYING')
    for key, rel in sorted(EVIDENCE.items()):
        if digest(read_bundle_file(root, rel)) != record[key]:
            raise StageError(f'evidence hash mismatch: {rel}')

    assets = {f'{ASSET_ROOT}/{rel}': content for rel, content in notices.items()}
    assets[f'{ASSET_ROOT}/receipt.json'] = receipt_bytes
    return {LIBRARY: library}, assets


# ----------------------------------------------------------------------------- outputs
#
# The outputs are caller paths, so every change is limited to files that this script can prove it
# wrote: the exact layout below. All checks of both outputs run before the first change. The
# changes then use directory descriptors opened without following symlinks, so a path swapped
# after the checks cannot redirect a removal or a write. Limits: see INTEGRATION.md, section 2.5.

O_DIR = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | getattr(os, 'O_CLOEXEC', 0)
O_NEW = os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW | getattr(os, 'O_CLOEXEC', 0)
MAX_SYSTEM_LINKS = 16
HERE = os.path.dirname(os.path.realpath(__file__))


def layouts(mode):
    """The exact layout that this script writes into each output: [(directories, files)]."""
    if mode == 'source':
        return [({'org', 'org/vosk'}, {f'org/vosk/{name}.java' for name in JAVA_NAMES}),
                (set(), {'VOSK-LICENSE.txt'})]
    return [({ABI}, {LIBRARY}),
            ({ASSET_ROOT, f'{ASSET_ROOT}/{NOTICES}'},
             {f'{ASSET_ROOT}/receipt.json'} | {f'{ASSET_ROOT}/{rel}' for rel in REVIEWED['notice_files']})]


def canonical_output(arg):
    """Returns (canonical absolute path, exists) of an output argument.

    Rejects an empty, relative or root path, '.' and '..' components, an output that is a symlink,
    and a symlink in an ancestor. The one exception is a root-owned symlink directly in / (system
    links such as /tmp and /var on macOS or /lib on Linux); its target is walked by the same rules.
    Every existing component must be a directory. Nothing is created.
    """
    if not isinstance(arg, str) or not arg or '\0' in arg:
        raise StageError('output path is empty')
    if not arg.startswith('/'):
        raise StageError(f'output path is not absolute: {arg!r}')
    parts = [part for part in arg.split('/') if part]
    if not parts:
        raise StageError('output path is the root directory')
    if any(part in ('.', '..') for part in parts):
        raise StageError(f'output path has a . or .. component: {arg!r}')
    pending, current, links = parts, '/', 0
    while pending:
        part = pending.pop(0)
        if part in ('', '.'):
            continue
        if part == '..':  # only from the target of a root-owned link; current has no symlink
            current = os.path.dirname(current)
            continue
        candidate = os.path.join(current, part)
        try:
            st = os.lstat(candidate)
        except FileNotFoundError:
            rest = [p for p in pending if p not in ('', '.')]
            if '..' in rest:
                raise StageError(f'output path has a .. component under a missing directory: {arg!r}') from None
            return os.path.join(candidate, *rest), False
        if stat.S_ISLNK(st.st_mode):
            if not pending:
                raise StageError(f'output is a symlink: {arg}')
            links += 1
            if current != '/' or st.st_uid != 0 or links > MAX_SYSTEM_LINKS:
                raise StageError(f'symlink in output path: {candidate}')
            target = os.readlink(candidate)
            if target.startswith('/'):
                current = '/'
            pending[:0] = target.split('/')
            continue
        if not stat.S_ISDIR(st.st_mode):
            raise StageError(f'output path component is not a directory: {candidate}')
        current = candidate
    return current, True


class Place:
    """A path with its name keys and (dev, inode) identities, itself first, then its ancestors."""

    def __init__(self, path):
        self.path = path
        self.keys, self.ids = [], []
        p = path
        while True:
            self.keys.append(unicodedata.normalize('NFC', p).casefold())
            try:
                st = os.stat(p)
                self.ids.append((st.st_dev, st.st_ino))
            except OSError:
                self.ids.append(None)
            parent = os.path.dirname(p)
            if parent == p:  # '/' (callers pass absolute paths)
                break
            p = parent

    def contains(self, other):
        """True if other is self or under self, by name (case and Unicode insensitive) or by inode."""
        return self.keys[0] in other.keys or (self.ids[0] is not None and self.ids[0] in other.ids)


def related(a, b):
    return a.contains(b) or b.contains(a)


def input_paths(mode, inputs):
    """The paths that no output may overlap: the archive, and the receipt and its bundle root."""
    paths = [os.path.realpath(inputs[0])]
    if mode == 'native':
        # The bundle root is the receipt's own directory, as native_files reads it; a receipt that
        # is a symlink fails there, but its target is protected here as well.
        paths += [os.path.realpath(inputs[1]), os.path.realpath(os.path.dirname(os.path.abspath(inputs[1])))]
    return paths


def walk(fd, layout, remove, prefix=''):
    """Returns the entries under the directory fd that are not in the layout. With remove, removes
    the layout files and then the layout directories that are empty. Never follows a symlink and
    never removes an entry outside the layout."""
    dirs, files = layout
    foreign = []
    for name in sorted(os.listdir(fd)):
        rel = prefix + name
        try:
            mode = os.stat(name, dir_fd=fd, follow_symlinks=False).st_mode
        except FileNotFoundError:
            continue
        if stat.S_ISDIR(mode) and rel in dirs:
            sub = os.open(name, O_DIR, dir_fd=fd)
            try:
                foreign += walk(sub, layout, remove, rel + '/')
            finally:
                os.close(sub)
            if remove:
                try:
                    os.rmdir(name, dir_fd=fd)
                except OSError as e:
                    if e.errno not in (errno.ENOTEMPTY, errno.EEXIST):
                        raise
        elif stat.S_ISREG(mode) and rel in files:
            if remove:
                os.unlink(name, dir_fd=fd)
        else:
            foreign.append(rel)
    return foreign


def open_dir(path, create):
    """Opens a canonical directory path one component at a time without following symlinks.
    With create, creates the missing components."""
    fd = os.open('/', O_DIR)
    try:
        for part in path.split('/')[1:]:
            try:
                child = os.open(part, O_DIR, dir_fd=fd)
            except FileNotFoundError:
                if not create:
                    raise
                try:
                    os.mkdir(part, 0o777, dir_fd=fd)
                except FileExistsError:
                    pass
                child = os.open(part, O_DIR, dir_fd=fd)
            os.close(fd)
            fd = child
    except OSError as e:
        os.close(fd)
        raise StageError(f'cannot open output {path} without following a symlink: {e.strerror}') from None
    return fd


def refuse_foreign(path, foreign):
    if foreign:
        shown = ', '.join(foreign[:5]) + (', ...' if len(foreign) > 5 else '')
        raise StageError(f'output {path} holds files that this stage did not write: {shown}. '
                         'Remove them or use an empty directory')


class Output:
    def __init__(self, path, identity, layout):
        self.path, self.identity, self.layout = path, identity, layout


def check_outputs(mode, inputs, outputs):
    """Checks both outputs before any change. Returns [Output]. Changes nothing."""
    plan, places = [], []
    protected = [Place(p) for p in input_paths(mode, inputs)]
    guarded = [Place(os.path.realpath(p)) for p in (os.getcwd(), os.path.expanduser('~'), HERE)]
    for arg, layout in zip(outputs, layouts(mode)):
        path, exists = canonical_output(os.fspath(arg))
        if path.count('/') < 2:
            raise StageError(f'output is a top-level directory: {path}')
        place = Place(path)
        for item in protected:
            if related(place, item):
                raise StageError(f'output {path} overlaps the input {item.path}')
        for item in guarded:
            if place.contains(item):
                raise StageError(f'output {path} contains {item.path}')
        for other in places:
            if related(place, other):
                raise StageError(f'output directories overlap: {other.path} and {path}')
        identity = None
        if exists:
            fd = open_dir(path, create=False)
            try:
                st = os.fstat(fd)
                identity = (st.st_dev, st.st_ino)
                refuse_foreign(path, walk(fd, layout, remove=False))
            finally:
                os.close(fd)
        places.append(place)
        plan.append(Output(path, identity, layout))
    return plan


def write_files(fd, files):
    for rel, data in sorted(files.items()):
        parts = rel.split('/')
        d = os.dup(fd)
        try:
            for part in parts[:-1]:
                try:
                    os.mkdir(part, 0o777, dir_fd=d)
                except FileExistsError:
                    pass
                child = os.open(part, O_DIR, dir_fd=d)
                os.close(d)
                d = child
            with os.fdopen(os.open(parts[-1], O_NEW, 0o666, dir_fd=d), 'wb') as f:
                f.write(data)
        finally:
            os.close(d)


def write_outputs(plan, build):
    """Removes the old layout files of both outputs, builds the new files and writes them. On any
    failure, removes the layout files again. The output directories themselves stay."""
    fds = []
    try:
        for out in plan:
            fd = open_dir(out.path, create=True)
            fds.append(fd)
            st = os.fstat(fd)
            if out.identity is not None and (st.st_dev, st.st_ino) != out.identity:
                raise StageError(f'output {out.path} changed after the check')
        for out, fd in zip(plan, fds):  # again on the descriptors, before the first removal
            refuse_foreign(out.path, walk(fd, out.layout, remove=False))
        try:
            for out, fd in zip(plan, fds):
                refuse_foreign(out.path, walk(fd, out.layout, remove=True))
            built = build()
            for out, files in zip(plan, built):
                if not set(files) <= out.layout[1]:
                    raise StageError(f'internal: files outside the layout of {out.path}')
            for fd, files in zip(fds, built):
                write_files(fd, files)
        except BaseException:
            for out, fd in zip(plan, fds):
                try:
                    walk(fd, out.layout, remove=True)
                except OSError:
                    pass  # the first error is the one to report
            raise
    finally:
        for fd in fds:
            os.close(fd)


def stage(mode, inputs, outputs):
    """Checks both outputs, then validates the inputs and writes the outputs."""
    plan = check_outputs(mode, inputs, outputs)
    build = source_files if mode == 'source' else native_files
    write_outputs(plan, lambda: build(*inputs))


# ----------------------------------------------------------------------------- CLI

def main(argv):
    modes = {'source': 3, 'native': 6}
    if not argv or argv[0] not in modes or len(argv) - 1 != modes[argv[0]]:
        sys.exit(__doc__)
    args = argv[1:]
    try:
        stage(argv[0], tuple(args[:-2]), tuple(args[-2:]))
    except (StageError, OSError) as e:
        sys.exit(f'Vosk {argv[0]} staging failed: {e}')


if __name__ == '__main__':
    main(sys.argv[1:])
