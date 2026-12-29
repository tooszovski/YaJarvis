#!/usr/bin/env python3
"""Run in a clean checkout: python3 android/app/test_clean_classpath_order.py /absolute/path/to/gradle"""
import pathlib
import re
import subprocess
import sys

if len(sys.argv) != 2:
    sys.exit(__doc__)
android = pathlib.Path(__file__).resolve().parents[1]
modules = ('app', 'audio', 'domain', 'native-integration', 'panel', 'remote-contract', 'speech')
existing = [str(android / name / 'build') for name in modules if (android / name / 'build').exists()]
if existing:
    sys.exit('Use a clean checkout without module build directories: ' + ', '.join(existing))
command = [sys.argv[1], '--offline', '--no-daemon', '--no-build-cache', '--no-parallel', '--console=plain',
           '-Pyajarvis.connected=true', ':app:verifyClasspathIsolation']
result = subprocess.run(command, cwd=android, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
print(result.stdout, end='')
if result.returncode:
    sys.exit(result.returncode)
lines = result.stdout.splitlines()
def task_index(path):
    matches = [i for i, line in enumerate(lines) if re.fullmatch(r'> Task ' + re.escape(path), line.strip())]
    if len(matches) != 1:
        sys.exit(f'Expected exactly one executed {path} task, found {len(matches)}')
    return matches[0]
check_index = task_index(':app:verifyClasspathIsolation')
for module in ('domain', 'native-integration'):
    if task_index(f':{module}:jar') >= check_index:
        sys.exit(f'{module}:jar did not precede verifyClasspathIsolation')
    if not (android / module / 'build/libs' / f'{module}.jar').is_file():
        sys.exit(f'{module} jar missing after build')
if 'verifyClasspathIsolation connected: 2 classpaths' not in result.stdout:
    sys.exit('Classpath verification did not report success')
print('Clean app producer ordering passed')
