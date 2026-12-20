# Optional Google compatibility and recovery

## Shipped code paths (not yet physically qualified)

* Device policy `google_play_compatibility` defaults false. Migration 0054 adds
  only that column; existing enrollment, approvals, network rules and data stay.
* Opt-in leaves `com.android.vending` installed, unhidden and unsuspended for
  background calls. It remains absent from child foreground approvals and lock
  task packages. The existing BLOCK_ACTIVITY_START_IN_TASK flag is retained.
  Unsuspension also requires observed managed lock task; otherwise Play remains
  suspended. An initial policy cycle may therefore defer compatibility.
  Group suspension and network policy still win; this is not a license bypass.
* PIN-gated tablet Settings offers a separate “Set up Google account on this
  tablet” action. It requires dashboard opt-in and a valid local parent session.
  It uses AccountManager.addAccount with Google's real authenticator; no server
  credentials, WebView cookie copying, or automatic sign-in are involved.
* The parent lease lasts five minutes, temporarily permits only launcher,
  Settings and GMS foreground tasks, and relaxes only account modification.
  It does not lift DNS/network, package-installation, uninstall, or user-switch
  restrictions. Managed lock task must be observed before authentication starts.
  Account setup refuses unrestricted recovery and active schedule locks.
* Completion, cancellation and errors restore the CURRENT cached policy, not a
  snapshot. The timeout uses an explicit OS PendingIntent; network grants which
  expire during setup are reconciled normally. Active parent setup is reported
  as pending, not an applied child-policy revision.
* Authorization is in memory only. A durable restore marker causes normal
  restrictions to be reapplied on process restart; locked-boot recovery restores
  account modification blocking and removes Google/Settings foreground approval.

IMPORTANT LIMIT: Android's lock-task package list and account restrictions are
persistent system policy, not process-scoped grants. There is no public atomic
“revoke these DPM changes when this process dies” API. If Android kills the
launcher without promptly restarting it, cleanup waits for restart or the
scheduled timeout. Exact alarm delivery itself depends on Android scheduling.
This code does NOT establish an instantaneous process-death revocation guarantee.
Do not leave the tablet with a child during parent account setup.

Android's Google authenticator may require other OEM-specific activities or
foreground permissions; these are not broadly allowlisted automatically.
During authorized setup, foreground grants are package-wide because DPM has no
per-activity lock-task allowlist. They are never normal child grants.

## Licensing and privacy

Play Billing binds to the Play Store client; Google authentication commonly
requires Play Services, and some installations also use GSF/device registration.
Games differ in use of Play licensing, Play Games, asset delivery and developer
backends. No physical Play Pass entitlement test has been performed here.
Server APK downloads alone do not establish runtime entitlement. Use an eligible
child family account where appropriate, rather than putting the parent's
payment-bearing account on the tablet.

After successful Google account creation, the host requests standard Contacts,
Calendar and Gmail content auto-sync off for that returned account. It requests
neither global master-sync changes nor account enumeration. These are best-effort
standard sync-adapter settings; they do not disable Google's private networking,
usage reporting, device registration, account polling, Play Services telemetry,
or licensing checks.

Unrelated Google apps remain subject to the approval policy. Existing DNS and
per-app network rules remain authoritative. No purported minimal Google hostname
allowlist is shipped: endpoints/CDNs and app requirements vary, and a fabricated
“licensing only” list would risk both privacy overclaims and broken entitlement.
The same Play client can deliver licensing and storefront functions. OS activity
containment does not semantically distinguish its background requests.
No tracking-elimination, purchase-prevention-across-all-games, or Play Pass
compatibility guarantee is made.

## Update filtering guard

Before committing a MANAGED launcher self-update with DNS filtering enabled, the
installer verifies the existing tunnel, persists a guard, applies always-on
lockdown with only the launcher exempt, and verifies the OS configuration.
Children briefly lose network access instead of bypassing a missing DNS tunnel.
Only a replacement process with a current tunnel releases the guard and restores
the cached resolved rules. Installer failure releases it while the old tunnel
is still running. Authenticated recovery can lift it.

This protects the managed self-update path, not arbitrary adb/third-party APK
replacement, force-stop, OEM process bugs, or every network-stack transition.
It needs signed-device behavioral qualification; it is not evidence that every
replacement filtering gap is eliminated. Existing boot/offline network caches
and deadline restoration are retained.

## Useful Android functionality

* Wallpaper and volume/brightness remain in the launcher's existing controls;
  no blanket SET_WALLPAPER/ADJUST_VOLUME prohibition was added.
* Existing managed Wi-Fi/Bluetooth controls remain available; global Settings
  stays parent-only. Headphone behavior and volume limits are unchanged.
* Enabled keyboards and accessibility services stay operational without a grant
  to browse their whole packages. Keyboard configuration is parent maintenance.
* Approved camera apps remain governed by approval and runtime camera policy.
  Cross-app camera intents still require the target app to be approved.
* Photo Picker, DocumentsUI/file providers, sharesheets, and OEM permission UIs
  can live in packages not approved for child foreground access. DPM provides no
  per-activity lock-task exception. We do not broadly approve Settings,
  PermissionController, DocumentsUI or Play Services to make one child intent
  work. These flows may be unavailable under strict lock task; classify actual
  component/intent behavior on the physical Android 16 tablet before enabling.
  Content URI grants alone do not confer foreground approval.

## Required physical checks

Actual Google authenticator completion/cancel/timeout, forced process death,
before-first-unlock recovery, account switching/removal containment, Play Pass
premium features and Billing, managed update guard/restart/failure recovery,
managed app removal, and picker/share/camera/permission intents on the target OEM.

References: Android DevicePolicyManager lock-task and suspension APIs,
AccountManager.addAccount, ContentResolver.setSyncAutomatically, Google Play
Pass subscription/family help, and Google Play Billing integration documentation.
