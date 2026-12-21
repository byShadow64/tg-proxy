# Registered-client Helper registry v1

Protocol for IP-based connection to an enrolled Helper from TG Proxy.

## Access model

The owner explicitly enables `registered-device-public` access. Any client can
automatically register its installation key and request a short-lived lease for
an enrolled Helper. Registration proves possession of that P-256 key. It does
not prove a human identity, physical device, hardware ID, genuine application,
paid account or private ownership of the Helper. Reinstallation can create a
new identity; per-key revocation is not a ban on a person.

Existing private Helpers remain private. Their global bearer token and owner-code
pairing are not published through the registry. Converting an existing private
server requires a separate, initially unchecked owner consent. Merely entering
an IP, receiving an unknown-server reply, installing an app or cancelling a form
must not enable public access. Private owner-code pairing remains described in
[HELPER_PAIRING.md](HELPER_PAIRING.md).

## Trust and client exchange

1. Each installation creates a P-256 signing key: Android Keystore on Android,
   DPAPI-protected private app storage on Windows. It is not copied into source,
   exports, reports or logs. The device ID is SHA-256 of canonical DER SPKI.
2. The client connects to its configured central registry using HTTPS with CA
   trust and hostname validation. A fixed trusted P-256 SPKI verifies registry
   signatures. This is a signing-key trust anchor, not acceptance of an arbitrary
   TLS certificate. There are no redirects, HTTP fallback or TOFU.
3. A fresh 32-byte challenge lasts at most 60 seconds. A signed proof binds the
   installation key, purpose, target and nonce. Valid matching proofs consume
   challenges once; an unauthenticated invalid signature must not burn another
   request's nonce or consume its privileged per-key quota.
4. An enrolled Helper is looked up by numeric IP. The registry signs a descriptor
   binding IP, port, Helper ID, TLS certificate SHA-256, protocol, access mode and
   validity. The client also verifies the signed lease's Helper ID, device ID,
   certificate pin and validity against that descriptor.
5. The lease lasts at most 600 seconds. The client checks the actual Helper TLS
   pin before presenting it, keeps it in RAM and refreshes it through the registry.
   A stored address or mode is not a stored lease. No permanent private token is
   returned to a public client.

The data socket uses a **bearer lease**, not proof-of-possession. Anyone obtaining
a valid lease can use it until expiry subject to Helper limits; the installation
signature is checked during registry authentication, not on every data frame.
Revocation prevents new issuance for that key. Already issued signatures are
not withdrawn: a still-valid lease can admit new sockets until it expires, even
after per-key revocation at the registry. The Helper checks lease/configuration
validity and the signed configuration's enabled flag when admitting each new data
socket. Expiry or a refreshed disabled configuration prevents new admissions;
it does not disconnect an already admitted socket or interrupt a transfer.
Stopping current sessions requires stopping the Helper data service. Do not treat
the 600-second lease as an upper bound on an established data socket's lifetime.

A missing registration reclaimed as inactive may be re-enrolled **once using the
same key**. A denied/revoked key must not take that recovery path. Failed requests
have bounded negative caching: normally 15 seconds, 60 for rate-limit/denial.
No busy retry loop or silent creation of a replacement identity is allowed.

## Helper TLS admission replies

The client sends a credential frame and a route frame over pinned TLS.
Only a two-byte `OK` reply allows the first MTProto frame. Older clients
already reject any other reply. An older Helper can return `NO` for several
conditions, including a full connection quota.

| Reply | Meaning | Registered client behaviour |
| --- | --- | --- |
| `BZ` | Valid credentials, no free connection slot or relay buffer capacity | Wait briefly, then retry once with the same lease. |
| `EX` | A verified, correctly bound lease has expired | Request a fresh lease and retry once if the token changed. |
| `RT` | Authenticated client requested an unsupported route | Report the route failure. |
| `NO` | Unspecified refusal | Android can refresh an older cached lease near expiry. Windows reports the refusal. |

Clients share renewals across concurrent requests. Both attempts use the
same setup deadline. A failed pin check never triggers credential renewal.
The server checks the current configuration before validating a lease.
Expired server configuration and invalid signatures do not qualify for `EX`.

## Proving and enrolling a Helper

An app cannot submit an arbitrary pin and thereby establish server ownership.
An explicit owner setup creates a separate P-256 agent identity and a public
HTTPS enrollment endpoint on TCP/443. The central registry performs its own
nonce-bound callback to the numeric public IP, requiring a CA-trusted IP SAN
certificate. It verifies the signed descriptor and TLS IP identity before
recording the Helper. Private/loopback/link-local/mapped address targets, DNS
re-resolution, redirects and disabled certificate validation are rejected.

The enrollment endpoint exposes public signed metadata only. It never reads or
returns the old Helper bearer token. This 443 certificate is separate from the
existing pinned data certificate on 8444. Renewal installs the certificate and
its matching key together, then verifies a signed enrollment response on port 443.
If verification fails, the previous certificate is restored when available.
The pinned data certificate and token are retained.
The short-lived CA profile currently used by the installer has about 160 hours
of validity, so the renewal timer and public ACME reachability are operational
requirements. See [SSH_SETUP.md](SSH_SETUP.md) for ports, consent and failure states.

## Resource and availability limits

Wire JSON is canonical, has exact version/key sets, unique keys, canonical
base64url and an 8192-byte bound. Requests, response bodies, TLS setup, socket
admission and DNS are bounded. Registry storage is bounded (10,000 device rows,
1,024 Helpers, 2,048 challenges); inactive approved registrations may be reclaimed
while revoked identities must remain denied. Global/IP quotas complement
per-key limits. A public enrollment model cannot prevent an attacker from
creating many independent keys; these controls bound resource use rather than
provide hardware identity or an absolute denial-of-service guarantee.

The Helper independently checks the central signature, signed config, Helper
identity, pin, lease lifetime, connection/frame and bandwidth budgets. Registered
data frames cannot be empty; each frame is charged at least 4 KiB against the
resource quota (not a monetary bill). Complete FIN messages and FIFO control/data are preserved. Admission
must include raw sockets still waiting for TLS. Reconnects and fresh leases must
not reset a device's traffic budget. Registered traffic permits at most 32 concurrent
sessions globally by default. One key may occupy at most the smaller of the signed
per-key allowance and half the configured global connection limit, rounded down
(with a minimum of one). The default is therefore 16 sessions per key out of 32;
renewing a lease does not create a new quota identity. This leaves admission room
for another key without weakening the global limit. It does not reserve a slot
for every user or prevent one person registering several keys. Existing private
token access remains separate. Messages are limited to 2 MiB, with upstream queue1. Upload reserves the entire bounded message atomically,
then sends one unfragmented binary WebSocket frame; async-iterator fragmentation is
not compatible with Telegram's initialization path. Default token buckets allow
4 MiB/s per device with a 2 MiB burst, and 16 MiB/s shared with a 4 MiB burst.
Download uses 64 KiB admission chunks. Closed device buckets remain until the full
burst-refill interval has passed, so reconnecting does not grant fresh credit.
Waiting for quota is cancellable. Private-token and legacy traffic retain the
16 MiB wire limit. All relay modes share a 512 MiB frame-buffer budget by default.
Before opening a WebSocket, the Helper checks that the pool has room for
the new relay and one additional 2 MiB upload, including buffering overhead.
During admission, authenticated TLS v2 clients receive `BZ` if the pool is
full. Established streams never receive a control reply in the data channel.
Each connection has space for a 64 KiB upload. Larger uploads can wait in
arrival order for up to two seconds before reading the frame body. If the
wait expires, only that connection closes. The owner can set
`--relay-memory-mib` between 96 and 2048 for a manually managed service.
The OS, TLS and process also need memory.

The queue holds at most two waiters per registered connection. Each device's
requests run in arrival order. While one device waits for its own credit,
other devices with sufficient credit can transfer data. If the shared budget
limits a request, younger requests wait so small downloads cannot starve a
large upload. Admission charges both budgets atomically. Cancellation wakes
the next eligible requests without spending quota credit.
Every registered message costs at least 4 KiB of billable budget, limiting tiny
messages to 1,024/s per device and 4,096/s shared after the bounded initial bursts
at the default rates. Empty registered uploads are rejected before forwarding.
These are quota charges; traffic counters continue to report actual transferred bytes.

## Persistence, operations and privacy

Only protected per-install private keys, nonsecret preferences and managed server
credentials/configuration are persisted. Passwords, leases, owner codes, raw
exceptions, SSH output and network payloads do not belong in logs or diagnostics.
Device IDs/IP descriptors are operational pseudonymous data, not hardware
attestation. The central signing key and server agent key stay in protected
owner-managed storage outside Git and publication assets.

Stopping a registry blocks refresh; it does not prove an already accepted data
socket has stopped. Owner disable/rollback procedures must confirm actual central
state. If an enrollment request may have committed but its response was lost,
report the state as unconfirmed, retain the agent identity for owner review and
do not promise an atomic cross-server rollback.

## Interoperability vectors

Synthetic protocol vectors are available in `tests/fixtures/helper_registry_v1.json`
and Android core test resources. Do not deploy test credentials.
