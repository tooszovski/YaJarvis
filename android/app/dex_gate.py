#!/usr/bin/env python3
import sys

SEAM = {'offline': b'Llocal/yajarvis/kotlin/app/OfflineRemoteFeatures;',
        'connected': b'Llocal/yajarvis/kotlin/app/ConnectedRemoteFeatures;'}
INTERFACE = b'Llocal/yajarvis/kotlin/app/RemoteFeatures;'
OFFLINE_FORBIDDEN = (b'Llocal/yajarvis/connected/', b'Llocal/yajarvis/credential/vault/',
                     b'Llocal/yajarvis/kotlin/app/remoteui/', b'Llocal/yajarvis/kotlin/app/ConnectedComposition')
REQUIRED_CONNECTED = tuple(x.encode() for x in (
    'Llocal/yajarvis/connected/session/ConnectedSession;',
    'Llocal/yajarvis/connected/state/ConnectedStateRepository;',
    'Llocal/yajarvis/connected/transport/BoundedTlsTransport;',
    'Llocal/yajarvis/connected/transport/HandshakeDiagnostic;',
    'Llocal/yajarvis/credential/vault/platform/LocalReadiness;',
    'Llocal/yajarvis/credential/vault/CredentialVault;',
    'Llocal/yajarvis/credential/vault/platform/AndroidCredentialVault;',
    'Llocal/yajarvis/kotlin/app/ConnectedComposition;',
    'Llocal/yajarvis/kotlin/app/remoteui/ConnectedSessionPageKt;',
))


def dex_problems(dex, variant):
    if variant not in SEAM:
        raise ValueError('Unknown variant')
    other = 'connected' if variant == 'offline' else 'offline'
    problems = []
    if not any(SEAM[variant] in d for d in dex):
        problems.append(f'Missing the {variant} remote seam class')
    if any(SEAM[other] in d for d in dex):
        problems.append(f'The {other} remote seam class is in the {variant} APK')
    if variant == 'offline' and any(prefix in d for prefix in OFFLINE_FORBIDDEN for d in dex):
        problems.append('A connected module class is in the APK')
    if variant == 'connected':
        for required in REQUIRED_CONNECTED:
            if not any(required in d for d in dex):
                problems.append(f'Missing connected class {required.decode()}')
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
        good = [interface, expected] + (list(REQUIRED_CONNECTED) if variant == "connected" else [])
        assert not dex_problems(good, variant)
        bad_cases = [[expected], [interface], good + [forbidden]]
        if variant == 'offline':
            bad_cases += [good + [prefix + b'Injected;'] for prefix in OFFLINE_FORBIDDEN]
        else:
            bad_cases += [[x for x in good if x != required] for required in REQUIRED_CONNECTED]
        for bad in bad_cases:
            assert dex_problems(bad, variant)
    print('DEX policy self-test: both variants passed')


if __name__ == '__main__':
    if sys.argv[1:] != ['--self-test']:
        sys.exit('usage: dex_gate.py --self-test')
    self_test()
