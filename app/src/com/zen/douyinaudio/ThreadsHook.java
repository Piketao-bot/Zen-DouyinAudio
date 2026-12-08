package com.zen.douyinaudio;

import android.app.Application;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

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
//     methods first). List arguments are sanitized before and after
//     the call; a List result is filtered too. The classifier ORs the
//     app's own sponsored check (v3.36), so THREAD-unit sponsored
//     posts are caught.
//  2. Row filter (v3.38): cold-start cached items bypass boundary
//     writes, so the row mapper returns no rows for items the app's
//     own sponsored chain proves sponsored.
//  3. Permalink: the (UseCase, List) step of PermalinkAdsUseCase that
//     validates/places reply-ad candidates gets its candidate list
//     replaced with an empty list, so no reply ad is placed.
// (The v3.28 Pando and rendered-label layers were proven inert on
// 457 — Media/feed items are not TreeJNI trees and Compose has no
// real TextView — and were removed in the v3.40 final cleanup,
// together with all diagnostic file logging/samplers/counters.)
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
    // v3.41: Pando + rendered-label layers restored from v3.39
    // (removed in the v3.40 cleanup, after which Zen reported ads
    // back + Threads crashing; root cause unproven, so the safe
    // final keeps every v3.39 layer).
    private static volatile boolean pandoInstalled = false;
    private static volatile boolean labelInstalled = false;
    private static final AtomicInteger pandoCalls = new AtomicInteger(0);
    private static final AtomicInteger pandoRemoved = new AtomicInteger(0);
    private static final AtomicInteger pandoHits = new AtomicInteger(0);
    private static final AtomicInteger labelHidden = new AtomicInteger(0);
    private static final WeakHashMap<View, Boolean> labelDone =
            new WeakHashMap<View, Boolean>();
    private static volatile boolean readyToastShown = false;

    private ThreadsHook() {
    }

    public static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!THREADS_PKG.equals(lpparam.packageName)) return;
        if (!lpparam.packageName.equals(lpparam.processName)) return;
        appLoader = lpparam.classLoader;
        XposedBridge.log(TAG + "loaded into " + lpparam.processName);

        // Video download (v3.30 copy-link trigger; v3.33: the ... menu's
        // Save item replaces the bookmark — see ThreadsVideoSave).
        // Idempotent, retried from onDiscoveryDone() if the class is
        // not loadable yet at this point.
        try {
            installLabelLayer();
        } catch (Throwable t) {
            XposedBridge.log(TAG + "label layer failed: " + t);
        }
        try {
            installPandoLayer();
        } catch (Throwable t) {
            XposedBridge.log(TAG + "pando layer failed: " + t);
        }
        try {
            ThreadsVideoSave.init(appLoader);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "video save init failed: " + t);
        }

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
                            try {
                                startDiscovery();
                            } catch (Throwable ignored) {
                            }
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
                            try {
                                startDiscovery();
                            } catch (Throwable ignored) {
                            }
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

    // v3.41: diagnostic file restored from v3.39 (removed in
    // v3.40; without it a failure like the v3.40 regression is
    // undiagnosable on-device). Never throws.
    private static void log(String line) {
        try {
            XposedBridge.log(TAG + line);
        } catch (Throwable ignored) {
        }
        try {
            File dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS);
            FileWriter w = new FileWriter(
                    new File(dir, "ZenThreadsDiag.txt"), true);
            w.write(new SimpleDateFormat("HH:mm:ss", Locale.US)
                    .format(new Date()) + " [formal] " + line + "\n");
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
                    + ", sponsored=" + r.sponsoredCheckClass
                    + ", rowChain=" + (r.rowMediaExtractor != null)
                    + ", restrictLambda=" + r.restrictLambdaClass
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
            try {
                installSponsoredCheck(r);
            } catch (Throwable t) {
                log("sponsored check install error: " + t);
            }
            try {
                installRowSponsoredChain(r);
            } catch (Throwable t) {
                log("row chain install error: " + t);
            }
            try {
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
            } catch (Throwable t) {
                log("boundary install error: " + t);
            }
            try {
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
            } catch (Throwable t) {
                log("permalink install error: " + t);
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

    // v3.36: install the app's own sponsored判定 into the
    // classifier. Ads are ordinary THREAD-unit posts whose Media
    // carries the sponsored mark (offline dex: X.04Z.A01 via
    // X.05C.A01, only THREAD units reach the Media check), so the
    // unit/Ad4ad classifier alone never sees them — that explains
    // every zero-removal log. Discovery: dex anchor string
    // "BarcelonaFeedSponsoredModelIdentifier" -> its class (scan);
    // here, that class must have exactly one static
    // (feedItemClass)->boolean method, else nothing installs
    // (fail-open). Recommendations are safe: non-THREAD units
    // return null inside the app's own check.
    private static void installSponsoredCheck(ThreadsDexScan.Result r) {
        try {
            if (r == null || r.sponsoredCheckClass == null
                    || r.feedItemClass == null) {
                log("sponsored check: no anchor class, not installing");
                return;
            }
            Class<?> cls = Class.forName(r.sponsoredCheckClass, false, appLoader);
            Class<?> feedItem = Class.forName(r.feedItemClass, false, appLoader);
            Method found = null;
            for (Method m : cls.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers())) continue;
                if (m.getReturnType() != boolean.class) continue;
                Class<?>[] params = m.getParameterTypes();
                if (params.length != 1 || params[0] != feedItem) continue;
                if (found != null) {
                    log("sponsored check: ambiguous static (feedItem)->boolean"
                            + " on " + r.sponsoredCheckClass + ", not installing");
                    return;
                }
                found = m;
            }
            if (found == null) {
                log("sponsored check: no static (feedItem)->boolean on "
                        + r.sponsoredCheckClass + ", not installing");
                return;
            }
            found.setAccessible(true);
            ThreadsAdCheck.setSponsoredCheck(found, feedItem);
            log("sponsored check installed: " + r.sponsoredCheckClass
                    + "." + found.getName());
        } catch (Throwable t) {
            log("sponsored check failed: " + t);
        }
    }

    // v3.37: install the row-level sponsored chain for the
    // cold-start filter. v3.36 boundary filtering only sees newly
    // fetched batches; disk-cache-restored items reach the row
    // mapper without passing a boundary write hook (17:26 log:
    // sponsored check installed, removed=1, ads visible at first,
    // gone after scrolling). The combine lambda classifies each
    // row item ad/post via extractor(wrapper)->Media,
    // wrap(Media-as-tree)->model, check(model)->boolean
    // (is_sponsored); ThreadsDexScan discovers that chain by shape
    // from the lambda's invoke targets, exactly-one validated.
    // Here every link is re-validated by reflection (static, exact
    // parameter/return types, Media assignable to the wrap's tree
    // parameter); any mismatch installs nothing (fail-open).
    private static void installRowSponsoredChain(ThreadsDexScan.Result r) {
        try {
            if (r == null || r.rowMediaExtractor == null
                    || r.rowSponsoredWrap == null
                    || r.rowSponsoredCheck == null
                    || r.rowMapper == null) {
                log("row sponsored chain: not discovered, row filter off");
                return;
            }
            Method extractor = resolveStaticMethod(r.rowMediaExtractor);
            Method wrap = resolveStaticMethod(r.rowSponsoredWrap);
            Method check = resolveStaticMethod(r.rowSponsoredCheck);
            Class<?> wrapperClass = resolveType(r.rowMapper.paramDescs[0]);
            Class<?> mediaClass = Class.forName(
                    "com.instagram.feed.media.Media", false, appLoader);
            if (extractor.getParameterTypes()[0] != wrapperClass
                    || extractor.getReturnType() != mediaClass
                    || !wrap.getParameterTypes()[0]
                            .isAssignableFrom(mediaClass)
                    || check.getParameterTypes()[0] != wrap.getReturnType()
                    || check.getReturnType() != boolean.class) {
                log("row sponsored chain: type mismatch, row filter off");
                return;
            }
            ThreadsAdCheck.setRowSponsoredChain(extractor, wrap, check,
                    wrapperClass, mediaClass);
            log("row sponsored chain installed: "
                    + r.rowMediaExtractor.className + "."
                    + r.rowMediaExtractor.methodName + " -> "
                    + r.rowSponsoredWrap.className + "."
                    + r.rowSponsoredWrap.methodName + " -> "
                    + r.rowSponsoredCheck.className + "."
                    + r.rowSponsoredCheck.methodName);
        } catch (Throwable t) {
            log("row sponsored chain failed: " + t);
        }
    }

    private static Method resolveStaticMethod(ThreadsDexScan.MethodRef ref)
            throws Exception {
        Class<?> clazz = Class.forName(ref.className, false, appLoader);
        Method m = clazz.getDeclaredMethod(ref.methodName,
                resolveParams(ref));
        if (!Modifier.isStatic(m.getModifiers())) {
            throw new Exception("not static: " + ref);
        }
        m.setAccessible(true);
        return m;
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
        // Retry the video-download/restrict hook install in case the
        // classes were not loadable at init() time (init is
        // idempotent) — before the layers line so it reports truth.
        try {
            ThreadsVideoSave.init(appLoader);
        } catch (Throwable t) {
            log("video save init error: " + t);
        }
        log("layers: boundary=" + boundaryInstalled
                + " pando=" + pandoInstalled
                + " permalink=" + permalinkInstalled
                + " label=" + labelInstalled
                + " savehook=" + ThreadsVideoSave.isSaveHookInstalled()
                + " restricthook=" + ThreadsVideoSave.isRestrictHookInstalled());
        // Row-mapper sponsored filter (cold-start cached ads).
        try {
            installRowFilter();
        } catch (Throwable t) {
            log("row filter install error: " + t);
        }
        if (boundaryInstalled || pandoInstalled
                || permalinkInstalled || labelInstalled) {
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
                hookWithParams(clazz, m.methodName, params,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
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
                XposedHelpers.findAndHookMethod(clazz, m.methodName,
                        int.class, int.class, java.util.List.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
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

    // ---------- row-mapper sponsored filter (v3.38, verified) ----------
    //
    // Cold-start/disk-cache-restored items bypass the boundary write
    // hooks but must pass the row mapper the feed's mapToFeedRows
    // pipeline calls once per item (shape-discovered, see
    // ThreadsDexScan). Before-hook: if the app's own sponsored chain
    // (ThreadsAdCheck.isSponsoredRowItem) proves the item sponsored,
    // return no rows; everything else passes untouched (fail-open).
    // This MUST live on the row mapper itself: v3.37 mistakenly
    // placed the check in Application.attach, whose arg0 is a
    // Context, so the chain was installed but never evaluated.
    private static final AtomicBoolean rowFilterInstalled =
            new AtomicBoolean(false);

    private static void installRowFilter() {
        if (rowFilterInstalled.get()) return;
        if (scanResult == null || scanResult.rowMapper == null) {
            log("row filter: no validated row mapper, not installing");
            return;
        }
        final ThreadsDexScan.MethodRef m = scanResult.rowMapper;
        try {
            Class<?> clazz = Class.forName(m.className, false, appLoader);
            Class<?>[] params = resolveParams(m);
            hookWithParams(clazz, m.methodName, params,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (param.args != null && param.args.length > 0
                                        && ThreadsAdCheck.isSponsoredRowItem(
                                                param.args[0])) {
                                    // Mutable empty list: a caller
                                    // that adds to the result must
                                    // not crash on an unmodifiable
                                    // Collections.emptyList().
                                    param.setResult(new ArrayList<Object>());
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            rowFilterInstalled.set(true);
            log("row filter installed: " + m
                    + " chain=" + ThreadsAdCheck.rowSponsoredChainInstalled());
        } catch (Throwable t) {
            log("row filter failed: " + t);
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
                    ThreadsAdCheck.removeAdsInPlace((List<?>) arg);
                }
            }
            if (returnsList && param.getResult() instanceof List) {
                List<?> res = (List<?>) param.getResult();
                List<Object> kept = ThreadsAdCheck.filterAds(res);
                int removed = res.size() - kept.size();
                if (removed > 0) {
                    param.setResult(kept);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------- permalink reply-ads ----------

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
                                param.args[1] = new ArrayList<Object>();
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
                            try {
                                param.setResult(null);
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            permalinkInstalled = true;
            log("legacy permalink installed: " + m);
        } catch (Throwable t) {
            log("legacy permalink hook failed " + m + ": " + t);
        }
    }

    // ---------- layer: Pando tree lists (restored v3.39) ----------

    // Hook TreeJNI List-returning accessors; filter ad trees out of
    // returned lists in place. Fail-open, never throws into host.
    private static void installPandoLayer() {
        try {
            Class<?> tree = Class.forName("com.facebook.pando.TreeJNI",
                    false, appLoader);
            Set<String> names = new HashSet<String>();
            for (Method m : tree.getDeclaredMethods()) {
                if (!List.class.isAssignableFrom(m.getReturnType())) continue;
                int mod = m.getModifiers();
                if (Modifier.isAbstract(mod) || Modifier.isNative(mod)
                        || Modifier.isStatic(mod)) continue;
                names.add(m.getName());
            }
            int hooked = 0;
            for (String name : names) {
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
                                        || first instanceof Boolean) return;
                                int calls = pandoCalls.incrementAndGet();
                                if (calls <= 3 || calls % 200 == 0) {
                                    int shown = 0;
                                    for (Object o : list) {
                                        if (shown >= 3) break;
                                        log("pando sample: "
                                                + ThreadsAdCheck.describeItem(o));
                                        shown++;
                                    }
                                }
                                if (calls % 200 == 0) {
                                    log("pando: calls=" + calls
                                            + " removed=" + pandoRemoved.get());
                                }
                                int removed = ThreadsAdCheck
                                        .removeAdsInPlace(list);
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
                    hooked++;
                } catch (Throwable t) {
                    log("pando hook failed for " + name + ": " + t);
                }
            }
            if (hooked == 0) {
                log("pando: no List accessors found on TreeJNI");
            } else {
                pandoInstalled = true;
                log("pando installed: " + hooked + " accessor names: " + names);
            }
        } catch (Throwable t) {
            log("pando layer failed: " + t);
        }
    }

    // ---------- layer: rendered Sponsored label (restored v3.39) ----------

    private static void installLabelLayer() {
        try {
            XposedBridge.hookAllMethods(TextView.class, "setText",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (param.args == null
                                        || param.args.length == 0) return;
                                Object arg = param.args[0];
                                if (!(arg instanceof CharSequence)) return;
                                String text = arg.toString().trim();
                                if (!"Sponsored".equals(text)
                                        && !"Ad".equals(text)) return;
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
        try {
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
                                        if (n <= 5) {
                                            log("label: hid ad card #" + n);
                                        }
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
                                            try {
                                                v.removeOnAttachStateChangeListener(this);
                                                v.post(hide);
                                            } catch (Throwable ignored) {
                                            }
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
        } catch (Throwable ignored) {
        }
    }

    // Walk up from the label to the card-sized ancestor (wide and
    // tall enough to be a feed card); stop at RecyclerView/DecorView.
    private static View findAdCard(View start) {
        try {
            int widthPixels = start.getResources().getDisplayMetrics().widthPixels;
            int heightPixels = start.getResources().getDisplayMetrics().heightPixels;
            View best = null;
            View cur = start;
            while (cur.getParent() instanceof View) {
                View parent = (View) cur.getParent();
                String parentName = parent.getClass().getName();
                if (parentName.contains("RecyclerView")) return cur;
                if (parentName.contains("DecorView")) break;
                if (parent instanceof ViewGroup
                        && parent.getWidth() >= widthPixels * 0.85
                        && parent.getHeight() >= heightPixels * 0.2) {
                    best = parent;
                }
                cur = parent;
            }
            return best;
        } catch (Throwable ignored) {
            return null;
        }
    }

}
