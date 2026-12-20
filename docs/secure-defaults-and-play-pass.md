# Secure defaults and Google Play Pass

Baseline review. The later optional compatibility flow and managed-update guard
are documented in [google-compatibility-and-recovery.md](google-compatibility-and-recovery.md);
that document supersedes earlier statements below about features not yet enabled.

## Implemented defaults

New enrollments already begin with an active empty approval allowlist and kiosk
policy. Unapproved launchable applications, including preinstalled storefronts
and browsers, are blocked without enumerating a denylist. Package-added
enforcement uses the same accepted cached policy offline.

Server migration 0053 converts active unrestricted/undefined app policies to
allowlist mode, retaining valid explicit approvals and selected catalog apps.
Installed inventory is not approval. Existing restrictive policies remain
unchanged; Settings/Play storefront approvals are removed. Enrollment, tokens,
network rules, schedules, and application data are not rewritten. Older clients
with legacy unrestricted wire semantics still require a launcher update.

Settings and Play Store are parent-only, even if an older allowlist contains
them. Play remains installed and suspended rather than hidden; the package-added
path now agrees with the ordinary enforcement path. This is NOT a background
licensing guarantee.

Enabled keyboards/accessibility services and Google Play Services/GSF are
protected dependencies, not automatically approved foreground applications.
The enforcement loop does not indiscriminately suspend system packages:
headless system components remain outside optional-app enforcement.
Previously hidden/suspended currently enabled dependencies are restored with
readback and failures reported.

Account modification, adding users, user switching, and application management
through Settings are restricted during child mode and lifted during authenticated
parent recovery. Per-package uninstall blocking is read back and reported;
fresh authenticated server removals clear only the target's block, and pending
removals are not reblocked by normal policy application. Global INSTALL_APPS
restriction is deliberately not set: Android documents that it also prevents
Device Owner installations.

The app page separates desired approval, reported hidden/suspended state,
protected service dependencies, and desired network policy with its inheritance
source. Missing observations remain unknown; none proves actual launchability,
live network connectivity, or licensing. Mandatory-control failures remain
visible and continue to prevent a false applied-revision acknowledgement.

## Foreground/background separation

DevicePolicyManager package suspension prevents activity starts and suppresses
notifications/recents/dialogs. Its API contract does NOT certify that every Play
Billing, asset delivery, licensing or Play Pass path works while suspended.
Hiding makes a package unavailable, so is not a licensing solution either.

The launcher already sets LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK.
On Android 16 this closes the usual same-task non-allowlisted activity gap;
lock-task package exclusion alone is insufficient without this flag.
Keeping Play unsuspended and outside this allowlist can separate activity starts
from services at the Android task boundary, provided managed lock task is
actually engaged. It does not prove Google licensing compatibility, and fails
as a child-containment boundary while lock task is absent/recovery is active.
No unqualified background-only Play mode was enabled in this change.

## Play Pass / Billing

Downloading an APK with the server's Google account does not authenticate the
tablet or establish runtime entitlement. Play Pass requires a supported Play
Store and an eligible Google account/subscription. A family member must join the
Google family and activate Play Pass for their own account. Prefer that child's
eligible family account over putting the parent's account/payment identity on
the tablet. Application-specific Play licensing, Play Billing, asset delivery,
Google Play Games, and developer-backend checks differ; test each actual game.
Google Play Services is not a substitute for the Play Store Billing client.

For a game requiring device authentication, legitimate parent provisioning means
physically controlling the tablet, entering PIN-gated maintenance, temporarily
pausing restrictions, using Google's real account UI, activating family Play
Pass if required, configuring purchase verification/approvals, and restoring and
verifying child restrictions before handing it back. This adds real on-device
account tokens; credentials cannot remain exclusively on the server in that case.
This workflow is manual, not a new automated account-provisioning feature.

No supported public DPC API was identified for importing a consumer Play account
or converting the server's OAuth/session token into tablet Play entitlement.
Google's OAuth device-code flow authorizes API access for a client; it does not
provision an Android system account or grant Play Pass. Google's own phone/QR
sign-in prompts may be used when offered by its real UI, but cannot be promised
or emulated by this MDM. Existing “sign in using a phone” signs the SERVER into
downloads, not the tablet into Play.

DISALLOW_MODIFY_ACCOUNTS has documented authenticator/programmatic exceptions;
it does not universally prevent in-app account selection. There is no general
consumer DPC API guaranteeing “all billing entitlements, no purchases” across
third-party games. No licensing responses/APKs are modified or faked.

## Verification limits

Unit/build/router checks are recorded in the session result. Physical Android 16
verification remains required for enabled IME/accessibility recovery, account
UI containment, explicit managed uninstall, OEM protected packages, and actual
Play Pass games. Network code's DNS/expiry algorithms were not changed; the
inventory report gained observations. The previously documented APK replacement
DNS-filtering gap remains: moving the VPN into another process is not a small,
verified fix.

## Primary references

* https://developer.android.com/reference/android/app/admin/DevicePolicyManager#setPackagesSuspended(android.content.ComponentName,java.lang.String[],boolean)
* https://developer.android.com/reference/android/app/admin/DevicePolicyManager#LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK
* https://developer.android.com/work/dpc/dedicated-devices/lock-task-mode
* https://developer.android.com/reference/android/os/UserManager#DISALLOW_MODIFY_ACCOUNTS
* https://developer.android.com/reference/android/os/UserManager#DISALLOW_INSTALL_APPS
* https://support.google.com/googleplay/answer/9473027
* https://developer.android.com/google/play/billing/integrate
* https://developers.google.com/identity/protocols/oauth2/limited-input-device
