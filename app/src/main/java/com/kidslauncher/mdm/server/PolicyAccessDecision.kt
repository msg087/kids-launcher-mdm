package com.kidslauncher.mdm.server

import com.kidslauncher.mdm.server.dto.PolicyResponse

/**
 * The one compatibility boundary for optional/user app authorization.
 *
 * Old servers did not send a capability or access mode, and their empty allowlist meant
 * unrestricted.  New-capability policies must explicitly select unrestricted access; an empty
 * allowlist otherwise means no optional application is authorized.  A missing accepted policy is
 * protected setup, never implicit unrestricted access.
 */
internal data class PolicyAccessDecision(
    val protectedSetup: Boolean,
    val unrestricted: Boolean,
    val allowedPackages: Set<String>,
    val parentMaintenance: Boolean = false,
) {
    fun allows(packageName: String): Boolean =
        (parentMaintenance || packageName !in PARENT_ONLY_PACKAGES) && (unrestricted || packageName in allowedPackages)

    fun requiresManagedHome(kioskDesired: Boolean) = kioskDesired && !unrestricted && !protectedSetup

    companion object {
        fun from(policy: PolicyResponse?): PolicyAccessDecision {
            if (ParentGoogleSetup.isActive()) return PolicyAccessDecision(
                protectedSetup=false, unrestricted=false,
                allowedPackages=setOf(SETTINGS_PACKAGE,"com.google.android.gms"), parentMaintenance=true,
            )
            if (policy == null) return PolicyAccessDecision(
                protectedSetup = true,
                unrestricted = false,
                allowedPackages = emptySet(),
            )
            if (policy.policyState == "setup_required") return PolicyAccessDecision(
                protectedSetup = true,
                unrestricted = false,
                allowedPackages = emptySet(),
            )
            // Absence is the legacy wire shape. Do not silently reinterpret it on deployed
            // launchers; servers opt in by sending app_access_mode.
            if (policy.appAccessMode == null) return PolicyAccessDecision(
                protectedSetup = false,
                unrestricted = policy.allowlist.isNullOrEmpty(),
                allowedPackages = policy.allowlist.orEmpty().toSet() - PARENT_ONLY_PACKAGES,
            )
            return PolicyAccessDecision(
                protectedSetup = false,
                unrestricted = policy.appAccessMode == POLICY_ACCESS_UNRESTRICTED,
                allowedPackages = policy.allowlist.orEmpty().toSet() - PARENT_ONLY_PACKAGES,
            )
        }
    }
}

internal const val POLICY_ACCESS_ALLOWLIST = "allowlist"
internal const val POLICY_ACCESS_UNRESTRICTED = "unrestricted"
internal val PARENT_ONLY_PACKAGES = setOf(
    SETTINGS_PACKAGE, "com.android.vending", "com.google.android.gms", "com.google.android.gsf",
)

/** Suspension is not a promise that licensing services work. */
internal fun hideUnapprovedPackage(packageName: String): Boolean = packageName != "com.android.vending"
internal fun suspendForChildAccess(packageName:String, approved:Boolean, compatibility:Boolean, groupBlocked:Boolean):Boolean =
    groupBlocked || (!approved && !(packageName=="com.android.vending" && compatibility))
