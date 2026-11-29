package com.kidslauncher.mdm.server

import android.content.Context
import android.provider.Settings

// This is per user. DEVICE_PROVISIONED alone can be true while this user's wizard is active.
internal const val USER_SETUP_COMPLETE_SETTING = "user_setup_complete"

internal fun androidSetupComplete(context: Context): Boolean =
    Settings.Secure.getInt(context.contentResolver, USER_SETUP_COMPLETE_SETTING, 0) == 1
