# Fresh enrollment protocol

Android's native compliance activity acknowledges the Device Owner and a persisted setup
handoff, not a successful HTTP enrollment. A persisted Android job continues that handoff
after first unlock and `user_setup_complete`. Policy enforcement must not replace HOME or
hide the wizard's dependencies during this transition. The launcher's own child-facing
routes remain closed until it has verified the initial policy and mandatory controls.

The Android adapter sends this idempotent request. `recovery_proof` is a persistent,
random 32-byte lowercase hexadecimal value for one setup operation; it is never logged.

```json
POST /api/devices/enroll
{
  "enrollment_code": "ABCDEFGH",
  "recovery_proof": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
}
```

```json
{
  "device_id": 42,
  "device_token": "issued-token-redacted",
  "enrollment_generation": "opaque-generation-example-1"
}
```

The server must return the same identity/generation for a repeated `(enrollment_code,
recovery_proof)` after an ambiguous client failure. A confirmed rejection is terminal and
requires a fresh handoff; timeouts and 5xx remain retryable.
The enrollment handler uses the recovery proof as the issued bearer; the
fixture redacts that equality and must never be copied into diagnostics.

`enrollment_generation` is an opaque JSON **string**, not a counter. The client preserves it
verbatim; a missing field or old numeric local value is unknown and cannot establish authority.

## Runtime authority seam

```kotlin
fun currentSetupAuthority(context: Context): Pair<String, String>?
```

The first value is the canonical HTTPS origin and the second is the opaque authenticated
enrollment generation. It returns `null` unless setup is `READY`, this package remains Device
Owner, and the live bearer in preferences matches the durable SHA-256 binding. It never returns
the bearer.

After verified readiness, durable setup retains only canonical origin, device id, generation, and
the bearer fingerprint. It removes the enrollment code, recovery proof, private-transport key,
and duplicate bearer. Android may deliver a provisioning callback more than once. A verified
completed handoff must survive those callbacks and subsequent restarts without trying to redeem
an empty enrollment code or applying the grant's expiry to the already enrolled device.
