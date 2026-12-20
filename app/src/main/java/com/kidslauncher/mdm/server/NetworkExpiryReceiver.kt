package com.kidslauncher.mdm.server

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Explicit PendingIntent target: expiry must not depend on a live process or a server poll. */
class NetworkExpiryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Log.i("NetworkExpiry", "Delivered elapsed=${android.os.SystemClock.elapsedRealtime()}")
        val pending=goAsync()
        Thread {
            try {
                if(intent.action==ParentGoogleSetup.ACTION) ParentGoogleSetup.close(context.applicationContext)
                else AppNetworkPolicy.restore(context.applicationContext)
            }
            catch(e:Exception) { Log.e("NetworkExpiry","Could not reconcile network deadline",e) }
            finally { pending.finish() }
        }.start()
    }
}
