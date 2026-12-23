package com.kidslauncher.mdm.ui.list

import android.os.Bundle
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.apps.AppFilter
import com.kidslauncher.mdm.databinding.ActivityListBinding
import com.kidslauncher.mdm.openSettings
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.server.LockReason
import com.kidslauncher.mdm.server.reevaluateLockReasonFromCache
import com.kidslauncher.mdm.ui.LockActivity

/**
 * The [AppListActivity] is used to view all apps and edit their settings.
 */
class AppListActivity : AbstractListActivity() {
    private lateinit var binding: ActivityListBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Initialise layout
        binding = ActivityListBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.listSettings.setOnClickListener {
            openSettings(this@AppListActivity)
        }
    }

    override fun onResume() {
        super.onResume()
        reevaluateLockReasonFromCache(this)
        if (LauncherPreferences.mdm().lockReason() != LockReason.NONE) {
            LockActivity.start(this)
            finish()
        }
    }

    fun updateTitle() {
        val titleResource =
            if (hiddenVisibility == AppFilter.Companion.AppSetVisibility.EXCLUSIVE) {
                R.string.list_title_hidden
            } else {
                R.string.list_title_view
            }
        binding.listHeading.text = getString(titleResource)
    }

    override fun setOnClicks() {
        binding.listClose.setOnClickListener { finish() }
    }

    override fun adjustLayout() {
        updateTitle()
    }
}
