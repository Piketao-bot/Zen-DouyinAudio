package com.zen.douyinaudio;

import android.app.Activity;
import android.app.Application;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.view.ContextThemeWrapper;
import android.content.pm.ApplicationInfo;
import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.AndroidAppHelper;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

// Instagram support (1.4-test16), clean-room own code. Isolated branch:
// MainHook dispatches here only for com.instagram.android. Douyin/XHS/
// Threads code paths untouched.
//
// Auto-adapt (Zen requirement, same as Threads): no obfuscated names are
// pinned. The Media model class name is unobfuscated in Meta apps
// (com.instagram.feed.media.Media, as in Threads); its accessors are
// discovered at runtime by dex marker scan (ThreadsDexScan: methods on
// Media referencing "video_versions" / "carousel_media" /
// "video_dash_manifest" / "logging_info_token"). If discovery is
// ambiguous or missing, nothing is installed for that layer (fail-open).
//
// Identity capture: hook the discovered video_versions accessor; every
// call records (media, urls, time). The playing reel/feed video calls
// it, so the most recent capture before the ... sheet opens is the
// current post. View tags in the sheet/activity decor are also scanned
// for a Media instance. Diag logs capture age + media id so a wrong
// capture is diagnosable from Zen's test.
//
// Ad-blocking (test10+): view-label hiding. test8/9 boundary hooks
// never saw the cached delivery path and taxed scrolling, so they are
// removed. A cheap TextView.setText check for sponsored labels
// collapses the enclosing post container; recycling restores it.
// test16: cross-promo (Facebook 为你精选/获取应用) labels are Litho
// drawables and component classes are obfuscated X.*, so view
// matching failed. Instead boundary-filter feed items whose unit
// name contains NETEGO (earlier samples: MEDIA / CLIPS_NETEGO /
// EXPLORE_STORY), with only a cached unit-accessor check per item.
public class InstagramHook {
    private static final String TAG = "ZenIG: ";
    private static final String IG_PKG = "com.instagram.android";
    private static final String MEDIA_CLASS = "com.instagram.feed.media.Media";
    private static final String REL_DIR = "Movies/Instagram";
    private static final String REL_DIR_AUDIO = "Music/Instagram";
    private static final String OVERLAY_TAG = "zen_ig_overlay";
    private static final long CAPTURE_MAX_AGE_MS = 180000;
    // test28: home-feed media is captured continuously from feed
    // accessor calls; freeze latest pre-sheet within 60s.
    private static final long FREEZE_MAX_AGE_MS = 60000; // test28 home feed

    private static volatile ClassLoader loader;
    private static volatile Context appCtx;
    private static volatile Activity lastActivity;
    private static volatile Class<?> mediaClass;
    private static volatile Method videoVersionsMethod;
    private static volatile Method carouselMethod;
    private static volatile Method dashMethod;
    private static volatile Method mediaIdMethod;
    private static volatile boolean scanDone;
    private static final AtomicBoolean SAVING = new AtomicBoolean(false);
    // 1.4.8: sequential save queue + progress pill (Zen request).
    private static final java.util.ArrayDeque<SaveJob> SAVE_QUEUE =
            new java.util.ArrayDeque<SaveJob>();
    private static final int SAVE_QUEUE_MAX = 5;
    private static TextView progressView;
    private static volatile int progressGen;
    private static final class SaveJob {
        SourceBundle bundle; boolean video; String id;
        SaveJob(SourceBundle b, boolean v, String i) {
            bundle = b; video = v; id = i;
        }
    }
    private static volatile boolean toast1Shown;
    private static volatile boolean toast2Shown;
    private static volatile long lastSummaryAt;
    private static volatile boolean sheetPresent;
    private static volatile long lastSheetLogAt;
    private static volatile long lastExcLogAt;
    private static volatile int scanCount;

    private static volatile Object lastMedia;
    private static volatile List<String> lastUrls;
    private static volatile Object lastUrlsMedia;
    private static volatile String lastDashManifest;
    private static volatile Object lastDashMedia;
    private static volatile long lastDashAt;
    private static volatile long lastCaptureAt;
    private static volatile int captureCount;
    // 1.4.5: timestamped complete captures. Sheet-open can trigger
    // preload of the NEXT reel (diag 06:32:43: captures=0 at sheet
    // candidate, then dash capture during sheet opening froze the
    // wrong media). Freeze only from history strictly before the
    // sheet was first seen; sheet-time captures are never used.
    private static final class CaptureEntry {
        Object media;
        List<String> urls;
        String dash;
        String id;
        long at;
        String layer;
        boolean complete() {
            return media != null && id != null && !"?".equals(id)
                    && ((urls != null && !urls.isEmpty()) || dash != null);
        }
    }
    private static final List<CaptureEntry> captureHistory =
            new ArrayList<CaptureEntry>();
    private static volatile long frozenCaptureAgeMs = -1;
    private static volatile long frozenStaleAgeMs = -1;
    // test22: capture frozen at sheet-open; preload of the next
    // Reel must not change what the two save buttons download.
    private static volatile Object frozenMedia;
    private static volatile List<String> frozenUrls;
    private static volatile String frozenDash;
    private static volatile String frozenId;
    private static volatile long frozenAt;
    private static volatile int frozenGeneration;
    // 1.4.2: debounce duplicate save clicks (same frozen id + type
    // within 5s) so a double-tap does not toast "still saving".
    private static volatile String lastSaveClickId;
    private static volatile Boolean lastSaveClickVideo;
    private static volatile long lastSaveClickAt;
    // test5 multi-layer capture counters/state
    private static volatile Object lastCtorMedia;
    private static volatile long lastCtorAt;
    private static volatile String lastNetUrl;
    private static volatile long lastNetAt;
    private static volatile int vvCalls, carouselCalls, dashCalls, idCalls;
    private static volatile int anyAccessorCalls, ctorCalls, saveRepoCalls, netCalls;
    private static final java.util.concurrent.ConcurrentHashMap<String, Integer>
            accessorCallCounts = new java.util.concurrent.ConcurrentHashMap<String, Integer>();
    // test10 view-label ad-block state
    private static volatile int adViewHidden, adViewRestored;
    private static volatile boolean adToastShown;
    // test13: WeakHashMap instead of setTag(int,...) — generateViewId()
    // is not an application-specific resource id and throws.
    private static final java.util.WeakHashMap<View, CollapsedState> collapsedContainers =
            new java.util.WeakHashMap<View, CollapsedState>();
    private static final java.util.WeakHashMap<View, View> adLabelContainers =
            new java.util.WeakHashMap<View, View>();
    // test19: sponsored feed posts are separate RecyclerView rows
    // (header/media/actions...). Header container -> all collapsed
    // sibling rows of the same post, restored together.
    private static final java.util.WeakHashMap<View, java.util.List<View>>
            collapsedGroups =
            new java.util.WeakHashMap<View, java.util.List<View>>();
    // test33: no alpha two-phase (flash remained); collapse
    // immediately in the same sweep that finds the label.
    private static volatile long lastAdSkipLogAt;
    private static volatile boolean viewLabelHookInstalled;
    private static volatile boolean bindHookInstalled;
    // 1.4.3: runtime adapter discovery (base-class bind hook never
    // logged/fired on IG's shaded RecyclerView; early diag also lost
    // before app context exists). Hook the real adapter hierarchy.
    private static final java.util.Set<String> bindHookedClasses =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    private static volatile int bindHidden;
    // adapter -> sponsored header positions, so following body
    // rows bound later can be collapsed before draw too.
    private static final java.util.WeakHashMap<Object, java.util.Set<Integer>>
            sponsoredPositions =
            new java.util.WeakHashMap<Object, java.util.Set<Integer>>();
    private static volatile boolean coldSweepStarted;
    // test17 boundary state (NETEGO promo + AdPreviewConfig sponsored)
    private static volatile Class<?> feedItemClass;
    private static volatile Method unitAccessorMethod;
    private static volatile int netegoBoundaryInstalled;
    private static volatile int netegoRemoved;
    private static volatile long lastNetegoLogAt;
    private static volatile int boundaryCalls;
    private static volatile int previewNonNullTotal;
    private static volatile int mediaSeenTotal;
    private static final java.util.concurrent.ConcurrentHashMap<String, Integer>
            unitCounts = new java.util.concurrent.ConcurrentHashMap<String, Integer>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Integer>
            hookCallCounts = new java.util.concurrent.ConcurrentHashMap<String, Integer>();
    private static volatile java.util.List<java.lang.reflect.Field> mediaExtractorFields;
    private static volatile java.util.List<Method> mediaExtractorMethods;
    private static volatile Method adPreviewMethod;
    private static volatile java.lang.reflect.Field adPreviewField;

    private static final class CollapsedState {
        int height;
        int visibility;
        boolean hasParams;
        float alpha = 1f;
        int marginTop, marginBottom, marginLeft, marginRight;
        int padTop, padBottom, padLeft, padRight;
    }

    public static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        loader = lpparam.classLoader;
        log("init instagram 457-target auto-adapt test36 promo-fix");
        // test18 cold start: sponsored labels can be bound from cache
        // before dex discovery finishes, so install the setText hook
        // and start the sweep before anything else.
        // test36: setText hide + sweep only (200ms, visible+edge
        // RecyclerView children, 300-node budget/child,
        // immediate collapse; promo labels included).
        // Boundary NETEGO hooks and bind prehide stay disabled
        // (lag/flash); sweep never restores collapsed rows.
        installViewLabelAdBlock();
        startColdStartSweep();
        try {
            XposedHelpers.findAndHookMethod(Application.class, "onCreate",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            appCtx = (Context) param.thisObject;
                            diag("diag file init: hook loaded, Download/ZenInstagramDiag.txt");
                            startDiscovery();
                        }
                    });
        } catch (Throwable t) {
            log("app hook failed: " + t);
        }
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onResume",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            lastActivity = (Activity) param.thisObject;
                            if (appCtx == null) {
                                appCtx = lastActivity.getApplicationContext();
                                startDiscovery();
                            }
                        }
                    });
        } catch (Throwable t) {
            log("activity hook failed: " + t);
        }
        startSheetPolling();
    }

    private static synchronized void startDiscovery() {
        if (scanDone) return;
        scanDone = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    discover();
                } catch (Throwable t) {
                    log("discovery failed: " + t);
                    diag("discovery failed: " + t);
                }
            }
        }, "zen-ig-discovery").start();
    }

    private static void discover() throws Exception {
        mediaClass = Class.forName(MEDIA_CLASS, false, loader);
        List<String> paths = new ArrayList<String>();
        Context ctx = appContext();
        if (ctx != null) {
            ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo(IG_PKG, 0);
            if (ai.sourceDir != null) paths.add(ai.sourceDir);
            if (ai.splitSourceDirs != null) {
                for (String s : ai.splitSourceDirs) paths.add(s);
            }
        }
        ThreadsDexScan.Result r = ThreadsDexScan.scanApk(paths);
        diag("dex scan: " + r.dexFiles + " dex classes=" + r.classes
                + " videoVersions=" + r.mediaVideoVersionsMethod
                + " carousel=" + r.mediaCarouselMethod
                + " dash=" + r.mediaDashMethod
                + " mediaId=" + r.mediaIdMethod
                + (r.error != null ? " err=" + r.error : ""));
        if (r.mediaVideoVersionsMethod != null) {
            videoVersionsMethod = mediaClass.getDeclaredMethod(r.mediaVideoVersionsMethod);
            videoVersionsMethod.setAccessible(true);
        }
        if (r.mediaCarouselMethod != null) {
            carouselMethod = mediaClass.getDeclaredMethod(r.mediaCarouselMethod);
            carouselMethod.setAccessible(true);
        }
        if (r.mediaDashMethod != null) {
            dashMethod = mediaClass.getDeclaredMethod(r.mediaDashMethod);
            dashMethod.setAccessible(true);
        }
        if (r.mediaIdMethod != null) {
            mediaIdMethod = mediaClass.getDeclaredMethod(r.mediaIdMethod);
            mediaIdMethod.setAccessible(true);
        }
        installCaptureLayers(r);
        diag("adblock boundary disabled test36 promo-fix");
    }


    // ---- test5 multi-layer capture (auto-adapt, fail-open) ----
    private static void installCaptureLayers(ThreadsDexScan.Result r) {
        try { hookAllMediaAccessors(); } catch (Throwable t) { diag("capture accessor layer failed: " + t); }
        try { hookMediaConstructors(); } catch (Throwable t) { diag("capture ctor layer failed: " + t); }
        try { installSaveCandidates(r); } catch (Throwable t) { diag("capture save-repo layer failed: " + t); }
        try { hookNetwork(); } catch (Throwable t) { diag("capture network layer failed: " + t); }
        diag("capture layers installed " + layerCounts());
    }

    private static String layerCounts() {
        return "layers vv=" + vvCalls + " carousel=" + carouselCalls
                + " dash=" + dashCalls + " id=" + idCalls
                + " anyAccessor=" + anyAccessorCalls + " ctor=" + ctorCalls
                + " saveRepo=" + saveRepoCalls + " net=" + netCalls
                + " captures=" + captureCount;
    }

    private static void recordCaptureHistory(Object media, String layer,
            List<String> urls, String dash) {
        if (media == null) return;
        boolean hasUrls = urls != null && !urls.isEmpty();
        if (!hasUrls && dash == null) return;
        CaptureEntry e = new CaptureEntry();
        e.media = media;
        e.urls = hasUrls ? new ArrayList<String>(urls)
                : new ArrayList<String>();
        e.dash = dash;
        e.id = mediaId(media);
        e.at = System.currentTimeMillis();
        e.layer = layer;
        if (!e.complete()) return;
        synchronized (captureHistory) {
            captureHistory.add(e);
            long cutoff = e.at - CAPTURE_MAX_AGE_MS;
            while (!captureHistory.isEmpty()
                    && (captureHistory.size() > 32
                        || captureHistory.get(0).at < cutoff)) {
                captureHistory.remove(0);
            }
        }
    }

    private static final ThreadLocal<Boolean> inFeedRecord =
            new ThreadLocal<Boolean>();
    // test28: cheap home-feed capture. Feed bind/playback calls
    // id/carousel accessors even when dash/video_versions never
    // fire, so remember the media candidate itself (reference +
    // id + time only, no scanning/probing on the scroll path);
    // its source is probed once at freeze/click time.
    private static void recordFeedMediaCandidate(Object media,
            String layer, String knownId) {
        if (media == null) return;
        try {
            String id = knownId;
            if (id == null && !Boolean.TRUE.equals(inFeedRecord.get())) {
                inFeedRecord.set(Boolean.TRUE);
                try { id = mediaId(media); }
                finally { inFeedRecord.remove(); }
            }
            if (id != null && id.length() > 24) id = id.substring(0, 24);
            long now = System.currentTimeMillis();
            synchronized (captureHistory) {
                if (!captureHistory.isEmpty()) {
                    CaptureEntry last =
                            captureHistory.get(captureHistory.size() - 1);
                    if (last.media == media) {
                        last.at = now;
                        last.layer = layer;
                        if (id != null && !"?".equals(id)) last.id = id;
                        return;
                    }
                }
                CaptureEntry e = new CaptureEntry();
                e.media = media;
                e.urls = new ArrayList<String>();
                e.id = id;
                e.at = now;
                e.layer = layer;
                captureHistory.add(e);
                long cutoff = now - CAPTURE_MAX_AGE_MS;
                while (!captureHistory.isEmpty()
                        && (captureHistory.size() > 32
                            || captureHistory.get(0).at < cutoff)) {
                    captureHistory.remove(0);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void recordMedia(Object media, String layer, List<String> urls) {
        try { recordMediaInner(media, layer, urls); }
        catch (Throwable ignored) {}
    }

    private static synchronized void recordMediaInner(Object media, String layer, List<String> urls) {
        if (media == null) return;
        recordFeedMediaCandidate(media, layer, null);
        lastMedia = media;
        lastCaptureAt = System.currentTimeMillis();
        if (urls != null && !urls.isEmpty()) {
            lastUrls = urls;
            lastUrlsMedia = media;
            captureCount++;
            String dash = lastDashMedia == media
                    && lastCaptureAt - lastDashAt <= CAPTURE_MAX_AGE_MS
                    ? lastDashManifest : null;
            recordCaptureHistory(media, layer, urls, dash);
            if (captureCount <= 5 || captureCount % 20 == 0) {
                diag("capture #" + captureCount + " layer=" + layer
                        + " urls=" + urls.size() + " id=" + mediaId(media));
            }
        }
    }


    // Hook every no-arg List/String accessor on Media (includes the
    // dex-discovered video_versions/carousel/dash/id accessors).
    // test4 evidence: video_versions alone never fired during Reel
    // playback, but bind/playback surely calls some Media accessor
    // (caption/id/image versions...), giving us the current instance;
    // urls are then probed on click via the discovered accessors.
    private static void hookAllMediaAccessors() {
        // test9 perf: hook ONLY the dex-discovered capture accessors
        // (video_versions/carousel/dash/id). test5-8 hooked ~235 Media
        // accessors, taxing every scroll/bind.
        java.util.Set<String> wanted = new java.util.HashSet<String>();
        if (videoVersionsMethod != null) wanted.add(videoVersionsMethod.getName());
        if (carouselMethod != null) wanted.add(carouselMethod.getName());
        if (dashMethod != null) wanted.add(dashMethod.getName());
        if (mediaIdMethod != null) wanted.add(mediaIdMethod.getName());
        int installed = 0;
        for (final Method m : mediaClass.getDeclaredMethods()) {
            if (!wanted.contains(m.getName())) continue;
            if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
            if (m.getParameterTypes().length != 0) continue;
            Class<?> rt = m.getReturnType();
            if (rt != List.class && rt != String.class) continue;
            final String name = m.getName();
            try {
                XposedBridge.hookAllMethods(mediaClass, name, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            anyAccessorCalls++;
                            Integer c = accessorCallCounts.get(name);
                            int n = c == null ? 1 : c.intValue() + 1;
                            accessorCallCounts.put(name, Integer.valueOf(n));
                            List<String> urls = null;
                            if (videoVersionsMethod != null && name.equals(videoVersionsMethod.getName())) {
                                vvCalls++;
                                urls = urlsFromVersions(param.getResult());
                            } else if (carouselMethod != null && name.equals(carouselMethod.getName())) {
                                carouselCalls++;
                            } else if (dashMethod != null && name.equals(dashMethod.getName())) {
                                dashCalls++;
                                Object d = param.getResult();
                                if (d instanceof String
                                        && ((String) d).contains("<MPD")) {
                                    lastDashManifest = (String) d;
                                    lastDashMedia = param.thisObject;
                                    lastDashAt = System.currentTimeMillis();
                                    recordCaptureHistory(param.thisObject,
                                            "dash-manifest",
                                            lastUrlsMedia == param.thisObject
                                                    ? lastUrls : null,
                                            (String) d);
                                    captureCount++;
                                    if (captureCount <= 5 || captureCount % 20 == 0) {
                                        diag("capture #" + captureCount
                                                + " layer=dash-manifest id="
                                                + mediaId(param.thisObject));
                                    }
                                }
                            } else if (mediaIdMethod != null && name.equals(mediaIdMethod.getName())) {
                                idCalls++;
                            }
                            if (n <= 2) {
                                Object res = param.getResult();
                                diag("accessor " + name + " call#" + n + " result="
                                        + (res == null ? "null" : res.getClass().getSimpleName()
                                           + (res instanceof List ? " size=" + ((List<?>) res).size() : "")));
                            }
                            if (mediaIdMethod != null
                                    && name.equals(mediaIdMethod.getName())) {
                                Object r = param.getResult();
                                recordFeedMediaCandidate(param.thisObject,
                                        "accessor:" + name,
                                        r instanceof String ? (String) r : null);
                                lastMedia = param.thisObject;
                                lastCaptureAt = System.currentTimeMillis();
                            } else {
                                recordMedia(param.thisObject,
                                        "accessor:" + name, urls);
                            }
                        } catch (Throwable ignored) {}
                    }
                });
                installed++;
            } catch (Throwable t) {
                diag("accessor hook failed " + name + ": " + t);
            }
        }
        diag("capture accessor hooks installed=" + installed);
    }

    private static void hookMediaConstructors() {
        java.util.Set<XC_MethodHook.Unhook> hooks = XposedBridge.hookAllConstructors(mediaClass,
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        ctorCalls++;
                        lastCtorMedia = param.thisObject;
                        lastCtorAt = System.currentTimeMillis();
                        if (ctorCalls <= 3) diag("media ctor #" + ctorCalls);
                    }
                });
        diag("capture ctor hooks installed=" + (hooks == null ? 0 : hooks.size()));
    }

    // Threads-style save-repository/toggle shape (from dex scan):
    // observe-only, native save untouched. IG may have zero matches.
    private static void installSaveCandidates(ThreadsDexScan.Result r) {
        int installed = 0;
        List<ThreadsDexScan.MethodRef> all = new ArrayList<ThreadsDexScan.MethodRef>();
        all.addAll(r.saveToggleCandidates);
        all.addAll(r.saveOpCandidates);
        diag("save-repo candidates toggle=" + r.saveToggleCandidates.size()
                + " op=" + r.saveOpCandidates.size());
        for (ThreadsDexScan.MethodRef ref : all) {
            if (installed >= 6) break;
            try {
                Class<?> cls = Class.forName(ref.className, false, loader);
                Class<?>[] params = new Class<?>[ref.paramDescs.length];
                for (int i = 0; i < params.length; i++) params[i] = resolveDesc(ref.paramDescs[i]);
                Method m = cls.getDeclaredMethod(ref.methodName, params);
                XposedBridge.hookAllMethods(cls, ref.methodName, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            saveRepoCalls++;
                            for (Object a : param.args) {
                                if (a != null && mediaClass.isInstance(a)) {
                                    diag("save-repo capture id=" + mediaId(a));
                                    recordMedia(a, "save-repo", null);
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                });
                installed++;
            } catch (Throwable t) {
                diag("save-repo hook failed " + ref + ": " + t);
            }
        }
        diag("save-repo hooks installed=" + installed);
    }

    private static Class<?> resolveDesc(String d) throws Exception {
        if ("Z".equals(d)) return boolean.class;
        if ("B".equals(d)) return byte.class;
        if ("C".equals(d)) return char.class;
        if ("S".equals(d)) return short.class;
        if ("I".equals(d)) return int.class;
        if ("J".equals(d)) return long.class;
        if ("F".equals(d)) return float.class;
        if ("D".equals(d)) return double.class;
        if ("V".equals(d)) return void.class;
        if (d.startsWith("[")) {
            return java.lang.reflect.Array.newInstance(
                    resolveDesc(d.substring(1)), 0).getClass();
        }
        if (d.startsWith("L") && d.endsWith(";")) {
            return Class.forName(d.substring(1, d.length() - 1).replace('/', '.'), false, loader);
        }
        throw new IllegalArgumentException("desc " + d);
    }

    private static void recordNetUrl(String url, String layer) {
        if (url == null) return;
        String low = url.toLowerCase(Locale.US);
        boolean cdn = low.contains("cdninstagram") || low.contains("fbcdn");
        if (!low.contains(".mp4") && !(cdn && low.contains("video"))) return;
        netCalls++;
        lastNetUrl = url;
        lastNetAt = System.currentTimeMillis();
        if (netCalls <= 5 || netCalls % 500 == 0) {
            int q = url.indexOf('?');
            diag("net capture #" + netCalls + " layer=" + layer + " "
                    + (q > 0 ? url.substring(0, q) : url));
        }
    }

    private static void hookNetwork() {
        int installed = 0;
        try {
            XposedBridge.hookAllConstructors(URL.class, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length == 1 && param.args[0] instanceof String) {
                            recordNetUrl((String) param.args[0], "URL");
                        }
                    } catch (Throwable ignored) {}
                }
            });
            installed++;
        } catch (Throwable t) { diag("net URL hook failed: " + t); }
        try {
            XposedHelpers.findAndHookMethod(android.media.MediaPlayer.class,
                    "setDataSource", String.class, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try { recordNetUrl((String) param.args[0], "MediaPlayer"); } catch (Throwable ignored) {}
                }
            });
            installed++;
        } catch (Throwable t) { diag("net MediaPlayer hook failed: " + t); }
        try {
            XposedHelpers.findAndHookMethod(HttpURLConnection.class, "connect", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        URL u = ((HttpURLConnection) param.thisObject).getURL();
                        if (u != null) recordNetUrl(u.toString(), "HttpURLConnection");
                    } catch (Throwable ignored) {}
                }
            });
            installed++;
        } catch (Throwable t) { diag("net HttpURLConnection hook failed: " + t); }
        // OkHttp if present under its public name (may be shaded).
        try {
            Class<?> builder = Class.forName("okhttp3.Request$Builder", false, loader);
            XposedHelpers.findAndHookMethod(builder, "url", String.class, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try { recordNetUrl((String) param.args[0], "OkHttp"); } catch (Throwable ignored) {}
                }
            });
            installed++;
            diag("net OkHttp present");
        } catch (Throwable t) {
            diag("net OkHttp absent/shaded: " + t.getClass().getSimpleName());
        }
        diag("capture network hooks installed=" + installed);
    }

    // ---- test10 view-label ad-blocking (fail-open) ----
    // Cheap exact/contains check on short label text only; captions
    // (long text) never match. No boundary/classifier hooks, so the
    // scroll path carries nothing but this length-gated check.
    // 0=none 1=sponsored 2=CTA 3=cross-promo header
    private static int adLabelKind(CharSequence text) {
        if (text == null) return 0;
        int len = text.length();
        if (len == 0 || len > 24) return 0;
        String t = text.toString().trim();
        if (t.isEmpty()) return 0;
        if (t.contains("赞助内容") || t.contains("赞助")
                || t.contains("广告")
                || t.equalsIgnoreCase("Sponsored")
                || t.toLowerCase(Locale.US).startsWith("sponsored")) return 1;
        if (t.equals("获取应用") || t.equals("立即安装")
                || t.equals("立即下载") || t.equals("立即购买")
                || t.equals("了解详情")
                || t.equals("详细了解")
                || t.equals("了解更多")
                || t.equalsIgnoreCase("Install now")
                || t.equalsIgnoreCase("Get app")
                || t.equalsIgnoreCase("Shop now")
                || t.equalsIgnoreCase("Learn more")) return 2;
        if (t.equals("为你精选")) return 3;
        return 0;
    }

    private static boolean isSponsoredLabel(CharSequence text) {
        return adLabelKind(text) != 0;
    }

    // Current ad-label string of a view: TextView text first, then
    // contentDescription (any view). Returns null if neither matches.
    private static String adLabelString(View v) {
        try {
            if (v instanceof TextView) {
                CharSequence t = ((TextView) v).getText();
                if (adLabelKind(t) != 0) return t.toString().trim();
            }
            CharSequence cd = v.getContentDescription();
            if (adLabelKind(cd) != 0) return cd.toString().trim();
        } catch (Throwable ignored) {}
        return null;
    }

    // test28 anti-flash: a collapsed sponsored row is restored
    // only on positive evidence it now shows a normal post
    // header (non-empty, non-ad short label). Empty/cleared text
    // during Litho rebind/scroll must not restore then re-collapse.
    private static boolean isNormalHeaderLabel(View v) {
        try {
            CharSequence[] cs = new CharSequence[2];
            if (v instanceof TextView) cs[0] = ((TextView) v).getText();
            cs[1] = v.getContentDescription();
            for (CharSequence c : cs) {
                if (c == null) continue;
                String t = c.toString().trim();
                if (!t.isEmpty() && t.length() <= 30
                        && adLabelKind(t) == 0) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean subtreeHasNormalHeader(View root) {
        try {
            java.util.ArrayDeque<View> stack =
                    new java.util.ArrayDeque<View>();
            stack.push(root);
            int budget = 200;
            while (!stack.isEmpty() && budget-- > 0) {
                View v = stack.pop();
                if (isNormalHeaderLabel(v)) return true;
                if (v instanceof ViewGroup) {
                    ViewGroup g = (ViewGroup) v;
                    for (int i = g.getChildCount() - 1; i >= 0; i--) {
                        stack.push(g.getChildAt(i));
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static synchronized void installViewLabelAdBlock() {
        if (viewLabelHookInstalled) return;
        viewLabelHookInstalled = true;
        int installed = 0;
        XC_MethodHook hook = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                try {
                    if (!(param.thisObject instanceof TextView)) return;
                    if (param.args == null || param.args.length == 0) return;
                    Object a = param.args[0];
                    CharSequence text = a instanceof CharSequence
                            ? (CharSequence) a : null;
                    onLabelText((TextView) param.thisObject, text);
                } catch (Throwable ignored) {}
            }
        };
        try {
            XposedHelpers.findAndHookMethod(TextView.class, "setText",
                    CharSequence.class, hook);
            installed++;
        } catch (Throwable t) {
            diag("adblock view-label setText hook failed: " + t);
        }
        try {
            XposedHelpers.findAndHookMethod(TextView.class, "setText",
                    CharSequence.class, TextView.BufferType.class, hook);
            installed++;
        } catch (Throwable t) {
            diag("adblock view-label setText(BufferType) hook failed: " + t);
        }
        diag("adblock view-label hooks installed=" + installed
                + " early=true");
    }


    // test20: hide sponsored posts at bind time, before draw, so
    // they never flash on screen while scrolling. RecyclerView.
    // Adapter.bindViewHolder is final in AndroidX, so hooking the
    // base class intercepts every feed adapter. After bind, scan
    // the holder itemView subtree (capped) for a sponsored label;
    // collapse the header row immediately and expand to sibling
    // body rows on pre-draw once attached/laid out.
    private static synchronized void installBindAdBlock() {
        if (true) return; // test30 disabled: bind prehide off
        if (bindHookInstalled) return;
        bindHookInstalled = true;
        String[] candidates = {
            "androidx.recyclerview.widget.RecyclerView$Adapter",
            "android.support.v7.widget.RecyclerView$Adapter",
        };
        for (String name : candidates) {
            try {
                Class<?> adapter = Class.forName(name, false, loader);
                Class<?> vh = Class.forName(
                        name.replace("$Adapter", "$ViewHolder"),
                        false, loader);
                XposedHelpers.findAndHookMethod(adapter, "bindViewHolder",
                        vh, int.class, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(
                            MethodHookParam param) {
                        try {
                            Object holder = param.args[0];
                            int position = (Integer) param.args[1];
                            java.lang.reflect.Field f =
                                    holder.getClass().getField("itemView");
                            Object iv = f.get(holder);
                            if (iv instanceof View) {
                                onBindItemView(param.thisObject, (View) iv, position);
                            }
                        } catch (Throwable ignored) {}
                    }
                });
                diag("adblock bind hook installed adapter=" + name);
                return;
            } catch (Throwable t) {
                diag("adblock bind hook failed " + name + ": " + t);
            }
        }
    }

    // 1.4.3: discover adapter via MainFeedRecyclerView.getAdapter()
    // during sweep, hook onBindViewHolder/bindViewHolder in its
    // hierarchy (most-derived onBindViewHolder preferred).
    private static void discoverBindHook(ViewGroup rv) {
        try {
            Object adapter = null;
            for (Class<?> c = rv.getClass(); c != null; c = c.getSuperclass()) {
                try {
                    Method m = c.getDeclaredMethod("getAdapter");
                    m.setAccessible(true);
                    adapter = m.invoke(rv);
                    break;
                } catch (NoSuchMethodException e) { /* walk up */ }
            }
            if (adapter == null) return;
            String adapterName = adapter.getClass().getName();
            if (bindHookedClasses.contains(adapterName)) return;
            Method onBind = null, bind = null;
            for (Class<?> c = adapter.getClass(); c != null; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if (m.getParameterTypes().length != 2) continue;
                    if (m.getParameterTypes()[1] != int.class) continue;
                    if (Modifier.isStatic(m.getModifiers())) continue;
                    if ("onBindViewHolder".equals(m.getName()) && onBind == null
                            && !c.getName().endsWith("RecyclerView$Adapter")) {
                        onBind = m;
                    } else if ("bindViewHolder".equals(m.getName()) && bind == null) {
                        bind = m;
                    }
                }
            }
            final Method target = onBind != null ? onBind : bind;
            if (target == null) {
                bindHookedClasses.add(adapterName);
                diag("adblock bind hook no method adapter=" + adapterName);
                return;
            }
            target.setAccessible(true);
            XposedBridge.hookAllMethods(target.getDeclaringClass(), target.getName(), new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length != 2
                                || !(param.args[1] instanceof Integer)) return;
                        Object holder = param.args[0];
                        int position = (Integer) param.args[1];
                        Object iv = null;
                        for (Class<?> c = holder.getClass(); c != null && iv == null;
                                c = c.getSuperclass()) {
                            try {
                                java.lang.reflect.Field f =
                                        c.getDeclaredField("itemView");
                                f.setAccessible(true);
                                iv = f.get(holder);
                            } catch (NoSuchFieldException e) { /* walk up */ }
                        }
                        if (iv instanceof View) {
                            onBindItemView(param.thisObject, (View) iv, position);
                        }
                    } catch (Throwable ignored) {}
                }
            });
            bindHookedClasses.add(adapterName);
            diag("adblock bind hook installed class=" + adapterName
                    + " method=" + target.getName()
                    + " declared=" + target.getDeclaringClass().getName());
        } catch (Throwable t) {
            diag("adblock bind discovery failed: " + t);
        }
    }

    private static void onBindItemView(final Object adapter,
            final View itemView, final int position) {
        try { onBindItemViewInner(adapter, itemView, position); }
        catch (Throwable ignored) {}
    }

    private static void onBindItemViewInner(final Object adapter,
            final View itemView, final int position) {
        // Scan subtree (cap 200 nodes) for sponsored label.
        View foundLabel = null;
        String foundText = null;
        java.util.ArrayDeque<View> stack = new java.util.ArrayDeque<View>();
        stack.push(itemView);
        int budget = 200;
        while (!stack.isEmpty() && budget-- > 0) {
            View v = stack.pop();
            String label = sponsoredSweepLabel(v);
            if (label != null) { foundLabel = v; foundText = label; break; }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = g.getChildCount() - 1; i >= 0; i--) {
                    stack.push(g.getChildAt(i));
                }
            }
        }
        if (foundLabel == null) {
            // Rebound to a normal post: restore if this row was a
            // collapsed sponsored header group.
            boolean wasHeader;
            synchronized (collapsedGroups) {
                wasHeader = collapsedGroups.containsKey(itemView);
            }
            if (wasHeader) {
                if (subtreeHasNormalHeader(itemView)) {
                    restoreGroup(itemView);
                }
                return;
            }
            // Body row of a sponsored post bound after its header:
            // collapse before draw (pre-draw, heights valid then).
            boolean inSponsoredRange = false;
            synchronized (sponsoredPositions) {
                java.util.Set<Integer> set = sponsoredPositions.get(adapter);
                if (set != null) {
                    for (int d = 1; d <= 7; d++) {
                        if (set.contains(position - d)) {
                            inSponsoredRange = true; break;
                        }
                    }
                }
            }
            if (inSponsoredRange) {
                // test27: collapse already-attached/partially visible
                // body rows synchronously at bind, before they can
                // peek into the viewport; pre-draw below remains the
                // fallback for rows whose height is not valid yet.
                try {
                    if (itemView.getHeight() > 0
                            && (!isHeaderLikeRow(itemView)
                                || subtreeHasAdKind(itemView, 2))
                            && !isStoryRow(itemView)
                            && collapseRow(itemView)) {
                        diag("adblock bind body prehide pos=" + position);
                    }
                } catch (Throwable ignored) {}
                itemView.post(new Runnable() {
                    @Override public void run() {
                        try {
                            android.view.ViewTreeObserver vto =
                                    itemView.getViewTreeObserver();
                            if (vto != null && vto.isAlive()) {
                                vto.addOnPreDrawListener(
                                        new android.view.ViewTreeObserver
                                                .OnPreDrawListener() {
                                    @Override public boolean onPreDraw() {
                                        try {
                                            android.view.ViewTreeObserver o =
                                                    itemView.getViewTreeObserver();
                                            if (o != null && o.isAlive()) {
                                                o.removeOnPreDrawListener(this);
                                            }
                                        } catch (Throwable ignored) {}
                                        try {
                                            if ((!isHeaderLikeRow(itemView)
                                                    || subtreeHasAdKind(itemView, 2))
                                                    && !isStoryRow(itemView)) {
                                                if (collapseRow(itemView)) {
                                                    diag("adblock bind body hide pos="
                                                            + position);
                                                }
                                            }
                                        } catch (Throwable ignored) {}
                                        return true;
                                    }
                                });
                            }
                        } catch (Throwable ignored) {}
                    }
                });
            } else {
                // Recycled body row rebound to normal content.
                boolean collapsed;
                synchronized (collapsedContainers) {
                    collapsed = collapsedContainers.containsKey(itemView);
                }
                if (collapsed && subtreeHasNormalHeader(itemView)) {
                    restoreGroup(itemView);
                }
            }
            return;
        }
        synchronized (sponsoredPositions) {
            java.util.Set<Integer> set = sponsoredPositions.get(adapter);
            if (set == null) {
                set = new java.util.HashSet<Integer>();
                sponsoredPositions.put(adapter, set);
            }
            set.add(position);
        }
        final View label = foundLabel;
        final String labelText = foundText;
        synchronized (adLabelContainers) {
            adLabelContainers.put(label, itemView);
        }
        // Collapse header row right now, before draw.
        boolean newly = collapseRow(itemView);
        synchronized (collapsedGroups) {
            if (!collapsedGroups.containsKey(itemView)) {
                java.util.List<View> rows = new ArrayList<View>();
                rows.add(itemView);
                collapsedGroups.put(itemView, rows);
            }
        }
        if (newly) {
            bindHidden++;
            if (bindHidden <= 20 || bindHidden % 10 == 0) {
                diag("adblock bind hide #" + bindHidden
                        + " label=" + labelText + " pos=" + position);
            }
            if (!adToastShown) {
                adToastShown = true;
            }
        }
        // test27: if siblings are already attached (partially
        // visible / just offscreen), collapse the whole group now,
        // synchronously at bind, instead of waiting for pre-draw.
        try { collapseForLabel(label, labelText, 0, "bind-prehide"); }
        catch (Throwable ignored) {}
        // Expand to sibling body rows before draw: post runs after
        // attach; pre-draw runs after layout, before the frame is
        // drawn, so body rows never flash either.
        itemView.post(new Runnable() {
            @Override public void run() {
                try {
                    if (adLabelString(label) == null) return;
                    final android.view.ViewTreeObserver vto =
                            itemView.getViewTreeObserver();
                    if (vto != null && vto.isAlive()) {
                        vto.addOnPreDrawListener(
                                new android.view.ViewTreeObserver
                                        .OnPreDrawListener() {
                            @Override public boolean onPreDraw() {
                                try {
                                    android.view.ViewTreeObserver o =
                                            itemView.getViewTreeObserver();
                                    if (o != null && o.isAlive()) {
                                        o.removeOnPreDrawListener(this);
                                    }
                                } catch (Throwable ignored) {}
                                try {
                                    collapseForLabel(label, labelText,
                                            0, "bind");
                                } catch (Throwable ignored) {}
                                return true;
                            }
                        });
                    } else {
                        collapseForLabel(label, labelText, 0, "bind");
                    }
                } catch (Throwable ignored) {}
            }
        });
    }

    // Restore a collapsed row group keyed by its header container.
    private static void restoreGroup(View container) {
        java.util.List<View> rows;
        synchronized (collapsedGroups) { rows = collapsedGroups.remove(container); }
        if (rows == null || rows.isEmpty()) {
            rows = new ArrayList<View>();
            rows.add(container);
        }
        boolean anyRestored = false;
        for (View row : rows) {
            CollapsedState st;
            synchronized (collapsedContainers) {
                st = collapsedContainers.remove(row);
            }
            if (st == null) continue;
            if (st.hasParams) {
                ViewGroup.LayoutParams lp = row.getLayoutParams();
                if (lp != null) {
                    lp.height = st.height;
                    if (lp instanceof ViewGroup.MarginLayoutParams) {
                        ViewGroup.MarginLayoutParams mlp =
                                (ViewGroup.MarginLayoutParams) lp;
                        mlp.topMargin = st.marginTop;
                        mlp.bottomMargin = st.marginBottom;
                        mlp.leftMargin = st.marginLeft;
                        mlp.rightMargin = st.marginRight;
                    }
                }
            }
            row.setPadding(st.padLeft, st.padTop,
                    st.padRight, st.padBottom);
            row.setVisibility(st.visibility);
            try { row.setAlpha(st.alpha); } catch (Throwable ignored) {}
            anyRestored = true;
        }
        if (!anyRestored) return;
        if (container.getParent() instanceof View) {
            ((View) container.getParent()).requestLayout();
        }
        adViewRestored++;
        if (adViewRestored <= 20 || adViewRestored % 10 == 0) {
            diag("adblock view-label restore #" + adViewRestored
                    + " container=" + container.getClass().getName()
                    + " rows=" + rows.size());
        }
    }

    private static void onLabelText(final TextView label, CharSequence text) {
        if (isSponsoredLabel(text)) {
            final String labelText = text.toString().trim();
            label.post(new Runnable() {
                @Override public void run() {
                    try { collapseForLabel(label, labelText, 0, "setText"); }
                    catch (Throwable ignored) {}
                }
            });
            return;
        }
        // test28: cleared/empty text during rebind is not a
        // normal header; keep collapsed state stable (anti-flash).
        if (text == null || text.toString().trim().isEmpty()) return;
        // Recycling: only tracked sponsored labels can restore, so
        // ordinary setText calls stay a map lookup.
        boolean tracked;
        synchronized (adLabelContainers) {
            tracked = adLabelContainers.containsKey(label);
        }
        if (!tracked) return;
        label.post(new Runnable() {
            @Override public void run() {
                try {
                    if (isNormalHeaderLabel(label)) restoreForLabel(label);
                } catch (Throwable ignored) {}
            }
        });
    }

    private static View findPostContainer(View label) {
        java.util.List<View> chain = new ArrayList<View>();
        View v = label;
        while (v.getParent() instanceof View) {
            v = (View) v.getParent();
            chain.add(v);
        }
        if (chain.isEmpty()) return null;
        // Direct child of a RecyclerView is the post container.
        View child = label;
        for (View ancestor : chain) {
            if (ancestor.getClass().getName().contains("RecyclerView")) {
                return child == label ? null : child;
            }
            child = ancestor;
        }
        // Fallback: largest ancestor below the root taller than
        // 300dp but not (nearly) the whole window. Never the root.
        View root = chain.get(chain.size() - 1);
        float density = label.getResources().getDisplayMetrics().density;
        int minH = (int) (300 * density);
        View best = null;
        for (View ancestor : chain) {
            if (ancestor == root) continue;
            int h = ancestor.getHeight();
            if (h > minH && (root.getHeight() <= 0
                    || h < root.getHeight() * 0.95f)) {
                best = ancestor; // keep outermost qualifying
            }
        }
        return best;
    }

    private static boolean viewHasExactText(View v, String want) {
        try {
            if (v instanceof TextView) {
                CharSequence t = ((TextView) v).getText();
                if (t != null && want.equals(t.toString().trim())) return true;
            }
            CharSequence cd = v.getContentDescription();
            return cd != null && want.equals(cd.toString().trim());
        } catch (Throwable ignored) { return false; }
    }

    private static void collapseForLabel(final View label,
            final String labelText, final int attempt, final String source) {
        try { collapseForLabelInner(label, labelText, attempt, source); }
        catch (Throwable ignored) {}
    }

    private static void collapseForLabelInner(final View label,
            final String labelText, final int attempt, final String source) {
        boolean combinedPromo = "为你推荐".equals(labelText)
                && "sweep".equals(source)
                && viewHasExactText(label, labelText);
        if (!combinedPromo && adLabelString(label) == null) return; // rebound already
        View container = findPostContainer(label);
        if (container == null) {
            if (attempt < 3) {
                label.postDelayed(new Runnable() {
                    @Override public void run() {
                        try { collapseForLabel(label, labelText, attempt + 1, source); }
                        catch (Throwable ignored) {}
                    }
                }, 80);
            } else if (System.currentTimeMillis() - lastAdSkipLogAt > 5000) {
                lastAdSkipLogAt = System.currentTimeMillis();
                diag("adblock view-label no container label=" + labelText
                        + " source=" + source);
            }
            return;
        }
        // CTA/cross-promo gate: only collapse plausible feed cards
        // (near full width; cross-promo header needs a tall card),
        // never unrelated small UI.
        int kind = combinedPromo ? 3
                : adLabelKind(adLabelString(label));
        if (kind >= 2) {
            View root = container.getRootView();
            int rootW = root != null ? root.getWidth() : 0;
            float density = label.getResources().getDisplayMetrics().density;
            boolean wide = rootW <= 0 || container.getWidth() >= rootW * 0.5f;
            // test33: promo header row alone is short; the exact
            // 为你精选/获取应用 label + wide gate is the guard.
            if (!wide) {
                if (System.currentTimeMillis() - lastAdSkipLogAt > 5000) {
                    lastAdSkipLogAt = System.currentTimeMillis();
                    diag("adblock view-label skip implausible label=" + labelText
                            + " kind=" + kind + " source=" + source
                            + " container=" + container.getClass().getName()
                            + " w=" + container.getWidth()
                            + " h=" + container.getHeight() + " rootW=" + rootW);
                }
                return;
            }
        }
        synchronized (adLabelContainers) {
            adLabelContainers.put(label, container);
        }
        // test35: standalone CTA (详细了解/立即安装/获取应用/
        // 了解更多) whose media/header already collapsed:
        // collapse CTA plus up to 3 actions/caption rows on
        // each side, stopping at media/header/story rows.
        boolean standaloneCta = kind == 2
                && ("详细了解".equals(labelText)
                    || "立即安装".equals(labelText)
                    || "获取应用".equals(labelText)
                    || "了解更多".equals(labelText));
        if (standaloneCta
                && container.getParent() instanceof ViewGroup
                && container.getParent().getClass().getName()
                        .contains("RecyclerView")) {
            ViewGroup rv = (ViewGroup) container.getParent();
            int idx = rv.indexOfChild(container);
            if (idx >= 0) {
                java.util.List<View> tail = new ArrayList<View>();
                for (int j = idx - 1, n = 0;
                        j >= 0 && n < 3; j--, n++) {
                    View sib = rv.getChildAt(j);
                    if (sib == null || isStoryRow(sib)
                            || isNextPostHeader(sib)
                            || sib.getHeight() > 400
                            || sib.getVisibility() != View.VISIBLE) break;
                    tail.add(0, sib);
                }
                tail.add(container);
                for (int j = idx + 1, n = 0;
                        j < rv.getChildCount() && n < 3; j++, n++) {
                    View sib = rv.getChildAt(j);
                    if (sib == null || isStoryRow(sib)
                            || isNextPostHeader(sib)
                            || sib.getHeight() > 400
                            || sib.getVisibility() != View.VISIBLE) break;
                    tail.add(sib);
                }
                StringBuilder heights = new StringBuilder();
                boolean anyNew = false;
                for (View row : tail) {
                    if (heights.length() > 0) heights.append(',');
                    heights.append(row.getHeight());
                    if (collapseRow(row)) anyNew = true;
                }
                synchronized (collapsedGroups) {
                    collapsedGroups.put(container, tail);
                }
                if (anyNew) rv.requestLayout();
                if (!anyNew) return;
                adViewHidden++;
                diag("adblock cta-tail hide #" + adViewHidden
                        + " label=" + labelText + " source=" + source
                        + " rows=" + tail.size()
                        + " heights=[" + heights + "]");
                return;
            }
        }
        // test34/36: up to 7 rows sponsored, header+4 promo:
        // header/media/CTA/actions/likes/caption/comments.
        // Short actions/caption rows after media are part of
        // this post (they previously remained under a blank
        // gap); stop at story or the next post header.
        java.util.List<View> rows = new ArrayList<View>();
        rows.add(container);
        boolean expandGroup = kind == 1 || kind == 3
                || (kind == 2 && "获取应用".equals(labelText));
        if (expandGroup
                && container.getParent() instanceof ViewGroup
                && container.getParent().getClass().getName()
                        .contains("RecyclerView")) {
            ViewGroup rv = (ViewGroup) container.getParent();
            int idx = rv.indexOfChild(container);
            if (idx >= 0) {
                boolean seenMedia = false;
                int shortTail = 0;
                int maxRows = kind == 3 ? 5 : 7;
                for (int j = idx + 1;
                        j < rv.getChildCount() && rows.size() < maxRows; j++) {
                    View sib = rv.getChildAt(j);
                    if (sib == null || isStoryRow(sib)) break;
                    boolean cta = subtreeHasAdKind(sib, 2);
                    if (!cta && isNextPostHeader(sib)) break;
                    if (kind != 3 && !cta && isHeaderLikeRow(sib)) {
                        // Before media: next post. After media:
                        // allow actions + caption/likes (2 short
                        // rows), then a short row is next header.
                        if (!seenMedia || shortTail >= 2) break;
                        shortTail++;
                    } else if (sib.getHeight() > 400) {
                        seenMedia = true;
                    } else if (seenMedia && sib.getHeight() > 0
                            && sib.getHeight() <= 400 && !cta) {
                        shortTail++;
                    }
                    rows.add(sib);
                }
            }
        }
        // test34: collapse immediately, no alpha phase.
        StringBuilder heights = new StringBuilder();
        boolean anyNew = false;
        for (View row : rows) {
            if (heights.length() > 0) heights.append(',');
            heights.append(row.getHeight());
            if (collapseRow(row)) anyNew = true;
        }
        synchronized (collapsedGroups) {
            collapsedGroups.put(container, rows);
        }
        if (anyNew && container.getParent() instanceof View) {
            ((View) container.getParent()).requestLayout();
        }
        if (!anyNew) return; // sweep re-hit an already hidden post
        adViewHidden++;
        if (adViewHidden <= 20 || adViewHidden % 10 == 0) {
            diag("adblock view-label hide #" + adViewHidden
                    + " label=" + labelText + " source=" + source
                    + " container=" + container.getClass().getName()
                    + " w=" + container.getWidth()
                    + " rows=" + rows.size()
                    + " heights=[" + heights + "]"
                    + " parent=" + (container.getParent() != null
                        ? container.getParent().getClass().getName() : "none"));
        }
        if (!adToastShown) {
            adToastShown = true;
        }
    }

    // Collapse one row; returns true if newly collapsed.
    private static boolean collapseRow(View row) {
        synchronized (collapsedContainers) {
            if (collapsedContainers.containsKey(row)) return false;
        }
        CollapsedState st = new CollapsedState();
        st.visibility = row.getVisibility();
        st.alpha = row.getAlpha();
        ViewGroup.LayoutParams lp = row.getLayoutParams();
        st.hasParams = lp != null;
        st.height = lp != null ? lp.height : 0;
        if (lp instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams mlp =
                    (ViewGroup.MarginLayoutParams) lp;
            st.marginTop = mlp.topMargin;
            st.marginBottom = mlp.bottomMargin;
            st.marginLeft = mlp.leftMargin;
            st.marginRight = mlp.rightMargin;
        }
        st.padTop = row.getPaddingTop();
        st.padBottom = row.getPaddingBottom();
        st.padLeft = row.getPaddingLeft();
        st.padRight = row.getPaddingRight();
        synchronized (collapsedContainers) {
            if (collapsedContainers.containsKey(row)) return false;
            collapsedContainers.put(row, st);
        }
        // Mutate params in place (no setLayoutParams per row);
        // caller requestLayouts the parent once per group.
        if (lp != null) {
            lp.height = 0;
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mlp =
                        (ViewGroup.MarginLayoutParams) lp;
                mlp.topMargin = 0;
                mlp.bottomMargin = 0;
                mlp.leftMargin = 0;
                mlp.rightMargin = 0;
            }
        }
        row.setPadding(0, 0, 0, 0);
        row.setVisibility(View.GONE);
        return true;
    }

    private static boolean subtreeHasText(View root) {
        java.util.ArrayDeque<View> stack = new java.util.ArrayDeque<View>();
        stack.push(root);
        int budget = 200;
        while (!stack.isEmpty() && budget-- > 0) {
            View v = stack.pop();
            try {
                if (v instanceof TextView) {
                    CharSequence t = ((TextView) v).getText();
                    if (t != null && t.toString().trim().length() > 0) {
                        return true;
                    }
                }
                CharSequence cd = v.getContentDescription();
                if (cd != null && cd.toString().trim().length() > 0) {
                    return true;
                }
            } catch (Throwable ignored) {}
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = g.getChildCount() - 1; i >= 0; i--) {
                    stack.push(g.getChildAt(i));
                }
            }
        }
        return false;
    }


    // Next post header markers (username rows carry these
    // sub-labels; actions/caption rows do not).
    private static boolean isNextPostHeader(View row) {
        try {
            java.util.ArrayDeque<View> stack =
                    new java.util.ArrayDeque<View>();
            stack.push(row);
            int budget = 120;
            while (!stack.isEmpty() && budget-- > 0) {
                View v = stack.pop();
                CharSequence[] cs = new CharSequence[2];
                if (v instanceof TextView) cs[0] = ((TextView) v).getText();
                cs[1] = v.getContentDescription();
                for (CharSequence c : cs) {
                    if (c == null) continue;
                    String t = c.toString().trim();
                    if (t.equals("为你推荐") || t.equals("原创音频")
                            || t.equals("赞助内容")
                            || t.equals("为你精选")
                            || t.equalsIgnoreCase("Sponsored")) {
                        return true;
                    }
                }
                if (v instanceof ViewGroup) {
                    ViewGroup g = (ViewGroup) v;
                    for (int i = g.getChildCount() - 1; i >= 0; i--) {
                        stack.push(g.getChildAt(i));
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    // Next post's header row: short row carrying text (username /
    // sponsored label). Media rows are tall, so this stops the
    // sibling walk before eating a normal post.
    private static boolean isHeaderLikeRow(View row) {
        int h = row.getHeight();
        return h > 0 && h <= 220 && subtreeHasText(row);
    }

    // Fail-open capped subtree check for an ad-label kind
    // (2 = CTA such as 立即安装） inside one feed row.
    private static boolean subtreeHasAdKind(View root, int kind) {
        try {
            java.util.ArrayDeque<View> stack =
                    new java.util.ArrayDeque<View>();
            stack.push(root);
            int budget = 200;
            while (!stack.isEmpty() && budget-- > 0) {
                View v = stack.pop();
                try {
                    if (v instanceof TextView
                            && adLabelKind(((TextView) v).getText()) == kind) {
                        return true;
                    }
                    if (adLabelKind(v.getContentDescription()) == kind) {
                        return true;
                    }
                } catch (Throwable ignored) {}
                if (v instanceof ViewGroup) {
                    ViewGroup g = (ViewGroup) v;
                    for (int i = g.getChildCount() - 1; i >= 0; i--) {
                        stack.push(g.getChildAt(i));
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }


    private static boolean isStoryRow(View row) {
        try {
            String cls = row.getClass().getName().toLowerCase(Locale.US);
            if (cls.contains("story")) return true;
            java.util.ArrayDeque<View> stack =
                    new java.util.ArrayDeque<View>();
            stack.push(row);
            int budget = 200;
            while (!stack.isEmpty() && budget-- > 0) {
                View v = stack.pop();
                CharSequence t = v instanceof TextView
                        ? ((TextView) v).getText() : null;
                CharSequence cd = v.getContentDescription();
                for (CharSequence c : new CharSequence[]{t, cd}) {
                    if (c == null) continue;
                    String s = c.toString();
                    if (s.contains("快拍")
                            || s.toLowerCase(Locale.US).contains("story")) {
                        return true;
                    }
                }
                if (v instanceof ViewGroup) {
                    ViewGroup g = (ViewGroup) v;
                    for (int i = g.getChildCount() - 1; i >= 0; i--) {
                        stack.push(g.getChildAt(i));
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static void restoreForLabel(View label) {
        View container;
        synchronized (adLabelContainers) {
            container = adLabelContainers.remove(label);
            if (container != null && adLabelContainers.containsValue(container)) {
                return; // another sponsored label still holds it
            }
        }
        if (container == null) return;
        restoreGroup(container);
    }

    // test18 cold-start sweep: cached sponsored posts may already be
    // bound before hooks/discovery settle. test36: every 200ms scan
    // ONLY visible RecyclerView direct-child subtrees, total node
    // cap 1500, for 赞助内容/Sponsored text or contentDescription,
    // collapsing the sponsored row group immediately. Skips the
    // scan entirely when no RecyclerView is visible (smoothness).
    private static synchronized void startColdStartSweep() {
        if (coldSweepStarted) return;
        coldSweepStarted = true;
        final Handler h = new Handler(Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            @Override public void run() {
                try { sweepSponsoredLabels(); }
                catch (Throwable t) { logExcThrottled("coldSweep", t); }
                h.postDelayed(this, 200);
            }
        }, 200);
    }

    private static String sponsoredSweepLabel(View v) {
        try {
            CharSequence[] candidates = new CharSequence[2];
            if (v instanceof TextView) candidates[0] = ((TextView) v).getText();
            candidates[1] = v.getContentDescription();
            for (CharSequence c : candidates) {
                if (c == null || c.length() == 0 || c.length() > 24) continue;
                String t = c.toString().trim();
                if (t.contains("赞助内容")
                        || t.equalsIgnoreCase("Sponsored")
                        || t.toLowerCase(Locale.US).startsWith("sponsored")
                        // test33 promo: exact labels only, so
                        // normal posts never match.
                        || t.equals("为你精选")
                        || t.equals("获取应用")
                        // test35 standalone CTA tail: media may
                        // already be collapsed while CTA/actions/
                        // caption remain visible.
                        || t.equals("详细了解")
                        || t.equals("立即安装")
                        || t.equals("了解更多")) {
                    return t;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static void sweepSponsoredLabels() {
        try { sweepSponsoredLabelsInner(); }
        catch (Throwable ignored) {}
    }

    private static void sweepSponsoredLabelsInner() {
        // test33: never restore collapsed rows in sweep
        // (hide/restore thrash caused flashing).
        List<View> roots = windowRoots();
        java.util.List<ViewGroup> visible = new ArrayList<ViewGroup>();
        for (View root : roots) {
            if (root.getVisibility() != View.VISIBLE) continue;
            java.util.List<ViewGroup> recyclers = new ArrayList<ViewGroup>();
            findRecyclerViews(root, recyclers, new int[]{600});
            for (ViewGroup rv : recyclers) {
                if (rv.isShown() && rv.getWidth() > 0 && rv.getHeight() > 0
                        && rv.getChildCount() > 0) {
                    visible.add(rv);
                }
            }
        }
        if (visible.isEmpty()) return; // no feed on screen: skip scan
        for (ViewGroup rv : visible) {
            // test33: visible + edge direct children (viewport
            // plus an 800px peek margin each side, so a sponsored
            // header about to peek in is caught), 300-node budget
            // per child, 200ms cadence. No bind discovery, no
            // restore ever in sweep.
            int rvH = rv.getHeight();
            for (int i = 0; i < rv.getChildCount(); i++) {
                View child = rv.getChildAt(i);
                if (child == null
                        || child.getVisibility() != View.VISIBLE) continue;
                if (child.getBottom() <= -800
                        || child.getTop() >= rvH + 800) {
                    continue;
                }
                scanChildSubtree(child, new int[]{300});
            }
        }
    }

    private static void findRecyclerViews(View root,
            java.util.List<ViewGroup> out, int[] budget) {
        java.util.ArrayDeque<View> stack = new java.util.ArrayDeque<View>();
        stack.push(root);
        while (!stack.isEmpty() && budget[0] > 0) {
            View v = stack.pop();
            budget[0]--;
            if (v.getClass().getName().contains("RecyclerView")) {
                if (v instanceof ViewGroup) out.add((ViewGroup) v);
                continue; // never descend into feed items here
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = g.getChildCount() - 1; i >= 0; i--) {
                    stack.push(g.getChildAt(i));
                }
            }
        }
    }

    private static void scanChildSubtree(View child, int[] budget) {
        if (child == null) return;
        synchronized (collapsedContainers) {
            if (collapsedContainers.containsKey(child)) return;
        }
        java.util.ArrayDeque<View> stack = new java.util.ArrayDeque<View>();
        stack.push(child);
        View recommendLabel = null;
        boolean recommendCompanion = false;
        while (!stack.isEmpty() && budget[0] > 0) {
            View v = stack.pop();
            budget[0]--;
            String label = sponsoredSweepLabel(v);
            if (label != null) {
                try { collapseForLabel(v, label, 0, "sweep"); }
                catch (Throwable ignored) {}
                return; // one sponsored label per post is enough
            }
            // test36 suggested-users promo: 为你推荐 alone is
            // also a normal post subtitle, so require 查看全部
            // or 关注 in the same row subtree before collapsing.
            if (viewHasExactText(v, "为你推荐")) {
                if (recommendLabel == null) recommendLabel = v;
            } else if (viewHasExactText(v, "查看全部")
                    || viewHasExactText(v, "关注")) {
                recommendCompanion = true;
            }
            if (recommendLabel != null && recommendCompanion) {
                try {
                    collapseForLabel(recommendLabel, "为你推荐", 0, "sweep");
                } catch (Throwable ignored) {}
                return;
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = g.getChildCount() - 1; i >= 0; i--) {
                    stack.push(g.getChildAt(i));
                }
            }
        }
    }

    private static List<View> windowRoots() {
        List<View> roots = new ArrayList<View>();
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            Object inst = XposedHelpers.callStaticMethod(wmg, "getInstance");
            java.lang.reflect.Field vf = wmg.getDeclaredField("mViews");
            vf.setAccessible(true);
            Object views = vf.get(inst);
            if (views instanceof List) {
                for (Object v : (List<?>) views) if (v instanceof View) roots.add((View) v);
            } else if (views instanceof Object[]) {
                for (Object v : (Object[]) views) if (v instanceof View) roots.add((View) v);
            }
        } catch (Throwable t) {
            logExcThrottled("window roots", t);
        }
        if (roots.isEmpty() && lastActivity != null && lastActivity.getWindow() != null) {
            roots.add(lastActivity.getWindow().getDecorView());
        }
        return roots;
    }

    private static String mediaId(Object media) {
        try {
            if (mediaIdMethod != null && media != null) {
                Object v = mediaIdMethod.invoke(media);
                if (v instanceof String) {
                    String s = (String) v;
                    return s.length() > 24 ? s.substring(0, 24) : s;
                }
            }
        } catch (Throwable ignored) {
        }
        return "?";
    }

    // ---------- bottom-sheet overlay ----------

    private static void startSheetPolling() {
        final Handler h = new Handler(Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    scanWindows();
                } catch (Throwable t) {
                    logExcThrottled("scanWindows", t);
                }
                // test29: 200ms only while a sheet is present,
                // else 1s (stale overlay windows must not pin
                // the fast scan on forever).
                int delay = sheetPresent ? 200 : 1000;
                h.postDelayed(this, delay);
            }
        }, 200);
    }

    private static void logExcThrottled(String where, Throwable t) {
        long now = System.currentTimeMillis();
        if (now - lastExcLogAt > 3000) {
            lastExcLogAt = now;
            diag("exception in " + where + ": " + t);
        }
    }


    // ---- test17 boundary filter: NETEGO + AdPreviewConfig (fail-open) ----
    // Cheap: cached unit/Media/AdPreview accessors, early exit for
    // non-feed lists, no sampling vectors. ALL boundary candidates
    // install (test16 top-12 missed the delivery path entirely).
    private static void installNetegoBoundary(ThreadsDexScan.Result r) {
        if (true) return; // test30 disabled: no boundary hooks
        diag("adblock netego scan feedItem=" + r.feedItemClass
                + " unitAccessors=" + r.unitTypeAccessors.size()
                + " boundaryCandidates=" + r.boundary.size());
        if (r.feedItemClass == null || r.unitTypeAccessors.isEmpty()
                || r.boundary.isEmpty()) {
            diag("adblock netego boundary not installing: missing discovery");
            return;
        }
        feedItemClass = null;
        try { feedItemClass = Class.forName(r.feedItemClass, false, loader); }
        catch (Throwable t) { diag("adblock netego feedItem load failed: " + t); return; }
        Method chosen = null;
        for (ThreadsDexScan.MethodRef acc : r.unitTypeAccessors) {
            try {
                Method m = feedItemClass.getDeclaredMethod(acc.methodName);
                Class<?> ret = m.getReturnType();
                if (ret != null && ret.isEnum()) {
                    Object[] cs = ret.getEnumConstants();
                    if (cs != null) {
                        for (Object o : cs) {
                            if (o instanceof Enum
                                    && ((Enum<?>) o).name().toUpperCase(Locale.US)
                                            .contains("NETEGO")) {
                                chosen = m; break;
                            }
                        }
                    }
                }
                if (chosen != null) break;
                if (chosen == null && (ret == String.class
                        || (ret != null && ret.isEnum()))) chosen = m;
            } catch (Throwable ignored) { }
        }
        if (chosen == null) {
            diag("adblock netego boundary not installing: no unit accessor");
            return;
        }
        chosen.setAccessible(true);
        unitAccessorMethod = chosen;
        discoverMediaExtractors();
        final String feedDesc = "L" + r.feedItemClass.replace('.', '/') + ";";
        java.util.List<ThreadsDexScan.MethodRef> ranked =
                new ArrayList<ThreadsDexScan.MethodRef>(r.boundary);
        Collections.sort(ranked, new Comparator<ThreadsDexScan.MethodRef>() {
            @Override public int compare(ThreadsDexScan.MethodRef a,
                                         ThreadsDexScan.MethodRef b) {
                return boundaryScore(b, feedDesc) - boundaryScore(a, feedDesc);
            }
        });
        int installed = 0;
        for (final ThreadsDexScan.MethodRef ref : ranked) {
            try {
                Class<?> cls = Class.forName(ref.className, false, loader);
                Class<?>[] params = new Class<?>[ref.paramDescs.length];
                for (int i = 0; i < params.length; i++) {
                    params[i] = resolveDesc(ref.paramDescs[i]);
                }
                final java.util.List<Integer> listArgs = ref.listArgIndices;
                final boolean returnsList = "Ljava/util/List;".equals(ref.returnDesc);
                Object[] args = new Object[params.length + 1];
                System.arraycopy(params, 0, args, 0, params.length);
                args[params.length] = new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        boundaryCalls++;
                        String hk = ref.className + "." + ref.methodName;
                        Integer hc = hookCallCounts.get(hk);
                        hookCallCounts.put(hk, Integer.valueOf(
                                hc == null ? 1 : hc.intValue() + 1));
                        try {
                            if (param.args == null) return;
                            for (int idx : listArgs) {
                                if (idx < 0 || idx >= param.args.length) continue;
                                if (!(param.args[idx] instanceof java.util.List)) continue;
                                java.util.List<Object> kept = filterNetego(
                                        (java.util.List<?>) param.args[idx]);
                                if (kept != null) param.args[idx] = kept;
                            }
                        } catch (Throwable ignored) { }
                    }
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (returnsList && param.getResult() instanceof java.util.List) {
                                java.util.List<Object> kept = filterNetego(
                                        (java.util.List<?>) param.getResult());
                                if (kept != null) param.setResult(kept);
                            }
                        } catch (Throwable ignored) { }
                    }
                };
                XposedHelpers.findAndHookMethod(cls, ref.methodName, args);
                installed++;
                diag("adblock netego boundary installed: " + ref);
            } catch (Throwable t) {
                diag("adblock netego boundary hook failed " + ref + ": " + t);
            }
        }
        netegoBoundaryInstalled = installed;
        diag("adblock netego boundary hooks installed=" + installed
                + "/" + ranked.size() + " unitAccessor=" + chosen.getName());
    }

    private static int boundaryScore(ThreadsDexScan.MethodRef m, String feedDesc) {
        String c = m.className.toLowerCase(Locale.US);
        int score = 0;
        if (c.contains("mainfeed")) score += 100;
        if (c.contains("delivery")) score += 80;
        if (c.contains("feed")) score += 30;
        for (String d : m.paramDescs) if (feedDesc.equals(d)) score += 60;
        if ("Ljava/util/List;".equals(m.returnDesc)) score += 20;
        if (m.listArgIndices.size() == 1) score += 10;
        return score;
    }

    // Cache feedItem->Media extractors and Media->AdPreviewConfig
    // accessor by type shape (auto-adapt, no obfuscated names).
    private static void discoverMediaExtractors() {
        try {
            if (mediaClass == null) {
                try { mediaClass = Class.forName(MEDIA_CLASS, false, loader); }
                catch (Throwable ignored) { }
            }
            java.util.List<java.lang.reflect.Field> fields =
                    new ArrayList<java.lang.reflect.Field>();
            java.util.List<Method> methods = new ArrayList<Method>();
            if (feedItemClass != null && mediaClass != null) {
                for (java.lang.reflect.Field f : feedItemClass.getDeclaredFields()) {
                    if (f.getType() == mediaClass) {
                        f.setAccessible(true); fields.add(f);
                    }
                }
                for (Method m : feedItemClass.getDeclaredMethods()) {
                    if (m.getParameterTypes().length == 0
                            && m.getReturnType() == mediaClass) {
                        m.setAccessible(true); methods.add(m);
                    }
                }
            }
            mediaExtractorFields = fields;
            mediaExtractorMethods = methods;
            adPreviewMethod = null; adPreviewField = null;
            if (mediaClass != null) {
                for (Method m : mediaClass.getDeclaredMethods()) {
                    if (m.getParameterTypes().length == 0
                            && m.getReturnType().getName().contains("AdPreviewConfig")) {
                        m.setAccessible(true); adPreviewMethod = m; break;
                    }
                }
                if (adPreviewMethod == null) {
                    for (java.lang.reflect.Field f : mediaClass.getDeclaredFields()) {
                        if (f.getType().getName().contains("AdPreviewConfig")) {
                            f.setAccessible(true); adPreviewField = f; break;
                        }
                    }
                }
            }
            diag("adblock boundary extractors fields=" + fields.size()
                    + " methods=" + methods.size()
                    + " adPreview=" + (adPreviewMethod != null
                            ? adPreviewMethod.getName() + "()"
                            : adPreviewField != null ? adPreviewField.getName() : "none"));
        } catch (Throwable t) {
            diag("adblock boundary extractor discovery failed: " + t);
        }
    }

    private static Object extractMedia(Object item) {
        try {
            java.util.List<java.lang.reflect.Field> fields = mediaExtractorFields;
            if (fields != null) {
                for (java.lang.reflect.Field f : fields) {
                    Object v = f.get(item);
                    if (v != null) return v;
                }
            }
            java.util.List<Method> methods = mediaExtractorMethods;
            if (methods != null) {
                for (Method m : methods) {
                    Object v = m.invoke(item);
                    if (v != null) return v;
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static boolean hasAdPreview(Object media) {
        if (media == null) return false;
        try {
            if (adPreviewMethod != null) return adPreviewMethod.invoke(media) != null;
            if (adPreviewField != null) return adPreviewField.get(media) != null;
        } catch (Throwable ignored) { }
        return false;
    }

    private static String topHookCounts() {
        java.util.List<java.util.Map.Entry<String, Integer>> es =
                new ArrayList<java.util.Map.Entry<String, Integer>>(hookCallCounts.entrySet());
        Collections.sort(es, new Comparator<java.util.Map.Entry<String, Integer>>() {
            @Override public int compare(java.util.Map.Entry<String, Integer> a,
                                         java.util.Map.Entry<String, Integer> b) {
                return b.getValue().intValue() - a.getValue().intValue();
            }
        });
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(5, es.size()); i++) {
            if (i > 0) sb.append(',');
            String k = es.get(i).getKey();
            int dot = k.lastIndexOf('.', k.lastIndexOf('.') - 1);
            sb.append(dot >= 0 ? k.substring(dot + 1) : k)
              .append('=').append(es.get(i).getValue());
        }
        return sb.toString();
    }

    // Returns filtered copy only if an item was removed.
    private static java.util.List<Object> filterNetego(java.util.List<?> list) {
        if (list == null || list.isEmpty() || feedItemClass == null
                || unitAccessorMethod == null) return null;
        boolean hasFeedItem = false;
        int probe = Math.min(list.size(), 3);
        for (int i = 0; i < probe; i++) {
            Object o = list.get(i);
            if (o != null && feedItemClass.isInstance(o)) { hasFeedItem = true; break; }
        }
        if (!hasFeedItem) return null;
        int n = list.size();
        boolean[] netego = new boolean[n];
        boolean[] preview = new boolean[n];
        int mediaSeen = 0, previewNonNull = 0;
        for (int i = 0; i < n; i++) {
            Object item = list.get(i);
            if (item == null || !feedItemClass.isInstance(item)) continue;
            String unit = null;
            try {
                Object u = unitAccessorMethod.invoke(item);
                if (u instanceof Enum) unit = ((Enum<?>) u).name();
                else if (u != null) unit = u.toString();
            } catch (Throwable ignored) { }
            if (unit != null) {
                Integer c = unitCounts.get(unit);
                unitCounts.put(unit, Integer.valueOf(c == null ? 1 : c.intValue() + 1));
                String up = unit.toUpperCase(Locale.US);
                if (up.contains("NETEGO")) netego[i] = true;
                if (up.contains("MEDIA")) {
                    mediaSeen++;
                    if (hasAdPreview(extractMedia(item))) {
                        preview[i] = true; previewNonNull++;
                    }
                }
            }
        }
        mediaSeenTotal += mediaSeen;
        previewNonNullTotal += previewNonNull;
        boolean previewGate = mediaSeen > 0 && previewNonNull > 0
                && previewNonNull * 100 <= 40 * mediaSeen;
        java.util.List<Object> kept = null;
        int removedHere = 0;
        for (int i = 0; i < n; i++) {
            if (netego[i] || (previewGate && preview[i])) {
                if (kept == null) kept = new ArrayList<Object>(list.subList(0, i));
                removedHere++;
            } else if (kept != null) {
                kept.add(list.get(i));
            }
        }
        if (removedHere > 0) netegoRemoved += removedHere;
        long now = System.currentTimeMillis();
        if (now - lastNetegoLogAt > 10000) {
            lastNetegoLogAt = now;
            diag("adblock boundary stats calls=" + boundaryCalls
                    + " units=" + unitCounts
                    + " previewNonNull=" + previewNonNullTotal
                    + "/" + mediaSeenTotal
                    + " removed=" + netegoRemoved
                    + " topHooks=" + topHookCounts());
        }
        if (removedHere > 0 && !adToastShown) {
            adToastShown = true;
        }
        return kept;
    }

    private static void scanWindows() {
        long scanStartedAt = System.currentTimeMillis();
        List<View> roots = windowRoots();
        scanCount++;
        StringBuilder statuses = new StringBuilder();
        boolean sheet = false;
        for (int i = 0; i < roots.size(); i++) {
            String st;
            try {
                View root = roots.get(i);
                if (root.getVisibility() != View.VISIBLE
                        || !root.isShown()) {
                    st = "hidden-root";
                } else {
                    st = tryInject(root, scanStartedAt);
                }
                if (st.startsWith("overlay-present")
                        || st.startsWith("buttons-added")
                        || st.startsWith("sheet")) sheet = true;
            } catch (Throwable t) {
                logExcThrottled("tryInject root" + i, t);
                st = "exc:" + t.getClass().getSimpleName();
            }
            if (statuses.length() < 600) {
                statuses.append('[').append(i).append(' ').append(st).append(']');
            }
        }
        sheetPresent = sheet;
        long now = System.currentTimeMillis();
        if (now - lastSummaryAt > 30000) {
            lastSummaryAt = now;
            diag("scan summary #" + scanCount + " windows=" + roots.size()
                    + " " + statuses);
        }
    }

    // Returns a short status for the periodic scan summary.
    private static String tryInject(View root, long sheetFirstSeenAt) {
        if (root == null) return "null-root";
        if (treeHasTag(root, OVERLAY_TAG)) return "overlay-present";
        List<TextView> texts = new ArrayList<TextView>();
        collectTextViews(root, texts, new int[]{0});
        TextView save = null, play = null, noInterest = null, report = null;
        boolean sheetMark = false, whyMark = false;
        StringBuilder sample = new StringBuilder();
        for (TextView tv : texts) {
            String s = textOf(tv);
            if (s == null || s.isEmpty()) continue;
            if (sample.length() < 220 && s.length() <= 24) {
                sample.append(s).append('|');
            }
            if ("保存".equals(s)) save = tv;
            else if ("播放".equals(s)) play = tv;
            else if ("没兴趣".equals(s)) { noInterest = tv; sheetMark = true; }
            else if ("举报".equals(s)) { report = tv; sheetMark = true; }
            else if (s.contains("为什么你会看到这篇帖子")) { sheetMark = true; whyMark = true; }
            else if ("有兴趣".equals(s)) sheetMark = true;
        }
        // test21: some Reels sheets have no 保存 tile (diag:
        // save=false play=true mark=true, texts include
        // 关于这条 Reels/播放/为什么你会看到这篇帖子/没兴趣/举报).
        // Require (why/mark) + 没兴趣 + 举报; save/play optional.
        if (!((whyMark || sheetMark) && noInterest != null && report != null)) {
            return "no-sheet save=" + (save != null) + " play=" + (play != null)
                    + " mark=" + sheetMark + " why=" + whyMark
                    + " noInterest=" + (noInterest != null)
                    + " report=" + (report != null)
                    + " texts=" + texts.size()
                    + " sample=" + sample;
        }
        if (!(root instanceof ViewGroup)) return "sheet root-not-group";
        Context ctx = root.getContext();
        int[] dLoc = new int[2];
        root.getLocationInWindow(dLoc);
        TextView boundsRef = play != null ? play
                : (noInterest != null ? noInterest : report);
        int[] labelB = labelBounds(root, boundsRef, dLoc);
        int[] ancB = ancestorBounds(root, boundsRef, dLoc);
        int labelAvail = root.getWidth() - (labelB[0] + labelB[2]) - dp(ctx, 14);
        int ancAvail = root.getWidth() - (ancB[0] + ancB[2]) - dp(ctx, 14);
        long now = System.currentTimeMillis();
        boolean logSheet = now - lastSheetLogAt > 2000;
        if (logSheet) {
            lastSheetLogAt = now;
            diag("sheet candidate root=" + root.getClass().getSimpleName()
                    + " rootW=" + root.getWidth() + " rootH=" + root.getHeight()
                    + " labelB=" + arr(labelB) + " labelAvail=" + labelAvail
                    + " ancB=" + arr(ancB) + " ancAvail=" + ancAvail);
        }
        // Placement (test5, Zen red marks): lower-right blank beside
        // the 没兴趣/举报 rows, right-aligned with margin, fully
        // on-screen. Fallback: right-aligned column at tile top.
        int width = dp(ctx, 120);
        int leftInRoot = root.getWidth() - width - dp(ctx, 16);
        int topInRoot;
        String mode;
        int avail = width;
        boolean compact = false;
        TextView anchor = noInterest != null ? noInterest : report;
        if (anchor != null) {
            int[] aLoc = new int[2];
            anchor.getLocationInWindow(aLoc);
            topInRoot = Math.max(0, aLoc[1] - dLoc[1] - dp(ctx, 8));
            mode = "lower-right";
        } else {
            topInRoot = Math.max(0, labelB[1]);
            mode = "right-fallback";
        }
        if (logSheet) {
            diag("placement mode=" + mode + " left=" + leftInRoot
                    + " top=" + topInRoot + " width=" + width
                    + " noInterest=" + (noInterest != null)
                    + " report=" + (report != null) + " " + layerCounts());
        }

        // Overlay views must NOT use the IG activity/root context:
        // its theme references IG attrs (diag test3: Failed to
        // resolve attribute 0x7f04089b in tryInject). Use the
        // application context wrapped in a framework theme and set
        // every color/background explicitly below.
        Context octx;
        try {
            octx = safeOverlayContext(root);
        } catch (Throwable t) {
            logExcThrottled("overlay step safe-context", t);
            return "overlay-failed step=safe-context";
        }
        LinearLayout col;
        try {
            col = new LinearLayout(octx);
            col.setTag(OVERLAY_TAG);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setBackgroundColor(Color.TRANSPARENT);
        } catch (Throwable t) {
            logExcThrottled("overlay step create-column", t);
            return "overlay-failed step=create-column";
        }
        TextView bv;
        try {
            bv = makeButton(octx, "保存视频", compact);
            bv.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { onSaveClicked(true); }
            });
        } catch (Throwable t) {
            logExcThrottled("overlay step create-video-button", t);
            return "overlay-failed step=create-video-button";
        }
        TextView ba;
        try {
            ba = makeButton(octx, "保存音频", compact);
            ba.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { onSaveClicked(false); }
            });
        } catch (Throwable t) {
            logExcThrottled("overlay step create-audio-button", t);
            return "overlay-failed step=create-audio-button";
        }
        try {
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.bottomMargin = dp(ctx, compact ? 6 : 8);
            col.addView(bv, blp);
            col.addView(ba, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        } catch (Throwable t) {
            logExcThrottled("overlay step add-buttons-to-column", t);
            return "overlay-failed step=add-buttons-to-column";
        }

        // Parent: nearest FrameLayout ancestor of the play label
        // (sheet container), else the root if it is a FrameLayout,
        // else root with generic params + setX/setY. Adding with
        // FrameLayout.LayoutParams to a non-FrameLayout parent
        // throws ClassCastException — a likely test2 failure mode,
        // previously swallowed silently.
        ViewGroup parent = frameAncestor(anchor != null ? anchor : play);
        if (parent == null && root instanceof FrameLayout) parent = (ViewGroup) root;
        if (parent == null) parent = (ViewGroup) root;
        int[] pLoc = new int[2];
        parent.getLocationInWindow(pLoc);
        int left = leftInRoot - (pLoc[0] - dLoc[0]);
        int top = topInRoot - (pLoc[1] - dLoc[1]);
        try {
            if (parent instanceof FrameLayout) {
                FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(
                        width, ViewGroup.LayoutParams.WRAP_CONTENT);
                flp.gravity = Gravity.TOP | Gravity.LEFT;
                flp.leftMargin = left;
                flp.topMargin = top;
                parent.addView(col, flp);
            } else {
                parent.addView(col, new ViewGroup.LayoutParams(
                        width, ViewGroup.LayoutParams.WRAP_CONTENT));
                col.setX(left);
                col.setY(top);
            }
        } catch (Throwable t) {
            logExcThrottled("overlay step add-column-to-parent", t);
            return "overlay-failed step=add-column-to-parent";
        }
        try { col.bringToFront(); } catch (Throwable t) {
            logExcThrottled("overlay step bring-to-front", t);
        }
        try { col.setElevation(dp(ctx, 8)); } catch (Throwable ignored) {}
        freezeCapture(sheetFirstSeenAt);
        diag("buttons added mode=" + mode + " avail=" + avail
                + " compact=" + compact + " parent="
                + parent.getClass().getSimpleName()
                + " left=" + left + " top=" + top + " width=" + width
                + " captureAgeMs=" + frozenCaptureAgeMs
                + " id=" + frozenId);
        final LinearLayout colF = col;
        col.post(new Runnable() {
            @Override public void run() {
                try {
                    int[] loc = new int[2];
                    colF.getLocationInWindow(loc);
                    diag("overlay laid out loc=" + loc[0] + "," + loc[1]
                            + " w=" + colF.getWidth() + " h=" + colF.getHeight()
                            + " vis=" + colF.getVisibility()
                            + " shown=" + colF.isShown()
                            + " parent=" + (colF.getParent() == null ? "null"
                                : colF.getParent().getClass().getSimpleName()));
                } catch (Throwable t) {
                    diag("overlay layout check failed: " + t);
                }
            }
        });
        return "buttons-added mode=" + mode;
    }

    private static String textOf(TextView tv) {
        try {
            CharSequence cs = tv.getText();
            if (cs != null && cs.length() > 0) return cs.toString().trim();
            CharSequence cd = tv.getContentDescription();
            if (cd != null && cd.length() > 0) return cd.toString().trim();
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String arr(int[] a) {
        return a[0] + "," + a[1] + "," + a[2] + "x" + a[3];
    }

    private static ViewGroup frameAncestor(View v) {
        View cur = v;
        for (int i = 0; i < 12; i++) {
            if (!(cur.getParent() instanceof View)) return null;
            View p = (View) cur.getParent();
            if (p instanceof FrameLayout) return (ViewGroup) p;
            cur = p;
        }
        return null;
    }

    // Label bounds {left, top, width, height} relative to root,
    // shifted up to cover the icon area above the label.
    private static int[] labelBounds(View root, TextView label, int[] dLoc) {
        int[] lLoc = new int[2];
        label.getLocationInWindow(lLoc);
        return new int[]{lLoc[0] - dLoc[0],
                Math.max(0, lLoc[1] - dLoc[1] - dp(root.getContext(), 44)),
                label.getWidth(), label.getHeight()};
    }

    // Widest tile-sized ancestor bounds, else label bounds.
    private static int[] ancestorBounds(View root, TextView label, int[] dLoc) {
        int[] best = labelBounds(root, label, dLoc);
        View cur = label;
        for (int i = 0; i < 5; i++) {
            if (!(cur.getParent() instanceof View)) break;
            View p = (View) cur.getParent();
            if (p.getWidth() <= 0 || p.getWidth() > root.getWidth() * 0.45f
                    || p.getHeight() > dp(root.getContext(), 180)) break;
            if (p.getWidth() > best[2]) {
                int[] pLoc = new int[2];
                p.getLocationInWindow(pLoc);
                best = new int[]{pLoc[0] - dLoc[0], pLoc[1] - dLoc[1],
                        p.getWidth(), p.getHeight()};
            }
            cur = p;
        }
        return best;
    }

    // Application context + framework theme only; never the IG
    // activity theme (unresolvable IG attrs crash view creation).
    private static Context safeOverlayContext(View root) {
        Context base = appCtx;
        if (base == null && root != null && root.getContext() != null) {
            base = root.getContext().getApplicationContext();
        }
        if (base == null && root != null) base = root.getContext();
        if (base == null) throw new IllegalStateException("no context for overlay");
        try {
            return new ContextThemeWrapper(base,
                    android.R.style.Theme_Material_Light_NoActionBar);
        } catch (Throwable t) {
            diag("overlay safe-context material theme failed, fallback device-default: " + t);
            return new ContextThemeWrapper(base,
                    android.R.style.Theme_DeviceDefault_Light);
        }
    }

    private static TextView makeButton(Context ctx, String text, boolean compact) {
        TextView b = new TextView(ctx);
        b.setText(text);
        b.setTextSize(compact ? 11f : 12.5f);
        b.setTextColor(0xFF333333);
        b.setHintTextColor(0xFF333333);
        b.setHighlightColor(Color.TRANSPARENT);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        if (compact) {
            b.setPadding(dp(ctx, 4), dp(ctx, 9), dp(ctx, 4), dp(ctx, 9));
        } else {
            b.setPadding(dp(ctx, 12), dp(ctx, 13), dp(ctx, 12), dp(ctx, 13));
        }
        android.graphics.drawable.GradientDrawable bg =
                new android.graphics.drawable.GradientDrawable();
        bg.setColor(0xFFFFFFFF);
        bg.setStroke(Math.max(1, dp(ctx, 1)), 0xFFE5E5E5);
        bg.setCornerRadius(dp(ctx, 10));
        b.setBackground(bg);
        return b;
    }

    private static boolean treeHasTag(View v, String tag) {
        if (v == null) return false;
        if (tag.equals(v.getTag())) return true;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                if (treeHasTag(g.getChildAt(i), tag)) return true;
            }
        }
        return false;
    }

    private static void collectTextViews(View v, List<TextView> out, int[] count) {
        if (v == null || count[0] > 3000) return;
        count[0]++;
        if (v instanceof TextView) out.add((TextView) v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectTextViews(g.getChildAt(i), out, count);
            }
        }
    }

    // ---------- save ----------

    private static class SourceBundle {
        List<String> urls = new ArrayList<String>();
        String dashManifest;
        boolean hasAny() {
            return !urls.isEmpty()
                    || (dashManifest != null && dashManifest.contains("<MPD"));
        }
    }

    private static class DashRep {
        String mime, codecs, url;
        long bandwidth;
        int width, height;
    }

    private static class DashSelection {
        DashRep video, audio;
        List<DashRep> videos = new ArrayList<DashRep>();
        int total, videoCount, audioCount;
    }

    private static boolean dashMuxable(String dash) {
        if (dash == null) return false;
        String d = dash.toLowerCase(Locale.US);
        return d.contains("avc1") || d.contains("hev1")
                || d.contains("hvc1");
    }

    // Incomplete = identity unknown, no source at all, or (video)
    // no progressive URL and dash has no AVC/HEVC rendition
    // (AV1-only dash cannot be muxed on Android 10).
    private static boolean frozenIncomplete(boolean video) {
        if (frozenMedia == null) return true;
        if (frozenId == null || "?".equals(frozenId)) return true;
        boolean noUrls = frozenUrls == null || frozenUrls.isEmpty();
        if (noUrls && frozenDash == null) return true;
        if (video && noUrls && !dashMuxable(frozenDash)) return true;
        return false;
    }

    // 1.4.4: re-probe the FROZEN media's own accessors
    // (video_versions/dash/carousel/id) — same identity only,
    // never freshest accessor media (串台 guard stays).
    private static void probeFrozen(String where, int attempt) {
        Object media = frozenMedia;
        if (media == null) {
            diag("capture retry " + where + " attempt=" + attempt
                    + " media=null");
            return;
        }
        SourceBundle probed = extractSource(media);
        String id = mediaId(media);
        if (id != null && !"?".equals(id)) frozenId = id;
        if (!probed.urls.isEmpty()) {
            frozenUrls = new ArrayList<String>(probed.urls);
        }
        if (probed.dashManifest != null) frozenDash = probed.dashManifest;
        diag("capture retry " + where + " attempt=" + attempt
                + " id=" + frozenId
                + " urls=" + (frozenUrls == null ? 0 : frozenUrls.size())
                + " dash=" + (frozenDash != null));
    }

    private static void freezeCapture(long sheetFirstSeenAt) {
        try {
            CaptureEntry pick = null;
            long staleAgeMs = -1;
            int historySize = 0;
            int excludedSheetTime = 0;
            synchronized (captureHistory) {
                historySize = captureHistory.size();
                for (int i = captureHistory.size() - 1; i >= 0; i--) {
                    CaptureEntry e = captureHistory.get(i);
                    if (e.at >= sheetFirstSeenAt) {
                        excludedSheetTime++;
                        continue;
                    }
                    if (e.media == null || e.id == null
                            || "?".equals(e.id)) continue;
                    long ageMs = sheetFirstSeenAt - e.at;
                    if (ageMs > FREEZE_MAX_AGE_MS) {
                        if (staleAgeMs < 0) staleAgeMs = ageMs;
                        continue;
                    }
                    pick = e;
                    break;
                }
            }
            Object media = pick == null ? null : pick.media;
            frozenMedia = media;
            frozenUrls = pick == null || pick.urls == null
                    ? new ArrayList<String>()
                    : new ArrayList<String>(pick.urls);
            frozenDash = pick == null ? null : pick.dash;
            frozenId = pick == null ? null : pick.id;
            frozenAt = System.currentTimeMillis();
            frozenCaptureAgeMs = pick == null ? -1
                    : sheetFirstSeenAt - pick.at;
            frozenStaleAgeMs = staleAgeMs;
            final int gen = ++frozenGeneration;
            diag("capture frozen source=" + (pick == null ? "none" : "history")
                    + " ageMs=" + frozenCaptureAgeMs
                    + " staleAgeMs=" + staleAgeMs
                    + " id=" + frozenId + " urls=" + frozenUrls.size()
                    + " dash=" + (frozenDash != null)
                    + " history=" + historySize
                    + " excludedSheetTime=" + excludedSheetTime);
            if (media != null && frozenIncomplete(true)) {
                // test28: candidate from feed accessors may carry
                // no source yet; probe its own dash/video_versions
                // now (once, at sheet open, not on scroll path).
                try { probeFrozen("sheet", 1); }
                catch (Throwable t) {
                    diag("capture retry sheet failed: " + t);
                }
            }
            if (media != null && frozenIncomplete(true)) {
                Handler h = new Handler(Looper.getMainLooper());
                for (int attempt = 2; attempt <= 3; attempt++) {
                    final int a = attempt;
                    h.postDelayed(new Runnable() {
                        @Override public void run() {
                            if (gen != frozenGeneration) return;
                            if (!frozenIncomplete(true)) return;
                            try { probeFrozen("sheet", a); }
                            catch (Throwable t) {
                                diag("capture retry sheet failed: " + t);
                            }
                        }
                    }, 500L * (attempt - 1));
                }
            }
        } catch (Throwable t) {
            diag("capture freeze failed: " + t);
        }
    }

    private static void onSaveClicked(final boolean video) {
        onSaveClickedAttempt(video, 1);
    }

    private static void onSaveClickedAttempt(final boolean video,
            final int attempt) {
        long now = System.currentTimeMillis();
        if (frozenMedia == null) {
            // 1.4.3: unknown identity must never fall back to the
            // freshest accessor/ctor/network media (串台: saved a
            // different video). Refuse outright.
            diag("click refused: frozen id unknown frozenId=" + frozenId
                    + " frozenAt=" + frozenAt
                    + " staleAgeMs=" + frozenStaleAgeMs);
            toast("Zen：点开视频播放几秒再保存");
            return;
        }
        if (attempt == 1 && frozenId != null && !"?".equals(frozenId)
                && frozenId.equals(lastSaveClickId)
                && lastSaveClickVideo != null
                && lastSaveClickVideo.booleanValue() == video
                && now - lastSaveClickAt < 5000) {
            diag("click duplicate ignored video=" + video
                    + " id=" + frozenId
                    + " sinceMs=" + (now - lastSaveClickAt));
            return;
        }
        // 1.4.4: retry frozen accessors up to 3 attempts, 500ms
        // apart, before refusing an occasional capture miss.
        if (frozenIncomplete(video)) {
            probeFrozen("click", attempt);
        }
        if (frozenIncomplete(video)) {
            if (attempt < 3) {
                lastSaveClickId = frozenId;
                lastSaveClickVideo = Boolean.valueOf(video);
                lastSaveClickAt = now;
                diag("capture retry click scheduled attempt="
                        + (attempt + 1) + " video=" + video
                        + " id=" + frozenId);
                new Handler(Looper.getMainLooper()).postDelayed(
                        new Runnable() {
                            @Override public void run() {
                                onSaveClickedAttempt(video, attempt + 1);
                            }
                        }, 500);
                return;
            }
            diag("click refused after retries frozenId=" + frozenId
                    + " urls=" + (frozenUrls == null ? 0 : frozenUrls.size())
                    + " dash=" + (frozenDash != null));
            lastSaveClickId = null;
            toast("Zen：没捕获到当前视频，先播放几秒再试");
            return;
        }
        Object media = frozenMedia;
        String clickId = frozenId;
        long age = now - frozenAt;
        SourceBundle bundle = new SourceBundle();
        if (frozenUrls != null) bundle.urls.addAll(frozenUrls);
        bundle.dashManifest = frozenDash;
        diag("click video=" + video + " captureAgeMs=" + age
                + " dashAgeMs=" + (now - lastDashAt)
                + " id=" + mediaId(media) + " urls=" + bundle.urls.size()
                + " dash=" + (bundle.dashManifest != null) + " " + layerCounts()
                + " netAgeMs=" + (now - lastNetAt)
                + " ctorAgeMs=" + (now - lastCtorAt)
                + " frozen=true frozenId=" + frozenId
                + " attempt=" + attempt);
        if (!bundle.hasAny()) {
            toast("Zen：没捕获到当前视频，先播放几秒再试");
            diag("click failed: no fresh capture " + layerCounts());
            return;
        }
        lastSaveClickId = clickId;
        lastSaveClickVideo = Boolean.valueOf(video);
        lastSaveClickAt = now;
        enqueueSave(new SaveJob(bundle, video, mediaId(media)));
    }

    private static void enqueueSave(SaveJob job) {
        int pos;
        synchronized (SAVE_QUEUE) {
            if (SAVE_QUEUE.size() >= SAVE_QUEUE_MAX) {
                diag("save queue full video=" + job.video + " id=" + job.id);
                progressNote("Zen：保存队列已满，稍后再试");
                hideProgressDelayed();
                return;
            }
            SAVE_QUEUE.addLast(job);
            pos = SAVE_QUEUE.size();
        }
        diag("save queued video=" + job.video + " id=" + job.id
                + " queue=" + pos + " saving=" + SAVING.get());
        progressNote(pos > 1 || SAVING.get()
                ? "Zen：已排队保存" + (job.video ? "视频" : "音频")
                        + "（前面还有 " + (pos - 1) + " 个）"
                : "Zen：开始保存" + (job.video ? "视频" : "音频") + "…");
        if (SAVING.compareAndSet(false, true)) {
            new Thread(new Runnable() {
                @Override public void run() { drainSaveQueue(); }
            }, "zen-ig-save").start();
        }
    }

    private static void drainSaveQueue() {
        try {
            while (true) {
                SaveJob job;
                synchronized (SAVE_QUEUE) { job = SAVE_QUEUE.pollFirst(); }
                if (job == null) break;
                progressNote("Zen：保存" + (job.video ? "视频" : "音频") + "中…");
                try {
                    saveSource(job.bundle, job.video, job.id);
                    progressNote("Zen：" + (job.video ? "视频" : "音频")
                            + "已保存 ✓");
                } catch (Throwable t) {
                    diag("save failed: " + t);
                    String msg = t.getMessage();
                    progressNote("Zen：保存失败"
                            + (msg == null ? "" : "：" + msg));
                    toast("Zen：保存失败 " + msg);
                }
            }
        } finally {
            SAVING.set(false);
            boolean empty;
            synchronized (SAVE_QUEUE) { empty = SAVE_QUEUE.isEmpty(); }
            if (empty) hideProgressDelayed();
            else if (SAVING.compareAndSet(false, true)) {
                new Thread(new Runnable() {
                    @Override public void run() { drainSaveQueue(); }
                }, "zen-ig-save").start();
            }
        }
    }

    private static SourceBundle extractSource(Object media) {
        SourceBundle out = new SourceBundle();
        try {
            if (dashMethod != null) {
                Object d = dashMethod.invoke(media);
                if (d instanceof String && ((String) d).contains("<MPD")) {
                    out.dashManifest = (String) d;
                }
            }
            if (videoVersionsMethod != null) {
                out.urls.addAll(urlsFromVersions(videoVersionsMethod.invoke(media)));
            }
            if (out.urls.isEmpty() && carouselMethod != null) {
                Object kids = carouselMethod.invoke(media);
                if (kids instanceof List) {
                    for (Object kid : (List<?>) kids) {
                        if (kid != null && mediaClass.isInstance(kid)) {
                            SourceBundle kidBundle = extractSource(kid);
                            out.urls.addAll(kidBundle.urls);
                            if (out.dashManifest == null) {
                                out.dashManifest = kidBundle.dashManifest;
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            diag("extract failed: " + t);
        }
        return out;
    }

    private static List<String> urlsFromVersions(Object versions) {
        List<String> out = new ArrayList<String>();
        if (!(versions instanceof List)) return out;
        String best = null;
        long bestScore = -1;
        for (Object el : (List<?>) versions) {
            if (el == null) continue;
            String url = renditionUrl(el);
            if (url == null) continue;
            long score = renditionScore(el);
            if (score >= bestScore) {
                bestScore = score;
                best = url;
            }
        }
        if (best != null) out.add(best);
        return out;
    }

    private static String renditionUrl(Object el) {
        String fallback = null;
        try {
            for (Method m : el.getClass().getMethods()) {
                if (m.getParameterTypes().length != 0) continue;
                if (m.getReturnType() != String.class) continue;
                if (Modifier.isStatic(m.getModifiers())) continue;
                if (m.getDeclaringClass() == Object.class) continue;
                Object v = m.invoke(el);
                if (!(v instanceof String)) continue;
                String s = (String) v;
                if (!s.startsWith("http")) continue;
                if (s.contains(".mp4")) return s;
                if (fallback == null) fallback = s;
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    private static long renditionScore(Object el) {
        long best = -1;
        try {
            for (Method m : el.getClass().getMethods()) {
                if (m.getParameterTypes().length != 0) continue;
                if (m.getReturnType() != Integer.class
                        && m.getReturnType() != int.class) continue;
                if (Modifier.isStatic(m.getModifiers())) continue;
                if (m.getDeclaringClass() == Object.class) continue;
                Object v = m.invoke(el);
                if (v instanceof Number) {
                    long n = ((Number) v).longValue();
                    if (n > best) best = n;
                }
            }
        } catch (Throwable ignored) {
        }
        return best;
    }

    // Parse a DASH MPD: AdaptationSet carries mimeType/codecs that
    // Representation may inherit; BaseURL is the rendition URL.
    // IG serves split renditions (video-only + audio-only), so both
    // must be selected and muxed; the first BaseURL alone is the
    // video-only file that saved unplayable in test5.
    private static DashSelection parseDash(String xml) throws Exception {
        DashSelection sel = new DashSelection();
        XmlPullParser p = XmlPullParserFactory.newInstance().newPullParser();
        p.setInput(new StringReader(xml));
        String setMime = null, setCodecs = null;
        int setWidth = 0, setHeight = 0;
        DashRep cur = null;
        int event = p.getEventType();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                String tag = p.getName();
                if ("AdaptationSet".equals(tag)) {
                    setMime = p.getAttributeValue(null, "mimeType");
                    setCodecs = p.getAttributeValue(null, "codecs");
                    setWidth = (int) parseLong(p.getAttributeValue(null, "width"));
                    setHeight = (int) parseLong(p.getAttributeValue(null, "height"));
                } else if ("Representation".equals(tag)) {
                    cur = new DashRep();
                    cur.mime = firstNonNull(
                            p.getAttributeValue(null, "mimeType"), setMime);
                    cur.codecs = firstNonNull(
                            p.getAttributeValue(null, "codecs"), setCodecs);
                    cur.bandwidth = parseLong(p.getAttributeValue(null, "bandwidth"));
                    cur.width = (int) parseLong(p.getAttributeValue(null, "width"));
                    if (cur.width == 0) cur.width = setWidth;
                    cur.height = (int) parseLong(p.getAttributeValue(null, "height"));
                    if (cur.height == 0) cur.height = setHeight;
                } else if ("BaseURL".equals(tag) && cur != null) {
                    String u = p.nextText();
                    if (u != null) cur.url = u.trim();
                }
            } else if (event == XmlPullParser.END_TAG) {
                String tag = p.getName();
                if ("Representation".equals(tag) && cur != null) {
                    if (cur.url != null && cur.url.startsWith("http")) {
                        sel.total++;
                        String mime = cur.mime == null ? "" : cur.mime;
                        String codecs = cur.codecs == null ? "" : cur.codecs;
                        if (mime.startsWith("video/")
                                || codecs.startsWith("avc")
                                || codecs.startsWith("hev")
                                || codecs.startsWith("av01")) {
                            sel.videoCount++;
                            sel.videos.add(cur);
                        } else if (mime.startsWith("audio/")
                                || codecs.startsWith("mp4a")) {
                            sel.audioCount++;
                            if (betterAudio(cur, sel.audio)) sel.audio = cur;
                        }
                    }
                    cur = null;
                } else if ("AdaptationSet".equals(tag)) {
                    setMime = null;
                    setCodecs = null;
                    setWidth = 0;
                    setHeight = 0;
                }
            }
            event = p.next();
        }
        Collections.sort(sel.videos, new Comparator<DashRep>() {
            public int compare(DashRep a, DashRep b) {
                int ra = codecRank(a), rb = codecRank(b);
                if (ra != rb) return ra - rb;
                long pa = (long) a.width * a.height;
                long pb = (long) b.width * b.height;
                if (pa != pb) return pa > pb ? -1 : 1;
                if (a.bandwidth != b.bandwidth)
                    return a.bandwidth > b.bandwidth ? -1 : 1;
                return 0;
            }
        });
        sel.video = sel.videos.isEmpty() ? null : sel.videos.get(0);
        StringBuilder reps = new StringBuilder();
        for (DashRep r : sel.videos) {
            if (reps.length() > 0) reps.append(" | ");
            reps.append(r.codecs).append(" ").append(r.width)
                    .append("x").append(r.height)
                    .append(" bw=").append(r.bandwidth);
        }
        diag("dash video reps ranked: " + reps);
        diag("dash representations total=" + sel.total
                + " video=" + sel.videoCount + " audio=" + sel.audioCount
                + " selVideo=" + repSummary(sel.video)
                + " selAudio=" + repSummary(sel.audio));
        return sel;
    }

    private static String firstNonNull(String a, String b) {
        return a != null ? a : b;
    }

    private static long parseLong(String s) {
        try {
            return s == null ? 0 : Long.parseLong(s.trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    // Best quality first, but only within a codec the MP4 muxer
    // can actually write: AVC/H.264 first (sample-copy, no quality
    // loss), then HEVC, then AV1 (Android 10 muxer rejects AV1
    // tracks, which is what failed in test6), then anything else.
    private static int codecRank(DashRep r) {
        String c = r.codecs == null ? "" : r.codecs;
        if (c.startsWith("avc1") || c.startsWith("avc")) return 0;
        if (c.startsWith("hev1") || c.startsWith("hvc1")
                || c.startsWith("hev") || c.startsWith("hvc")) return 1;
        if (c.startsWith("av01")) return 2;
        return 3;
    }

    private static boolean betterAudio(DashRep c, DashRep best) {
        if (best == null) return true;
        boolean cMp4a = c.codecs != null && c.codecs.startsWith("mp4a");
        boolean bMp4a = best.codecs != null && best.codecs.startsWith("mp4a");
        if (cMp4a != bMp4a) return cMp4a;
        return c.bandwidth > best.bandwidth;
    }

    // Host + path-type only; never log the signed URL.
    private static String repSummary(DashRep r) {
        if (r == null) return "none";
        String where = "?";
        try {
            URL u = new URL(r.url);
            String path = u.getPath();
            int cut = path.lastIndexOf('/');
            where = u.getHost() + (cut > 0 ? path.substring(0, cut + 1) : "/");
        } catch (Throwable ignored) {
        }
        return r.mime + "/" + r.codecs + " bw=" + r.bandwidth
                + " " + r.width + "x" + r.height + " " + where;
    }

    private static void saveSource(SourceBundle bundle, boolean video, String id)
            throws Exception {
        Context ctx = appContext();
        if (ctx == null) throw new Exception("no app context");
        // DASH first when it carries the needed renditions: IG's
        // progressive URL may be the video-only rendition.
        if (bundle.dashManifest != null) {
            DashSelection sel = parseDash(bundle.dashManifest);
            if (video && sel.video != null && sel.audio != null) {
                try {
                    saveDashVideo(ctx, sel);
                    diag("saved video=true via dash id=" + id);
                    toast("Zen：视频已保存到 Movies/Instagram");
                    return;
                } catch (Throwable t) {
                    diag("dash video failed, progressive fallback urls="
                            + bundle.urls.size() + " err=" + t);
                    if (bundle.urls.isEmpty()) {
                        if (t instanceof Exception) throw (Exception) t;
                        throw new Exception(String.valueOf(t));
                    }
                }
            }
            if (!video && sel.audio != null) {
                saveDashAudio(ctx, sel);
                diag("saved video=false via dash id=" + id);
                toast("Zen：音频已保存到 Music/Instagram");
                return;
            }
            diag("dash missing needed rendition, progressive fallback urls="
                    + bundle.urls.size());
        }
        if (bundle.urls.isEmpty()) {
            throw new Exception(video
                    ? "dash has no audio rendition"
                    : "dash has no audio rendition");
        }
        saveUrls(bundle.urls, video, id);
    }

    private static void saveDashVideo(Context ctx, DashSelection sel)
            throws Exception {
        long stamp = System.currentTimeMillis();
        File vTmp = new File(ctx.getCacheDir(), "zen_ig_dash_v_" + stamp + ".mp4");
        File aTmp = new File(ctx.getCacheDir(), "zen_ig_dash_a_" + stamp + ".mp4");
        File loudAudio = new File(ctx.getCacheDir(), "zen_ig_dash_loud_" + stamp + ".m4a");
        File out = new File(ctx.getCacheDir(), "zen_ig_dash_out_" + stamp + ".mp4");
        // test22: never download AV1 renditions the muxer will
        // reject (diag: 8 AV1 attempts, bw up to 11Mbps, all fail).
        // No AVC/HEVC in manifest -> fail fast to progressive URL.
        java.util.List<DashRep> muxable = new ArrayList<DashRep>();
        for (DashRep r : sel.videos) if (codecRank(r) <= 1) muxable.add(r);
        if (muxable.isEmpty()) {
            diag("dash no avc/hevc rendition, skip to progressive");
            throw new Exception("dash has no avc/hevc rendition");
        }
        sel.videos = muxable;
        sel.video = muxable.get(0);
        diag("dash selected codec=" + sel.video.codecs + " "
                + sel.video.width + "x" + sel.video.height
                + " bw=" + sel.video.bandwidth);
        try {
            // Parallel: audio + best video rendition together.
            final Exception[] dlErr = new Exception[1];
            Thread audioThread = new Thread(new Runnable() {
                @Override public void run() {
                    try { download(sel.audio.url, aTmp, "Zen：下载音频"); }
                    catch (Exception e) { dlErr[0] = e; }
                }
            }, "zen-ig-audio-dl");
            audioThread.start();
            download(sel.video.url, vTmp, "Zen：下载视频");
            audioThread.join();
            if (dlErr[0] != null) throw dlErr[0];
            if (!isMp4(aTmp) || !hasTrack(aTmp, "audio/")) {
                throw new Exception("dash audio rendition invalid");
            }
            double gain = -1;
            File audioForMux = null;
            try {
                gain = enhanceAudio(ctx, aTmp, loudAudio);
                if (gain > 0 && hasTrack(loudAudio, "audio/")) {
                    audioForMux = loudAudio;
                }
            } catch (Throwable t) {
                diag("dash loudness failed, original audio mux: " + t);
            }
            if (audioForMux == null) {
                extractAudioTrack(aTmp, loudAudio);
                audioForMux = loudAudio;
            }
            diag("dash video loudness gain=" + gain);
            // Try ranked renditions best-first; a codec the muxer
            // rejects (e.g. AV1 on Android 10) falls through to the
            // next representation instead of failing the whole save.
            // Video samples are copied as-is: MP4 is only the
            // container, picture quality is untouched.
            Exception lastError = null;
            List<DashRep> attempts = sel.videos.isEmpty()
                    ? Collections.singletonList(sel.video) : sel.videos;
            for (int i = 0; i < attempts.size(); i++) {
                DashRep rep = attempts.get(i);
                try {
                    diag("dash video attempt " + (i + 1) + "/"
                            + attempts.size() + " " + repSummary(rep));
                    if (i > 0) download(rep.url, vTmp, "Zen：下载视频");
                    if (!isMp4(vTmp) || !hasTrack(vTmp, "video/")) {
                        throw new Exception("dash video rendition invalid");
                    }
                    if (out.exists()) out.delete();
                    muxVideoWithAudio(vTmp, audioForMux, out);
                    validateAv(out, true, true);
                    String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                            .format(new Date());
                    saveToGallery(ctx, out, "Instagram_" + ts + ".mp4");
                    diag("dash video saved attempt=" + (i + 1)
                            + " codec=" + rep.codecs + " " + rep.width
                            + "x" + rep.height + " bw=" + rep.bandwidth);
                    return;
                } catch (Throwable t) {
                    lastError = t instanceof Exception
                            ? (Exception) t : new Exception(String.valueOf(t));
                    diag("dash video attempt " + (i + 1) + " failed codec="
                            + rep.codecs + " err=" + t);
                }
            }
            throw lastError != null ? lastError
                    : new Exception("no dash video rendition worked");
        } finally {
            vTmp.delete();
            aTmp.delete();
            loudAudio.delete();
            out.delete();
        }
    }

    private static void saveDashAudio(Context ctx, DashSelection sel)
            throws Exception {
        long stamp = System.currentTimeMillis();
        File aTmp = new File(ctx.getCacheDir(), "zen_ig_dash_a_" + stamp + ".mp4");
        File m4a = new File(ctx.getCacheDir(), "zen_ig_dash_audio_" + stamp + ".m4a");
        try {
            download(sel.audio.url, aTmp, "Zen：下载音频");
            if (!isMp4(aTmp) || !hasTrack(aTmp, "audio/")) {
                throw new Exception("dash audio rendition invalid");
            }
            double gain = -1;
            boolean enhanced = false;
            try {
                gain = enhanceAudio(ctx, aTmp, m4a);
                enhanced = gain > 0 && hasTrack(m4a, "audio/");
            } catch (Throwable t) {
                diag("dash audio enhance failed, remux: " + t);
            }
            if (!enhanced) extractAudioTrack(aTmp, m4a);
            diag("dash audio loudness gain=" + gain);
            validateAv(m4a, false, true);
            String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                    .format(new Date());
            saveAudioToMusic(ctx, m4a, "Instagram_" + ts + ".m4a");
        } finally {
            aTmp.delete();
            m4a.delete();
        }
    }

    // Tracks + duration + size gate before MediaStore insert; a
    // video-only file must never be reported as a successful save.
    private static void validateAv(File file, boolean needVideo,
                                   boolean needAudio) throws Exception {
        if (!isMp4(file) || file.length() < 10240) {
            throw new Exception("output too small/not mp4 size=" + file.length());
        }
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(file.getAbsolutePath());
            boolean hasVideo = false, hasAudio = false;
            long durationUs = 0;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) hasVideo = true;
                if (mime != null && mime.startsWith("audio/")) hasAudio = true;
                if (f.containsKey(MediaFormat.KEY_DURATION)) {
                    durationUs = Math.max(durationUs,
                            f.getLong(MediaFormat.KEY_DURATION));
                }
            }
            diag("validate " + file.getName() + " size=" + file.length()
                    + " video=" + hasVideo + " audio=" + hasAudio
                    + " durationMs=" + (durationUs / 1000));
            if (needVideo && !hasVideo) throw new Exception("no video track");
            if (needAudio && !hasAudio) throw new Exception("no audio track");
            if (durationUs <= 0) throw new Exception("no duration");
        } finally {
            ex.release();
        }
    }

    private static void saveUrls(List<String> urls, boolean video, String id)
            throws Exception {
        Context ctx = appContext();
        if (ctx == null) throw new Exception("no app context");
        int done = 0;
        Exception lastError = null;
        for (int i = 0; i < urls.size(); i++) {
            File tmp = new File(ctx.getCacheDir(),
                    "zen_ig_" + System.currentTimeMillis() + "_" + i + ".mp4");
            File loudAudio = null, loudVideo = null, m4a = null;
            try {
                download(urls.get(i), tmp, "Zen：下载" + (video ? "视频" : "音频"));
                if (!isMp4(tmp)) throw new Exception("not an mp4");
                String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                        .format(new Date());
                if (video) {
                    // Progressive fallback is only valid with both
                    // tracks; never save a video-only rendition.
                    validateAv(tmp, true, true);
                    File toSave = tmp;
                    double gain = -1;
                    try {
                        loudAudio = new File(ctx.getCacheDir(),
                                "zen_ig_loud_" + System.currentTimeMillis() + ".m4a");
                        loudVideo = new File(ctx.getCacheDir(),
                                "zen_ig_loud_" + System.currentTimeMillis() + ".mp4");
                        gain = enhanceAudio(ctx, tmp, loudAudio);
                        if (gain > 0) {
                            muxVideoWithAudio(tmp, loudAudio, loudVideo);
                            validateAv(loudVideo, true, true);
                            toSave = loudVideo;
                        }
                    } catch (Throwable t) {
                        diag("loudness failed, keep original: " + t);
                        toSave = tmp;
                    }
                    diag("video loudness gain=" + gain);
                    saveToGallery(ctx, toSave, "Instagram_" + ts
                            + (urls.size() > 1 ? "_" + (i + 1) : "") + ".mp4");
                } else {
                    if (!hasTrack(tmp, "audio/")) throw new Exception("no audio track");
                    m4a = new File(ctx.getCacheDir(),
                            "zen_ig_audio_" + System.currentTimeMillis() + ".m4a");
                    boolean enhanced = false;
                    try {
                        enhanced = enhanceAudio(ctx, tmp, m4a) > 0;
                    } catch (Throwable t) {
                        diag("audio enhance failed, remux: " + t);
                    }
                    if (!enhanced) extractAudioTrack(tmp, m4a);
                    validateAv(m4a, false, true);
                    saveAudioToMusic(ctx, m4a, "Instagram_" + ts
                            + (urls.size() > 1 ? "_" + (i + 1) : "") + ".m4a");
                }
                done++;
            } catch (Exception e) {
                lastError = e;
                diag("progressive candidate " + i + " failed: " + e);
            } finally {
                tmp.delete();
                if (loudAudio != null) loudAudio.delete();
                if (loudVideo != null) loudVideo.delete();
                if (m4a != null) m4a.delete();
            }
        }
        if (done == 0) {
            throw lastError != null ? lastError : new Exception("nothing saved");
        }
        diag("saved video=" + video + " count=" + done + " id=" + id);
        toast(video ? "Zen：视频已保存到 Movies/Instagram"
                : "Zen：音频已保存到 Music/Instagram");
    }

    // 1.4.8 progress pill (Xiaohongshu style): dark rounded,
    // bottom-center, shown immediately on click; download/encode
    // % + ETA feed it via progressNote, result stays briefly.
    private static void progressNote(final String text) {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                try {
                    progressGen++;
                    List<View> roots = windowRoots();
                    View host = null;
                    for (int i = roots.size() - 1; i >= 0; i--) {
                        View r = roots.get(i);
                        if (r instanceof ViewGroup && r.isAttachedToWindow()
                                && r.getWidth() > 0) { host = r; break; }
                    }
                    if (host == null && lastActivity != null
                            && lastActivity.getWindow() != null) {
                        host = lastActivity.getWindow().getDecorView();
                    }
                    if (!(host instanceof ViewGroup)) return;
                    if (progressView == null) {
                        Context octx = safeOverlayContext(host);
                        progressView = new TextView(octx);
                        progressView.setTextColor(Color.WHITE);
                        progressView.setTextSize(13);
                        progressView.setSingleLine(true);
                        progressView.setPadding(dp(octx, 14), dp(octx, 8),
                                dp(octx, 14), dp(octx, 8));
                        android.graphics.drawable.GradientDrawable bg =
                                new android.graphics.drawable.GradientDrawable();
                        bg.setColor(0xCC222222);
                        bg.setCornerRadius(dp(octx, 16));
                        progressView.setBackground(bg);
                    }
                    if (progressView.getParent() != host) {
                        if (progressView.getParent() != null) {
                            ((ViewGroup) progressView.getParent())
                                    .removeView(progressView);
                        }
                        if (host instanceof FrameLayout) {
                            FrameLayout.LayoutParams lp =
                                    new FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT);
                            lp.gravity = Gravity.BOTTOM
                                    | Gravity.CENTER_HORIZONTAL;
                            lp.bottomMargin = dp(host.getContext(), 96);
                            ((ViewGroup) host).addView(progressView, lp);
                        } else {
                            ((ViewGroup) host).addView(progressView,
                                    new ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT));
                        }
                    }
                    progressView.setText(text);
                    progressView.setVisibility(View.VISIBLE);
                    progressView.bringToFront();
                    if (!(host instanceof FrameLayout)) {
                        final View h = host;
                        progressView.post(new Runnable() {
                            @Override public void run() {
                                progressView.setX(Math.max(0,
                                        (h.getWidth() - progressView.getWidth()) / 2f));
                                progressView.setY(Math.max(0, h.getHeight()
                                        - progressView.getHeight()
                                        - dp(h.getContext(), 96)));
                            }
                        });
                    }
                } catch (Throwable t) {
                    logExcThrottled("progress pill", t);
                }
            }
        });
    }

    private static void hideProgressDelayed() {
        final int gen = progressGen;
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() {
                if (gen != progressGen) return;
                try {
                    if (progressView != null
                            && progressView.getParent() != null) {
                        ((ViewGroup) progressView.getParent())
                                .removeView(progressView);
                    }
                    progressView = null;
                } catch (Throwable ignored) { }
            }
        }, 2500);
    }

    private static int dp(Context ctx, float v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }

    private static Context appContext() {
        if (appCtx != null) return appCtx;
        try {
            Application app = AndroidAppHelper.currentApplication();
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

    private static void toast(final String msg) {
        try {
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    try {
                        Context ctx = appContext();
                        if (ctx != null) {
                            Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static void log(String line) {
        try {
            XposedBridge.log(TAG + line);
        } catch (Throwable ignored) {
        }
    }

    private static void diag(String line) {
        log(line);
        try {
            Context ctx = appContext();
            if (ctx != null) InstagramDiag.send(ctx, line);
        } catch (Throwable ignored) {
        }
    }

    // ---------- loudness / mux / download pipeline ----------
    // Same recipe as Douyin/XHS/Threads: RMS 0.30, gain cap 10x,
    // tanh soft limiter above 0.90, fallback to original on failure.
    static double audioGain(double peakN, double rmsN) {
        if (rmsN <= 0 || peakN <= 0) return -1;
        // Never skip: 1.30x floor even when already loud.
        return Math.max(rawLoudnessGain(rmsN), 1.30);
    }

    // Uncapped-decision gain toward RMS 0.30 (cap 10x), before the
    // skip rules. Used for logging skipped video loudness.
    static double rawLoudnessGain(double rmsN) {
        if (rmsN <= 0) return 0;
        return Math.min(0.34 / rmsN, 10.0);
    }

    // Video-save loudness decision: identical recipe/skip rules to
    // the audio save (gain < 1.2, or peak >= 0.98 with gain <= 2,
    // keeps the original file untouched).
    static double videoLoudnessGain(double peakN, double rmsN) {
        return audioGain(peakN, rmsN);
    }

    private static boolean hasTrack(File file, String mimePrefix) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith(mimePrefix)) return true;
            }
            return false;
        } catch (Throwable t) {
            return false;
        } finally {
            ex.release();
        }
    }

    // Muxes the ORIGINAL video track (copied sample-for-sample, no
    // re-encode) with the loudness-enhanced audio track into a new
    // MP4, interleaved by presentation time. The enhanced audio is
    // offset by the original audio track's first sample time so
    // A/V sync is preserved. Rotation hint is carried over when the
    // source format exposes it. Throws on any problem; the caller
    // then saves the downloaded original instead.
    private static void muxVideoWithAudio(File original, File enhancedAudio,
                                          File out) throws Exception {
        long audioOffsetUs = firstSampleTimeUs(original, "audio/");
        if (audioOffsetUs < 0) audioOffsetUs = 0;
        MediaExtractor vEx = new MediaExtractor();
        MediaExtractor aEx = new MediaExtractor();
        MediaMuxer muxer = null;
        boolean muxerStarted = false;
        try {
            vEx.setDataSource(original.getAbsolutePath());
            aEx.setDataSource(enhancedAudio.getAbsolutePath());
            int vTrack = -1;
            int aTrack = -1;
            MediaFormat vFmt = null;
            MediaFormat aFmt = null;
            for (int i = 0; i < vEx.getTrackCount(); i++) {
                MediaFormat f = vEx.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    vTrack = i;
                    vFmt = f;
                    break;
                }
            }
            for (int i = 0; i < aEx.getTrackCount(); i++) {
                MediaFormat f = aEx.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    aTrack = i;
                    aFmt = f;
                    break;
                }
            }
            if (vTrack < 0) throw new Exception("no video track");
            if (aTrack < 0) throw new Exception("no enhanced audio track");
            vEx.selectTrack(vTrack);
            aEx.selectTrack(aTrack);
            muxer = new MediaMuxer(out.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int rotation = rotationDegrees(vFmt);
            if (rotation != 0) {
                try {
                    muxer.setOrientationHint(rotation);
                } catch (Throwable ignored) {
                }
            }
            int outV = muxer.addTrack(vFmt);
            int outA = muxer.addTrack(aFmt);
            muxer.start();
            muxerStarted = true;
            int bufSize = Math.max(maxInputSize(vFmt), maxInputSize(aFmt));
            ByteBuffer buffer = ByteBuffer.allocate(bufSize);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long written = 0;
            long lastVPts = -1, lastAPts = -1;
            while (true) {
                long vTime = vEx.getSampleTime();
                long aTime = aEx.getSampleTime();
                if (vTime < 0 && aTime < 0) break;
                boolean takeVideo = aTime < 0
                        || (vTime >= 0 && vTime <= aTime + audioOffsetUs);
                if (takeVideo) {
                    int size = vEx.readSampleData(buffer, 0);
                    if (size < 0) {
                        // Extractor reported a time but no data;
                        // advance defensively to avoid spinning.
                        if (!vEx.advance()) break;
                        continue;
                    }
                    info.offset = 0;
                    info.size = size;
                    if ((vEx.getSampleFlags()
                            & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        info.presentationTimeUs = Math.max(vTime, lastVPts + 1);
                        lastVPts = info.presentationTimeUs;
                        info.flags = vEx.getSampleFlags();
                        muxer.writeSampleData(outV, buffer, info);
                        written++;
                    }
                    vEx.advance();
                } else {
                    int size = aEx.readSampleData(buffer, 0);
                    if (size < 0) {
                        if (!aEx.advance()) break;
                        continue;
                    }
                    info.offset = 0;
                    info.size = size;
                    if ((aEx.getSampleFlags()
                            & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        info.presentationTimeUs = Math.max(
                                aTime + audioOffsetUs, lastAPts + 1);
                        lastAPts = info.presentationTimeUs;
                        info.flags = aEx.getSampleFlags();
                        muxer.writeSampleData(outA, buffer, info);
                        written++;
                    }
                    aEx.advance();
                }
            }
            if (written == 0) throw new Exception("mux wrote no samples");
            muxer.stop();
            muxerStarted = false;
        } finally {
            if (muxer != null) {
                if (muxerStarted) {
                    try {
                        muxer.stop();
                    } catch (Throwable ignored) {
                    }
                }
                try {
                    muxer.release();
                } catch (Throwable ignored) {
                }
            }
            vEx.release();
            aEx.release();
        }
        if (out.length() == 0) throw new Exception("mux output empty");
    }

    private static int maxInputSize(MediaFormat fmt) {
        int size = 1024 * 1024;
        try {
            if (fmt != null && fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                size = Math.max(size, fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
            }
        } catch (Throwable ignored) {
        }
        return Math.min(size, 16 * 1024 * 1024);
    }

    private static int rotationDegrees(MediaFormat fmt) {
        try {
            if (fmt != null && fmt.containsKey("rotation-degrees")) {
                int r = fmt.getInteger("rotation-degrees");
                if (r == 90 || r == 180 || r == 270) return r;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static long firstSampleTimeUs(File file, String mimePrefix) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith(mimePrefix)) {
                    ex.selectTrack(i);
                    return ex.getSampleTime();
                }
            }
            return -1;
        } catch (Throwable t) {
            return -1;
        } finally {
            ex.release();
        }
    }

    // Lossless remux of the audio track into an .m4a (fallback when
    // no loudness lift is needed or enhancement fails).
    private static void extractAudioTrack(File video, File out) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        ex.setDataSource(video.getAbsolutePath());
        int audioTrack = -1;
        MediaFormat fmt = null;
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) {
                audioTrack = i;
                fmt = f;
                break;
            }
        }
        if (audioTrack < 0) {
            ex.release();
            throw new Exception("no audio track");
        }
        ex.selectTrack(audioTrack);
        MediaMuxer muxer = new MediaMuxer(out.getAbsolutePath(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        boolean started = false;
        long written = 0;
        try {
            int outTrack = muxer.addTrack(fmt);
            muxer.start();
            started = true;
            ByteBuffer buffer = ByteBuffer.allocate(1024 * 1024);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long lastPts = -1;
            while (true) {
                int size = ex.readSampleData(buffer, 0);
                if (size < 0) break;
                if ((ex.getSampleFlags()
                        & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    info.offset = 0;
                    info.size = size;
                    info.presentationTimeUs = Math.max(
                            ex.getSampleTime(), lastPts + 1);
                    lastPts = info.presentationTimeUs;
                    info.flags = ex.getSampleFlags();
                    muxer.writeSampleData(outTrack, buffer, info);
                    written++;
                }
                ex.advance();
            }
            if (written == 0) throw new Exception("extract wrote no samples");
            muxer.stop();
            started = false;
        } finally {
            if (started) {
                try { muxer.stop(); } catch (Throwable ignored) { }
            }
            try { muxer.release(); } catch (Throwable ignored) { }
            ex.release();
        }
    }

    // Decodes the audio track to PCM, measures peak/RMS, and
    // re-encodes to AAC-LC with a loudness lift (RMS target 0.30,
    // gain cap 10x, tanh soft limiter above 0.90; 192k stereo /
    // 128k mono — the Douyin/XHS recipe). Returns false when no
    // lift is worthwhile; the caller then remuxes losslessly (audio
    // save) or keeps the original MP4 (video save).
    // Encode progress feeds the pill from 10% up.
    // Returns the applied gain (> 0), or the negated raw gain when
    // skipped (0 when there is no audio / silence), so callers can
    // log the decision. Throws when encoding produced no output.
    private static double enhanceAudio(Context ctx, File video, File out)
            throws Exception {
        MediaExtractor ex = new MediaExtractor();
        ex.setDataSource(video.getAbsolutePath());
        int track = -1;
        MediaFormat srcFmt = null;
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) {
                track = i;
                srcFmt = f;
                break;
            }
        }
        if (track < 0) {
            ex.release();
            return 0;
        }
        ex.selectTrack(track);
        String mime = srcFmt.getString(MediaFormat.KEY_MIME);
        MediaCodec decoder = MediaCodec.createDecoderByType(mime);
        decoder.configure(srcFmt, null, null, 0);
        decoder.start();

        int sampleRate = srcFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                ? srcFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
        int channels = srcFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                ? srcFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;

        File pcmFile = new File(ctx.getCacheDir(),
                "zen_ig_pcm_" + System.currentTimeMillis() + ".pcm");
        FileOutputStream pcmOut = new FileOutputStream(pcmFile);
        Loudness.Analyzer analyzer = new Loudness.Analyzer();
        long totalSamples = 0;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inDone = false, outDone = false;
        byte[] chunk = new byte[262144];
        while (!outDone) {
            if (!inDone) {
                int idx = decoder.dequeueInputBuffer(10000);
                if (idx >= 0) {
                    ByteBuffer ib = decoder.getInputBuffer(idx);
                    int sz = ex.readSampleData(ib, 0);
                    if (sz < 0) {
                        decoder.queueInputBuffer(idx, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inDone = true;
                    } else {
                        decoder.queueInputBuffer(idx, 0, sz, ex.getSampleTime(), 0);
                        ex.advance();
                    }
                }
            }
            int oidx = decoder.dequeueOutputBuffer(info, 10000);
            if (oidx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat of = decoder.getOutputFormat();
                if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                }
                if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                    channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                }
            } else if (oidx >= 0) {
                ByteBuffer ob = decoder.getOutputBuffer(oidx);
                if (info.size > 0 && ob != null) {
                    ob.position(info.offset);
                    ob.limit(info.offset + info.size);
                    int n = info.size;
                    while (n > 0) {
                        int r = Math.min(n, chunk.length);
                        ob.get(chunk, 0, r);
                        pcmOut.write(chunk, 0, r);
                        analyzer.addPcm(chunk, r, channels, sampleRate);
                        totalSamples += r / 2;
                        n -= r;
                    }
                }
                decoder.releaseOutputBuffer(oidx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    outDone = true;
                }
            }
        }
        decoder.stop();
        decoder.release();
        ex.release();
        pcmOut.close();

        Loudness.Plan plan = analyzer.finish();
        double gain = plan.gain;
        diag(plan.diag());
        if (totalSamples == 0 || plan.gain == 0) {
            pcmFile.delete();
            return 0;
        }
        if (plan.skip) {
            pcmFile.delete();
            return -gain;
        }

        MediaFormat outFmt = MediaFormat.createAudioFormat(
                "audio/mp4a-latm", sampleRate, channels);
        outFmt.setInteger(MediaFormat.KEY_BIT_RATE, channels >= 2 ? 192000 : 128000);
        outFmt.setInteger(MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        outFmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 262144);
        MediaCodec encoder = MediaCodec.createEncoderByType("audio/mp4a-latm");
        encoder.configure(outFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        MediaMuxer muxer = new MediaMuxer(out.getAbsolutePath(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        encoder.start();
        FileInputStream fis = new FileInputStream(pcmFile);
        boolean inDone2 = false, outDone2 = false, muxerStarted = false;
        long muxSamplesWritten = 0;
        int outTrack = -1;
        long framesQueued = 0;
        long totalFrames = Math.max(1, totalSamples / Math.max(1, channels));
        long encodeT0 = System.currentTimeMillis();
        byte[] inChunk = new byte[16384];
        while (!outDone2) {
            if (!inDone2) {
                int idx = encoder.dequeueInputBuffer(10000);
                if (idx >= 0) {
                    ByteBuffer ib = encoder.getInputBuffer(idx);
                    int want = Math.min(inChunk.length, ib.remaining());
                    int rd = fis.read(inChunk, 0, want);
                    if (rd < 0) {
                        encoder.queueInputBuffer(idx, 0, 0,
                                framesQueued * 1000000L / sampleRate,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inDone2 = true;
                    } else {
                        Loudness.apply(inChunk, rd, plan);
                        ib.clear();
                        ib.put(inChunk, 0, rd);
                        long pts = framesQueued * 1000000L / sampleRate;
                        encoder.queueInputBuffer(idx, 0, rd, pts, 0);
                        framesQueued += (rd / 2) / Math.max(1, channels);
                        int pct = (int) (framesQueued * 100 / totalFrames);
                        if (pct >= 10) {
                            double sec = Math.max(0.2,
                                    (System.currentTimeMillis() - encodeT0) / 1000.0);
                            long eta = pct > 0
                                    ? Math.round(sec * (100 - pct) / pct) : 0;
                            progressNote("Zen：处理音频 " + pct
                                    + "% · 还剩约" + Math.max(1, eta) + "秒");
                        }
                    }
                }
            }
            int oidx = encoder.dequeueOutputBuffer(info, 10000);
            if (oidx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                outTrack = muxer.addTrack(encoder.getOutputFormat());
                muxer.start();
                muxerStarted = true;
            } else if (oidx >= 0) {
                ByteBuffer ob = encoder.getOutputBuffer(oidx);
                if (info.size > 0 && muxerStarted && ob != null
                        && (info.flags
                            & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    ob.position(info.offset);
                    ob.limit(info.offset + info.size);
                    muxer.writeSampleData(outTrack, ob, info);
                    muxSamplesWritten++;
                }
                encoder.releaseOutputBuffer(oidx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    outDone2 = true;
                }
            }
        }
        fis.close();
        encoder.stop();
        encoder.release();
        boolean muxOk = muxerStarted && muxSamplesWritten > 0;
        if (muxOk) {
            try {
                muxer.stop();
            } catch (Throwable t) {
                // Output may still be valid; caller validates track.
                diag("enhance muxer stop failed samples="
                        + muxSamplesWritten + " err=" + t);
                muxOk = out.length() > 0 && hasTrack(out, "audio/");
            }
        }
        try { muxer.release(); } catch (Throwable ignored) { }
        pcmFile.delete();
        if (!muxOk || out.length() == 0) {
            throw new Exception("audio encode produced no output");
        }
        return gain;
    }

    // MediaStore Audio collection, Music/Threads; _2 retry on
    // insert-null (same ROM quirk as XHS/video).
    private static void saveAudioToMusic(Context ctx, File file, String name)
            throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, "audio/mp4");
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, REL_DIR_AUDIO);
            ContentResolver cr = ctx.getContentResolver();
            Uri item = cr.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cv);
            if (item == null) {
                String name2 = name.replaceFirst("(\\.[^.]+)$", "_2$1");
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name2);
                item = cr.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cv);
            }
            if (item == null) throw new Exception("MediaStore insert failed");
            OutputStream os = cr.openOutputStream(item);
            if (os == null) throw new Exception("MediaStore open failed");
            FileInputStream fis = new FileInputStream(file);
            byte[] buf = new byte[65536];
            int n;
            while ((n = fis.read(buf)) > 0) os.write(buf, 0, n);
            fis.close();
            os.close();
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_MUSIC), "Instagram");
            if (!dir.exists()) dir.mkdirs();
            File dst = new File(dir, name);
            FileInputStream fis = new FileInputStream(file);
            FileOutputStream fos = new FileOutputStream(dst);
            byte[] buf = new byte[65536];
            int n;
            while ((n = fis.read(buf)) > 0) fos.write(buf, 0, n);
            fis.close();
            fos.close();
        }
    }

    // Same verified-download pattern as XHS: HTTP 200, Content-Length,
    // truncated check, 500MB cap, progress with % + ETA.
    private static void download(String url, File out, String label) throws Exception {
        String u = url.startsWith("http://") ? "https://" + url.substring(7) : url;
        HttpURLConnection conn = (HttpURLConnection) new URL(u).openConnection();
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(20000);
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36");
        int code = conn.getResponseCode();
        if (code != 200) throw new Exception("http " + code);
        long expected = conn.getContentLengthLong();
        InputStream in = conn.getInputStream();
        BufferedOutputStream fos = new BufferedOutputStream(new FileOutputStream(out), 262144);
        byte[] buf = new byte[262144];
        int n;
        long total = 0;
        long t0 = System.currentTimeMillis();
        long lastUi = 0;
        while ((n = in.read(buf)) > 0) {
            fos.write(buf, 0, n);
            total += n;
            if (total > 500L * 1024 * 1024) throw new Exception("file too large");
            if (label != null) {
                long nowMs = System.currentTimeMillis();
                if (nowMs - lastUi > 250) {
                    lastUi = nowMs;
                    double sec = Math.max(0.2, (nowMs - t0) / 1000.0);
                    double speed = total / sec;
                    if (expected > 0) {
                        int pct = (int) (total * 100 / expected);
                        long eta = speed > 1 ? Math.round((expected - total) / speed) : 0;
                        progressNote(label + " " + pct + "% · 还剩约" + Math.max(1, eta) + "秒");
                    } else {
                        progressNote(label + " 已下" + String.format(Locale.US, "%.1f", total / 1048576.0)
                                + "MB · " + String.format(Locale.US, "%.1f", speed / 1048576.0) + "MB/s");
                    }
                }
            }
        }
        fos.close();
        in.close();
        if (total == 0) throw new Exception("empty download");
        if (expected > 0 && total != expected) {
            throw new Exception("truncated download " + total + "/" + expected);
        }
    }

    private static boolean isMp4(File f) {
        try {
            if (f.length() < 12) return false;
            FileInputStream fis = new FileInputStream(f);
            byte[] head = new byte[12];
            int rd = fis.read(head);
            fis.close();
            return rd == 12 && head[4] == 'f' && head[5] == 't' && head[6] == 'y' && head[7] == 'p';
        } catch (Throwable t) {
            return false;
        }
    }

    // MediaStore Video collection, Movies/Threads; _2 retry on
    // insert-null (same ROM quirk as XHS).
    private static void saveToGallery(Context ctx, File file, String name) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, REL_DIR);
            ContentResolver cr = ctx.getContentResolver();
            Uri item = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
            if (item == null) {
                String name2 = name.replaceFirst("(\\.[^.]+)$", "_2$1");
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name2);
                item = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
            }
            if (item == null) throw new Exception("MediaStore insert failed");
            OutputStream os = cr.openOutputStream(item);
            if (os == null) throw new Exception("MediaStore open failed");
            FileInputStream fis = new FileInputStream(file);
            byte[] buf = new byte[65536];
            int n;
            while ((n = fis.read(buf)) > 0) os.write(buf, 0, n);
            fis.close();
            os.close();
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_MOVIES), "Instagram");
            if (!dir.exists()) dir.mkdirs();
            File dst = new File(dir, name);
            FileInputStream fis = new FileInputStream(file);
            FileOutputStream fos = new FileOutputStream(dst);
            byte[] buf = new byte[65536];
            int n;
            while ((n = fis.read(buf)) > 0) fos.write(buf, 0, n);
            fis.close();
            fos.close();
        }
    }

}
