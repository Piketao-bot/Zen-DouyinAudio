package com.zen.douyinaudio;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.view.ContextThemeWrapper;
import android.content.pm.PackageInfo;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import de.robv.android.xposed.AndroidAppHelper;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

// Facebook support (1.4), clean-room own code. Isolated
// branch: watermark-free video save + audio save first (ads
// later; sweep kept in code but not started). Sweep pattern
// follows the verified Instagram test36 approach (200ms,
// visible+edge RecyclerView children, 300-node budget/child,
// immediate group collapse, sweep never restores, fail-open).
// No boundary/bind hooks (they caused lag/flash on Instagram).
public final class FacebookHook {
    private static final String FB_PKG = "com.facebook.katana";
    private static volatile Context appCtx;
    private static volatile Activity lastActivity;
    private static volatile boolean sweepStarted;
    private static volatile boolean discoveryStarted;
    private static volatile boolean sheetPollStarted;
    private static volatile int adHidden;
    private static volatile int netCalls;
    private static volatile long lastExcLogAt;
    private static final java.util.WeakHashMap<View, Boolean> collapsed =
            new java.util.WeakHashMap<View, Boolean>();
    private static final java.util.WeakHashMap<View, String> sheetSigs =
            new java.util.WeakHashMap<View, String>();
    // ---- save capture/freeze/queue state (test2) ----
    private static final String OVERLAY_TAG = "zen_fb_overlay";
    private static final long FREEZE_MAX_AGE_MS = 120000;
    private static final long CLUSTER_MS = 6000;
    private static final class Capture {
        String url; long at; long firstAt; String layer; int hits = 1;
        Capture(String u, long a, String l) {
            url = u; at = a; firstAt = a; layer = l;
        }
    }
    private static final List<Capture> captureHistory =
            new ArrayList<Capture>();
    private static volatile List<String> frozenUrls;
    private static volatile long[] frozenAges;
    private static volatile int[] frozenHits;
    private static volatile long[] frozenSpans;
    private static volatile float frozenAspect = -1;
    private static volatile float frozenTapYFrac = -1;
    private static volatile int[] frozenFrame;
    private static volatile int frozenFrameW, frozenFrameH;
    private static volatile int[] frozenFrame2;
    private static volatile int frozenCodecW, frozenCodecH;
    // Menu-tap snapshot (1.4): binding is frozen at the
    // ... tap itself, before the sheet opens, so preload bursts
    // triggered by opening the menu can never enter the cluster
    // and the user is never asked to replay the video.
    private static volatile List<Capture> tapSnapshot;
    private static volatile long tapSnapshotAt;
    private static volatile float tapSnapshotAspect = -1;
    private static volatile float tapSnapshotTapYFrac = -1;
    private static volatile int[] tapSnapshotFrame;
    private static volatile int tapSnapshotFrameW, tapSnapshotFrameH;
    private static volatile int[] tapSnapshotFrame2;
    private static volatile int tapCodecW, tapCodecH;
    private static volatile String tapBoundUrl;
    private static volatile String frozenBoundUrl;
    private static volatile String surfaceBoundUrl;
    // Deterministic player-pipeline binding: extractor URL on a
    // thread + MediaCodec.configure(surface) on the same thread
    // binds that Surface to that media; MediaPlayer likewise.
    // Surface(SurfaceTexture) construction maps codec surfaces
    // back to TextureViews.
    private static final java.util.Map<Long, Capture> extractorByThread =
            new java.util.HashMap<Long, Capture>();
    private static final java.util.Map<Integer, String> surfaceUrl =
            new java.util.HashMap<Integer, String>();
    private static final java.util.Map<Integer, Integer> surfaceToTexture =
            new java.util.HashMap<Integer, Integer>();
    // Codec-configure dims per Surface (1.4): FB's player
    // bypasses MediaExtractor (playerBound=false in diag), but
    // MediaCodec.configure still reveals the exact rendition
    // size bound to the target surface.
    private static final java.util.Map<Integer, int[]> surfaceCodec =
            new java.util.HashMap<Integer, int[]>();
    private static final java.util.WeakHashMap<Object, String>
            mediaPlayerUrl = new java.util.WeakHashMap<Object, String>();
    private static volatile float lastTapX = -1, lastTapY = -1;
    private static volatile long lastTapAt;
    private static volatile long frozenAgeMs = -1;
    private static volatile long frozenAt;
    private static volatile boolean sheetPresent;
    private static View overlayCol;
    private static TextView progressView;
    private static volatile int progressGen;
    private static final java.util.concurrent.atomic.AtomicBoolean SAVING =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final class SaveJob {
        List<String> urls; boolean video;
        long[] ages; int[] hits; long[] spans; float aspect; float tapYFrac;
        int[] frame; int frameW, frameH; String boundUrl;
        int[] frame2; int codecW, codecH;
        SaveJob(List<String> u, boolean v, long[] a, int[] hi, long[] sp,
                float asp, float ty, int[] fr, int fw, int fh,
                String bound) {
            urls = u; video = v; ages = a; hits = hi; spans = sp;
            aspect = asp; tapYFrac = ty;
            frame = fr; frameW = fw; frameH = fh; boundUrl = bound;
            frame2 = frozenFrame2;
            codecW = frozenCodecW; codecH = frozenCodecH;
        }
    }
    private static final java.util.ArrayDeque<SaveJob> SAVE_QUEUE =
            new java.util.ArrayDeque<SaveJob>();
    private static volatile String lastClickKey;
    private static volatile long lastClickAt;

    private FacebookHook() {}

    public static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!FB_PKG.equals(lpparam.packageName)) return;
        if (!lpparam.packageName.equals(lpparam.processName)) return;
        log("init facebook 1.4 save");
        FacebookSave.Diag = new FacebookSave.Diag() {
            public void log(String line) { diag(line); }
        };
        FacebookSave.Progress = new FacebookSave.Progress() {
            public void note(String text) { progressNote(text); }
        };
        hookNetwork();
        hookPlayerPipeline();
        hookTap();
        hookSheetText();
        // Ads later (Zen): sweep not started in test2.
        startSheetPolling();
        try {
            XposedHelpers.findAndHookMethod(Application.class, "onCreate",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            appCtx = (Context) param.thisObject;
                            diagVersion();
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
                                diagVersion();
                            }
                        }
                    });
        } catch (Throwable t) {
            log("activity hook failed: " + t);
        }
    }

    private static void diagVersion() {
        try {
            Context ctx = appContext();
            String fb = "?";
            if (ctx != null) {
                PackageInfo pi = ctx.getPackageManager()
                        .getPackageInfo(FB_PKG, 0);
                fb = pi.versionName + " (" + pi.versionCode + ")";
            }
            diag("diag file init: hook loaded 1.4 facebook=" + fb
                    + ", Download/ZenFacebookDiag.txt");
            // Dex discovery not started in test2 (lag risk).
        } catch (Throwable t) {
            diag("diag file init: hook loaded 1.4 facebook=? err=" + t);
        }
    }

    // Structural discovery (diag only): DexKit-style marker search,
    // no hard-coded obfuscated names, no version fast path yet —
    // unknown versions keep the sweep fallback. Surfaces are
    // reported separately (sponsored / multi-ad / ad-channel /
    // CSR cache-render / feed-unit) for the next build.
    private static synchronized void startDiscovery() {
        if (discoveryStarted) return;
        discoveryStarted = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Context ctx = appContext();
                    List<String> paths = new ArrayList<String>();
                    if (ctx != null) {
                        android.content.pm.ApplicationInfo ai = ctx
                                .getPackageManager()
                                .getApplicationInfo(FB_PKG, 0);
                        if (ai.sourceDir != null) paths.add(ai.sourceDir);
                        if (ai.splitSourceDirs != null) {
                            for (String s : ai.splitSourceDirs) paths.add(s);
                        }
                    }
                    FacebookDexScan.Result r =
                            FacebookDexScan.scanApk(paths);
                    diag("dex scan: " + r.dexFiles + " dex strings="
                            + r.strings + " types=" + r.types
                            + " sponsored=" + r.sponsoredStrings
                            + " multiAd=" + r.multiAdStrings
                            + " adChannel=" + r.adChannelStrings
                            + " csr=" + r.csrStrings
                            + " feedUnit=" + r.feedUnitStrings
                            + (r.error != null ? " err=" + r.error : ""));
                    for (String t : r.typeCandidates) {
                        diag("dex type candidate: " + t);
                    }
                    for (String s : r.stringCandidates) {
                        diag("dex string candidate: " + s);
                    }
                } catch (Throwable t) {
                    diag("dex scan failed: " + t);
                }
            }
        }, "zen-fb-discovery").start();
    }

    private static Context appContext() {
        if (appCtx != null) return appCtx;
        try {
            Application app = AndroidAppHelper.currentApplication();
            if (app != null) return app;
        } catch (Throwable ignored) {}
        return null;
    }

    private static void log(String msg) {
        XposedBridge.log("ZenFB: " + msg);
    }

    private static void diag(String line) {
        log(line);
        Context ctx = appContext();
        if (ctx != null) FacebookDiag.send(ctx, line);
    }

    private static void logExcThrottled(String where, Throwable t) {
        long now = System.currentTimeMillis();
        if (now - lastExcLogAt > 3000) {
            lastExcLogAt = now;
            diag("exception in " + where + ": " + t);
        }
    }

    // ---- media URL capture diag (fbcdn mp4 only, count) ----

    private static void recordNetUrl(String url, String layer) {
        try {
            if (url == null || url.length() < 20) return;
            String low = url.toLowerCase(Locale.US);
            if (!low.contains("fbcdn")) return;
            boolean media = low.contains(".mp4") || low.contains(".m4a")
                    || low.contains(".mpd");
            if (!media) return;
            long now = System.currentTimeMillis();
            synchronized (captureHistory) {
                for (Capture c : captureHistory) {
                    if (c.url.equals(url)) {
                        c.at = now; c.layer = layer; c.hits++;
                        return;
                    }
                }
                captureHistory.add(new Capture(url, now, layer));
                long cutoff = now - 300000;
                while (!captureHistory.isEmpty()
                        && (captureHistory.size() > 96
                            || captureHistory.get(0).at < cutoff)) {
                    captureHistory.remove(0);
                }
            }
            netCalls++;
            if (netCalls <= 8 || netCalls % 50 == 0) {
                int q = url.indexOf('?');
                String path = q > 0 ? url.substring(0, q) : url;
                int cut = path.lastIndexOf('/');
                diag("net capture #" + netCalls + " layer=" + layer + " "
                        + (cut > 0 ? path.substring(0, cut + 1) : path)
                        + " history=" + captureHistory.size());
            }
        } catch (Throwable ignored) {}
    }


    private static void bindSurface(Object surface, String url,
            String via) {
        if (surface == null || url == null) return;
        synchronized (surfaceUrl) {
            surfaceUrl.put(System.identityHashCode(surface), url);
            if (surfaceUrl.size() > 64) surfaceUrl.clear();
        }
        diag("player bind via=" + via + " surface="
                + System.identityHashCode(surface));
    }
    private static void hookPlayerPipeline() {
        int installed = 0;
        try {
            XposedHelpers.findAndHookMethod(
                    android.media.MediaExtractor.class, "setDataSource",
                    String.class, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(
                                MethodHookParam param) {
                            try {
                                String u = (String) param.args[0];
                                if (u != null && u.contains("fbcdn")) {
                                    synchronized (extractorByThread) {
                                        extractorByThread.put(
                                                Thread.currentThread()
                                                        .getId(),
                                                new Capture(u,
                                                        System.currentTimeMillis(),
                                                        "extractor"));
                                    }
                                    recordNetUrl(u, "MediaExtractor");
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
            installed++;
        } catch (Throwable t) { diag("extractor hook failed: " + t); }
        try {
            XposedHelpers.findAndHookMethod(
                    android.media.MediaCodec.class, "configure",
                    android.media.MediaFormat.class,
                    android.view.Surface.class,
                    android.media.MediaCrypto.class, int.class,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(
                                MethodHookParam param) {
                            try {
                                android.media.MediaFormat f =
                                        (android.media.MediaFormat)
                                                param.args[0];
                                Object surface = param.args[1];
                                String mime = f == null ? null
                                        : f.getString(
                                                android.media.MediaFormat
                                                        .KEY_MIME);
                                if (surface == null || mime == null
                                        || !mime.startsWith("video/")) {
                                    return;
                                }
                                try {
                                    int cw = f.getInteger(
                                            android.media.MediaFormat
                                                    .KEY_WIDTH);
                                    int ch = f.getInteger(
                                            android.media.MediaFormat
                                                    .KEY_HEIGHT);
                                    synchronized (surfaceCodec) {
                                        surfaceCodec.put(
                                                System.identityHashCode(
                                                        surface),
                                                new int[]{cw, ch});
                                        if (surfaceCodec.size() > 64) {
                                            surfaceCodec.clear();
                                        }
                                    }
                                } catch (Throwable ignored) {}
                                Capture c;
                                synchronized (extractorByThread) {
                                    c = extractorByThread.get(
                                            Thread.currentThread()
                                                    .getId());
                                }
                                if (c != null && System.currentTimeMillis()
                                        - c.at < 5000) {
                                    bindSurface(surface, c.url,
                                            "codec+extractor");
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
            installed++;
        } catch (Throwable t) { diag("codec hook failed: " + t); }
        try {
            XposedBridge.hookAllConstructors(
                    android.view.Surface.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(
                                MethodHookParam param) {
                            try {
                                if (param.args.length == 1
                                        && param.args[0] instanceof
                                                android.graphics
                                                        .SurfaceTexture) {
                                    synchronized (surfaceToTexture) {
                                        surfaceToTexture.put(
                                                System.identityHashCode(
                                                        param.thisObject),
                                                System.identityHashCode(
                                                        param.args[0]));
                                        if (surfaceToTexture.size() > 64) {
                                            surfaceToTexture.clear();
                                        }
                                    }
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
            installed++;
        } catch (Throwable t) { diag("surface ctor hook failed: " + t); }
        try {
            XposedHelpers.findAndHookMethod(
                    android.media.MediaPlayer.class, "setDataSource",
                    String.class, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(
                                MethodHookParam param) {
                            try {
                                String u = (String) param.args[0];
                                if (u != null && u.contains("fbcdn")) {
                                    synchronized (mediaPlayerUrl) {
                                        mediaPlayerUrl.put(
                                                param.thisObject, u);
                                    }
                                    recordNetUrl(u, "MediaPlayer");
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
            XposedHelpers.findAndHookMethod(
                    android.media.MediaPlayer.class, "setSurface",
                    android.view.Surface.class, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(
                                MethodHookParam param) {
                            try {
                                String u;
                                synchronized (mediaPlayerUrl) {
                                    u = mediaPlayerUrl.get(
                                            param.thisObject);
                                }
                                bindSurface(param.args[0], u,
                                        "mediaplayer");
                            } catch (Throwable ignored) {}
                        }
                    });
            installed++;
        } catch (Throwable t) { diag("mediaplayer hook failed: " + t); }
        try {
            XposedHelpers.findAndHookMethod(
                    android.media.MediaExtractor.class, "setDataSource",
                    Context.class, android.net.Uri.class,
                    java.util.Map.class, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(
                                MethodHookParam param) {
                            try {
                                Object u = param.args[1];
                                if (u != null && u.toString()
                                        .contains("fbcdn")) {
                                    synchronized (extractorByThread) {
                                        extractorByThread.put(
                                                Thread.currentThread()
                                                        .getId(),
                                                new Capture(u.toString(),
                                                        System.currentTimeMillis(),
                                                        "extractor-uri"));
                                    }
                                    recordNetUrl(u.toString(),
                                            "MediaExtractorUri");
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
            XposedHelpers.findAndHookMethod(
                    android.media.MediaPlayer.class, "setDataSource",
                    Context.class, android.net.Uri.class,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(
                                MethodHookParam param) {
                            try {
                                Object u = param.args[1];
                                if (u != null && u.toString()
                                        .contains("fbcdn")) {
                                    synchronized (mediaPlayerUrl) {
                                        mediaPlayerUrl.put(
                                                param.thisObject,
                                                u.toString());
                                    }
                                    recordNetUrl(u.toString(),
                                            "MediaPlayerUri");
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
            XposedHelpers.findAndHookMethod(
                    android.media.MediaPlayer.class, "setDisplay",
                    android.view.SurfaceHolder.class,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(
                                MethodHookParam param) {
                            try {
                                String u;
                                synchronized (mediaPlayerUrl) {
                                    u = mediaPlayerUrl.get(
                                            param.thisObject);
                                }
                                android.view.SurfaceHolder h =
                                        (android.view.SurfaceHolder)
                                                param.args[0];
                                if (h != null) {
                                    bindSurface(h.getSurface(), u,
                                            "mediaplayer-display");
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
            installed++;
        } catch (Throwable t) { diag("player uri hooks failed: " + t); }
        diag("player pipeline hooks installed=" + installed);
    }
    private static String boundUrlForView(View v) {
        try {
            Integer key = null;
            if (v instanceof SurfaceView) {
                android.view.Surface sf =
                        ((SurfaceView) v).getHolder().getSurface();
                if (sf != null) key = System.identityHashCode(sf);
            } else if (v instanceof TextureView) {
                android.graphics.SurfaceTexture st =
                        ((TextureView) v).getSurfaceTexture();
                if (st != null) {
                    int stKey = System.identityHashCode(st);
                    synchronized (surfaceUrl) {
                        for (java.util.Map.Entry<Integer, String> e
                                : surfaceUrl.entrySet()) {
                            Integer mapped;
                            synchronized (surfaceToTexture) {
                                mapped = surfaceToTexture.get(e.getKey());
                            }
                            if (mapped != null && mapped == stKey) {
                                return e.getValue();
                            }
                        }
                    }
                }
            }
            if (key != null) {
                synchronized (surfaceUrl) {
                    return surfaceUrl.get(key);
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static int[] boundDimsForView(View v) {
        try {
            java.util.List<Integer> keys =
                    new java.util.ArrayList<Integer>();
            if (v instanceof SurfaceView) {
                android.view.Surface sf =
                        ((SurfaceView) v).getHolder().getSurface();
                if (sf != null) keys.add(System.identityHashCode(sf));
            } else if (v instanceof TextureView) {
                android.graphics.SurfaceTexture st =
                        ((TextureView) v).getSurfaceTexture();
                if (st != null) {
                    int stKey = System.identityHashCode(st);
                    synchronized (surfaceToTexture) {
                        for (java.util.Map.Entry<Integer, Integer> e
                                : surfaceToTexture.entrySet()) {
                            if (e.getValue() == stKey) {
                                keys.add(e.getKey());
                            }
                        }
                    }
                }
            }
            synchronized (surfaceCodec) {
                for (Integer k : keys) {
                    int[] d = surfaceCodec.get(k);
                    if (d != null) return d;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    // Freeze the latest capture cluster strictly before the sheet
    // was seen (cutoff backdated by the poll interval so sheet-time
    // preload of the next video can never enter). Refuse stale or
    // unknown captures instead of saving the wrong video.
    private static void hookTap() {
        try {
            XposedHelpers.findAndHookMethod(Activity.class,
                    "dispatchTouchEvent", MotionEvent.class,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(
                                MethodHookParam param) {
                            try {
                                MotionEvent e = (MotionEvent) param.args[0];
                                if (e.getActionMasked()
                                        == MotionEvent.ACTION_UP) {
                                    lastTapX = e.getRawX();
                                    lastTapY = e.getRawY();
                                    lastTapAt = System.currentTimeMillis();
                                    snapshotAtTap(lastTapAt);
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
        } catch (Throwable t) { diag("tap hook failed: " + t); }
    }

    // Freeze capture history + target surface + a small frame of
    // the tapped post's video at menu-tap time. Only right-side
    // taps (post ... / share area) snapshot; sheet freeze reuses
    // it when the sheet follows within 3s.
    private static void snapshotAtTap(long tapAt) {
        try {
            View decor = lastActivity == null ? null
                    : lastActivity.getWindow().getDecorView();
            if (decor == null || decor.getWidth() <= 0) return;
            if (lastTapX < decor.getWidth() * 0.55f) return;
            List<Capture> copy = new ArrayList<Capture>();
            synchronized (captureHistory) {
                for (Capture c : captureHistory) {
                    Capture n = new Capture(c.url, c.at, c.layer);
                    n.firstAt = c.firstAt; n.hits = c.hits;
                    copy.add(n);
                }
            }
            tapSnapshot = copy;
            tapSnapshotAt = tapAt;
            tapSnapshotFrame = null;
            tapSnapshotFrame2 = null;
            tapCodecW = 0; tapCodecH = 0;
            tapBoundUrl = null;
            tapSnapshotFrameW = 0; tapSnapshotFrameH = 0;
            float[] surf = targetSurface(tapAt, true);
            tapSnapshotAspect = surf[0];
            tapSnapshotTapYFrac = surf[1];
            diag("tap snapshot urls=" + copy.size()
                    + " aspect=" + tapSnapshotAspect
                    + " frame=" + (tapSnapshotFrame == null ? 0
                            : tapSnapshotFrame.length)
                    + " playerBound=" + (tapBoundUrl != null)
                    + " codec=" + tapCodecW + "x" + tapCodecH);
        } catch (Throwable t) {
            diag("tap snapshot failed: " + t);
        }
    }

    // Visible video surfaces in the activity decor (sheet excluded
    // by size): bounds tell which post the menu belongs to. The
    // surface nearest below a recent right-side tap (the post's
    // ... button sits in its header, video below it) wins; else
    // the largest visible surface. Returns {aspect, tapYFrac} and
    // logs every surface for diag.
    private static float[] targetSurface(long sheetScanAt) {
        return targetSurface(sheetScanAt, false);
    }
    private static float[] targetSurface(long sheetScanAt,
            boolean captureFrame) {
        float aspect = -1, tapYFrac = -1;
        try {
            View decor = lastActivity == null ? null
                    : lastActivity.getWindow().getDecorView();
            if (decor == null || decor.getHeight() <= 0) {
                return new float[]{-1, -1};
            }
            List<int[]> rects = new ArrayList<int[]>();
            List<View> surfViews = new ArrayList<View>();
            collectSurfaces(decor, rects, surfViews, new int[]{6000});
            boolean tapFresh = lastTapAt > 0
                    && sheetScanAt - lastTapAt < 4000
                    && lastTapX > decor.getWidth() * 0.55f;
            if (tapFresh) tapYFrac = lastTapY / decor.getHeight();
            int[] best = null;
            View bestView = null;
            long bestScore = Long.MIN_VALUE;
            StringBuilder sb = new StringBuilder();
            for (int ri = 0; ri < rects.size(); ri++) {
                int[] r = rects.get(ri);
                int w = r[2] - r[0], hh = r[3] - r[1];
                int visH = Math.min(r[3], decor.getHeight())
                        - Math.max(r[1], 0);
                if (w < 200 || visH < 120) continue;
                sb.append(" [").append(r[0]).append(",").append(r[1])
                        .append("-").append(r[2]).append(",")
                        .append(r[3]).append("]");
                long score = (long) w * visH / 1000;
                if (tapFresh) {
                    // Video of the tapped post starts at/below its
                    // header tap; penalise surfaces above the tap
                    // (the previous post in a nested share) heavily.
                    if (r[3] < lastTapY) score -= 10000000L;
                    else score -= (long) Math.abs(r[1] - lastTapY) * 10;
                }
                if (score > bestScore) {
                    bestScore = score; best = r;
                    bestView = ri < surfViews.size()
                            ? surfViews.get(ri) : null;
                }
            }
            if (best != null) {
                aspect = (float) (best[2] - best[0])
                        / Math.max(1, best[3] - best[1]);
            }
            if (bestView != null) {
                surfaceBoundUrl = boundUrlForView(bestView);
                if (captureFrame) {
                    tapBoundUrl = surfaceBoundUrl;
                    int[] dims = boundDimsForView(bestView);
                    if (dims != null) {
                        tapCodecW = dims[0]; tapCodecH = dims[1];
                    }
                    captureSurfaceFrame(bestView, false);
                    final View fv = bestView;
                    new Handler(Looper.getMainLooper()).postDelayed(
                            new Runnable() {
                                public void run() {
                                    captureSurfaceFrame(fv, true);
                                }
                            }, 700);
                    logPostContainer(bestView);
                }
            }
            diag("target surface tapFresh=" + tapFresh
                    + " view=" + (bestView == null ? "none"
                            : bestView.getClass().getSimpleName())
                    + " tapY=" + (int) lastTapY
                    + " aspect=" + aspect + " surfaces=" + sb);
        } catch (Throwable t) {
            diag("target surface failed: " + t);
        }
        return new float[]{aspect, tapYFrac};
    }
    // Diag evidence: view hierarchy of the tapped post (parent
    // chain + container texts) so binding can be tightened from
    // facts, not guesses.
    private static void logPostContainer(View surface) {
        try {
            StringBuilder chain = new StringBuilder();
            View row = surface;
            View cur = surface;
            for (int i = 0; i < 10 && cur != null; i++) {
                if (chain.length() > 0) chain.append('>');
                chain.append(cur.getClass().getSimpleName());
                if (cur.getParent() instanceof View) {
                    View par = (View) cur.getParent();
                    if (par.getClass().getName()
                            .contains("RecyclerView")) {
                        row = cur;
                        break;
                    }
                    cur = par;
                } else break;
            }
            String texts = collectTexts(row, new int[]{250});
            if (texts.length() > 300) texts = texts.substring(0, 300);
            diag("post container chain=" + chain
                    + " texts=" + texts);
        } catch (Throwable t) {
            diag("post container failed: " + t);
        }
    }
    private static void collectSurfaces(View v, List<int[]> out,
            List<View> views, int[] budget) {
        if (v == null || budget[0] <= 0) return;
        budget[0]--;
        if ((v instanceof SurfaceView || v instanceof TextureView)
                && v.getVisibility() == View.VISIBLE
                && v.getWidth() > 0 && v.getHeight() > 0
                && v.isShown()) {
            int[] loc = new int[2];
            v.getLocationInWindow(loc);
            out.add(new int[]{loc[0], loc[1],
                    loc[0] + v.getWidth(), loc[1] + v.getHeight()});
            views.add(v);
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectSurfaces(g.getChildAt(i), out, views, budget);
            }
        }
    }

    // Small frame of the target surface for internal frame-match
    // tie-breaking in Save (no user replay needed). TextureView
    // is synchronous; SurfaceView uses PixelCopy (API 26+).
    private static void captureSurfaceFrame(final View v,
            final boolean second) {
        try {
            if (v instanceof TextureView) {
                android.graphics.Bitmap b =
                        ((TextureView) v).getBitmap(96, 96);
                storeTapFrame(b, second);
                return;
            }
            if (v instanceof SurfaceView
                    && android.os.Build.VERSION.SDK_INT >= 26) {
                int w = Math.max(16, v.getWidth() / 16);
                int h = Math.max(16, v.getHeight() / 16);
                final android.graphics.Bitmap b =
                        android.graphics.Bitmap.createBitmap(w, h,
                                android.graphics.Bitmap.Config.ARGB_8888);
                android.view.PixelCopy.request((SurfaceView) v, b,
                        new android.view.PixelCopy
                                .OnPixelCopyFinishedListener() {
                            public void onPixelCopyFinished(int result) {
                                if (result == android.view.PixelCopy
                                        .SUCCESS) {
                                    storeTapFrame(b, second);
                                }
                            }
                        }, new Handler(Looper.getMainLooper()));
            }
        } catch (Throwable t) {
            diag("surface frame failed: " + t);
        }
    }
    private static void storeTapFrame(android.graphics.Bitmap b,
            boolean second) {
        try {
            if (b == null || b.getWidth() <= 0) return;
            android.graphics.Bitmap small =
                    android.graphics.Bitmap.createScaledBitmap(
                            b, 96, 96, true);
            int[] px = new int[96 * 96];
            small.getPixels(px, 0, 96, 0, 0, 96, 96);
            if (second) {
                tapSnapshotFrame2 = px;
            } else {
                tapSnapshotFrame = px;
                tapSnapshotFrameW = 96; tapSnapshotFrameH = 96;
            }
        } catch (Throwable ignored) {}
    }

    private static void freezeCapture(long sheetScanAt) {
        // Prefer the menu-tap snapshot: it predates the sheet, so
        // menu-open preload cannot pollute the cluster.
        boolean useTap = tapSnapshot != null && tapSnapshotAt > 0
                && sheetScanAt - tapSnapshotAt >= 0
                && sheetScanAt - tapSnapshotAt < 3000;
        long cutoff = useTap ? tapSnapshotAt : sheetScanAt - 400;
        List<Capture> source = useTap ? tapSnapshot : null;
        List<Capture> cluster = new ArrayList<Capture>();
        long latest = -1;
        if (source != null) {
            for (Capture c : source) {
                if (c.at <= cutoff && c.at > latest) latest = c.at;
            }
            if (latest > 0) {
                for (Capture c : source) {
                    if (c.at <= cutoff && c.at >= latest - CLUSTER_MS) {
                        cluster.add(c);
                    }
                }
            }
        } else {
            synchronized (captureHistory) {
                for (Capture c : captureHistory) {
                    if (c.at <= cutoff && c.at > latest) latest = c.at;
                }
                if (latest > 0) {
                    for (Capture c : captureHistory) {
                        if (c.at <= cutoff
                                && c.at >= latest - CLUSTER_MS) {
                            cluster.add(c);
                        }
                    }
                }
            }
        }
        // Oldest -> newest by LAST capture time: list order is the
        // recency rank Save scores groups by (insertion order lost
        // it when a playing video re-parsed its URL).
        java.util.Collections.sort(cluster,
                new java.util.Comparator<Capture>() {
                    public int compare(Capture a, Capture b) {
                        return a.at < b.at ? -1 : (a.at == b.at ? 0 : 1);
                    }
                });
        List<String> urls = new ArrayList<String>();
        long[] ages = new long[cluster.size()];
        int[] hits = new int[cluster.size()];
        long[] spans = new long[cluster.size()];
        int maxHits = 0;
        for (int i = 0; i < cluster.size(); i++) {
            Capture c = cluster.get(i);
            urls.add(c.url);
            ages[i] = Math.max(0, cutoff - c.at);
            hits[i] = c.hits;
            spans[i] = Math.max(0, c.at - c.firstAt);
            if (c.hits > maxHits) maxHits = c.hits;
        }
        frozenUrls = urls;
        frozenAges = ages;
        frozenHits = hits;
        frozenSpans = spans;
        if (useTap) {
            frozenAspect = tapSnapshotAspect;
            frozenTapYFrac = tapSnapshotTapYFrac;
            frozenFrame = tapSnapshotFrame;
            frozenFrame2 = tapSnapshotFrame2;
            frozenCodecW = tapCodecW; frozenCodecH = tapCodecH;
            frozenBoundUrl = tapBoundUrl;
            frozenFrameW = tapSnapshotFrameW;
            frozenFrameH = tapSnapshotFrameH;
        } else {
            float[] surf = targetSurface(sheetScanAt);
            frozenAspect = surf[0];
            frozenTapYFrac = surf[1];
            frozenFrame = null; frozenFrameW = 0; frozenFrameH = 0;
            frozenFrame2 = null; frozenCodecW = 0; frozenCodecH = 0;
            frozenBoundUrl = surfaceBoundUrl;
        }
        frozenAt = System.currentTimeMillis();
        frozenAgeMs = latest > 0 ? cutoff - latest : -1;
        diag("capture frozen tapBound=" + useTap + " urls=" + urls.size()
                + " ageMs=" + frozenAgeMs
                + " maxHits=" + maxHits
                + " aspect=" + frozenAspect
                + " history=" + captureHistory.size());
    }

    private static void hookNetwork() {
        int installed = 0;
        try {
            XposedBridge.hookAllConstructors(URL.class, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length == 1
                                && param.args[0] instanceof String) {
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
                    try {
                        recordNetUrl((String) param.args[0], "MediaPlayer");
                    } catch (Throwable ignored) {}
                }
            });
            installed++;
        } catch (Throwable t) { diag("net MediaPlayer hook failed: " + t); }
        try {
            XposedHelpers.findAndHookMethod(android.net.Uri.class,
                    "parse", String.class, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Object a = param.args[0];
                        if (a instanceof String
                                && ((String) a).contains("fbcdn")) {
                            recordNetUrl((String) a, "Uri.parse");
                        }
                    } catch (Throwable ignored) {}
                }
            });
            installed++;
        } catch (Throwable t) { diag("net Uri hook failed: " + t); }
        diag("capture network hooks installed=" + installed);
    }

    // ---- sweep ad-block (fail-open, never restores) ----

    private static synchronized void startSweep() {
        if (sweepStarted) return;
        sweepStarted = true;
        final Handler h = new Handler(Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            @Override public void run() {
                try { sweepLabels(); }
                catch (Throwable t) { logExcThrottled("sweep", t); }
                h.postDelayed(this, 200);
            }
        }, 200);
    }

    private static String sweepLabel(View v) {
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
                        || t.equals("为你精选")
                        || t.equals("获取应用")) {
                    return t;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static void sweepLabels() {
        try { sweepLabelsInner(); }
        catch (Throwable ignored) {}
    }

    private static void sweepLabelsInner() {
        List<View> roots = windowRoots();
        List<ViewGroup> visible = new ArrayList<ViewGroup>();
        for (View root : roots) {
            if (root.getVisibility() != View.VISIBLE) continue;
            List<ViewGroup> recyclers = new ArrayList<ViewGroup>();
            findRecyclerViews(root, recyclers, new int[]{600});
            for (ViewGroup rv : recyclers) {
                if (rv.isShown() && rv.getWidth() > 0 && rv.getHeight() > 0
                        && rv.getChildCount() > 0) {
                    visible.add(rv);
                }
            }
        }
        if (visible.isEmpty()) return;
        for (ViewGroup rv : visible) {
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
            List<ViewGroup> out, int[] budget) {
        java.util.ArrayDeque<View> stack = new java.util.ArrayDeque<View>();
        stack.push(root);
        while (!stack.isEmpty() && budget[0] > 0) {
            View v = stack.pop();
            budget[0]--;
            if (v.getClass().getName().contains("RecyclerView")) {
                if (v instanceof ViewGroup) out.add((ViewGroup) v);
                continue;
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
        synchronized (collapsed) {
            if (collapsed.containsKey(child)) return;
        }
        java.util.ArrayDeque<View> stack = new java.util.ArrayDeque<View>();
        stack.push(child);
        while (!stack.isEmpty() && budget[0] > 0) {
            View v = stack.pop();
            budget[0]--;
            String label = sweepLabel(v);
            if (label != null) {
                try { collapseForLabel(v, label); }
                catch (Throwable ignored) {}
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

    private static View findPostContainer(View label) {
        View child = label;
        View v = label;
        while (v.getParent() instanceof View) {
            v = (View) v.getParent();
            if (v.getClass().getName().contains("RecyclerView")) {
                return child == label ? null : child;
            }
            child = v;
        }
        return null;
    }

    private static void collapseForLabel(View label, String labelText) {
        try { collapseForLabelInner(label, labelText); }
        catch (Throwable ignored) {}
    }

    private static void collapseForLabelInner(View label, String labelText) {
        if (sweepLabel(label) == null) return; // rebound already
        View container = findPostContainer(label);
        if (container == null) return;
        // Promo gate: exact label + near-full-width card only.
        if ("为你精选".equals(labelText) || "获取应用".equals(labelText)) {
            View root = container.getRootView();
            int rootW = root != null ? root.getWidth() : 0;
            if (rootW > 0 && container.getWidth() < rootW * 0.5f) return;
        }
        List<View> rows = new ArrayList<View>();
        rows.add(container);
        if (container.getParent() instanceof ViewGroup
                && container.getParent().getClass().getName()
                        .contains("RecyclerView")) {
            ViewGroup rv = (ViewGroup) container.getParent();
            int idx = rv.indexOfChild(container);
            if (idx >= 0) {
                boolean seenMedia = false;
                int shortTail = 0;
                for (int j = idx + 1;
                        j < rv.getChildCount() && rows.size() < 7; j++) {
                    View sib = rv.getChildAt(j);
                    if (sib == null || isStoryRow(sib)) break;
                    if (isNextPostHeader(sib)) break;
                    if (isHeaderLikeRow(sib)) {
                        if (!seenMedia || shortTail >= 2) break;
                        shortTail++;
                    } else if (sib.getHeight() > 400) {
                        seenMedia = true;
                    } else if (seenMedia && sib.getHeight() > 0
                            && sib.getHeight() <= 400) {
                        shortTail++;
                    }
                    rows.add(sib);
                }
            }
        }
        StringBuilder heights = new StringBuilder();
        boolean anyNew = false;
        for (View row : rows) {
            if (heights.length() > 0) heights.append(',');
            heights.append(row.getHeight());
            if (collapseRow(row)) anyNew = true;
        }
        if (anyNew && container.getParent() instanceof View) {
            ((View) container.getParent()).requestLayout();
        }
        if (!anyNew) return;
        adHidden++;
        if (adHidden <= 20 || adHidden % 10 == 0) {
            diag("adblock view-label hide #" + adHidden
                    + " label=" + labelText + " source=sweep"
                    + " container=" + container.getClass().getName()
                    + " w=" + container.getWidth()
                    + " rows=" + rows.size()
                    + " heights=[" + heights + "]"
                    + " parent=" + (container.getParent() != null
                        ? container.getParent().getClass().getName() : "none"));
        }
    }

    private static boolean collapseRow(View row) {
        synchronized (collapsed) {
            if (collapsed.containsKey(row)) return false;
            collapsed.put(row, Boolean.TRUE);
        }
        ViewGroup.LayoutParams lp = row.getLayoutParams();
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

    private static boolean isHeaderLikeRow(View row) {
        int h = row.getHeight();
        return h > 0 && h <= 220 && subtreeHasText(row);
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

    // ---- sheet/menu texts diag ----

    private static volatile long lastScanPostAt;
    private static void scheduleScanSoon() {
        long now = System.currentTimeMillis();
        if (now - lastScanPostAt < 60) return;
        lastScanPostAt = now;
        new Handler(Looper.getMainLooper()).postDelayed(
                new Runnable() {
                    @Override public void run() {
                        try { scanSheets(); }
                        catch (Throwable t) {
                            logExcThrottled("scanSheets", t);
                        }
                    }
                }, 16);
    }
    // Event-driven injection (test11): sheet marker text being set
    // triggers an immediate scan instead of waiting for the poll
    // (was up to 700ms + scan, ~1s perceived delay).
    private static void hookSheetText() {
        try {
            XposedHelpers.findAndHookMethod(TextView.class, "setText",
                    CharSequence.class, TextView.BufferType.class,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(
                                MethodHookParam param) {
                            Object a = param.args[0];
                            if (a == null) return;
                            String t = a.toString();
                            if (t.startsWith("收藏")
                                    || t.startsWith("举报")
                                    || "没兴趣".equals(t)) {
                                scheduleScanSoon();
                            }
                        }
                    });
        } catch (Throwable t) {
            log("sheet text hook failed: " + t);
        }
        try {
            XposedHelpers.findAndHookMethod(View.class,
                    "setContentDescription", CharSequence.class,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(
                                MethodHookParam param) {
                            Object a = param.args[0];
                            if (a == null) return;
                            String t = a.toString();
                            if (t.startsWith("收藏")
                                    || t.startsWith("举报")
                                    || "没兴趣".equals(t)) {
                                scheduleScanSoon();
                            }
                        }
                    });
        } catch (Throwable t) {
            log("sheet cd hook failed: " + t);
        }
    }

    private static synchronized void startSheetPolling() {
        if (sheetPollStarted) return;
        sheetPollStarted = true;
        final Handler h = new Handler(Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            @Override public void run() {
                try { scanSheets(); }
                catch (Throwable t) { logExcThrottled("scanSheets", t); }
                h.postDelayed(this, sheetPresent ? 200 : 150);
            }
        }, 50);
    }

    private static void scanSheets() {
        long scanAt = System.currentTimeMillis();
        List<View> roots = windowRoots();
        View mainDecor = null;
        try {
            if (lastActivity != null && lastActivity.getWindow() != null) {
                mainDecor = lastActivity.getWindow().getDecorView();
            }
        } catch (Throwable ignored) {}
        boolean sheet = false;
        for (View root : roots) {
            if (root == null) continue;
            if (root.getVisibility() != View.VISIBLE) continue;
            if (root.getWidth() <= 0 || root.getHeight() <= 0) continue;
            if (treeHasTag(root, OVERLAY_TAG)) {
                // Sheet may live in the activity decor: remove the
                // pills when the sheet markers disappear.
                if (root == mainDecor && !sheetMarkersPresent(root)) {
                    if (overlayCol != null
                            && overlayCol.getParent() instanceof ViewGroup) {
                        ((ViewGroup) overlayCol.getParent())
                                .removeView(overlayCol);
                    }
                    overlayCol = null;
                    continue;
                }
                sheet = true;
                continue;
            }
            String texts = root == mainDecor ? ""
                    : collectTexts(root, new int[]{400});
            if (!texts.isEmpty()) {
                String sig = texts.length() > 300
                        ? texts.substring(0, 300) : texts;
                String prev;
                synchronized (sheetSigs) {
                    prev = sheetSigs.get(root);
                    if (!sig.equals(prev)) {
                        sheetSigs.put(root, sig);
                        diag("sheet texts root="
                                + root.getClass().getSimpleName()
                                + " w=" + root.getWidth()
                                + " h=" + root.getHeight()
                                + " texts=" + sig);
                    }
                }
            }
            try {
                if (tryInject(root, scanAt)) sheet = true;
            } catch (Throwable t) {
                logExcThrottled("tryInject", t);
                diag("tryInject failed: " + t);
            }
        }
        sheetPresent = sheet;
    }

    // Sheet per Zen screenshot: 有兴趣/没兴趣 box, then
    // 收藏 Reels/举报 Reels/AI 内容 box, then 更多选项.
    // Pills go in the right blank INSIDE the
    // 收藏Reels/举报Reels/AI内容 box, beside those rows,
    // right-aligned and fully on-screen.
    private static boolean tryInject(View root, long scanAt) {
        // Diag (589): 关闭|有兴趣|没兴趣|收藏 Reels|举报 Reels|更多选项
        // (AI内容 row absent). Markers may be contentDescriptions on
        // non-TextViews, and the sheet sits deep in a full-screen decor
        // tree, so scan any View, topmost children first.
        List<View> texts = new ArrayList<View>();
        collectMarkerViews(root, texts, new int[]{8000});
        View noInterest = null, collect = null, report = null;
        boolean moreMark = false;
        for (View tv : texts) {
            String t = textOf(tv);
            if (t == null) continue;
            if ("没兴趣".equals(t)) noInterest = tv;
            else if (t.startsWith("收藏")) collect = tv;
            else if (t.startsWith("举报")) report = tv;
            else if ("更多选项".equals(t)) moreMark = true;
        }
        boolean isSheet = collect != null && report != null
                && (noInterest != null || moreMark);
        if (!isSheet || !(root instanceof ViewGroup)) return false;
        Context ctx = root.getContext();
        int width = dp(ctx, 118);
        int leftInRoot = root.getWidth() - width - dp(ctx, 28);
        if (leftInRoot < dp(ctx, 8)) leftInRoot = dp(ctx, 8);
        View anchor = collect;
        int[] dLoc = new int[2];
        root.getLocationInWindow(dLoc);
        int[] aLoc = new int[2];
        anchor.getLocationInWindow(aLoc);
        // Center the two pills between the 收藏 and 举报 rows so
        // neither protrudes above/below their box (screenshot: top
        // pill stuck out above the box when anchored to 收藏 top).
        int[] rLoc = new int[2];
        report.getLocationInWindow(rLoc);
        int collectCenter = aLoc[1] - dLoc[1] + anchor.getHeight() / 2;
        int reportCenter = rLoc[1] - dLoc[1] + report.getHeight() / 2;
        int estColH = dp(ctx, 80);
        int topInRoot = Math.max(0,
                (collectCenter + reportCenter) / 2 - estColH / 2);
        Context octx = safeOverlayContext(root);
        LinearLayout col = new LinearLayout(octx);
        col.setTag(OVERLAY_TAG);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setBackgroundColor(Color.TRANSPARENT);
        TextView bv = makeButton(octx, "保存视频");
        bv.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onSaveClicked(true); }
        });
        TextView ba = makeButton(octx, "保存音频");
        ba.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onSaveClicked(false); }
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.bottomMargin = dp(ctx, 6);
        col.addView(bv, blp);
        col.addView(ba, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        ViewGroup parent = frameAncestor(anchor);
        if (parent == null && root instanceof FrameLayout) {
            parent = (ViewGroup) root;
        }
        if (parent == null) parent = (ViewGroup) root;
        int[] pLoc = new int[2];
        parent.getLocationInWindow(pLoc);
        int left = leftInRoot - (pLoc[0] - dLoc[0]);
        int top = topInRoot - (pLoc[1] - dLoc[1]);
        // Clamp fully inside the root.
        int estH = estColH;
        if (topInRoot + estH > root.getHeight() - dp(ctx, 8)) {
            top -= (topInRoot + estH) - (root.getHeight() - dp(ctx, 8));
            if (top < 0) top = 0;
        }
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
        overlayCol = col;
        try { col.bringToFront(); } catch (Throwable ignored) {}
        try { col.setElevation(dp(ctx, 8)); } catch (Throwable ignored) {}
        freezeCapture(scanAt);
        diag("buttons added anchor=" + textOf(anchor)
                + " left=" + leftInRoot + " top=" + topInRoot
                + " width=" + width + " rootW=" + root.getWidth()
                + " frozenUrls=" + (frozenUrls == null ? 0 : frozenUrls.size())
                + " frozenAgeMs=" + frozenAgeMs);
        return true;
    }

    private static boolean sheetMarkersPresent(View root) {
        List<View> texts = new ArrayList<View>();
        collectMarkerViews(root, texts, new int[]{8000});
        boolean collect = false, report = false, mark = false;
        for (View tv : texts) {
            String t = textOf(tv);
            if (t == null) continue;
            if (t.startsWith("收藏")) collect = true;
            else if (t.startsWith("举报")) report = true;
            else if ("没兴趣".equals(t) || "更多选项".equals(t)) {
                mark = true;
            }
        }
        return collect && report && mark;
    }

    // Any view carrying text/contentDescription, children in reverse
    // (topmost sheet first) so a huge decor tree cannot starve it.
    private static void collectMarkerViews(View v, List<View> out,
            int[] budget) {
        if (v == null || budget[0] <= 0) return;
        budget[0]--;
        if (textOf(v) != null) out.add(v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = g.getChildCount() - 1; i >= 0; i--) {
                collectMarkerViews(g.getChildAt(i), out, budget);
            }
        }
    }

    private static String textOf(View tv) {
        try {
            if (tv instanceof TextView) {
                CharSequence cs = ((TextView) tv).getText();
                if (cs != null && cs.length() > 0) {
                    return cs.toString().trim();
                }
            }
            CharSequence cd = tv.getContentDescription();
            if (cd != null && cd.length() > 0) return cd.toString().trim();
        } catch (Throwable ignored) {}
        return null;
    }

    private static ViewGroup frameAncestor(View v) {
        View cur = v;
        for (int i = 0; i < 12 && cur != null; i++) {
            if (!(cur.getParent() instanceof View)) return null;
            View par = (View) cur.getParent();
            if (par instanceof FrameLayout) return (ViewGroup) par;
            cur = par;
        }
        return null;
    }

    private static Context safeOverlayContext(View root) {
        Context base = appCtx;
        if (base == null && root != null && root.getContext() != null) {
            base = root.getContext().getApplicationContext();
        }
        if (base == null && root != null) base = root.getContext();
        if (base == null) throw new IllegalStateException("no overlay ctx");
        try {
            return new ContextThemeWrapper(base,
                    android.R.style.Theme_Material_Light_NoActionBar);
        } catch (Throwable t) {
            return new ContextThemeWrapper(base,
                    android.R.style.Theme_DeviceDefault_Light);
        }
    }

    private static TextView makeButton(Context ctx, String text) {
        TextView b = new TextView(ctx);
        b.setText(text);
        b.setTextSize(12.5f);
        b.setTextColor(0xFF333333);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        b.setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10));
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

    private static void collectTextViews(View v, List<TextView> out,
            int[] count) {
        if (v == null || count[0] > 2000) return;
        count[0]++;
        if (v instanceof TextView) out.add((TextView) v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectTextViews(g.getChildAt(i), out, count);
            }
        }
    }

    private static int dp(Context ctx, float v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density
                + 0.5f);
    }

    // ---- save click / queue / progress ----

    private static void onSaveClicked(boolean video) {
        List<String> urls = frozenUrls;
        long age = frozenAgeMs;
        diag("click video=" + video + " frozenUrls="
                + (urls == null ? 0 : urls.size()) + " ageMs=" + age);
        if (urls == null || urls.isEmpty() || age < 0
                || age > FREEZE_MAX_AGE_MS) {
            diag("click refused stale/unknown capture ageMs=" + age);
            progressNote("Zen：没抓到当前视频，已停止避免下错");
            hideProgressDelayed();
            return;
        }
        String key = urls.get(urls.size() - 1) + "|" + video;
        long now = System.currentTimeMillis();
        if (key.equals(lastClickKey) && now - lastClickAt < 3000) {
            diag("click debounced video=" + video);
            return;
        }
        lastClickKey = key;
        lastClickAt = now;
        enqueueSave(new SaveJob(new ArrayList<String>(urls), video,
                frozenAges, frozenHits, frozenSpans, frozenAspect,
                frozenTapYFrac, frozenFrame, frozenFrameW, frozenFrameH,
                frozenBoundUrl));
    }

    private static void enqueueSave(SaveJob job) {
        int pos;
        synchronized (SAVE_QUEUE) {
            if (SAVE_QUEUE.size() >= 5) {
                diag("save queue full video=" + job.video);
                progressNote("Zen：保存队列已满，稍后再试");
                hideProgressDelayed();
                return;
            }
            SAVE_QUEUE.addLast(job);
            pos = SAVE_QUEUE.size();
        }
        diag("save queued video=" + job.video + " queue=" + pos
                + " saving=" + SAVING.get());
        progressNote(pos > 1 || SAVING.get()
                ? "Zen：已排队保存" + (job.video ? "视频" : "音频")
                        + "（前面还有 " + (pos - 1) + " 个）"
                : "Zen：开始保存" + (job.video ? "视频" : "音频") + "…");
        if (SAVING.compareAndSet(false, true)) {
            new Thread(new Runnable() {
                @Override public void run() { drainSaveQueue(); }
            }, "zen-fb-save").start();
        }
    }

    private static void drainSaveQueue() {
        try {
            while (true) {
                SaveJob job;
                synchronized (SAVE_QUEUE) { job = SAVE_QUEUE.pollFirst(); }
                if (job == null) break;
                progressNote("Zen：保存" + (job.video ? "视频" : "音频")
                        + "中…");
                try {
                    FacebookSave.save(appContext(), job.urls, job.ages,
                        job.hits, job.spans, job.aspect, job.tapYFrac,
                        job.frame, job.frameW, job.frameH,
                        job.boundUrl, job.frame2,
                        job.codecW, job.codecH, job.video);
                    progressNote("✓ " + (job.video ? "视频" : "音频")
                            + "已保存");
                    toast(job.video
                            ? "Zen：视频已保存到 Movies/Facebook"
                            : "Zen：音频已保存到 Music/Facebook");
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
                }, "zen-fb-save").start();
            }
        }
    }

    private static void toast(final String msg) {
        try {
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override public void run() {
                    try {
                        Context ctx = appContext();
                        if (ctx != null) {
                            Toast.makeText(ctx, msg,
                                    Toast.LENGTH_SHORT).show();
                        }
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable ignored) {}
    }

    private static void progressNote(final String text) {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                try {
                    progressGen++;
                    List<View> roots = windowRoots();
                    View host = null;
                    for (int i = roots.size() - 1; i >= 0; i--) {
                        View r = roots.get(i);
                        if (r instanceof ViewGroup
                                && r.isAttachedToWindow()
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
                        progressView.setSingleLine(false); progressView.setMaxLines(2); progressView.setGravity(Gravity.CENTER); progressView.setEllipsize(android.text.TextUtils.TruncateAt.END); // 1.6bug60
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
                    if (host.getWidth() > 0) progressView.setMaxWidth((int) (host.getWidth() * 0.86f)); // 1.6bug60
                    progressView.setText(text);
                    progressView.setVisibility(View.VISIBLE);
                    progressView.bringToFront();
                    if (!(host instanceof FrameLayout)) {
                        final View h = host;
                        progressView.post(new Runnable() {
                            @Override public void run() {
                                if (progressView == null) return;
                                progressView.setX(Math.max(0,
                                        (h.getWidth()
                                            - progressView.getWidth()) / 2f));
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
                } catch (Throwable ignored) {}
            }
        }, 2500);
    }

    private static String collectTexts(View root, int[] budget) {
        StringBuilder sb = new StringBuilder();
        java.util.ArrayDeque<View> stack = new java.util.ArrayDeque<View>();
        stack.push(root);
        int count = 0;
        while (!stack.isEmpty() && budget[0] > 0 && count < 40) {
            View v = stack.pop();
            budget[0]--;
            try {
                CharSequence t = v instanceof TextView
                        ? ((TextView) v).getText() : null;
                if (t == null || t.toString().trim().isEmpty()) {
                    t = v.getContentDescription();
                }
                if (t != null) {
                    String s = t.toString().trim();
                    if (!s.isEmpty() && s.length() <= 60) {
                        if (sb.length() > 0) sb.append('|');
                        sb.append(s);
                        count++;
                    }
                }
            } catch (Throwable ignored) {}
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = g.getChildCount() - 1; i >= 0; i--) {
                    stack.push(g.getChildAt(i));
                }
            }
        }
        return sb.toString();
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
                for (Object v : (List<?>) views) {
                    if (v instanceof View) roots.add((View) v);
                }
            } else if (views instanceof Object[]) {
                for (Object v : (Object[]) views) {
                    if (v instanceof View) roots.add((View) v);
                }
            }
        } catch (Throwable t) {
            logExcThrottled("window roots", t);
        }
        if (roots.isEmpty() && lastActivity != null
                && lastActivity.getWindow() != null) {
            roots.add(lastActivity.getWindow().getDecorView());
        }
        return roots;
    }
}
