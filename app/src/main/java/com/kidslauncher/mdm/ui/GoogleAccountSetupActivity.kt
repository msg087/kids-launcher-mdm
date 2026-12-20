package com.kidslauncher.mdm.ui

import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentResolver
import android.os.Bundle
import android.widget.Button
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.kidslauncher.mdm.server.ParentGoogleSetup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Private PIN-authorized host. Google supplies the authentication UI, not an embedded imitation. */
class GoogleAccountSetupActivity : AppCompatActivity() {
    private var started=false
    private var closed=false
    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        setContentView(Button(this).apply { text="Cancel Google account setup";setOnClickListener { close() } })
        if(state!=null) { close();return }
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { ParentGoogleSetup.begin(this@GoogleAccountSetupActivity) }
                started=true
                startLockTask()
                check(getSystemService(android.app.ActivityManager::class.java).lockTaskModeState ==
                    android.app.ActivityManager.LOCK_TASK_MODE_LOCKED) { "Managed lock task is required for account setup" }
                val authentication=AccountManager.get(this@GoogleAccountSetupActivity).addAccount("com.google",null,null,null,
                    this@GoogleAccountSetupActivity,{ future ->
                        try {
                            val result=future.result
                            val name=result.getString(AccountManager.KEY_ACCOUNT_NAME)
                            val type=result.getString(AccountManager.KEY_ACCOUNT_TYPE)
                            if(name!=null && type=="com.google") {
                                val account=Account(name,type)
                                for(authority in listOf("com.android.contacts","com.android.calendar","gmail-ls","com.google.android.gm")) {
                                    runCatching { ContentResolver.setSyncAutomatically(account,authority,false) }
                                }
                            }
                        } catch(_:Exception) { /* Cancellation and authenticator failures close the lease too. */ }
                        close()
                    },null)
                ParentGoogleSetup.registerCancellation { authentication.cancel(true) }
            } catch(e:Exception) {
                Toast.makeText(this@GoogleAccountSetupActivity,e.message ?: "Account setup unavailable",Toast.LENGTH_LONG).show()
                close()
            }
        }
    }
    private fun close() {
        if(closed) return
        closed=true
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { ParentGoogleSetup.close(this@GoogleAccountSetupActivity) }
            finish()
        }
    }
    override fun onDestroy() {
        if(started && !closed) {
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch { ParentGoogleSetup.close(applicationContext) }
        }
        super.onDestroy()
    }
}
