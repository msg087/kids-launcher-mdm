# Google Play background compatibility

Compatibility does not approve the Play storefront. The launcher keeps Play out
of child launch authorization and managed lock-task packages. Background
availability requires verified managed LOCKED state, exact package/feature
readback, and BLOCK_ACTIVITY_START_IN_TASK plus KEYGUARD. Compatibility off or
containment loss suspends Play. Existing authenticated emergency recovery
retains its explicitly unrestricted behavior.

Package reconciliation runs after kiosk configuration and again on managed
lock-task entry, package callbacks, normal synchronization, process/service
restart, parent-mode restoration and periodic containment checks. Approved
hidden packages are unhidden before suspension is queried; app-group
suspensions are retained. Android refuses some enable/install operations on
OEM-protected clients; readback failures remain visible.

Play-installed third-party packages are conservatively excluded from VPS APK
replacement, including a verified-package guard immediately before committing
an install. Unreadable existing installer provenance withholds replacement.
This is stronger than a per-device source selection; it does not add such a UI.
It does not cancel explicitly parent-requested removals.

Physical-device acceptance is still required:

1. Enable compatibility with kiosk active. Confirm Play installed, enabled,
   hidden=false and suspended=false, and managed lock-task LOCKED.
2. Request an approved, absent package through play.google.com without opening
   the tablet storefront. Confirm its Android installer is com.android.vending.
3. Verify approved game visibility, including com.lego.supermario without
   uninstalling it; check group/schedule restrictions separately.
4. Attempt storefront entry through game links, intents and notifications.
   Confirm Android denies it. Package/configuration readback alone is not this test.
5. Repeat across kiosk entry/exit, parent maintenance, restart and boot/unlock.
   Disable compatibility and confirm Play suspended without removing accounts.
6. Check legitimate Play Pass/licensing in the actual game and ensure VPS sync
   does not replace its Play-installed package.

No public silent consumer-Play install API is added. If Play requires a
foreground confirmation or installation activity on a particular device, it
will remain blocked under child containment; collect that activity's denial
and use explicit parent supervision rather than silently allowlisting Play or
relaxing activity-blocking flags. Network/DNS rules remain independent and can
still intentionally prevent delivery or licensing.
