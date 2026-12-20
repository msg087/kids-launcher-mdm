# Launcher UI redesign qualification

Home and Discover have been redesigned without modifying manifest, network,
enforcement, enrollment or signing behavior in this workstream.

The implementation/validation report is in the sibling repository:
`kid-phone-server/docs/UI-REDESIGN-2026-12-20.md`.

## Changed experience

- 64/72/80dp home icons, icon dock, font-aware grid and persistent drag ordering.
- Built-in wallpapers, scoped image-only photo picker with preview/focal crop,
  accent colors and light/dark appearance.
- Administrative settings moved out of the everyday dock; existing PIN gate,
  direct-boot guards and readiness checks preserved.
- Recyclable responsive Discover grid, artwork, categories, request history,
  request confirmation, loading/offline states and immediate accepted-install
  feedback rather than waiting on a large download.

## Acceptance still required

Compilation and unit tests pass, but the changed Android screens have **not**
been visually qualified on an installed build. Do not treat the parent browser
screenshots as Android evidence.

Use the established approved CI-signed release path, checking package/signature
compatibility before any installation. No release or installation was performed.

Test Android 16 portrait/landscape on small and large tablet displays, font
scale 1×/2×, light/dark, all icon sizes/densities, long labels, drag persistence,
wallpaper preview and cancellation, photo access after reboot, network loss,
Open/Install/Request/Pending states, approval delivery and install failures.

Specifically verify that the scoped photo picker can open under mandatory
lock-task rules; no policy exemptions or restriction bypass were added.
While the picker is away, lock/readiness can change: result display and save
must continue to be refused until normal child use is permitted.
