package com.kidslauncher.mdm.test

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import com.kidslauncher.mdm.Application
import com.kidslauncher.mdm.server.*
import com.kidslauncher.mdm.server.dto.ProvisioningExtras
import kotlinx.coroutines.runBlocking

/** Drives the actual enrollment/synchronization path against the isolated real Rust server. */
class RemoteNetworkInstrumentation : Instrumentation() {
    private lateinit var args:Bundle
    override fun onCreate(arguments:Bundle) { args=arguments;super.onCreate(arguments);start() }
    override fun onStart() {
        val previous=Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread,error ->
            android.util.Log.e("NetworkRemote","Qualification process failure",error)
            previous?.uncaughtException(thread,error)
        }
        val result=Bundle()
        try {
            val context=targetContext
            runOnMainSync { (context.applicationContext as Application).initAfterUnlock() }
            runBlocking {
                if(args.containsKey("code")) {
                    val origin=args.getString("origin")!!
                    check(origin=="https://10.0.2.2:42443") { "This test accepts only the isolated local server" }
                    val enrolled=applyProvisioningExtras(context,ProvisioningExtras(origin,"",args.getString("code")!!))
                    result.putString("enrollment",enrolled.fold({"ready"},{"enrolled/setup result: ${it.message}"}))
                }
                result.putBoolean("authenticatedPolicyFetch",performMdmSync(context))
                CommandListenerService.start(context)
                if(args.getString("grant")=="true") AppNetworkPolicy.launch(context,"local.netclient") {}
                if(args.getBoolean("launch",false)) {
                    runOnMainSync {
                        AppNetworkPolicy.launch(context,"local.netclient") {
                            context.startActivity(Intent().setClassName("local.netclient","local.networktest.Client").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    }
                }
            }
            val start=SystemClock.elapsedRealtime()
            val until=start+(args.getString("hold")?.toLongOrNull() ?: 100_000L)
            var launched=false
            while(SystemClock.elapsedRealtime()<until) {
                if(!launched && args.containsKey("launchDelay") && SystemClock.elapsedRealtime()-start>=args.getLong("launchDelay")) {
                    launched=true
                    runOnMainSync {
                        AppNetworkPolicy.launch(context,"local.netclient") {
                            context.startActivity(Intent().setClassName("local.netclient","local.networktest.Client").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    }
                }
                SystemClock.sleep(1000)
            }
            result.putString("network",AppNetworkPolicy.observation(context).toString())
            result.putLong("revision",cachedPolicy()?.policyRevision ?: -1)
            finish(-1,result)
        } catch(e:Exception) {result.putString("failure",android.util.Log.getStackTraceString(e));finish(0,result)}
    }
}
