package com.zen.douyinaudio;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.view.MotionEvent;
import android.widget.PopupWindow;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileWriter;
import java.lang.reflect.Field;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.Map;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

// TEST (1.3-test4): Douyin share-panel 「帮上热门」 -> 「保存视频」.
// Identity capture: on click we programmatically click the panel's own
// 「分享链接/复制链接」 item and flag pending-video; MainHook's existing
// clipboard hook then routes that link to the video pipeline instead of
// audio. The first clipboard link binds to the pending flag; duplicate
// clipboard events for the SAME link within 60s are ignored, never routed
// to audio (test3 串台: the programmatic copy fired several clipboard
// events, the flag was consumed by the first, the rest saved audio).
// Fail-open everywhere: any error leaves the panel untouched.
// Diag: forwarded to the module process (DiagReceiver), which writes
// Download/ZenDouyinDiag.txt via MediaStore; legacy dual-write kept.
public final class DouyinVideoHook {
    private static final String TAG = "DyVideo: ";
    private static final String TARGET = "帮上热门";
    private static final String NEW_LABEL = "保存视频";
    private static volatile long pendingVideoUntil = 0;
    // Link bound to the last 保存视频 click + suppression window end.
    private static volatile String videoLink;
    private static volatile long videoLinkUntil = 0;
    public static final int ROUTE_AUDIO = 0;
    public static final int ROUTE_VIDEO = 1;
    public static final int ROUTE_IGNORE = 2;
    // Diag lines produced before an app context exists; flushed on capture
    // so Download/ZenDouyinDiag.txt is created as soon as Douyin opens.
    private static final java.util.List<String> diagQueue =
            new ArrayList<String>();
    private static final Set<Integer> diagPanels = new HashSet<Integer>();
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static volatile Context appCtx;
    private static volatile boolean pollStarted;
    private static volatile int foregroundActivities;
    private static volatile boolean sawResume;
    private static final Set<String> diagSeenTexts = new HashSet<String>();
    private static final Set<String> diagSeenWindows = new HashSet<String>();
    // Root decor -> replaced anchor; poll skips window while anchor intact.
    private static final Map<View, View> replacedRoots =
            new WeakHashMap<View, View>();

    private DouyinVideoHook() {
    }

    // Route one clipboard Douyin link. Synchronized: the three clipboard
    // hook paths can fire near-simultaneously for one copy action.
    public static synchronized int routeClipboard(String url) {
        long now = System.currentTimeMillis();
        if (url != null && url.equals(videoLink) && now < videoLinkUntil) {
            diag("duplicate clipboard event for video link ignored: " + url);
            return ROUTE_IGNORE;
        }
        if (now < pendingVideoUntil) {
            pendingVideoUntil = 0;
            videoLink = url;
            videoLinkUntil = now + 60000;
            diag("pending-video bound to link, audio suppressed 60s: " + url);
            return ROUTE_VIDEO;
        }
        if (videoLink != null && now >= videoLinkUntil) videoLink = null;
        return ROUTE_AUDIO;
    }

    private static void captureContext(Context ctx) {
        if (ctx == null) return;
        boolean first = appCtx == null;
        appCtx = ctx;
        if (first) {
            java.util.List<String> queued;
            synchronized (diagQueue) {
                queued = new ArrayList<String>(diagQueue);
                diagQueue.clear();
            }
            for (String line : queued) DouyinDiag.send(ctx, line);
            DouyinDiag.send(ctx, "diag file init (test4): hook loaded, "
                    + "this file is Download/ZenDouyinDiag.txt");
        }
    }

    public static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        // Panel may be Dialog / PopupWindow / in-activity bottom sheet.
        // TextView.setText catches all three (creation + RecyclerView recycle).
        try {
            XposedBridge.hookAllMethods(TextView.class, "setText", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length == 0) return;
                        String s;
                        if (param.args[0] instanceof CharSequence) {
                            s = param.args[0].toString().trim();
                        } else if (param.args[0] instanceof Integer) {
                            try { s = ((TextView) param.thisObject).getResources()
                                    .getString((Integer) param.args[0]).trim(); }
                            catch (Throwable e) { return; }
                        } else return;
                        final TextView tv = (TextView) param.thisObject;
                        if (isPanelMarker(s)) {
                            scheduleScan(tv);
                        } else if (Boolean.TRUE.equals(tv.getTag(0x7a650001))) {
                            // Recycled away from our item: restore original click.
                            restoreCell(tv);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.log(TAG + "hooked TextView.setText");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "setText hook failed: " + t);
        }
        try {
            XposedHelpers.findAndHookMethod(android.app.Dialog.class, "show",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                android.app.Dialog d = (android.app.Dialog) param.thisObject;
                                if (d.getWindow() != null)
                                    scheduleScan(d.getWindow().getDecorView());
                            } catch (Throwable ignored) {
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "dialog hook failed: " + t);
        }
        // Context capture for diag dual-write.
        try {
            XposedHelpers.findAndHookMethod(Application.class, "onCreate", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    captureContext((Context) param.thisObject);
                    diag("app context captured");
                    startPolling();
                }
            });
        } catch (Throwable t) { XposedBridge.log(TAG + "app hook failed: " + t); }
        // Activity decor scan (in-activity bottom sheet panel) + fg tracking.
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try { Activity a = (Activity) param.thisObject;
                        sawResume = true;
                        foregroundActivities++;
                        captureContext(a.getApplicationContext());
                        startPolling();
                        scheduleScan(a.getWindow().getDecorView());
                    } catch (Throwable ignored) {}
                }
            });
            XposedHelpers.findAndHookMethod(Activity.class, "onPause", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    if (foregroundActivities > 0) foregroundActivities--;
                }
            });
        } catch (Throwable t) { XposedBridge.log(TAG + "activity hook failed: " + t); }
        // contentDescription may carry the label instead of text.
        try {
            XposedHelpers.findAndHookMethod(View.class, "setContentDescription",
                    CharSequence.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (param.args[0] == null) return;
                                if (isPanelMarker(param.args[0].toString().trim()))
                                    scheduleScan((View) param.thisObject);
                            } catch (Throwable ignored) {}
                        }
                    });
        } catch (Throwable t) { XposedBridge.log(TAG + "cd hook failed: " + t); }
        // Views added after panel opens (lazy/RecyclerView bind).
        try {
            XposedBridge.hookAllMethods(ViewGroup.class, "addView", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length == 0
                                || !(param.args[0] instanceof View)) return;
                        View child = (View) param.args[0];
                        if (subtreeHasMarker(child, 60)) scheduleScan(child);
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable t) { XposedBridge.log(TAG + "addView hook failed: " + t); }
        // TextViews created with attrs text (no setText call seen).
        try {
            XposedBridge.hookAllConstructors(TextView.class, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        final TextView tv = (TextView) param.thisObject;
                        UI.postDelayed(new Runnable() {
                            @Override public void run() {
                                try {
                                    if (isPanelMarker(textOf(tv))
                                            || isPanelMarker(descOf(tv)))
                                        scheduleScan(tv);
                                } catch (Throwable ignored) {}
                            }
                        }, 300);
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable t) { XposedBridge.log(TAG + "tv ctor hook failed: " + t); }
        // PopupWindow panel.
        try {
            XC_MethodHook pw = new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try { PopupWindow w = (PopupWindow) param.thisObject;
                        scheduleScan(w.getContentView());
                    } catch (Throwable ignored) {}
                }
            };
            XposedBridge.hookAllMethods(PopupWindow.class, "showAtLocation", pw);
            XposedBridge.hookAllMethods(PopupWindow.class, "showAsDropDown", pw);
        } catch (Throwable t) { XposedBridge.log(TAG + "popup hook failed: " + t); }
        startPolling();
        diag("init ok hooks installed");
    }

    private static boolean isPanelMarker(String s) {
        if (s == null || s.length() == 0) return false;
        return s.contains("热门") || s.contains("分享给")
                || s.contains("复制链接") || s.contains("分享链接");
    }

    private static String descOf(View v) {
        try {
            CharSequence cd = v.getContentDescription();
            return cd == null ? "" : cd.toString().trim();
        } catch (Throwable t) { return ""; }
    }

    private static boolean subtreeHasMarker(View v, int budget) {
        if (v == null || budget <= 0) return false;
        if (v instanceof TextView && isPanelMarker(textOf((TextView) v))) return true;
        if (isPanelMarker(descOf(v))) return true;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            int n = Math.min(g.getChildCount(), budget);
            for (int i = 0; i < n; i++)
                if (subtreeHasMarker(g.getChildAt(i), budget - 1)) return true;
        }
        return false;
    }

    // Poll all window decor views every 500ms while foreground. This is
    // the safety net: test2's event hooks never saw the panel at all.
    private static void startPolling() {
        if (pollStarted) return;
        pollStarted = true;
        UI.postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    // Scan when an activity is resumed; if resume was
                    // never observed (hook issue), still scan.
                    if (foregroundActivities > 0 || !sawResume) pollWindows();
                } catch (Throwable t) {
                    XposedBridge.log(TAG + "poll error: " + t);
                }
                UI.postDelayed(this, 500);
            }
        }, 500);
        diag("polling started");
    }

    private static List<View> windowRoots() {
        List<View> out = new ArrayList<View>();
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            Object inst = XposedHelpers.callStaticMethod(wmg, "getInstance");
            Field vf = wmg.getDeclaredField("mViews");
            vf.setAccessible(true);
            Object views = vf.get(inst);
            if (views instanceof List) {
                for (Object o : (List<?>) views)
                    if (o instanceof View) out.add((View) o);
            } else if (views instanceof Object[]) {
                for (Object o : (Object[]) views)
                    if (o instanceof View) out.add((View) o);
            }
        } catch (Throwable t) {
            synchronized (diagSeenWindows) {
                if (diagSeenWindows.add("wmg-fail"))
                    diag("WindowManagerGlobal mViews failed: " + t);
            }
        }
        return out;
    }

    private static void pollWindows() {
        for (View root : windowRoots()) {
            try {
                synchronized (replacedRoots) {
                    View anchor = replacedRoots.get(root);
                    if (anchor != null) {
                        boolean intact = anchor.isAttachedToWindow()
                                && Boolean.TRUE.equals(anchor.getTag(0x7a650001));
                        if (intact) continue; // done with this window
                        replacedRoots.remove(root); // recycled/reopened
                    }
                }
                scanPanel(root);
            } catch (Throwable t) {
                XposedBridge.log(TAG + "poll scan error: " + t);
            }
        }
    }

    private static void scheduleScan(final View anchor) {
        if (anchor == null) return;
        for (final long delay : new long[]{0, 300, 800}) {
            UI.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        View root = anchor.getRootView();
                        if (root != null) scanPanel(root);
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "scan error: " + t);
                    }
                }
            }, delay);
        }
    }

    private static void collectTextViews(View v, List<TextView> out) {
        if (v == null) return;
        if (v instanceof TextView) out.add((TextView) v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectTextViews(g.getChildAt(i), out);
        }
    }

    private static String textOf(TextView tv) {
        CharSequence cs = tv.getText();
        return cs == null ? "" : cs.toString().trim();
    }

    private static void collectViews(View v, List<View> out, int budget) {
        if (v == null || out.size() >= budget) return;
        out.add(v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount() && out.size() < budget; i++)
                collectViews(g.getChildAt(i), out, budget);
        }
    }

    private static void scanPanel(View root) {
        if (root == null) return;
        List<View> views = new ArrayList<View>();
        collectViews(root, views, 3000);
        boolean panelLike = false;
        View target = null;
        List<String> texts = new ArrayList<String>();
        for (View v : views) {
            String t = v instanceof TextView ? textOf((TextView) v) : "";
            String d = descOf(v);
            if (t.length() > 0) texts.add(t);
            if (d.length() > 0 && !d.equals(t)) texts.add("cd:" + d);
            if (isPanelMarker(t) || isPanelMarker(d)
                    || t.contains("转发到日常") || t.contains("建群分享"))
                panelLike = true;
            // Replace only the real 帮上热门 entry, not any 热门 label.
            if (t.contains(TARGET) || d.contains(TARGET)) target = v;
            if (target == null && NEW_LABEL.equals(t)
                    && Boolean.TRUE.equals(v.getTag(0x7a650001))) target = v;
        }
        if (!panelLike && target == null) return;
        // Diag: every distinct text in panel-like windows, once each,
        // batched per scan, so a miss shows exactly what was on screen.
        StringBuilder fresh = new StringBuilder();
        synchronized (diagSeenTexts) {
            for (String t : texts) {
                String key = t.length() > 80 ? t.substring(0, 80) : t;
                if (diagSeenTexts.size() < 800 && diagSeenTexts.add(key)) {
                    if (fresh.length() < 900) fresh.append(key).append('|');
                }
            }
        }
        String winSig = root.getClass().getName() + "@"
                + System.identityHashCode(root);
        synchronized (diagSeenWindows) {
            if (diagSeenWindows.add(winSig))
                diag("panel-like window " + winSig + " views=" + views.size()
                        + " target=" + (target != null));
        }
        if (fresh.length() > 0) diag("panel texts new: " + fresh);
        int key = System.identityHashCode(root);
        synchronized (diagPanels) {
            if (diagPanels.add(key)) {
                diag("panel seen target=" + (target != null));
                if (diagPanels.size() > 50) diagPanels.clear();
            }
        }
        if (target == null) return;
        if (Boolean.TRUE.equals(target.getTag(0x7a650001))) {
            synchronized (replacedRoots) { replacedRoots.put(root, target); }
            return;
        }
        applyReplacement(target, root);
    }

    private static View clickableAncestor(View v) {
        View cur = v;
        for (int i = 0; i < 6 && cur != null; i++) {
            if (cur.isClickable() || getClickListener(cur) != null) return cur;
            cur = cur.getParent() instanceof View ? (View) cur.getParent() : null;
        }
        // Fall back to the label's parent cell (icon+label container).
        return v.getParent() instanceof View ? (View) v.getParent() : v;
    }

    private static View.OnClickListener getClickListener(View v) {
        try {
            Field f = View.class.getDeclaredField("mListenerInfo");
            f.setAccessible(true);
            Object info = f.get(v);
            if (info == null) return null;
            Field lf = info.getClass().getDeclaredField("mOnClickListener");
            lf.setAccessible(true);
            Object l = lf.get(info);
            return l instanceof View.OnClickListener ? (View.OnClickListener) l : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void applyReplacement(final View label, View root) {
        try {
            final View cell = clickableAncestor(label);
            if (label.getTag(0x7a650002) == null) {
                label.setTag(0x7a650002, getClickListener(cell));
                label.setTag(0x7a650003, cell);
            }
            label.setTag(0x7a650001, Boolean.TRUE);
            if (label instanceof TextView) {
                // setText re-enters our hook with 保存视频: no-op there.
                ((TextView) label).setText(NEW_LABEL);
            } else {
                label.setContentDescription(NEW_LABEL);
                List<TextView> inner = new ArrayList<TextView>();
                collectTextViews(label, inner);
                for (TextView tv : inner)
                    if (textOf(tv).contains(TARGET)) tv.setText(NEW_LABEL);
            }
            View.OnClickListener click = new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onSaveVideoClick(label);
                }
            };
            cell.setClickable(true);
            label.setClickable(true);
            cell.setOnClickListener(click);
            label.setOnClickListener(click);
            // Consume touch so a parent RecyclerView/adapter item-click
            // cannot fire the original 帮上热门 action.
            View.OnTouchListener touch = new View.OnTouchListener() {
                @Override public boolean onTouch(View v, MotionEvent e) {
                    if (e.getAction() == MotionEvent.ACTION_UP) onSaveVideoClick(label);
                    return true;
                }
            };
            cell.setOnTouchListener(touch);
            label.setOnTouchListener(touch);
            synchronized (replacedRoots) {
                if (root != null) replacedRoots.put(root, label);
            }
            diag("replaced 帮上热门 anchor=" + label.getClass().getName()
                    + " cell=" + cell.getClass().getName());
        } catch (Throwable t) {
            diag("replace failed: " + t);
            XposedBridge.log(TAG + "replace failed: " + t);
        }
    }

    private static void restoreCell(View label) {
        try {
            Object cellObj = label.getTag(0x7a650003);
            Object orig = label.getTag(0x7a650002);
            if (cellObj instanceof View) {
                ((View) cellObj).setOnClickListener(
                        orig instanceof View.OnClickListener
                                ? (View.OnClickListener) orig : null);
            }
            label.setOnClickListener(null);
            label.setOnTouchListener(null);
            if (cellObj instanceof View) ((View) cellObj).setOnTouchListener(null);
            label.setTag(0x7a650001, Boolean.FALSE);
            label.setTag(0x7a650002, null);
            label.setTag(0x7a650003, null);
            diag("restored recycled cell");
        } catch (Throwable ignored) {
        }
    }

    private static volatile long lastClickAt;
    private static void onSaveVideoClick(final View label) {
        long now = System.currentTimeMillis();
        if (now - lastClickAt < 1500) return;
        lastClickAt = now;
        try {
            Context ctx = label.getContext();
            View root = label.getRootView();
            diag("保存视频 clicked");
            if (clickCopyLink(root)) return;
            // Copy item may be off-screen right in the horizontal row:
            // scroll scrollable ancestors and retry once.
            scrollRowRight(label);
            UI.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (!clickCopyLink(label.getRootView())) {
                            diag("copy-link item NOT found after scroll");
                            toast(label.getContext(),
                                    "Zen：没找到分享链接");
                        }
                    } catch (Throwable t) {
                        diag("retry click error: " + t);
                    }
                }
            }, 450);
            toast(ctx, "Zen：正在保存视频…");
        } catch (Throwable t) {
            diag("click handler error: " + t);
        }
    }

    private static boolean clickCopyLink(View root) {
        if (root == null) return false;
        List<View> tvs = new ArrayList<View>();
        collectViews(root, tvs, 3000);
        StringBuilder texts = new StringBuilder();
        for (View tv : tvs) {
            String s = tv instanceof TextView ? textOf((TextView) tv) : descOf(tv);
            if (s.length() > 0 && texts.length() < 600) texts.append(s).append('|');
            if ("分享链接".equals(s) || "复制链接".equals(s)) {
                View cell = clickableAncestor(tv);
                pendingVideoUntil = System.currentTimeMillis() + 10000;
                boolean ok = cell.performClick();
                if (!ok) ok = tv.performClick();
                diag("copy-link clicked label=" + s + " performClick=" + ok);
                if (!ok) {
                    pendingVideoUntil = 0;
                    diag("copy-link performClick failed, pending-video cleared");
                }
                return ok;
            }
        }
        diag("copy-link not in tree texts=" + texts);
        return false;
    }

    private static void scrollRowRight(View v) {
        View cur = v;
        for (int i = 0; i < 8 && cur != null; i++) {
            try {
                if (cur.canScrollHorizontally(1)) {
                    cur.scrollBy(cur.getWidth() / 2, 0);
                    diag("scrolled " + cur.getClass().getName());
                    return;
                }
            } catch (Throwable ignored) {
            }
            cur = cur.getParent() instanceof View ? (View) cur.getParent() : null;
        }
    }

    public static void diagUrl(String url) {
        diag("captured video link: " + url);
    }

    static void diag(final String msg) {
        XposedBridge.log(TAG + msg);
        Context c0 = appCtx;
        if (c0 != null) {
            DouyinDiag.send(c0, msg);
        } else {
            synchronized (diagQueue) {
                if (diagQueue.size() < 200) diagQueue.add(msg);
            }
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                String line = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
                        .format(new Date()) + " " + msg + "\n";
                // 1) Public Download (may fail under scoped storage).
                try {
                    File dir = Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS);
                    FileWriter w = new FileWriter(new File(dir, "ZenDouyinDiag.txt"), true);
                    w.write(line); w.close();
                } catch (Throwable t) {
                    XposedBridge.log(TAG + "diag Download write failed: " + t);
                }
                // 2) App-specific external dir (always writable by Douyin):
                // Android/data/com.ss.android.ugc.aweme/files/ZenDouyinDiag.txt
                try {
                    Context c = appCtx;
                    if (c != null) {
                        File d2 = c.getExternalFilesDir(null);
                        if (d2 != null) {
                            FileWriter w2 = new FileWriter(
                                    new File(d2, "ZenDouyinDiag.txt"), true);
                            w2.write(line); w2.close();
                        }
                    }
                } catch (Throwable t) {
                    XposedBridge.log(TAG + "diag appdir write failed: " + t);
                }
            }
        }).start();
    }

    private static void toast(final Context ctx, final String msg) {
        UI.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) {
                }
            }
        });
    }
}
