# LAN panel: open gates (YJ-122, YJ-132)

This module is the pure JVM core of the LAN settings panel: pairing, sessions, request rules and shared
admission. It has no listener, no TLS implementation and no platform code. The app does not depend on it.
**NO-GO to ship** until each gate below is closed with evidence.

## What the module proves (JVM tests, synthetic data)

- Disabled by default; only a local native call enables it; each enable and disable starts a new generation.
- One private IPv4 endpoint and one port; IPv6, loopback, wildcard and host names are refused.
- Local two-minute pairing window, one-use 8-digit code, one pending request, five failures per window,
  explicit local approval, match text, session issue only after approval.
- Exact `Host`, exact `Origin`, fetch metadata, marker header, CSRF token per session, exact routes and methods,
  one framing form, header and body limits, reported deadlines.
- Shared admission: four connections, one request per connection, ten requests per second, two mutations per
  second per session, one settings mutation slot for all sessions without a queue.
- Revocation, expiry, logout and disable end sessions at once; an admitted commit runs to its end and its reply
  is 410 `revoked`; nothing retries or reopens.
- Local approve and deny take the opaque `PairingHandle` of the shown pending request. A handle of another
  generation, window or request (after expiry, re-arm, disable and enable, deny, issue or a new client) changes
  nothing (`LanRaceTest`).
- Each gate operation of a request gets the admission ticket (generation, connection, window). A request that
  paused after admission gets 503 `lan_closed` or 403 `pairing_closed` before it changes a window, a failure
  count, a session or the mutation slot (`LanRaceTest`).
- A settings read or write reserves the contract of its session at admission and releases it in `finally`. A
  conflicting call of the same session gets 429 at once; no request waits for a contract lock or a store write.
  The gate lock is not held during a contract call (`LanRaceTest`, `LanAdmissionTest`).

## Open gates

| Gate | Owner | What must be shown |
|---|---|---|
| Real TLS | LAN / platform | An established TLS implementation terminates each connection. Only TLS 1.3. `TlsFacts` comes from the completed handshake, never from request data. No HTTP fallback and no plain listener. |
| Certificate provisioning and browser trust | LAN / platform | A usable, reviewed way for the owner's browser to trust the panel certificate without a warning bypass. The certificate id in `enable` is the fingerprint of that certificate. Certificate change calls `disable(CERTIFICATE_CHANGED)`. **Release blocker.** |
| Listener adapter | Platform | Binds exactly `LanEndpoint` (no wildcard, no port fallback, no discovery). Enforces header, body and deadline limits with its own timers while it reads, before it builds `LanRequest`. Writes `Content-Length` and closes each connection after one response. Calls `LanConnection.close()` on each end. |
| Lifecycle wiring | App | `disable` on local disable, on leaving the foreground LAN screen, on interface or address change, and before process stop. No automatic re-enable. |
| WebView coexistence | App / panel | The WebView panel session is closed while the LAN panel is enabled, or both use one admission control. The LAN admission covers LAN sessions only. |
| Entropy source | App | `LanEntropy` uses the cryptographically strong source of the platform. |
| LAN page assets | Panel UI | LAN-specific bundled `index.html`, `panel.css`, `panel.js`: same-origin `fetch` with `X-YaJarvis: 1` and the CSRF header, pairing UI with the match text, read after a lost reply, never an automatic resubmission. Not part of this module yet. |
| Native UI | App | Shows the code and the match text, approve and deny, the session list with revoke, and a disable control. Approve and deny pass the `PendingPairing.handle` of the request that the screen showed; the screen never reads `pendingPairing()` again at the tap. A refused handle refreshes the screen and approves nothing. |
| Device validation | Release | Exact source and APK identity, YaOS version, authorized YaOS Store path. Listener lifecycle, certificate trust, interface change and restoration of native services on the device. No root or ADB fallback. |

## Known limits of this core

- The deadlines and TLS facts are reports of the adapter. This module checks them but cannot measure them.
- A read of the session that holds the mutation slot gets 429 `mutation_busy`, and a read or write of a session
  with a read in flight gets 429 `session_busy`; the page reads again later and never resends a write by itself.
- A request admitted just before a local re-arm gets 403 `pairing_closed`; the browser enters the new code again.
- The tests are JVM tests on synthetic data with deterministic pause points. They do not prove the behaviour of a
  real listener, real TLS or a device.
- HSTS is not sent: browsers ignore it for IP-address hosts.
- The limits are proposed acceptance limits, not measured device capabilities.
