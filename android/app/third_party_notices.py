"""Supplemental third-party notices of the APK: generate from pinned sources, check pinned bytes.

Standard library only. Run with `python3 -I`.

  check-assets <assets dir> <inventory.json>
      Every pinned notice (PINNED and RUNTIME) in <assets dir> has the pinned SHA-256, and the
      inventory has its pinned SHA-256. :app:verifyThirdPartyNotices runs this before each build.
  check-apk <apk>
      Every pinned notice (PINNED and RUNTIME) is in the APK exactly once under assets/ with the
      pinned SHA-256 (verify-apk).
  generate <inventory.json> <jna libffi dir> <OpenBLAS.tar.gz> <Apache LICENSE-2.0.txt> <out dir>
      Rebuild the PINNED notices from the upstream sources and compare them with the pins. The
      libffi dir holds the raw files of JNA commit 3c493c1 (native/libffi/...), each checked by git
      blob SHA-1 and SHA-256. The archive is checked by SHA-256. Nothing is downloaded.
  generate-runtime <upstream dir> <out dir>
      Rebuild the RUNTIME notices from the raw upstream files and compare them with the pins.
      <upstream dir> holds each file of RUNTIME[*]['url'] under its base name: COPYING3,
      COPYING.RUNTIME, libgcc2.c, sync-cache.c, LICENSE.TXT (the decoded bytes of Gitiles
      `?format=TEXT`) and basic-filebuf.h (the raw member src/util/basic-filebuf.h of the pinned
      Kaldi source archive). Each file is checked by SHA-256 (and size, when listed). Each notice
      is the exact byte range [offset, offset + bytes) of its file; the range is checked first.

Both generators check every input, the set of names and every pin before the first write. Then
they write into <out dir>, which must be an absolute path to a new directory (its parent exists)
or to an empty directory. They never overwrite a file, never follow a symlink in <out dir> or its
ancestors (except a root-owned link directly in /, such as /tmp and /var on macOS), and create
each file with O_CREAT|O_EXCL|O_NOFOLLOW. On a failure they remove only the files that they
created; the directory stays. Copy the result into src/main/assets yourself and review the diff.

The notices hold the license texts, the leading copyright and permission comments of the source
files, and one trailing license comment (Kaldi basic-filebuf.h), byte for byte. They hold no other
source code. The inventory and the reasons are in
speech/NOTICES.md.
"""
import hashlib
import io
import json
import os
import pathlib
import re
import stat
import sys
import tarfile
import zipfile

# Pinned bytes of the supplemental notices (assets/<name> in the APK).
PINNED = {
    'libffi-LICENSE.txt': '2c9c2acb9743e6b007b91350475308aee44691d96aa20eacef8e199988c8c388',
    'libffi-NOTICES.txt': 'b6ef57e1c139a1a0807bb490c74aebb4d786dec4f05cce3d04a968d69d022dc6',
    'OpenBLAS-file-NOTICES.txt': 'a2895d17b5aecf730ca854428c04081c7bf5b2713a69aceed7a7ad230b231a91',
    'vosk-model-Apache-2.0.txt': 'cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30',
}
INVENTORY_SHA256 = '1eb9a1eaa6c0d1a5163c5aebb0bee61b8ddf6253ee799984ae1a4149df367590'

# Notices copied from upstream source files (YJ-019 and YJ-022, retrieved 2026-12-28): runtime
# libraries and one source supplement. The asset is bytes [offset, offset + bytes) of the upstream
# file. A whole-file notice (header_only False) has offset 0 and the complete file. A part
# (header_only True) is a strict part of the file: the leading copyright and license comment
# (offset 0), or an exact slice at a nonzero offset (the Kaldi entry). source_sha256 is the SHA-256
# of the complete upstream file; source_bytes, when listed, is its size.
# GCC_SNAPSHOT is the Android GCC commit of branch ndk-r12-release whose BASE-VER and DATESTAMP match
# the `GCC: (GNU) 4.9.x 20150123 (prerelease)` string of the JNA binary. It is a compatible source
# reference for the license texts. It is NOT proven to be the commit that compiled libjnidispatch.so.
# LLVM_COMMIT is the toolchain commit of NDK 28.2.13676358 that built libvosk.so.
# KALDI_COMMIT and KALDI_ARCHIVE_SHA256 are the Kaldi source lock of the libvosk.so build
# (speech/stage_vosk.py DEPENDENCIES); the upstream file is member src/util/basic-filebuf.h of it.
GCC_SNAPSHOT = '3791dafeb2d58bc6c45753f4cdf0fa5431963cfa'
LLVM_COMMIT = '97a699bf4812a18fb657c2779f5296a4ab2694d2'
KALDI_COMMIT = '8b7fecf92b329b7253d9d1cd97898c8b13f9aef3'
KALDI_ARCHIVE_SHA256 = '7c2049449ccca915080e6516148b7cf68ee095c51274717b3b4de64f1395dfb4'
_GCC = f'https://android.googlesource.com/toolchain/gcc/+/{GCC_SNAPSHOT}/gcc-4.9/'
_LLVM = f'https://android.googlesource.com/toolchain/llvm-project/+/{LLVM_COMMIT}/'
_KALDI = f'https://github.com/alphacep/kaldi/blob/{KALDI_COMMIT}/'
RUNTIME = {
    'GCC-COPYING3.txt': {
        'url': _GCC + 'COPYING3', 'header_only': False, 'offset': 0, 'bytes': 35147,
        'source_sha256': '8ceb4b9ee5adedde47b31e975c1d90c73ad27b6b165a1dcd80c7c545eb65b903',
        'sha256': '8ceb4b9ee5adedde47b31e975c1d90c73ad27b6b165a1dcd80c7c545eb65b903'},
    'GCC-COPYING.RUNTIME.txt': {
        'url': _GCC + 'COPYING.RUNTIME', 'header_only': False, 'offset': 0, 'bytes': 3324,
        'source_sha256': '9d6b43ce4d8de0c878bf16b54d8e7a10d9bd42b75178153e3af6a815bdc90f74',
        'sha256': '9d6b43ce4d8de0c878bf16b54d8e7a10d9bd42b75178153e3af6a815bdc90f74'},
    'GCC-libgcc2-NOTICE.txt': {
        'url': _GCC + 'libgcc/libgcc2.c', 'header_only': True, 'offset': 0, 'bytes': 1057,
        'source_sha256': '1543b5b4e9e0b927161052ead773aa1a28fbeb8a49451caead4e1f5cb3536c9f',
        'sha256': '44379813010452ab7f31c1b5037aa1146312e65ab5312e502b105c4f751ca552'},
    'GCC-aarch64-sync-cache-NOTICE.txt': {
        'url': _GCC + 'libgcc/config/aarch64/sync-cache.c', 'header_only': True, 'offset': 0, 'bytes': 1031,
        'source_sha256': '51595a5e6c3f650635fbc80b172900a75539220da6a93a78a0373c93a7118c63',
        'sha256': '30164d6effca537d2babe9400c76931eb4b55406c25caedfca2b62fb0683ed32'},
    'LLVM-libunwind-LICENSE.txt': {
        'url': _LLVM + 'libunwind/LICENSE.TXT', 'header_only': False, 'offset': 0, 'bytes': 16706,
        'source_sha256': 'b5efebcaca80879234098e52d1725e6d9eb8fb96a19fce625d39184b705f7b6d',
        'sha256': 'b5efebcaca80879234098e52d1725e6d9eb8fb96a19fce625d39184b705f7b6d'},
    # Lines 791-994 of basic-filebuf.h: the trailing libc++ license comment (dual MIT and
    # University of Illinois/NCSA, with the embedded CREDITS.TXT). kaldi::basic_filebuf is in
    # kaldi-util.a(kaldi-io.o) of the libvosk.so link map.
    'Kaldi-basic-filebuf-NOTICES.txt': {
        'url': _KALDI + 'src/util/basic-filebuf.h', 'archive_sha256': KALDI_ARCHIVE_SHA256,
        'header_only': True, 'offset': 28759, 'bytes': 6806, 'source_bytes': 35565,
        'source_sha256': '5c658e1fdb4daad232b54845698481c3ed4cf80294b80b1fa9d9cbe2fc644774',
        'sha256': '863c64dbf069746a29fc12a7da8ef731e0df73325d09197ef22b40918d0e586c'},
}
RULE = '-' * 72


class NoticeError(Exception):
    pass


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def git_blob(data):
    return hashlib.sha1(b'blob %d\0' % len(data) + data).hexdigest()


def checked(data, entry, what):
    """Return data if its size and SHA-256 (and git blob, when listed) equal the entry."""
    if len(data) != entry['bytes'] or sha256(data) != entry['sha256']:
        raise NoticeError(f'{what}: size or SHA-256 differs from the inventory')
    if 'git_blob' in entry and git_blob(data) != entry['git_blob']:
        raise NoticeError(f'{what}: git blob differs from the inventory')
    return data


def excerpt(data, entry):
    part = data[:entry['excerpt_bytes']]
    if sha256(part) != entry['excerpt_sha256']:
        raise NoticeError(f'{entry["path"]}: excerpt SHA-256 differs from the inventory')
    return part


def section(head, body):
    return f'{RULE}\n{head}\n{RULE}\n'.encode() + body + (b'' if body.endswith(b'\n') else b'\n') + b'\n'


def render_libffi(inv, read):
    """read(path) returns the raw bytes of a file below the JNA repository root."""
    files = inv['files']
    out = io.BytesIO()
    out.write((
        'libffi copyright and permission notices\n\n'
        f'Component: {inv["component"]}, SHA-256 {inv["binary_sha256"]}.\n'
        f'Source: {inv["repository"]}, tag {inv["tag"]}, commit {inv["commit"]},\n'
        f'directory native/libffi; {inv["source_version"]}.\n'
        'The binary is the published JNA build. It is not rebuilt from this source.\n'
        'The complete libffi LICENSE file is in libffi-LICENSE.txt.\n\n'
        'Each section holds the leading bytes of one source file without change: the\n'
        'copyright and permission comment. For src/dlmalloc.c it holds the public-domain\n'
        'statement only (lines 1-5). The head of each section gives the path, the number\n'
        'of bytes, and the SHA-256 and git blob SHA-1 of the complete source file.\n\n'
    ).encode())
    for entry in files:
        data = checked(read(entry['path']), entry, entry['path'])
        out.write(section(f'{entry["path"]}: first {entry["excerpt_bytes"]} bytes of {entry["bytes"]}\n'
                          f'SHA-256 {entry["sha256"]}, git blob {entry["git_blob"]}', excerpt(data, entry)))
    return out.getvalue()


def render_openblas(inv, read):
    """read(path) returns the raw bytes of a file below the OpenBLAS archive root."""
    groups = {}
    without = []
    for entry in inv['files']:
        data = checked(read(entry['path']), entry, entry['path'])
        if entry['excerpt_bytes']:
            groups.setdefault(excerpt(data, entry), []).append(entry)
        else:
            without.append(entry['path'])
    ordered = sorted(groups.items(), key=lambda kv: kv[1][0]['path'])
    out = io.BytesIO()
    out.write((
        'OpenBLAS file-level copyright notices\n\n'
        f'Component: {inv["component"]}.\n'
        f'Source: {inv["repository"]}, commit {inv["commit"]},\n'
        f'archive SHA-256 {inv["archive_sha256"]}.\n'
        'The project-level texts are in vosk-native/notices/OpenBLAS-*.txt.\n\n'
        f'Scope: the {inv["linked_members"]} members of libopenblas.a in the link map of libvosk.so,\n'
        'their source files from the build log, and every file that these sources reach\n'
        f'with #include "..." ({len(inv["files"])} files). The include list is textual: it also has\n'
        'headers that #if excludes on arm64, so it can list more files than the compiler read.\n\n'
        'Each section holds a leading comment block without change, the same bytes as at\n'
        'the start of each file listed under it. The list gives the SHA-256 of each\n'
        'complete file and the archive members compiled from it.\n\n'
    ).encode())
    for number, (body, entries) in enumerate(ordered, 1):
        lines = [f'Notice {number} of {len(ordered)}: {len(body)} bytes, SHA-256 {sha256(body)}']
        out.write(section(lines[0], body))
        out.write(b'Applies to:\n')
        for entry in entries:
            built = ', '.join(entry['compiled_as']) if entry['compiled_as'] else 'included only'
            out.write(f'  {entry["path"]}\n    SHA-256 {entry["sha256"]}; {built}\n'.encode())
        out.write(b'\n')
    out.write(f'{RULE}\nFiles in the scope that hold no copyright or license comment:\n{RULE}\n'.encode())
    for path in without:
        out.write(f'  {path}\n'.encode())
    return out.getvalue()


def render(inventory_path, libffi_dir, openblas_tar, apache_txt):
    """Build the PINNED notices from the sources and return {name: bytes}. Reads only; writes nothing."""
    inventory = json.loads(pathlib.Path(inventory_path).read_bytes())
    libffi = inventory['libffi']
    blas = inventory['OpenBLAS']
    root = pathlib.Path(libffi_dir)

    def read_libffi(path):
        p = root / path
        if p.is_symlink() or not p.is_file():
            raise NoticeError(f'{path}: missing libffi source file')
        return p.read_bytes()

    archive = pathlib.Path(openblas_tar).read_bytes()
    if sha256(archive) != blas['archive_sha256']:
        raise NoticeError('OpenBLAS archive SHA-256 differs from the inventory')
    with tarfile.open(fileobj=io.BytesIO(archive), mode='r:gz') as tar:
        members = {m.name: m for m in tar.getmembers()}

        def read_blas(path):
            m = members.get(blas['archive_root'] + path)
            if m is None or not m.isfile():
                raise NoticeError(f'{path}: missing OpenBLAS source file')
            return tar.extractfile(m).read()

        outputs = {
            'libffi-LICENSE.txt': checked(read_libffi(libffi['license']['path']), libffi['license'], 'LICENSE'),
            'libffi-NOTICES.txt': render_libffi(libffi, read_libffi),
            'OpenBLAS-file-NOTICES.txt': render_openblas(blas, read_blas),
            'vosk-model-Apache-2.0.txt': pathlib.Path(apache_txt).read_bytes(),
        }
    return outputs


def verify(outputs, pins, what):
    """Raise unless the names of outputs equal the names of pins and every SHA-256 equals its pin."""
    if set(outputs) != set(pins):
        raise NoticeError(f'{what} differ from the pinned names: generated {sorted(outputs)}, '
                          f'pinned {sorted(pins)}')
    differ = sorted(name for name, data in outputs.items() if sha256(data) != pins[name])
    if differ:
        raise NoticeError(f'{what} differ from the pins: ' + ', '.join(
            f'{n} {sha256(outputs[n])}' for n in differ))


def generate(inventory_path, libffi_dir, openblas_tar, apache_txt, out_dir, pinned=None):
    """Render the PINNED notices, compare them with the pins, then write them into a fresh out_dir."""
    pinned = PINNED if pinned is None else pinned
    outputs = render(inventory_path, libffi_dir, openblas_tar, apache_txt)
    verify(outputs, pinned, 'generated notices')
    write_fresh(out_dir, outputs)
    return outputs


def upstream_name(entry):
    return entry['url'].rsplit('/', 1)[1]


def notice_range(source, entry, size):
    """Return (start, end) of the notice in an upstream file of `size` bytes, or raise."""
    offset, length = entry['offset'], entry['bytes']
    if type(offset) is not int or type(length) is not int or offset < 0 or length <= 0:
        raise NoticeError(f'{source}: invalid notice range (offset {offset!r}, bytes {length!r})')
    if 'source_bytes' in entry and size != entry['source_bytes']:
        raise NoticeError(f'{source}: size {size} differs from the inventory ({entry["source_bytes"]} bytes)')
    if not entry['header_only'] and (offset != 0 or length != size):
        raise NoticeError(f'{source}: a whole-file notice must hold the complete file')
    if offset + length > size:
        raise NoticeError(f'{source}: shorter than the pinned notice (bytes {offset} to '
                          f'{offset + length} of {size})')
    if entry['header_only'] and length == size:
        raise NoticeError(f'{source}: a part notice must be a strict part of the file')
    return offset, offset + length


def render_runtime(upstream_dir, runtime=None):
    """Cut the RUNTIME notices from the raw upstream files and return {name: bytes}. Writes nothing."""
    runtime = RUNTIME if runtime is None else runtime
    outputs = {}
    for name, entry in sorted(runtime.items()):
        source = upstream_name(entry)
        p = pathlib.Path(upstream_dir) / source
        if p.is_symlink() or not p.is_file():
            raise NoticeError(f'{source}: missing upstream file ({entry["url"]})')
        data = p.read_bytes()
        if sha256(data) != entry['source_sha256']:
            raise NoticeError(f'{source}: SHA-256 differs from {entry["url"]}')
        start, end = notice_range(source, entry, len(data))
        outputs[name] = data[start:end]
    return outputs


def generate_runtime(upstream_dir, out_dir, runtime=None):
    """Render the RUNTIME notices, compare them with the pins, then write them into a fresh out_dir."""
    runtime = RUNTIME if runtime is None else runtime
    outputs = render_runtime(upstream_dir, runtime)
    verify(outputs, {name: entry['sha256'] for name, entry in runtime.items()}, 'generated runtime notices')
    write_fresh(out_dir, outputs)
    return outputs


# ----------------------------------------------------------------------------- output
# The generators never overwrite and never follow a symlink in the output path. The output is a
# directory that does not exist yet (its parent must exist) or an empty directory. Every file is
# created with O_CREAT|O_EXCL|O_NOFOLLOW through descriptors opened without following symlinks.

O_DIR = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | getattr(os, 'O_CLOEXEC', 0)
O_NEW = os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW | getattr(os, 'O_CLOEXEC', 0)
MAX_SYSTEM_LINKS = 16
SAFE_NAME = re.compile(r'[A-Za-z0-9][A-Za-z0-9._-]*\Z')


def output_path(arg):
    """Return (canonical absolute path, exists) of an output argument. Creates nothing.

    Rejects an empty or relative path, '/', '.' and '..' components, an output that is a symlink
    or not a directory, and a symlink in an ancestor. The one exception is a root-owned symlink
    directly in / (system links such as /tmp and /var on macOS); its target is walked by the same
    rules. A missing output needs an existing parent directory.
    """
    arg = os.fspath(arg)
    if not isinstance(arg, str) or not arg or '\0' in arg:
        raise NoticeError('output path is empty')
    if not arg.startswith('/'):
        raise NoticeError(f'output path is not absolute: {arg!r}')
    parts = [part for part in arg.split('/') if part]
    if not parts:
        raise NoticeError('output path is the root directory')
    if any(part in ('.', '..') for part in parts):
        raise NoticeError(f'output path has a . or .. component: {arg!r}')
    pending, current, links = parts, '/', 0
    while pending:
        part = pending.pop(0)
        if part in ('', '.'):
            continue
        if part == '..':  # only from the target of a root-owned link in /
            current = os.path.dirname(current)
            continue
        candidate = os.path.join(current, part)
        try:
            st = os.lstat(candidate)
        except FileNotFoundError:
            if any(p not in ('', '.') for p in pending):
                raise NoticeError(f'output parent directory does not exist: {candidate}') from None
            return candidate, False
        if stat.S_ISLNK(st.st_mode):
            if not pending:
                raise NoticeError(f'output is a symlink: {arg}')
            links += 1
            if current != '/' or st.st_uid != 0 or links > MAX_SYSTEM_LINKS:
                raise NoticeError(f'symlink in output path: {candidate}')
            target = os.readlink(candidate)
            if target.startswith('/'):
                current = '/'
            pending[:0] = target.split('/')
            continue
        if not stat.S_ISDIR(st.st_mode):
            raise NoticeError(f'output path component is not a directory: {candidate}')
        current = candidate
    if current == '/':
        raise NoticeError('output path is the root directory')
    return current, True


def open_dir(path):
    """Open an existing canonical directory one component at a time without following symlinks."""
    fd = os.open('/', O_DIR)
    try:
        for part in [p for p in path.split('/') if p]:
            child = os.open(part, O_DIR, dir_fd=fd)
            os.close(fd)
            fd = child
    except OSError as e:
        os.close(fd)
        raise NoticeError(f'cannot open {path} without following a symlink: {e.strerror}') from None
    return fd


def write_fresh(out_dir, outputs):
    """Write outputs ({name: bytes}) into out_dir, a new or empty directory. Never overwrites.

    All names and the output path are checked before the first change. On a failure, only the
    files that this call created (same device and inode) are removed; the directory stays.
    """
    known = set(PINNED) | set(RUNTIME)
    for name in outputs:
        if not isinstance(name, str) or not SAFE_NAME.match(name) or name not in known:
            raise NoticeError(f'unsafe or unknown notice name: {name!r}')
    path, exists = output_path(out_dir)
    parent, leaf = os.path.split(path)
    pfd = open_dir(parent)
    try:
        if not exists:
            try:
                os.mkdir(leaf, 0o777, dir_fd=pfd)
            except FileExistsError:
                pass  # created by someone else after the check; it must still be an empty directory
        try:
            fd = os.open(leaf, O_DIR, dir_fd=pfd)
        except OSError as e:
            raise NoticeError(f'cannot open output {path} without following a symlink: {e.strerror}') from None
    finally:
        os.close(pfd)
    created = []
    try:
        if os.listdir(fd):
            raise NoticeError(f'output {path} is not empty: use a new or empty directory')
        for name, data in sorted(outputs.items()):
            try:
                f = os.open(name, O_NEW, 0o666, dir_fd=fd)
            except FileExistsError:
                raise NoticeError(f'output {path}/{name} appeared during the run; it was not changed') from None
            st = os.fstat(f)
            created.append((name, (st.st_dev, st.st_ino)))
            with os.fdopen(f, 'wb') as out:
                out.write(data)
    except BaseException:
        left = []
        for name, identity in created:
            try:
                st = os.stat(name, dir_fd=fd, follow_symlinks=False)
                if (st.st_dev, st.st_ino) == identity:
                    os.unlink(name, dir_fd=fd)
                    continue
            except OSError:
                pass
            left.append(name)
        if left:
            print(f'third-party notices: incomplete output left in {path}: {", ".join(left)}; '
                  'do not use it', file=sys.stderr)
        raise
    finally:
        os.close(fd)


def all_pins(pinned=None, runtime=None):
    """Asset name -> SHA-256 of every packaged supplemental notice (generated and runtime)."""
    pinned = PINNED if pinned is None else pinned
    runtime = RUNTIME if runtime is None else runtime
    if set(pinned) & set(runtime):
        raise NoticeError('a notice is pinned twice')
    return pinned | {name: entry['sha256'] for name, entry in runtime.items()}


def check_assets(assets_dir, inventory_path, pinned=None, inventory_sha256=None, runtime=None):
    pins = all_pins(pinned, runtime)
    inventory_sha256 = INVENTORY_SHA256 if inventory_sha256 is None else inventory_sha256
    inventory = pathlib.Path(inventory_path)
    if not inventory.is_file() or sha256(inventory.read_bytes()) != inventory_sha256:
        raise NoticeError('third-party-notices.json is missing or differs from the pin')
    for name, digest in sorted(pins.items()):
        p = pathlib.Path(assets_dir) / name
        if p.is_symlink() or not p.is_file():
            raise NoticeError(f'missing notice {name}')
        if sha256(p.read_bytes()) != digest:
            raise NoticeError(f'changed notice {name}')


def check_apk(apk, pinned=None, runtime=None):
    pins = all_pins(pinned, runtime)
    with zipfile.ZipFile(apk) as z:
        names = z.namelist()
        for name, digest in sorted(pins.items()):
            entry = 'assets/' + name
            count = names.count(entry)
            if count == 0:
                raise NoticeError(f'missing notice {entry}')
            # zipfile reads the last of equal names; a reader can take the first.
            if count > 1:
                raise NoticeError(f'duplicate notice {entry}')
            if sha256(z.read(entry)) != digest:
                raise NoticeError(f'changed notice {entry}')


def main(argv):
    try:
        if len(argv) == 3 and argv[0] == 'check-assets':
            check_assets(argv[1], argv[2])
        elif len(argv) == 2 and argv[0] == 'check-apk':
            check_apk(argv[1])
        elif len(argv) == 6 and argv[0] == 'generate':
            generate(*argv[1:])
        elif len(argv) == 3 and argv[0] == 'generate-runtime':
            generate_runtime(*argv[1:])
        else:
            print(__doc__, file=sys.stderr)
            return 2
    except (NoticeError, OSError, KeyError, ValueError, tarfile.TarError, zipfile.BadZipFile) as e:
        print(f'third-party notices: {e}', file=sys.stderr)
        return 1
    count = {'generate': len(PINNED), 'generate-runtime': len(RUNTIME)}.get(argv[0], len(all_pins()))
    print(f'third-party notices: {argv[0]} OK ({count} notices)')
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
