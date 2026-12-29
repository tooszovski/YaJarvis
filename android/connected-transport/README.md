# :connected-transport (YJ-173)

The bounded TLS transport of the connected build: plan YJ-111, task C4, decision D1. It implements `RemoteTransport` of `:remote-contract` for the five closed routes. It sends one request on one new connection, with no retry, redirect, proxy, cookie, compression or free URL.

**Status: source only. NO-GO for runtime.** No app module depends on this module. No test resolves a name, reads a real credential or calls `PlatformTls.kt`. Only the T2 loopback test opens connections, to 127.0.0.1 only, through a test-only adapter. The `TRANSPORT` runtime gate (YJ-111 D6) stays false until gates G2 (T3 emulator TLS cases still open) and G4–G7 pass. Nothing here proves that a provider accepts a request, or that TLS works on a device.

## Layout

| File | Content |
|---|---|
| `TransportPorts.kt` | Narrow ports: `CredentialLeases`/`CredentialLease` (exact slot and generation, a value copy only into a buffer of the transport), `SecureChannelFactory`/`SecureChannel` (resolve, connect, handshake, read, write as separate steps), `TlsFacts`, `PhaseTimeoutException`, `Watchdog`/`WatchGuard` |
| `RouteTable.kt` | `RouteTable`: the five reviewed routes (host, method, path form, auth scheme, slot, budget, body form). `RequestHead`: the F8 head in RAM without the credential, 8 KiB limit |
| `BoundedTlsTransport.kt` | The engine: the send order below, the watchdog guard, the erasure of buffers |
| `HttpResponseReader.kt` | A strict bounded HTTP/1.1 reader of one answer |
| `PollingWatchdog.kt` | The real watchdog: one daemon thread that polls every 25 ms. Its abort closes only the plain connection. Run by the T2 loopback test |
| `PlatformTls.kt` | The real channel: `Socket(Proxy.NO_PROXY)`, `SSLSocket` with a new `SSLContext` with platform defaults, SNI, `endpointIdentificationAlgorithm = "HTTPS"`, TLS 1.3/1.2, ALPN `http/1.1`, and a `HostnameCheck` after the handshake. **The only file with `java.net`, `javax.net` or `Socket`.** Source only |

## Send order of one `execute`

1. Route table and head check. A mismatch is `ROUTE_REFUSED, false`. No port is called.
2. Cancel, deadline (the smaller of `remainingMillis` and `budget.totalMillis`) and permit revoke are checked. Then comes `leaseIfGeneration(slot, generation)`. A null or an exception is `CREDENTIAL_CHANGED, false`, and no connection is opened.
3. Resolve (first address), connect (port 443, no proxy) and handshake. These steps share the connect budget (5 s). A failure is `CONNECT` or `TLS`, `false`. A platform timeout is `TIMEOUT, false`.
4. The handshake facts must show TLS 1.3 or 1.2, ALPN `http/1.1` or none, at least one peer certificate and a positive host name check. If not, the result is `TLS, false`, and the lease is not read.
5. Only now the lease copies the value, after the last header line. The value must be bytes 0x21..0x7E, 1..4096. If not, the buffer is erased and the result is `CREDENTIAL_CHANGED, false`. The lease is closed.
6. `permit.consume()` is called exactly once, immediately before the first byte. A false result is `ADMISSION_REVOKED, false`.
7. One `write` sends head, credential header (last), empty line and body. The buffer is erased.
8. One answer is read (see below). The connection is closed on each path: after the watch stops, the attempt thread calls `SecureChannel.release()`. `PlatformTlsChannel` closes the plain socket first in `close()` (the watchdog path, which never touches the `SSLSocket`, because its close can wait for a lock that a blocked step holds). `release()` closes the plain socket again and only then the `SSLSocket`.

Before step 6, each failure is `mayHaveBeenSent = false`. From step 6 on, each failure is `mayHaveBeenSent = true`, and a cancel only stops the wait. The watchdog closes the channel on cancel, at the deadline, at the connect deadline during step 3, and on a permit revoke before step 6. It reads the permit before the commit flag. The flag is set before the consume, so a consumed permit never reads as a revoke.

A `Response` is an HTTP answer only. The codecs of `:remote-contract` decide whether a scenario was accepted or an AI text is usable. No header, reason phrase, exception or error text leaves the transport: `Halt` and `PhaseTimeoutException` carry no message.

## HTTP/1.1 answer rules

- Status line `HTTP/1.1 SSS[ reason]`. HTTP/1.0, any other version and each 1xx answer give `PROTOCOL`. A 3xx answer gives `REDIRECT_REFUSED`, and its body is not read.
- Head limit: 16 KiB including line ends, and 64 fields. Each line ends with CR LF. These give `PROTOCOL`: a bare LF or CR, an obs-fold line, a space before the colon, a field name that is not a token, a control character in a value.
- Body framing: exactly one `Content-Length` (digits only, at most 10), or `Transfer-Encoding: chunked` alone. These give `PROTOCOL`: both framing forms, a second `Content-Length` (also with the same value), another or a listed transfer coding, no length at all. A 204 answer has no body.
- `Content-Encoding`: absent or `identity`. Any other value gives `COMPRESSED_REFUSED`, and the body is not read.
- Chunked: hex size only (no extension, at most 8 digits), CR LF after each chunk, no trailer field, at most 8192 chunks.
- Body limit: `budget.maxResponseBytes`. A size at the limit passes. One byte more fails before the bytes are stored (`BODY_TOO_LARGE`).
- One-byte reads work. More than 64 zero-progress reads in a row give `CONNECTION_LOST`. A truncated answer gives `CONNECTION_LOST`. Bytes after the framed body are not read.

## Tests (T1, synthetic JVM)

`./gradlew :connected-transport:test` runs these tests. Fake clock, fake channel, manual watchdog polls, in-memory bytes; no sleep, thread, DNS, file or connection. `ContractAccess.java` (test only) gives the tests the real `SendGate`, the real AI codecs and off-table requests through the bytecode visibility of Kotlin `internal`.

- `RouteAndFramingTest`: golden bytes for all five routes; the secret occurs once, as the last header. Order: lease, open, resolve, connect, handshake, copy, lease close, write, read, close. 18 off-table requests are refused before any port. Budget arithmetic.
- `SendBoundaryTest`: stale generation and store failure open no connection. Invalid secret bytes. A revoke at 7 barriers writes zero bytes. A revoke after the consume does not stop the answer. Each failure after the consume is `true`. One consume, one connection. TLS refusal (host name, TLS 1.1/1.0/SSLv3, ALPN `h2`/`http/1.0`, no certificate) copies no secret. Cancel and timeout in resolve, connect, handshake, write and read. No canary in any result.
- `HttpResponseReaderTest`: every rule above, with one-byte and zero-progress reads.
- `SourcePolicyTest`: network tokens only in `PlatformTls.kt`. No trust, key or host name verifier code, no proxy, cookie, log, client library or test double. One `.consume()`. The engine never turns bytes into a String. Pins on `PlatformTls.kt`, including the close order (`close()` plain socket only, `release()` plain then `SSLSocket`).
- `PollingWatchdogTest`: a stop during a poll suppresses the abort.

## Tests (T2, JSSE loopback, YJ-186)

`LoopbackTlsTest` with the test-only fixture `LoopbackFixture.kt`. It runs the real `BoundedTlsTransport` and the real `PollingWatchdog` against a real JSSE server on an ephemeral 127.0.0.1 port.

- PKI: the JDK `keytool` of `java.home` makes a test CA, a rogue CA and one EC P-256 leaf with three certificates (test CA + SAN `DNS:localhost`, test CA + SAN `DNS:wrong-name.invalid`, rogue CA + SAN `DNS:localhost`). The store password goes through the environment. The files are in a new temp directory only while keytool runs; after that, everything is in RAM. No download, no dependency.
- Trust: a private per-test `X509TrustManager` with the test CA only. No default `SSLContext`, trust store, system property, security property or proxy setting is read or changed.
- Adapter: `LoopbackChannels` is a test-only `SecureChannelFactory`. It gives one JSSE loopback channel per `open`, with loopback address (no DNS), the ephemeral port, the private trust, TLS 1.3/1.2, ALPN `http/1.1`, SNI and HTTPS endpoint identification. It verifies the test-only name `localhost` (not the fixed `RemoteHost.authority`), and its host name fact is an exact DNS SAN match. It has the same close order as `PlatformTlsChannel`.
- Credential: the synthetic `TEST_CANARY` through `FakeLeases`. Deadlines run on `SteppedClock`; only socket waits are real.
- Cases: a positive request (200, one connection, one handshake, the first application byte at the server only after the consume, the canary once as the last header line, lease erased); a TLS 1.2 only server is accepted; refused before the secret with zero application bytes: a wrong SAN, the fixed authority against the localhost certificate, an untrusted CA, a TLS 1.1 only server, a plaintext server; a stalled handshake ended by the watchdog at the connect deadline (< 2 s after the clock step; the watchdog thread closes the plain socket first, and only the worker closes the `SSLSocket`); a cancel during a stalled handshake (< 1 s); the step timeout on a stalled handshake (300 ms budget); a cancel and a revoke after a real handshake and before the consume (zero application bytes); a silent server after the send, which ends at the overall deadline as `TIMEOUT, true`.

## Residual gates (not proven here)

- **T2 limits**: `PlatformTlsChannels` is not called by any test. Its port 443, DNS, platform trust, platform `HostnameCheck` and its close order (a source pin only) stay for T3. The JDK JSSE provider runs, not Conscrypt. The TLS 1.1 case shows only that a TLS 1.1 only server is refused; the JDK disables TLS 1.1 on its own. The time bounds are generous wall-clock bounds (2 s watchdog, 1 s cancel), not the 250 ms target. In the silent-server case, the watchdog close or the reader deadline check can end the wait first.
- **T3 API 30 emulator (G2)**: Conscrypt behavior of `SSLParameters.applicationProtocols`, `getApplicationProtocol()`, endpoint identification and default trust. Cancel by close during handshake and read.
- **T4 owner device (G6/G7)**: positive TLS to each real host, YaOS behavior, provider acceptance. Nothing here claims any of these.
- **DNS cancel**: the JDK lookup cannot be interrupted. The step stops waiting at its timeout or on close, but the lookup thread can live until the system resolver timeout (YJ-111 section 8: `DnsResolver` is deferred). `HandshakeDiagnostic` (YJ-234) reads the real lookup-thread count through the diagnostic-only `ResolverDrain` port: while a lookup of an earlier diagnostic still runs, a new one returns `BUSY`; an unknown drain or a cleanup failure returns `CLEANUP_FAILED` and locks diagnostics out for the process lifetime. `READY` needs a confirmed drain.
- **Platform buffers**: the transport erases its own buffers. TLS record buffers inside the platform stack and the decrypted value inside the vault lease are out of its reach.
- **Grok (F12)**: the route is in the table because the contract has it. The runtime slice stays NO-GO until the host is confirmed.
- **Composition (C5/C7)**: the vault lease adapter, `HostnameCheck` from the platform default verifier, the `SystemClock` clock and the `TRANSPORT` gate belong to later tasks.
