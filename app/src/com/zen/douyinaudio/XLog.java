package com.zen.douyinaudio;

import java.lang.reflect.Method;

// Logs via XposedBridge when running inside a hooked process (Douyin),
// falls back to android.util.Log in the module's own process (SaveService),
// where the Xposed API classes do not exist.
public final class XLog {
    private static Method xposedLog;
    private static boolean tried;

    public static void log(String msg) {
        try {
            if (!tried) {
                tried = true;
                try {
                    Class<?> c = Class.forName("de.robv.android.xposed.XposedBridge");
                    xposedLog = c.getMethod("log", String.class);
                } catch (Throwable ignored) {
                    xposedLog = null;
                }
            }
            if (xposedLog != null) {
                xposedLog.invoke(null, msg);
                return;
            }
        } catch (Throwable ignored) {
        }
        android.util.Log.i("DyAudio", msg);
    }
}
