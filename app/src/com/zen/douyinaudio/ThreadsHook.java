package com.zen.douyinaudio;

import android.app.Application;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileWriter;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.AndroidAppHelper;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

// Threads ad-blocking (v3.28), clean-room reimplementation in plain Java
// per threads-design.md. Fully isolated from Douyin/XHS code: MainHook
// dispatches here only for com.instagram.barcelona.
//
// Layers (independent — losing one does not lose the rest):
//  1. Feed boundary: runtime dex discovery finds methods (int, int, List)
//     -> non-void whose code references the "Sponsored" string; installed
//     only on 1-8 matches, else nothing broad. The List argument is
//     sanitized before and after the call.
//  2. Pando: com.facebook.pando.TreeJNI List accessors (shape-selected:
//     returns List, non-abstract, non-native) have ad items removed from
//     the returned list.
//  3. Permalink: the single static method (OwnClass) -> Object (the
//     reply-ads fetch use case) is short-circuited so no request is sent;
//     installed only on exactly one match.
//  4. Rendered label: a TextView whose text is exactly "Sponsored" or
//     "Ad" gets its feed card collapsed (inert on Compose builds).
//
// Fail-open everywhere: unclassifiable items are left alone; no layer
// throws into the host app. No single global lock: hook code runs on
// multiple threads and can re-enter class init (Atomic* + ConcurrentHashMap
// only). Translation was removed entirely in v3.28 (user: the system
// long-press menu already has Translate) — no clipboard hooks, no
// translate endpoint, no translation UI in this file.
public final class ThreadsHook {
    private static final String TAG = "ZenThreads: ";
    private static final String THREADS_PKG = "com.instagram.barcelona";
    private static final String PANDO_CLASS = "com.facebook.pando.TreeJNI";
    private static final int MAX_BOUNDARY_MATCHES = 8;
    private static final int[] RETRY_DELAYS_MS = {250, 1000, 3000};
    private static final int MAX_DISCOVERY_ATTEMPTS = 4; // 1 + 3 retries

    private static volatile ClassLoader appLoader;
    private static final AtomicBoolean discoveryStarted = new AtomicBoolean(false);
    private static volatile boolean boundaryInstalled = false;
    private static volatile boolean permalinkInstalled = false;
    private static volatile boolean pandoInstalled = false;
    private static volatile boolean labelInstalled = false;
    private static volatile boolean readyToastShown = false;

    private static final AtomicInteger boundaryBatches = new AtomicInteger(0);
    private static final AtomicInteger boundaryRemoved = new AtomicInteger(0);
    private static final AtomicInteger pandoRemoved = new AtomicInteger(0);
    private static final AtomicInteger pandoHits = new AtomicInteger(0);
    private static final AtomicInteger labelHidden = new AtomicInteger(0);
    private static final AtomicInteger permalinkShort = new AtomicInteger(0);

    // Views whose ad card was already hidden (main-thread use only).
    private static final WeakHashMap<View, Boolean> labelDone = new WeakHashMap<View, Boolean>();

    private ThreadsHook() {
    }

    public static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!THREADS_PKG.equals(lpparam.packageName)) return;
        if (!lpparam.packageName.equals(lpparam.processName)) return;
        appLoader = lpparam.classLoader;
        XposedBridge.log(TAG + "loaded into " + lpparam.processName);

        installLabelLayer();
        installPandoLayer();

        // Discovery runs after Application.attach() (class loader ready).
        // attach() is final on Application, so it cannot be overridden away.
        try {
            XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            startDiscovery();
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "attach hook failed: " + t);
        }
        // Backup: onCreate (may be overridden without super call, so the
        // attach hook above is the primary trigger).
        try {
            XposedHelpers.findAndHookMethod(Application.class, "onCreate",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            startDiscovery();
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "onCreate hook failed: " + t);
        }
        // Last resort: if neither fired, start anyway after 5s.
        new Thread(new Runnable() {
            @Override
            public void run() {
                sleepQuietly(5000);
                startDiscovery();
            }
        }, "ZenThreadsDiscoverFallback").start();
    }

    // ---------- logging ----------

    private static void log(String line) {
        XposedBridge.log(TAG + line);
        try {
            File dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS);
            FileWriter w = new FileWriter(new File(dir, "ZenThreadsDiag.txt"), true);
            w.write(new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date())
                    + " [formal] " + line + "\n");
            w.close();
        } catch (Throwable ignored) {
        }
    }

    private static Context appContext() {
        try {
            android.app.Application app = AndroidAppHelper.currentApplication();
            if (app != null) return app;
        } catch (Throwable ignored) {
        }
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = XposedHelpers.callStaticMethod(at, "currentApplication");
            if (app instanceof Context) return (Context) app;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void toastOnce(final String msg) {
        if (readyToastShown) return;
        readyToastShown = true;
        final Context ctx = appContext();
        if (ctx == null) return;
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (Throwable ignored) {
        }
    }

    // ---------- discovery (boundary + permalink) ----------

    private static void startDiscovery() {
        if (!discoveryStarted.compareAndSet(false, true)) return;
        new Thread(new Runnable() {
            @Override
            public void run() {
                runDiscoveryAttempt(0);
            }
        }, "ZenThreadsDiscover").start();
    }

    private static void runDiscoveryAttempt(int attempt) {
        try {
            ThreadsDexScan.Result r = ThreadsDexScan.scanApk(apkPaths(appContext()));
            log("dex scan attempt " + attempt + ": " + r.dexFiles + " dex, "
                    + r.classes + " classes, " + r.methods + " methods, boundary="
                    + r.boundary.size() + ", permalink=" + r.permalink.size()
                    + (r.error != null ? ", err=" + r.error : ""));
            boolean needRetry = false;
            if (r.boundary.size() >= 1 && r.boundary.size() <= MAX_BOUNDARY_MATCHES) {
                installBoundary(r.boundary);
            } else if (r.boundary.size() > MAX_BOUNDARY_MATCHES) {
                log("boundary: " + r.boundary.size()
                        + " matches, too many, not installing");
            } else {
                log("boundary: no match");
                needRetry = true;
            }
            if (r.permalink.size() == 1) {
                installPermalink(r.permalink.get(0));
            } else if (r.permalink.size() > 1) {
                log("permalink: " + r.permalink.size()
                        + " matches, not installing (need exactly 1)");
            } else {
                log("permalink: no match");
            }
            if (needRetry && attempt + 1 < MAX_DISCOVERY_ATTEMPTS) {
                int delay = RETRY_DELAYS_MS[Math.min(attempt, RETRY_DELAYS_MS.length - 1)];
                sleepQuietly(delay);
                runDiscoveryAttempt(attempt + 1);
                return;
            }
            onDiscoveryDone();
        } catch (Throwable t) {
            log("discovery error: " + t);
            if (attempt + 1 < MAX_DISCOVERY_ATTEMPTS) {
                int delay = RETRY_DELAYS_MS[Math.min(attempt, RETRY_DELAYS_MS.length - 1)];
                sleepQuietly(delay);
                runDiscoveryAttempt(attempt + 1);
                return;
            }
            onDiscoveryDone();
        }
    }

    private static void onDiscoveryDone() {
        log("layers: boundary=" + boundaryInstalled + " pando=" + pandoInstalled
                + " permalink=" + permalinkInstalled + " label=" + labelInstalled);
        if (boundaryInstalled || pandoInstalled || permalinkInstalled || labelInstalled) {
            toastOnce("Zen：去广告已就位");
        } else {
            log("no Threads ad-block layer installed");
        }
    }

    private static List<String> apkPaths(Context ctx) {
        List<String> out = new ArrayList<String>();
        if (ctx == null) return out;
        try {
            ApplicationInfo ai = ctx.getPackageManager()
                    .getApplicationInfo(THREADS_PKG, 0);
            if (ai.sourceDir != null) out.add(ai.sourceDir);
            if (ai.splitSourceDirs != null) {
                for (String s : ai.splitSourceDirs) out.add(s);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    // ---------- layer 1: feed boundary ----------

    private static void installBoundary(List<ThreadsDexScan.MethodRef> methods) {
        if (boundaryInstalled) return;
        for (ThreadsDexScan.MethodRef m : methods) {
            try {
                Class<?> clazz = Class.forName(m.className, false, appLoader);
                XposedHelpers.findAndHookMethod(clazz, m.methodName,
                        int.class, int.class, java.util.List.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                sanitizeBoundaryArgs(param);
                            }

                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                sanitizeBoundaryAfter(param);
                            }
                        });
                log("boundary installed: " + m);
            } catch (Throwable t) {
                log("boundary hook failed " + m + ": " + t);
            }
        }
        boundaryInstalled = true;
    }

    // Before the batch reaches the feed cache: swap the List argument for
    // a filtered copy (the original list may be unmodifiable).
    private static void sanitizeBoundaryArgs(XC_MethodHook.MethodHookParam param) {
        try {
            if (param.args == null || param.args.length < 3) return;
            Object arg = param.args[2];
            if (!(arg instanceof List)) return;
            List<?> list = (List<?>) arg;
            if (list.isEmpty()) return;
            List<Object> kept = ThreadsAdCheck.filterAds(list);
            int removed = list.size() - kept.size();
            if (removed > 0) {
                param.args[2] = kept;
                boundaryRemoved.addAndGet(removed);
            }
            int n = boundaryBatches.incrementAndGet();
            if (removed > 0 && (n <= 5 || n % 100 == 0)) {
                log("boundary batch #" + n + ": removed " + removed + " ad items");
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "boundary before error: " + t);
        }
    }

    // After the call: the method may have added items to the (now our)
    // list; remove late arrivals in place.
    private static void sanitizeBoundaryAfter(XC_MethodHook.MethodHookParam param) {
        try {
            if (param.args == null || param.args.length < 3) return;
            Object arg = param.args[2];
            if (!(arg instanceof List)) return;
            int removed = ThreadsAdCheck.removeAdsInPlace((List<?>) arg);
            if (removed > 0) {
                boundaryRemoved.addAndGet(removed);
                log("boundary after: removed " + removed + " late ad items");
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------- layer 2: Pando ----------

    private static void installPandoLayer() {
        try {
            Class<?> tree = Class.forName(PANDO_CLASS, false, appLoader);
            Set<String> names = new HashSet<String>();
            for (Method m : tree.getDeclaredMethods()) {
                if (List.class.isAssignableFrom(m.getReturnType())
                        && !Modifier.isAbstract(m.getModifiers())
                        && !Modifier.isNative(m.getModifiers())
                        && !Modifier.isStatic(m.getModifiers())) {
                    names.add(m.getName());
                }
            }
            for (final String name : names) {
                try {
                    XposedBridge.hookAllMethods(tree, name, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Object res = param.getResult();
                                if (!(res instanceof List)) return;
                                List<?> list = (List<?>) res;
                                if (list.isEmpty()) return;
                                Object first = list.get(0);
                                if (first == null || first instanceof String
                                        || first instanceof Number
                                        || first instanceof Boolean) {
                                    return; // primitive list, not feed items
                                }
                                int removed = ThreadsAdCheck.removeAdsInPlace(list);
                                if (removed > 0) {
                                    int total = pandoRemoved.addAndGet(removed);
                                    int hits = pandoHits.incrementAndGet();
                                    if (hits <= 5 || total % 50 == 0) {
                                        log("pando: removed " + removed
                                                + " ad items (total " + total + ")");
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                } catch (Throwable t) {
                    log("pando hook failed for " + name + ": " + t);
                }
            }
            if (!names.isEmpty()) {
                pandoInstalled = true;
                log("pando installed: " + names.size() + " accessor names: " + names);
            } else {
                log("pando: no List accessors found on TreeJNI");
            }
        } catch (Throwable t) {
            log("pando layer failed: " + t);
        }
    }

    // ---------- layer 3: permalink reply-ads fetch ----------

    private static void installPermalink(ThreadsDexScan.MethodRef m) {
        if (permalinkInstalled) return;
        try {
            Class<?> clazz = Class.forName(m.className, false, appLoader);
            // The single parameter is the use-case class itself.
            XposedHelpers.findAndHookMethod(clazz, m.methodName, clazz,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            int n = permalinkShort.incrementAndGet();
                            if (n <= 5) {
                                log("permalink fetch short-circuited #" + n);
                            }
                            param.setResult(null);
                        }
                    });
            permalinkInstalled = true;
            log("permalink installed: " + m);
        } catch (Throwable t) {
            log("permalink hook failed " + m + ": " + t);
        }
    }

    // ---------- layer 4: rendered "Sponsored"/"Ad" label ----------

    private static void installLabelLayer() {
        try {
            XposedBridge.hookAllMethods(TextView.class, "setText", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args == null || param.args.length == 0) return;
                        if (!(param.args[0] instanceof CharSequence)) return;
                        String s = param.args[0].toString().trim();
                        if (!"Sponsored".equals(s) && !"Ad".equals(s)) return;
                        hideAdCard((TextView) param.thisObject);
                    } catch (Throwable ignored) {
                    }
                }
            });
            labelInstalled = true;
            log("label layer installed");
        } catch (Throwable t) {
            log("label layer failed: " + t);
        }
    }

    private static void hideAdCard(final TextView tv) {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (labelDone.containsKey(tv)) return;
                    final Runnable hide = new Runnable() {
                        @Override
                        public void run() {
                            try {
                                if (labelDone.containsKey(tv)) return;
                                labelDone.put(tv, Boolean.TRUE);
                                View card = findAdCard(tv);
                                if (card != null) {
                                    card.setVisibility(View.GONE);
                                    int n = labelHidden.incrementAndGet();
                                    if (n <= 5) log("label: hid ad card #" + n);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    };
                    if (tv.isAttachedToWindow()) {
                        tv.post(hide);
                    } else {
                        tv.addOnAttachStateChangeListener(
                                new View.OnAttachStateChangeListener() {
                                    @Override
                                    public void onViewAttachedToWindow(View v) {
                                        v.removeOnAttachStateChangeListener(this);
                                        v.post(hide);
                                    }

                                    @Override
                                    public void onViewDetachedFromWindow(View v) {
                                    }
                                });
                    }
                } catch (Throwable ignored) {
                }
            }
        });
    }

    // The feed card is the RecyclerView item root holding the label; if no
    // RecyclerView ancestor exists, fall back to the highest wide/tall
    // ancestor below the decor view. Returns null if nothing card-like.
    private static View findAdCard(View label) {
        try {
            DisplayMetrics dm = label.getResources().getDisplayMetrics();
            int sw = dm.widthPixels;
            int sh = dm.heightPixels;
            View cur = label;
            View fallback = null;
            while (cur.getParent() instanceof View) {
                View parent = (View) cur.getParent();
                if (parent.getClass().getName().contains("RecyclerView")) {
                    return cur;
                }
                cur = parent;
                if (cur.getClass().getName().contains("DecorView")) break;
                if (cur instanceof ViewGroup) {
                    if (cur.getWidth() >= sw * 0.85 && cur.getHeight() >= sh * 0.20) {
                        fallback = cur; // highest matching ancestor wins
                    }
                }
            }
            return fallback;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
