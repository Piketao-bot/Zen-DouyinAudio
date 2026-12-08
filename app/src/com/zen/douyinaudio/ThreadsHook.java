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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.AndroidAppHelper;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

// Threads ad-blocking (v3.29), clean-room reimplementation in plain Java
// per threads-design.md. Fully isolated from Douyin/XHS code: MainHook
// dispatches here only for com.instagram.barcelona.
//
// v3.29: rewritten after offline analysis of the real Threads 457 dex.
// v3.28 failed on-device because its discovery rules did not match 457:
// the dex class_data index is per-list (v3.28 accumulated across
// direct+virtual methods, misattributing most virtual methods), the
// 16-dex cap truncated the scan, no exact "Sponsored" string exists, no
// (int, int, List) method exists, and the feed item's unit-type enum has
// obfuscated constant names. The new discovery finds the feed item union
// class by its Ad4adDictImpl field anchor, then the batch methods that
// invoke its unit-type accessor; the classifier checks the enum's name()
// AND toString(), uppercased.
//
// v3.31: fixed the hook-install varargs bug — findAndHookMethod
// was called with (Class[] params, hook), which javac packs into
// Object[]{Class[], hook}; XposedHelpers then rejects the array as a
// parameter type ("parameter type must either be specified as Class
// or String"). All boundary/permalink/copy-link installs failed in
// v3.29 AND v3.30 (the Pando layer alone made v3.29's feed look
// clean on a quick test, masking it). hookWithParams() passes one
// combined Object[] instead. Layers flags now mean "a hook actually
// installed", not "candidates were found".
//
// v3.32: "no app context" fix + ad-block instrumentation (see
// threads-design.md). ThreadsHook now captures the Application object
// from attach()/onCreate() and shares it with ThreadsVideoSave;
// the shortcode parser accepts threads.com and strips ?/#; the
// boundary layer logs firings + unit-type samples, the Pando layer
// logs a call counter, so the next on-device log can tell "method
// never called" apart from "classifier blind". No classifier change:
// offline dex check confirmed X.3AH overrides toString() and carries
// the real name in a String field, so name()+toString() coverage is
// correct, and on-device accessor validation already passed.
//
// v3.33 (save trigger + ad-block, same build): (a) video download
// moves from "Copy link" to the ... menu's Save item (bookmark
// REPLACED — user doesn't want collections; see ThreadsVideoSave);
// (b) boundary installs ALL scan candidates (the 05:39 log proved
// the top-4 methods are per-item cache writes with 1-2 organic
// items each — ads bypass them entirely; Pando classified 200 lists
// and removed 0); (c) the Pando layer now samples the unit types it
// actually sees, so the next log reveals what ad trees look like.
// The ad classifier itself is UNCHANGED in this build (no definite
// classifier bug was found — the samples prove ads simply never
// reach the hooked paths).
//
// v3.34 (repost-video fallback + cache-read sampler):
// (a) Track 1 found the repost video is NOT inside the top-level
// Media: Media has exactly one no-arg Media accessor, A32() ->
// "carousel_parent". Repost/quoted Medias live one level UP on the
// Thread/Post model (interface X/8wq; CYp() = reposted post's Media,
// CU8() = quoted post's Media). The first v3.34 build only added a
// nested-Media fallback, so the william_maple0514 repost was still
// expected to report "no video". SUPERSEDED in this same v3.34 by
// the post-model bridge (ThreadsVideoSave header): Media.A35() ->
// text_post_app_info -> Che() -> post model, the chain the app
// itself uses on the save Media (X.9YX.A08) — no menu capture
// needed; the repost is now resolved from the Media argument.
// ThreadsVideoSave falls back one level to nested Media when the
// top level has no video (shape-discovered, fail-safe, cycle-guarded;
// covers carousel-parent nesting). 60s dedup key still the OUTER
// post's id; "no video" toast only for true non-video posts.
// (b) Track 2 proved with a proper instruction-width dex decode that
// the 10 boundary methods are the COMPLETE set of feed-item-list
// handlers (none missed), the warm feed is vended 1-2 items at a
// time, and ads never pass any hooked path as X.5eY items — so NO
// ad-blocking change ships in this build (no blind change). Instead
// a READ-ONLY sampler on the cache read window
// BarcelonaFeedCache.A07(int)->List (verified offline: the only
// (int)->List method on that class; callers Cache.A09 and the
// suspend read Cache.A0J) records what the UI actually displays,
// settling whether ads sit in the cache list or are injected at
// render time. See installCacheReadSampler for the decision rule.
//
// Layers (independent — losing one does not lose the rest):
//  1. Feed boundary: runtime dex discovery finds List-taking methods
//     that invoke the feed item's unit-type accessor (feed-cache batch
//     methods first). The List arguments are sanitized before and after
//     the call; a List result is filtered too.
//  2. Pando: com.facebook.pando.TreeJNI List accessors (shape-selected:
//     returns List, non-abstract, non-native) have ad items removed from
//     the returned list. Items here are raw trees, so the classifier
//     probes them by Pando field name.
//  3. Permalink: the (UseCase, List) step of PermalinkAdsUseCase that
//     validates/places reply-ad candidates gets its candidate list
//     replaced with an empty list, so no reply ad is placed.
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
    // The Application object itself, captured from Application.attach()
    // / onCreate() (the hook's thisObject IS the Application). The
    // v3.31 save failed with "no app context" because
    // AndroidAppHelper.currentApplication() returned null in the
    // Threads process; a captured reference cannot be null and needs
    // no reflection or hidden-API call. Shared with ThreadsVideoSave.
    private static volatile Context capturedApp;
    // Last successful dex-scan result, shared with ThreadsVideoSave
    // so the media accessors need no second scan. Volatile; may be
    // null before the first discovery attempt finishes.
    static volatile ThreadsDexScan.Result scanResult;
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
    // v3.32 instrumentation counters (see logBoundaryFire): firings
    // per installed boundary method, total firings, and Pando
    // accessor calls that reached classification.
    private static final ConcurrentHashMap<String, AtomicInteger> boundaryFireCounts =
            new ConcurrentHashMap<String, AtomicInteger>();
    private static final AtomicInteger boundaryFireTotal = new AtomicInteger(0);
    private static final AtomicInteger pandoCalls = new AtomicInteger(0);
    // v3.34 cache-read sampler counters (see installCacheReadSampler):
    // reads of the feed window via BarcelonaFeedCache.A07(int)->List.
    private static final AtomicInteger cacheReadCalls = new AtomicInteger(0);
    private static final AtomicInteger cacheReadTotalItems = new AtomicInteger(0);
    private static final AtomicBoolean cacheReadInstalled = new AtomicBoolean(false);
    // v3.35 row-pipeline sampler counters (see installRowSampler):
    // row-mapper calls, and how many backing items had an ad unit.
    private static final AtomicInteger rowCalls = new AtomicInteger(0);
    private static final AtomicInteger rowAdUnits = new AtomicInteger(0);
    private static final AtomicBoolean rowSamplerInstalled = new AtomicBoolean(false);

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

        // Video download (v3.30 copy-link trigger; v3.33: the ... menu's
        // Save item replaces the bookmark — see ThreadsVideoSave).
        // Idempotent, retried from onDiscoveryDone() if the class is
        // not loadable yet at this point.
        ThreadsVideoSave.init(appLoader);

        // Discovery runs after Application.attach() (class loader ready).
        // attach() is final on Application, so it cannot be overridden away.
        // The hook's thisObject is the Application itself — capture it
        // as the guaranteed app Context (v3.32, see capturedApp).
        try {
            XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                capturedApp = (Context) param.thisObject;
                            } catch (Throwable ignored) {
                            }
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
                            try {
                                capturedApp = (Context) param.thisObject;
                            } catch (Throwable ignored) {
                            }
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

    // Package-visible: the Application captured at attach/onCreate.
    // ThreadsVideoSave's first Context source (v3.32).
    static Context capturedAppContext() {
        return capturedApp;
    }

    static Context appContext() {
        Context c = capturedApp;
        if (c != null) return c;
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
            scanResult = r; // shared with ThreadsVideoSave
            log("dex scan attempt " + attempt + ": " + r.dexFiles + " dex, "
                    + r.classes + " classes, " + r.methods + " methods"
                    + ", feedItem=" + r.feedItemClass
                    + ", accessors=" + r.unitTypeAccessors.size()
                    + ", boundary=" + r.boundary.size()
                    + ", permalinkA06=" + (r.permalinkA06 != null)
                    + ", legacyBoundary=" + r.legacyBoundary.size()
                    + ", legacyPermalink=" + r.legacyPermalink.size()
                    + ", mediaVideo=" + r.mediaVideoVersionsMethod
                    + ", mediaCarousel=" + r.mediaCarouselMethod
                    + ", saveToggle=" + r.saveToggleCandidates.size()
                    + ", saveOp=" + r.saveOpCandidates.size()
                    + ", mediaId=" + r.mediaIdMethod
                    + ", rowMapper=" + r.rowMapper
                    + ", rowUnitArg=" + r.rowMapperUnitArg
                    + (r.error != null ? ", err=" + r.error : ""));
            // Validate the unit-type accessor at runtime: the enum it
            // returns must declare ad/recommendation constants (checked
            // via name() and toString(), uppercased — 457 obfuscates the
            // constant names). This confirms the feed-item anchor.
            String validAccessor = validateUnitTypeAccessor(r);
            if (validAccessor != null) {
                log("unit-type accessor validated: "
                        + r.feedItemClass + "." + validAccessor);
            } else {
                log("unit-type accessor NOT validated (installing anyway,"
                        + " classifier is fail-open)");
            }
            if (!r.boundary.isEmpty()) {
                installBoundary(rankBoundary(r.boundary), validAccessor);
            } else if (r.legacyBoundary.size() >= 1
                    && r.legacyBoundary.size() <= MAX_BOUNDARY_MATCHES) {
                installLegacyBoundary(r.legacyBoundary);
            } else if (!r.legacyBoundary.isEmpty()) {
                log("legacy boundary: " + r.legacyBoundary.size()
                        + " matches, too many, not installing");
            } else {
                log("boundary: no match");
            }
            if (r.permalinkA06 != null) {
                installPermalinkA06(r.permalinkA06);
            } else if (r.legacyPermalink.size() == 1) {
                installLegacyPermalink(r.legacyPermalink.get(0));
            } else if (r.legacyPermalink.size() > 1) {
                log("permalink: " + r.legacyPermalink.size()
                        + " matches, not installing (need exactly 1)");
            } else {
                log("permalink: no match");
            }
            boolean needRetry = !boundaryInstalled && !permalinkInstalled;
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

    // FeedCache classes first (the cache ingest is the primary target),
    // then the rest in scan order. v3.33: NO cap — the 05:39 log proved
    // the top-4 methods are per-item cache writes (1-2 items each, all
    // organic THREAD), so the real feed batch must be among the other
    // 6 candidates; install all of them. The classifier is fail-open
    // (a List is only replaced when an ad was actually removed), so
    // extra candidates are safe.
    private static List<ThreadsDexScan.MethodRef> rankBoundary(
            List<ThreadsDexScan.MethodRef> in) {
        List<ThreadsDexScan.MethodRef> ranked =
                new ArrayList<ThreadsDexScan.MethodRef>();
        List<ThreadsDexScan.MethodRef> rest =
                new ArrayList<ThreadsDexScan.MethodRef>();
        for (ThreadsDexScan.MethodRef m : in) {
            if (m.className.contains("FeedCache")) {
                ranked.add(m);
            } else {
                rest.add(m);
            }
        }
        ranked.addAll(rest);
        log("boundary: " + in.size() + " candidates, installing all " + ranked.size());
        return ranked;
    }

    // Returns the validated accessor method name, or null. A candidate
    // validates when its return type is an enum whose constants mention
    // ad or recommendation unit names (name() or toString(), uppercased).
    private static String validateUnitTypeAccessor(ThreadsDexScan.Result r) {
        if (r.feedItemClass == null || r.unitTypeAccessors.isEmpty()) {
            return null;
        }
        try {
            Class<?> feedItem = Class.forName(r.feedItemClass, false, appLoader);
            for (ThreadsDexScan.MethodRef acc : r.unitTypeAccessors) {
                Method m;
                try {
                    m = feedItem.getDeclaredMethod(acc.methodName);
                } catch (Throwable ignored) {
                    continue;
                }
                Class<?> ret = m.getReturnType();
                if (ret == null || !ret.isEnum()) continue;
                Object[] constants;
                try {
                    constants = ret.getEnumConstants();
                } catch (Throwable ignored) {
                    continue;
                }
                if (constants == null) continue;
                for (Object o : constants) {
                    Enum<?> e = (Enum<?>) o;
                    if (ThreadsAdCheck.isAdUnitName(e.name())
                            || ThreadsAdCheck.isAdUnitName(e.toString())) {
                        return acc.methodName;
                    }
                    String n = e.name().toUpperCase(Locale.US);
                    if (n.contains("NETEGO") || n.startsWith("SUGGESTED_")) {
                        return acc.methodName;
                    }
                }
            }
        } catch (Throwable t) {
            log("accessor validation error: " + t);
        }
        return null;
    }

    // Hook a method whose parameter types were resolved at runtime.
    // findAndHookMethod takes varargs: passing a Class[] PLUS the
    // callback as separate arguments makes javac pack them into
    // Object[]{Class[], hook}, so XposedHelpers sees the array itself
    // as a parameter type and throws "parameter type must either be
    // specified as Class or String" (v3.29/v3.30 on-device failure —
    // every boundary/permalink/copy-link install failed this way).
    // The single combined Object[] below is passed as the varargs
    // array itself, so each Class lands as one parameter type.
    // Do NOT call findAndHookMethod(clazz, name, paramsArray, hook)
    // directly anywhere. Package-visible so ThreadsVideoSave can use it.
    static XC_MethodHook.Unhook hookWithParams(Class<?> clazz, String methodName,
                                               Class<?>[] params, XC_MethodHook hook) {
        Object[] args = new Object[params.length + 1];
        System.arraycopy(params, 0, args, 0, params.length);
        args[params.length] = hook;
        return XposedHelpers.findAndHookMethod(clazz, methodName, args);
    }

    // Resolve a dex type descriptor to a Class for hooking. Primitives,
    // common java types, arrays, and app classes via the app loader.
    private static Class<?> resolveType(String desc) throws Exception {
        if ("I".equals(desc)) return int.class;
        if ("Z".equals(desc)) return boolean.class;
        if ("J".equals(desc)) return long.class;
        if ("D".equals(desc)) return double.class;
        if ("F".equals(desc)) return float.class;
        if ("B".equals(desc)) return byte.class;
        if ("C".equals(desc)) return char.class;
        if ("S".equals(desc)) return short.class;
        if ("V".equals(desc)) return void.class;
        if (desc.startsWith("[")) {
            return Class.forName(desc.replace('/', '.'), false, appLoader);
        }
        if (desc.startsWith("L") && desc.endsWith(";")) {
            String name = desc.substring(1, desc.length() - 1).replace('/', '.');
            return Class.forName(name, false, appLoader);
        }
        throw new Exception("unresolvable descriptor " + desc);
    }

    private static Class<?>[] resolveParams(ThreadsDexScan.MethodRef m)
            throws Exception {
        Class<?>[] out = new Class<?>[m.paramDescs.length];
        for (int i = 0; i < m.paramDescs.length; i++) {
            out[i] = resolveType(m.paramDescs[i]);
        }
        return out;
    }

    private static void onDiscoveryDone() {
        log("layers: boundary=" + boundaryInstalled + " pando=" + pandoInstalled
                + " permalink=" + permalinkInstalled + " label=" + labelInstalled
                + " savehook=" + ThreadsVideoSave.isSaveHookInstalled());
        // v3.34: read-only sampler on the cache read window (see
        // installCacheReadSampler) — diagnostic only, no filtering.
        installCacheReadSampler();
        // v3.35: read-only sampler on the row pipeline (see
        // installRowSampler) — diagnostic only, no filtering.
        installRowSampler();
        // Retry the video-download hook install in case the use-case
        // class was not loadable at init() time (init is idempotent).
        ThreadsVideoSave.init(appLoader);
        if (boundaryInstalled || pandoInstalled || permalinkInstalled || labelInstalled) {
            toastOnce("Zen：去广告已就位");
        } else {
            log("no Threads ad-block layer installed");
        }
    }

    static List<String> apkPaths(Context ctx) {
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

    private static void installBoundary(List<ThreadsDexScan.MethodRef> methods,
                                        final String validAccessor) {
        if (boundaryInstalled) return;
        int installed = 0;
        for (final ThreadsDexScan.MethodRef m : methods) {
            // Only install candidates that invoke the validated accessor
            // (when validation succeeded — otherwise install anyway,
            // the classifier is fail-open).
            if (validAccessor != null && m.accessorName != null
                    && !validAccessor.equals(m.accessorName)) {
                log("boundary skip (wrong accessor): " + m);
                continue;
            }
            try {
                Class<?> clazz = Class.forName(m.className, false, appLoader);
                Class<?>[] params = resolveParams(m);
                final List<Integer> listArgs = m.listArgIndices;
                final boolean returnsList =
                        "Ljava/util/List;".equals(m.returnDesc);
                final String tag = shortBoundaryTag(m);
                hookWithParams(clazz, m.methodName, params,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                logBoundaryFire(tag, param);
                                sanitizeBoundaryArgs(param, listArgs);
                            }

                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                sanitizeBoundaryAfter(param, listArgs, returnsList);
                            }
                        });
                installed++;
                log("boundary installed: " + m);
            } catch (Throwable t) {
                log("boundary hook failed " + m + ": " + t);
            }
        }
        // v3.31: the flag means "at least one hook actually installed",
        // not "candidates were found" — the old unconditional set hid
        // the v3.29/v3.30 total install failure from the diag.
        if (installed > 0) boundaryInstalled = true;
        log("boundary: installed " + installed + "/" + methods.size() + " hooks");
    }

    // Legacy v3.28 boundary: (int, int, List) -> non-void. Kept as a
    // fallback for older Threads versions only.
    private static void installLegacyBoundary(List<ThreadsDexScan.MethodRef> methods) {
        if (boundaryInstalled) return;
        int installed = 0;
        for (ThreadsDexScan.MethodRef m : methods) {
            try {
                Class<?> clazz = Class.forName(m.className, false, appLoader);
                final List<Integer> listArgs = new ArrayList<Integer>();
                listArgs.add(2);
                final String tag = shortBoundaryTag(m);
                XposedHelpers.findAndHookMethod(clazz, m.methodName,
                        int.class, int.class, java.util.List.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                logBoundaryFire(tag, param);
                                sanitizeBoundaryArgs(param, listArgs);
                            }

                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                sanitizeBoundaryAfter(param, listArgs, false);
                            }
                        });
                installed++;
                log("legacy boundary installed: " + m);
            } catch (Throwable t) {
                log("legacy boundary hook failed " + m + ": " + t);
            }
        }
        // v3.31: flag means a hook actually installed (see installBoundary).
        if (installed > 0) boundaryInstalled = true;
        log("legacy boundary: installed " + installed + "/" + methods.size() + " hooks");
    }

    // ---------- v3.34: cache-read sampler (diagnostic only) ----------
    //
    // v3.33 log proved ads bypass every hooked path: all 10 boundary
    // methods fire but only ever see 1-2 organic THREAD items, and
    // Pando classified 3200 lists with 0 removals. Offline dex research
    // (FeedProbe, proper instruction-width decode) proved the 10 are
    // the COMPLETE set of feed-item-list handlers — no batch method was
    // missed — and in a warm session the feed is vended 1-2 items at a
    // time. The one untested path is the cache READ window the UI
    // actually displays: MainViewModel -> Orchestrator.A02(int) ->
    // Cache.A0J(int) -> Cache.A07(int)->List. This sampler hooks that
    // read (afterHookedMethod, READ-ONLY, no filtering, no behaviour
    // change) and samples what the window contains, so the next log
    // settles whether ads sit in the cache list or are injected at
    // render time. Decision rule: samples showing unit=AD/AD4AD or
    // ad4ad=true -> filter the A07 result in the next build (the
    // classifier already handles it); all-THREAD samples while ads
    // are still visible -> render-time injection, sample the row
    // pipeline next.
    //
    // v3.35 (ad-block evidence round 2, diagnostics only — NO
    // filtering change): the v3.34 cache sampler never fired in its
    // 30s session, and the v3.33 log proved a real 157-item batch
    // reached X.3Zo.A00 with zero classifier-flagged ads. Two new
    // read-only samplers: (a) row pipeline — the mapToFeedRows
    // combine lambda's row mapper (X.4Fz.A00 in 457,
    // shape-discovered) is hooked afterHookedMethod; each call logs
    // the backing item's unit (rowUnitOf unwraps the X.3zX wrapper
    // to the X.756 payload's unit enum), the feed kind (FOR_YOU
    // etc.) and the rows produced, first 5 + every 25th
    // ("row sample: unit=.. kind=.. rows=.."); (b) full-batch unit
    // distribution — when a boundary list has > 5 items, the unit
    // values across the WHOLE list are counted ("boundary batch
    // dist: items=N THREAD=.. AD=.. ?=.."). Both counters also feed
    // the boundary summary line (rowCalls=/rowAd=). Classifier
    // unchanged.
    //
    // Discovery: BarcelonaFeedCache (unobfuscated in 457) must have
    // exactly one (int)->List method (verified offline: A07, the only
    // one; its callers are Cache.A09 and the suspend read Cache.A0J);
    // otherwise nothing installs. A07 is private — Xposed can still
    // hook it (findAndHookMethod uses getDeclaredMethods).
    private static void installCacheReadSampler() {
        if (!cacheReadInstalled.compareAndSet(false, true)) return;
        try {
            Class<?> cache = Class.forName(
                    "com.instagram.barcelona.feed.data.cache.BarcelonaFeedCache",
                    false, appLoader);
            Method target = null;
            for (Method m : cache.getDeclaredMethods()) {
                if (m.getParameterTypes().length != 1) continue;
                if (m.getParameterTypes()[0] != int.class) continue;
                if (!List.class.isAssignableFrom(m.getReturnType())) continue;
                if (target != null) {
                    log("cache read sampler: ambiguous (int)->List methods,"
                            + " not installing");
                    return;
                }
                target = m;
            }
            if (target == null) {
                log("cache read sampler: no (int)->List method, not installing");
                return;
            }
            final String sig = "BarcelonaFeedCache." + target.getName() + "(int)->List";
            hookWithParams(cache, target.getName(), new Class<?>[]{int.class},
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                int n = cacheReadCalls.incrementAndGet();
                                Object res = param.getResult();
                                if (!(res instanceof List)) return;
                                List<?> list = (List<?>) res;
                                cacheReadTotalItems.addAndGet(list.size());
                                if (n <= 3 || n % 50 == 0) {
                                    log("cache read: #" + n + " items=" + list.size());
                                    int shown = 0;
                                    for (Object item : list) {
                                        if (shown >= 3) break;
                                        log("cache read sample: "
                                                + ThreadsAdCheck.describeItem(item));
                                        shown++;
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            log("cache read sampler installed: " + sig);
        } catch (Throwable t) {
            log("cache read sampler failed: " + t);
        }
    }

    // ---------- v3.35: row-pipeline sampler (diagnostic only) ----------
    //
    // The v3.34 cache-read sampler never fired in its 30s session,
    // and the v3.33 log proved a real 157-item batch reached a hooked
    // boundary (X.3Zo.A00) with zero classifier-flagged ads — so
    // either ads are injected at render time (row building) or the
    // classifier is blind to Play-variant ad items. This sampler
    // hooks the row mapper the feed's mapToFeedRows pipeline calls
    // once per item (X.4Fz.A00 in 457, discovered by shape from the
    // combine lambda — see ThreadsDexScan) and logs, read-only, the
    // backing item's unit (via ThreadsAdCheck.rowUnitOf: unwrap the
    // X.3zX wrapper, read the payload's unit-type enum), the feed
    // kind (FOR_YOU etc., the mapper's enum parameter), and how many
    // rows the item produced. No filtering, no behaviour change.
    // Decision rule: row samples showing unit=AD/AD4AD while ads are
    // visible -> render-time injection confirmed, next build hooks
    // the row path; all-THREAD rows + a boundary batch dist showing
    // AD>0 -> ads ARE in the lists and the classifier is blind.
    private static void installRowSampler() {
        if (!rowSamplerInstalled.compareAndSet(false, true)) return;
        if (scanResult == null || scanResult.rowMapper == null) {
            log("row sampler: no validated row mapper, not installing");
            return;
        }
        final ThreadsDexScan.MethodRef m = scanResult.rowMapper;
        final int unitArg = scanResult.rowMapperUnitArg;
        try {
            Class<?> clazz = Class.forName(m.className, false, appLoader);
            Class<?>[] params = resolveParams(m);
            hookWithParams(clazz, m.methodName, params,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                int n = rowCalls.incrementAndGet();
                                String unit = "?";
                                String kind = "?";
                                int rows = -1;
                                try {
                                    if (param.args != null && param.args.length > 0) {
                                        unit = ThreadsAdCheck.rowUnitOf(param.args[0]);
                                    }
                                    if (param.args != null && unitArg >= 0
                                            && unitArg < param.args.length
                                            && param.args[unitArg] instanceof Enum) {
                                        kind = ((Enum<?>) param.args[unitArg]).name();
                                    }
                                } catch (Throwable ignored) {
                                }
                                try {
                                    Object res = param.getResult();
                                    if (res instanceof List) {
                                        rows = ((List<?>) res).size();
                                    }
                                } catch (Throwable ignored) {
                                }
                                if (ThreadsAdCheck.isAdUnitName(unit)) {
                                    rowAdUnits.incrementAndGet();
                                }
                                if (n <= 5 || n % 25 == 0) {
                                    log("row sample: unit=" + unit + " kind=" + kind
                                            + " rows=" + rows);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            log("row sampler installed: " + m + " unitArg=" + unitArg);
        } catch (Throwable t) {
            log("row sampler failed: " + t);
        }
    }

    // Short tag for a boundary candidate, e.g. "BarcelonaFeedCache.A01".
    private static String shortBoundaryTag(ThreadsDexScan.MethodRef m) {
        String c = m.className;
        int dot = c.lastIndexOf('.');
        return (dot >= 0 ? c.substring(dot + 1) : c) + "." + m.methodName;
    }

    // v3.32 instrumentation: prove whether each installed boundary
    // method is ever CALLED on the feed path, and what unit types the
    // items actually carry. First 3 firings per method log the call
    // (with item count) plus a sample of up to 3 items (class / unit
    // name+toString / Ad4ad field / classifier verdict); every 50th
    // firing per method and every 50th firing overall log a counters
    // summary. Without this the log cannot distinguish "method never
    // called" (wrong boundary target) from "classifier blind" (ad
    // items present but unrecognised). Never throws.
    private static void logBoundaryFire(String tag, XC_MethodHook.MethodHookParam param) {
        try {
            AtomicInteger per = boundaryFireCounts.get(tag);
            if (per == null) {
                per = new AtomicInteger(0);
                AtomicInteger prev = boundaryFireCounts.putIfAbsent(tag, per);
                if (prev != null) per = prev;
            }
            int n = per.incrementAndGet();
            int total = boundaryFireTotal.incrementAndGet();
            int items = 0;
            List<?> firstList = null;
            if (param.args != null) {
                for (Object a : param.args) {
                    if (a instanceof List) {
                        List<?> l = (List<?>) a;
                        items += l.size();
                        if (firstList == null && !l.isEmpty()) firstList = l;
                    }
                }
            }
            if (n <= 3 || n % 50 == 0) {
                log("boundary fired: " + tag + " #" + n + " items=" + items);
            }
            if (n <= 3 && firstList != null) {
                int shown = 0;
                for (Object item : firstList) {
                    if (shown >= 3) break;
                    log("boundary sample: " + ThreadsAdCheck.describeItem(item));
                    shown++;
                }
            }
            // v3.35: full-batch unit distribution — when a batch has
            // more than 5 items, count the unit value across the
            // WHOLE list (not just the first 3 samples). A 157-item
            // batch with zero AD units proves the classifier is not
            // the problem; AD>0 proves ads ARE in the lists and the
            // classifier is blind. Read-only, same unit value the
            // classifier reads (ThreadsAdCheck.unitNameOf).
            if (firstList != null && firstList.size() > 5) {
                log("boundary batch dist: "
                        + ThreadsAdCheck.batchUnitDistribution(firstList));
            }
            if (total % 50 == 0) {
                log("boundary summary: fired=" + total + " removed=" + boundaryRemoved.get()
                        + " pandoCalls=" + pandoCalls.get()
                        + " pandoRemoved=" + pandoRemoved.get()
                        + " permalink=" + permalinkShort.get()
                        + " labelHidden=" + labelHidden.get()
                        + " cacheRead=" + cacheReadCalls.get()
                        + " cacheItems=" + cacheReadTotalItems.get()
                        + " rowCalls=" + rowCalls.get()
                        + " rowAd=" + rowAdUnits.get());
            }
        } catch (Throwable ignored) {
        }
    }

    // Before a batch reaches the feed cache: swap each List argument for
    // a filtered copy (the original list may be unmodifiable). An
    // argument is only replaced when at least one ad item was removed,
    // so non-feed lists pass through untouched.
    private static void sanitizeBoundaryArgs(XC_MethodHook.MethodHookParam param,
                                             List<Integer> listArgs) {
        try {
            if (param.args == null) return;
            for (int idx : listArgs) {
                if (idx < 0 || idx >= param.args.length) continue;
                Object arg = param.args[idx];
                if (!(arg instanceof List)) continue;
                List<?> list = (List<?>) arg;
                if (list.isEmpty()) continue;
                List<Object> kept = ThreadsAdCheck.filterAds(list);
                int removed = list.size() - kept.size();
                if (removed > 0) {
                    param.args[idx] = kept;
                    boundaryRemoved.addAndGet(removed);
                    int n = boundaryBatches.incrementAndGet();
                    if (n <= 5 || n % 100 == 0) {
                        log("boundary batch #" + n + ": removed "
                                + removed + " ad items");
                    }
                } else {
                    boundaryBatches.incrementAndGet();
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "boundary before error: " + t);
        }
    }

    // After the call: the method may have added items to the (now our)
    // lists; remove late arrivals in place. If the method returns a List,
    // filter that too.
    private static void sanitizeBoundaryAfter(XC_MethodHook.MethodHookParam param,
                                              List<Integer> listArgs,
                                              boolean returnsList) {
        try {
            if (param.args != null) {
                for (int idx : listArgs) {
                    if (idx < 0 || idx >= param.args.length) continue;
                    Object arg = param.args[idx];
                    if (!(arg instanceof List)) continue;
                    int removed = ThreadsAdCheck.removeAdsInPlace((List<?>) arg);
                    if (removed > 0) {
                        boundaryRemoved.addAndGet(removed);
                        log("boundary after: removed " + removed + " late ad items");
                    }
                }
            }
            if (returnsList && param.getResult() instanceof List) {
                List<?> res = (List<?>) param.getResult();
                List<Object> kept = ThreadsAdCheck.filterAds(res);
                int removed = res.size() - kept.size();
                if (removed > 0) {
                    param.setResult(kept);
                    boundaryRemoved.addAndGet(removed);
                    log("boundary result: removed " + removed + " ad items");
                }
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
                                // v3.32: count every object list that
                                // reaches classification, so the diag
                                // can prove the layer is alive even
                                // when nothing is removed.
                                int calls = pandoCalls.incrementAndGet();
                                // v3.33: sample what the layer actually
                                // sees — the 05:39 log proved it
                                // classifies 200 lists and removes 0,
                                // but never showed one item. First 3
                                // classified lists + every 200th: up
                                // to 3 items each via describeItem, so
                                // the next log reveals what ad trees
                                // look like in the Play variant.
                                if (calls <= 3 || calls % 200 == 0) {
                                    int shown = 0;
                                    for (Object item : list) {
                                        if (shown >= 3) break;
                                        log("pando sample: "
                                                + ThreadsAdCheck.describeItem(item));
                                        shown++;
                                    }
                                }
                                if (calls % 200 == 0) {
                                    log("pando: calls=" + calls
                                            + " removed=" + pandoRemoved.get());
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

    // ---------- layer 3: permalink reply-ads ----------

    // The (UseCase, List) step of PermalinkAdsUseCase validates and
    // places reply-ad candidates. Replace its candidate list with an
    // empty list, so no reply ad is placed. The reply posts themselves
    // are not in this list (they flow through a separate path).
    private static void installPermalinkA06(ThreadsDexScan.MethodRef m) {
        if (permalinkInstalled) return;
        try {
            Class<?> clazz = Class.forName(m.className, false, appLoader);
            Class<?>[] params = resolveParams(m);
            hookWithParams(clazz, m.methodName, params,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (param.args == null || param.args.length < 2) return;
                                Object arg = param.args[1];
                                if (!(arg instanceof List)) return;
                                int n = ((List<?>) arg).size();
                                param.args[1] = new ArrayList<Object>();
                                int c = permalinkShort.incrementAndGet();
                                if (c <= 5) {
                                    log("permalink candidates cleared (was "
                                            + n + ") #" + c);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            permalinkInstalled = true;
            log("permalink installed: " + m);
        } catch (Throwable t) {
            log("permalink hook failed " + m + ": " + t);
        }
    }

    // Legacy v3.28 permalink: the single static method (OwnClass) ->
    // Object (the reply-ads fetch use case) short-circuited so no request
    // is sent. Kept as a fallback for older Threads versions only.
    private static void installLegacyPermalink(ThreadsDexScan.MethodRef m) {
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
            log("legacy permalink installed: " + m);
        } catch (Throwable t) {
            log("legacy permalink hook failed " + m + ": " + t);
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
