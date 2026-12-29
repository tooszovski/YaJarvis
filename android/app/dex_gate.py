#!/usr/bin/env python3
import sys

SEAM = {'offline': b'Llocal/yajarvis/kotlin/app/OfflineRemoteFeatures;',
        'connected': b'Llocal/yajarvis/kotlin/app/ConnectedRemoteFeatures;'}
INTERFACE = b'Llocal/yajarvis/kotlin/app/RemoteFeatures;'
CONNECTED_MODULES = b'Llocal/yajarvis/connected/'


def dex_problems(dex, variant):
    if variant not in SEAM:
        raise ValueError('Unknown variant')
    other = 'connected' if variant == 'offline' else 'offline'
    problems = []
    if not any(SEAM[variant] in d for d in dex):
        problems.append(f'Missing the {variant} remote seam class')
    if any(SEAM[other] in d for d in dex):
        problems.append(f'The {other} remote seam class is in the {variant} APK')
    if any(CONNECTED_MODULES in d for d in dex):
        problems.append('A connected module class is in the APK')
    if not any(INTERFACE in d for d in dex):
        problems.append('Missing the remote seam interface')
    return problems


def self_test():
    fixtures = {
        'offline': (b'Llocal/yajarvis/kotlin/app/OfflineRemoteFeatures;',
                    b'Llocal/yajarvis/kotlin/app/ConnectedRemoteFeatures;'),
        'connected': (b'Llocal/yajarvis/kotlin/app/ConnectedRemoteFeatures;',
                      b'Llocal/yajarvis/kotlin/app/OfflineRemoteFeatures;'),
    }
    for variant, (expected, forbidden) in fixtures.items():
        interface = b'Llocal/yajarvis/kotlin/app/RemoteFeatures;'
        good = [interface, expected]
        assert not dex_problems(good, variant)
        for bad in ([expected], [interface], good + [forbidden],
                    good + [b'Llocal/yajarvis/connected/Injected;']):
            assert dex_problems(bad, variant)
    print('DEX policy self-test: both variants passed')


if __name__ == '__main__':
    if sys.argv[1:] != ['--self-test']:
        sys.exit('usage: dex_gate.py --self-test')
    self_test()
