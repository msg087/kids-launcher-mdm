package com.kidslauncher.mdm.test;

import android.app.Instrumentation;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.os.Bundle;
import android.os.SystemClock;
import java.io.File;
import java.io.FileOutputStream;
import java.util.HashMap;
import java.util.Map;

/** Test setup for an emulator owned by the actual launcher, never included in release APKs.
 * Injects a local accepted application/network policy; does NOT claim server authentication. */
public final class NetworkInstrumentation extends Instrumentation {
    private String mode;
    @Override public void onCreate(Bundle args) {
        mode = args.getString("mode", "block");
        super.onCreate(args);
        start();
    }
    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            Context context = getTargetContext();
            ClassLoader loader = context.getClassLoader();
            runOnMainSync(() -> ((com.kidslauncher.mdm.Application) context.getApplicationContext()).initAfterUnlock());
            Object preferences = loader.loadClass("com.kidslauncher.mdm.preferences.LauncherPreferences").getMethod("mdm").invoke(null);
            int minutes = mode.equals("allow") ? -1 : mode.equals("timed") ? 1 : 0;
            String policy = "{\"app_access_mode\":\"allowlist\",\"allowlist\":[\"local.allowed\",\"local.netclient\"],\"network_rules\":{\"local.netclient\":" + minutes + "},\"vpn_filter_enabled\":true}";
            preferences.getClass().getMethod("kidModePolicy", String.class).invoke(preferences, policy);
            DevicePolicyManager dpm = context.getSystemService(DevicePolicyManager.class);
            ComponentName admin = new ComponentName(context, "com.kidslauncher.mdm.server.MdmDeviceAdminReceiver");
            for (String pkg : new String[]{"local.allowed", "local.netclient"}) {
                dpm.setApplicationHidden(admin, pkg, false);
                dpm.setPackagesSuspended(admin, new String[]{pkg}, false);
            }
            try (FileOutputStream file = new FileOutputStream(new File(context.getFilesDir(), "dns_blocklist.snapshot"))) {
                file.write("{\"version\":\"network-qualification\",\"domains\":{\"blocked.example\":\"Test\"},\"allowed_domains\":[]}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            Class<?> dns = loader.loadClass("com.kidslauncher.mdm.server.DnsFilterEngine");
            dns.getMethod("loadFromDisk", Context.class).invoke(dns.getField("INSTANCE").get(null), context);
            Class<?> network = loader.loadClass("com.kidslauncher.mdm.server.AppNetworkPolicy");
            Object instance = network.getField("INSTANCE").get(null);
            Map<String,Integer> rules = new HashMap<>();
            rules.put("local.netclient", minutes);
            runOnMainSync(() -> {
                try {
                    network.getMethod("configure", Context.class, Map.class, long.class).invoke(instance, context, rules, 0L);
                    if (mode.equals("timed")) {
                        Class<?> action = loader.loadClass("kotlin.jvm.functions.Function0");
                        Object launch = java.lang.reflect.Proxy.newProxyInstance(loader, new Class<?>[]{action},
                            (proxy, method, params) -> loader.loadClass("kotlin.Unit").getField("INSTANCE").get(null));
                        network.getMethod("launch", Context.class, String.class, action).invoke(instance, context, "local.netclient", launch);
                    }
                } catch (Exception e) { throw new IllegalStateException(e); }
            });
            SystemClock.sleep(2500);
            result.putString("observation", network.getMethod("observation", Context.class).invoke(instance, context).toString());
            finish(-1, result);
        } catch (Exception e) {
            result.putString("failure", android.util.Log.getStackTraceString(e));
            finish(0, result);
        }
    }
}
