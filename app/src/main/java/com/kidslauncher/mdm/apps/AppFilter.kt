package com.kidslauncher.mdm.apps

import android.content.Context
import android.content.pm.PackageManager
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.server.OfflineOverride
import com.kidslauncher.mdm.server.PolicyAccessDecision
import com.kidslauncher.mdm.server.cachedPolicy
import java.util.Locale

class AppFilter(
    var context: Context,
    var hiddenVisibility: AppSetVisibility = AppSetVisibility.HIDDEN,
    var pinnedVisibility: AppSetVisibility = AppSetVisibility.VISIBLE
) {

    operator fun invoke(apps: List<AbstractDetailedAppInfo>): List<AbstractDetailedAppInfo> =
        visibleApps(apps, PolicyAccessDecision.from(cachedPolicy()))
            .sortedBy { it.getCustomLabel(context).lowercase(Locale.ROOT) }

    internal fun visibleApps(
        apps: List<AbstractDetailedAppInfo>, access: PolicyAccessDecision,
    ): List<AbstractDetailedAppInfo> {
        val hidden = LauncherPreferences.apps().hidden() ?: setOf()
        val pinned = LauncherPreferences.minimalist().apps() ?: setOf()
        val recovery = OfflineOverride.isActive() || LauncherPreferences.mdm().restrictionsPaused()
        val suspended = mutableMapOf<String, Boolean>()
        return apps.filter { info ->
            val pkg = (info.getRawInfo() as? AppInfo)?.packageName
            hiddenVisibility.predicate(hidden, info)
                    && pinnedVisibility.predicate(pinned, info)
                    && (pkg == null || ((recovery || access.allows(pkg)) &&
                        !suspended.getOrPut(pkg) { isMdmSuspended(pkg) }))
        }
    }

    /**
     * Belt-and-suspenders check alongside [android.app.admin.DevicePolicyManager.setApplicationHidden]
     * (which should already make MDM-blocked apps disappear from the underlying app enumeration):
     * excludes anything currently OS-suspended, so a live-updating drawer/home list never shows an
     * app the parent has blocked even if hiding doesn't fully take effect on a given Android version.
     */
    private fun isMdmSuspended(packageName: String): Boolean {
        return try {
            context.packageManager.isPackageSuspended(packageName)
        } catch (e: PackageManager.NameNotFoundException) {
            true
        }
    }

    companion object {
        enum class AppSetVisibility(
            val predicate: (set: Set<AbstractAppInfo>, AbstractDetailedAppInfo) -> Boolean
        ) {
            VISIBLE({ _, _ -> true }),
            HIDDEN({ set, appInfo -> !set.contains(appInfo.getRawInfo()) }),
            EXCLUSIVE({ set, appInfo -> set.contains(appInfo.getRawInfo()) }),
            ;
        }
    }
}
