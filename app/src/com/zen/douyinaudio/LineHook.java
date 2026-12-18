package com.zen.douyinaudio;

import android.app.Application;
import android.content.Context;
import android.telephony.TelephonyManager;
import android.widget.Toast;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

// LINE region spoof, added 2026-12-13 (1.6bug1).
// LINE refuses Google login from mainland China based on SIM/network
// country even behind a Japanese proxy node. Present a Japanese SIM
// (NTT DOCOMO 44010) to LINE only; no other app is touched.
public class LineHook {
    private static final String TAG = "DyAudio: line ";

    public static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        hookReturn("getSimCountryIso", "jp");
        hookReturn("getNetworkCountryIso", "jp");
        hookReturn("getSimOperator", "44010");
        hookReturn("getNetworkOperator", "44010");
        hookReturn("getSimOperatorName", "NTT DOCOMO");
        hookReturn("getNetworkOperatorName", "NTT DOCOMO");
        try {
            XposedHelpers.findAndHookMethod(Application.class, "attach",
                    Context.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Context ctx = (Context) param.args[0];
                            Toast.makeText(ctx, "Zen LINE 1.6bug1",
                                    Toast.LENGTH_SHORT).show();
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "toast hook failed: " + t);
        }
        XposedBridge.log(TAG + "init done");
    }

    private static void hookReturn(String method, final String value) {
        try {
            XposedBridge.hookAllMethods(TelephonyManager.class, method,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            param.setResult(value);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + method + " hook failed: " + t);
        }
    }
}
