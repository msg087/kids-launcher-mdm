# Network enforcement qualification — 2026-12-20

Scope: existing enrolled Android 16 emulator `emulator-5584`, actual launcher,
isolated real Rust server, authenticated admin API changes. No production deployment.

## Causes and changes

* DNS refresh was in the deferred application-installation lane. Its
  `currentSetupAuthority` readiness gate rejected this enrolled emulator because
  Android Settings suspension failed. Consequently the configured `example.com`
  blocklist never replaced the injected `blocked.example` test snapshot.
  `performMdmSync` now schedules DNS refresh independently after accepting fresh
  policy. A dedicated mutex serializes downloads; enrollment and DNS-version
  checks reject stale work before activation. Installation readiness is unchanged.
* Original temporary-window scheduling used a Handler and an
  `AlarmManager.OnAlarmListener`. Android alarm history records
  `listener_binder_died` for the old `app network window` alarm.
  The durable explicit PendingIntent/receiver path now solely drives expiry;
  no process-local timer can mask missing receiver delivery. Receiver restoration
  uses cached rules, with persisted monotonic deadlines. Scheduling refusal
  immediately revokes timed windows rather than leaving access open.
* Earlier `enabled=false` tests used injected local rules while real server
  synchronization supplied an all-allow policy (`{"*":-1}`, revision 1).
  These were not valid expiration tests. This qualification uses authenticated
  server block/timed rules, accepted revisions 3–5.

Mandatory Settings failures remain visible in server compliance reports;
the applied-revision gate is not bypassed.

## Behavioral evidence

* Server block accepted by launcher; Android VPN lockdown active. Target app:
  IPv4 TCP/UDP and IPv6 TCP/UDP all false, DNS/HTTPS fail. Allowed app: all four
  socket probes true and HTTPS 200.
* Server list downloaded and activated with version
  `268d035125e88bd4134db4b6ce3e941fe247e2af09a17506d822b2934c527ef2`.
  Cached map contains `example.com: Custom`.
* Android VPN LinkProperties: DNS `192.0.2.2`, route `192.0.2.2/32` through TUN.
  Allowed-app DNS query ID 4660 appears in KidVpnService as
  `domain=example.com decision=block`; reply is NOERROR, zero answers.
  `example.org` appears as `decision=forward`; reply is NOERROR, two answers.
  A and AAAA block probes both return zero answers.
* Timed target demonstrably blocked at emulator time 14:33:53.
  One-minute launch grant scheduled at 14:33:59.612; target's four socket probes
  succeed and HTTPS returns 200 at 14:34:05–06.
* AlarmManager readback shows an exact ELAPSED_WAKEUP broadcast to
  NetworkExpiryReceiver at elapsed 2477017. Screen was put to sleep.
  Receiver delivered at elapsed 2477020 (3 ms later), 14:34:59.420.
  Reconciliation at 14:34:59.454: enabled=true, denied=1, windows=0.
  At 14:35:01 target's four socket probes fail and DNS/HTTPS fail;
  allowed app's four probes still succeed, DNS resolves and HTTPS returns 200.
* Instrumentation completes with authenticatedPolicyFetch=true, revision=5,
  network outcome=applied, lockdown=true, tunnel_exclusions=1.
* Final local checks: 71 unit tests, zero failures; debug/release APK assembly
  successful; diff whitespace check clean.

## Limits

Physical-device testing remains required. This pass does not qualify reboot,
before-first-unlock, Doze duration/rate limits, arbitrary app-owned DoH/DoT, or
TCP/IPv6 DNS interception. The VPN remains the existing narrow IPv4 UDP DNS
filter, not a general packet-forwarding engine.

An immediate probe during debug APK replacement observed a transient filter gap
before the new TUN was established. Stable-state checks above were repeated after
the tunnel became active. No claim of uninterrupted filtering during replacement
is made.
