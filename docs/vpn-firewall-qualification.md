# Network enforcement qualification

The existing `KidVpnService` is DNS-only: it routes `192.0.2.2/32`,
parses IPv4 UDP/53, and does not forward arbitrary TCP/UDP or IPv6.
Enabling blanket lockdown on this tunnel is not safe.

## Candidate evaluated

In an isolated emulator Device Owner fixture:

1. Use the existing DNS-only routing shape (no default/full-tunnel route).
2. Configure always-on VPN with lockdown using the four-argument
   `DevicePolicyManager.setAlwaysOnVpnPackage`.
3. Put allowed applications and the Device Owner in the lockdown exception list.
4. Exclude denied applications from the VPN using `addDisallowedApplication`.
   They must NOT be in the lockdown exception list. VPN exclusion alone is not
   blocking.
5. Explicitly permit IPv6 family fallback for allowed apps; this is not an IPv6
   forwarding engine.

The first fixture observed denied-app IPv4 TCP connections fail, allowed-app
ordinary connections succeed, and removal of the deny rule restore ordinary
connections. Explicit physical-network connection qualification is incomplete.
The Device Owner could reach the local TCP test endpoint. The first fixture
discarded DNS packets and therefore did not qualify real-server HTTPS or DNS
filtering; receiving packets on the TUN is not proof that DNS works.

A second fixture added a protected UDP DNS relay. Actual results on an Android
16/API 36 emulator:

- Allowed app: ordinary IPv4 TCP and DNS resolution succeeded.
- Denied app: ordinary and explicitly physical-network-bound IPv4 TCP failed;
  DNS resolution failed.
- Device Owner: IPv4 TCP succeeded and HTTPS to
  `https://kids-mdm.gannettsolutions.io/login` returned HTTP 200.
  This is reachability, NOT authenticated launcher policy synchronization.
- After force-stopping the fixture Device Owner, the denied app's TCP and DNS
  attempts still failed.
- Allowed-app explicitly physical-network-bound sockets failed in this fixture;
  this still needs investigation rather than assuming all allowed traffic works.

The relay was a fixture, not the production `DnsFilterEngine`/DoT implementation.
The candidate shows that lockdown exceptions merit further evaluation before
choosing a full-tunnel forwarding engine. It is not production qualification.

## Release gates

The launcher activates this design whenever resolved network rules contain block
or timed restrictions. There is no independent experimental activation switch.
Existing rule inheritance is retained. Restriction enforcement requires the DNS
service and keeps it running. The old boolean on the server wire is derived from
rules for older launcher compatibility; its database column is no longer authoritative.
The former enterprise-routing rule is retired only if owned by this launcher.
Do not deploy broadly before the remaining qualification gates pass.

Actual launcher (debug package as Device Owner, Android 16/API 36 emulator):

- Firewall on: allowed app normal IPv4 TCP, UDP echo, and DNS resolution worked.
- Denied app: ordinary and attempted physical-network-bound IPv4 TCP failed,
  UDP echo received no reply, and DNS resolution failed.
- The actual launcher UID reached the production MDM login endpoint over HTTPS
  (HTTP 200). This is not proof of authenticated policy sync.
- Turning the firewall off via the local policy entry point restored denied-app
  TCP and DNS connectivity. End-to-end remote delivery is not yet qualified.
- Debug/release builds and launcher unit tests passed.

The debug APK includes `com.kidslauncher.mdm.test.NetworkInstrumentation` for
repeatable local policy injection on an emulator owned by the actual launcher:
`adb shell am instrument -w -e mode block com.kidslauncher.mdm.debug/com.kidslauncher.mdm.test.NetworkInstrumentation`
Modes are `block`, `allow`, and `timed` (one minute). Its external traffic probes
use packages `local.allowed` and `local.netclient`. The instrumentation is absent
from release APKs. These modes are not authenticated-server qualification.

Normal app networking is the compatibility criterion. An app's failure to bypass
the VPN through an explicitly selected physical network is not itself a failure.
Binding explicitly to the VPN is a different case and has not been qualified.

Required before integration:

- Test the actual launcher and its existing DoT filtering, not just a fixture.
- Prove authenticated MDM sync and recovery against the actual server.
- Verify IPv4/IPv6 TCP and UDP, system DNS, direct DNS, and direct IP traffic.
- Verify Wi-Fi/cellular transitions, existing sockets, UID sharing, new installs,
  removals, work profiles, and exception-list refresh.
- Prove cached-policy enforcement through VPN process death, force-stop, restart,
  and reboot, while retaining management recovery.
- Verify changes do not unnecessarily interrupt allowed application connections.
- Keep management/recovery UIDs exempt; never infer packet enforcement from DPM
  configuration readback alone.

No full-tunnel forwarding engine, second VPN, external service, or new dependency
was added.
