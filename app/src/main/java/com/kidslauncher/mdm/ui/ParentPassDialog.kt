package com.kidslauncher.mdm.ui

import android.view.WindowManager
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.server.OfflineOverride
import com.kidslauncher.mdm.server.OfflineParentPasses
import com.kidslauncher.mdm.server.cachedPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Choose the exact action before entering the PIN. No reusable admin session. */
internal class ParentPassDialog(private val home: HomeActivity, private val ready: () -> Boolean) {
    private var current: AlertDialog? = null

    fun dismiss() {
        current?.dismiss()
        current = null
    }

    private fun show(builder: AlertDialog.Builder): AlertDialog = builder.create().also {
        current = it
        it.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        it.show()
    }

    private fun notify(text: Int) = Toast.makeText(home, text, Toast.LENGTH_LONG).show()

    fun open(learningOnly: Boolean = false) {
        if (!ready()) return
        if (!OfflineOverride.isConfigured()) return notify(R.string.settings_gate_recovery_required)
        val policy = cachedPolicy() ?: return notify(R.string.parent_pass_empty)
        val targets = OfflineParentPasses.targets(policy).filter {
            !learningOnly || it == OfflineParentPasses.LEARNING
        }
        if (targets.isEmpty()) return notify(R.string.parent_pass_empty)
        val existing = OfflineParentPasses.active(home, policy, System.currentTimeMillis())
        val labels = targets.map { pkg ->
            if (pkg == OfflineParentPasses.LEARNING) home.getString(R.string.parent_pass_learning)
            else {
                val name = runCatching {
                    home.packageManager.getApplicationInfo(pkg, 0).loadLabel(home.packageManager).toString()
                }.getOrDefault(pkg)
                home.getString(R.string.parent_pass_resume, name)
            }
        }
        fun verify(target: String, description: String, minutes: Int) {
            val dialog = show(AlertDialog.Builder(home, R.style.AlertDialogCustom)
                .setTitle(R.string.settings_gate_dialog_title)
                .setMessage(description)
                .setView(R.layout.dialog_offline_override_pin)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, null))
            val input = dialog.findViewById<EditText>(R.id.dialog_offline_override_pin_input) ?: return
            input.isSaveEnabled = false
            val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            button.setOnClickListener {
                button.isEnabled = false
                val pin = input.text.toString()
                input.text.clear()
                home.lifecycleScope.launch {
                    val result = withContext(Dispatchers.Default) { OfflineOverride.verifyPin(pin) }
                    if (current !== dialog || !dialog.isShowing || !ready()) return@launch
                    when (result) {
                        is OfflineOverride.Verification.Incorrect -> {
                            notify(R.string.lock_unlock_code_wrong)
                            button.isEnabled = true
                            return@launch
                        }
                        is OfflineOverride.Verification.Throttled -> notify(R.string.lock_unlock_code_locked_out)
                        OfflineOverride.Verification.Unavailable -> notify(R.string.settings_gate_recovery_required)
                        OfflineOverride.Verification.Accepted -> {
                            dialog.dismiss()
                            val saved = withContext(Dispatchers.IO) {
                                OfflineParentPasses.change(home.applicationContext, policy, target, minutes)
                            }
                            notify(if (!saved) R.string.parent_pass_failed else if (minutes == 0)
                                R.string.parent_pass_ended else R.string.parent_pass_saved)
                        }
                    }
                    dialog.dismiss()
                }
            }
        }
        fun choose(index: Int) {
            val target = targets[index]
            val times = if (target in existing) listOf(15, 30, 60, 0) else listOf(15, 30, 60)
            val options = times.map { if (it == 0) home.getString(R.string.parent_pass_end)
                else home.getString(R.string.parent_pass_minutes, it) }
            show(AlertDialog.Builder(home).setTitle(labels[index])
                .setItems(options.toTypedArray()) { _, which ->
                    verify(target, "${labels[index]} · ${options[which]}\n${home.getString(R.string.parent_pass_scope)}", times[which])
                }.setNegativeButton(android.R.string.cancel, null))
        }
        if (targets.size == 1) choose(0)
        else show(AlertDialog.Builder(home).setTitle(R.string.parent_passes)
            .setItems(labels.toTypedArray()) { _, index -> choose(index) }
            .setNegativeButton(android.R.string.cancel, null))
    }
}
