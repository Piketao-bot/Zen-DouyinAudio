package com.zen.douyinaudio;

import android.app.Activity;
import android.app.Dialog;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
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
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

// Formal Xiaohongshu feature hook (v3.0), fully isolated from Douyin code:
// MainHook dispatches here only for com.xingin.xhs, everything is wrapped in
// try/catch, and all work runs inside the XHS process.
//
// What diagnostics proved (2026-12-06, XHS 9.57.0):
// - In-app progressive .mp4 streams under /stream/79/ are standard codecs
//   (HEVC/H.264) with NO watermark. DASH .m4s segments and /stream/1/ mp4s
//   use Xiaohongshu's encrypted "rvc1" format and are unusable as files.
// - The current note id is tracked from note_id= params of video_played /
//   get_danmaku / videofeed requests; streams are matched to the note by
//   capture-time proximity.
// - The share panel is a PopupWindow whose items load late; we scan the
//   decor view for the panel container (identified by its 复制链接 item)
//   and append a Zen button row: 无水印下载 / 保存音频.
public final class XhsHook {
    private static final String TAG = "ZenXhs: ";
    private static final String ROW_TAG = "zen_xhs_row";
    private static final Pattern NOTE_ID_RE = Pattern.compile("note_id=([0-9a-f]{24})");
    private static final Pattern SEG_RE = Pattern.compile("(01e[0-9a-f]{28,40})");
    private static final long MATCH_WINDOW_MS = 180000;

    private static volatile Activity lastActivity;
    private static volatile String currentNoteId;
    private static volatile long currentNoteAt;
    private static volatile boolean injectToastShown = false;

    private static final class Cand {
        String url;
        final long at;
        final boolean clean79;
        final String seg;

        Cand(String url, long at, boolean clean79, String seg) {
            this.url = url;
            this.at = at;
            this.clean79 = clean79;
            this.seg = seg;
        }
    }

    private static final List<Cand> cands = new ArrayList<>();
    private static final List<Cand> playerHits = new ArrayList<>();

    private XhsHook() {
    }

    public static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!lpparam.packageName.equals(lpparam.processName)) return;
        XposedBridge.log(TAG + "loaded into " + lpparam.processName);
        hookUrlConstructor();
        hookOkHttp(lpparam.classLoader);
        hookActivityResume();
        hookDialogShow();
        hookPopupShow();
        hookFragmentResume(lpparam.classLoader);
    }

    // ---------- logging (lite, same file as diagnostics) ----------

    private static void log(String line) {
        XposedBridge.log(TAG + line);
        String stamped = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date())
                + " [formal] " + line + "\n";
        try {
            File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            FileWriter w = new FileWriter(new File(dir, "ZenXhsDiag.txt"), true);
            w.write(stamped);
            w.close();
        } catch (Throwable ignored) {
        }
        try {
            Context c = lastActivity;
            if (c != null) {
                File d2 = c.getExternalFilesDir(null);
                if (d2 != null) {
                    FileWriter w2 = new FileWriter(new File(d2, "ZenXhsDiag.txt"), true);
                    w2.write(stamped);
                    w2.close();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void dumpPool(String noteId) {
        try {
            long now = System.currentTimeMillis();
            synchronized (cands) {
                int n = 0;
                for (Cand c : cands) {
                    if (now - c.at > 300000) continue;
                    if (++n > 40) break;
                    log("pool seg=" + c.seg + " score=" + prefixScore(c.seg, noteId)
                            + " clean=" + c.clean79 + " age=" + ((now - c.at) / 1000) + "s");
                }
                log("pool total=" + n + " note=" + noteId);
            }
        } catch (Throwable t) {
            log("dumpPool failed: " + t);
        }
    }

    private static void toast(final String msg) {
        final Context ctx = lastActivity;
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

    // ---------- save-progress overlay (live ETA text) ----------

    private static volatile View lastPanelWindow;
    private static TextView progressView;

    private static View progressHost() {
        try {
            if (lastPanelWindow != null && lastPanelWindow.isAttachedToWindow()
                    && lastPanelWindow instanceof ViewGroup) {
                return lastPanelWindow;
            }
            Activity a = lastActivity;
            if (a != null && a.getWindow() != null) return a.getWindow().getDecorView();
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void showProgress(final String text) {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    View host = progressHost();
                    if (host == null) return;
                    Activity a = lastActivity;
                    if (a == null) return;
                    if (progressView == null) {
                        progressView = new TextView(a);
                        progressView.setTextColor(Color.WHITE);
                        progressView.setTextSize(13);
                        progressView.setPadding(dp(a, 14), dp(a, 8), dp(a, 14), dp(a, 8));
                        android.graphics.drawable.GradientDrawable bg =
                                new android.graphics.drawable.GradientDrawable();
                        bg.setColor(0xCC222222);
                        bg.setCornerRadius(dp(a, 16));
                        progressView.setBackground(bg);
                    }
                    if (progressView.getParent() != null) {
                        ((ViewGroup) progressView.getParent()).removeView(progressView);
                    }
                    android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
                    lp.bottomMargin = dp(a, 96);
                    ((ViewGroup) host).addView(progressView, lp);
                    progressView.setText(text);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private static void updateProgress(final String text) {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (progressView == null) {
                        showProgress(text);
                        return;
                    }
                    if (progressView.getParent() == null) {
                        View host = progressHost();
                        if (host == null) return;
                        Activity a = lastActivity;
                        if (a == null) return;
                        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
                        lp.bottomMargin = dp(a, 96);
                        ((ViewGroup) host).addView(progressView, lp);
                    }
                    progressView.setText(text);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private static void hideProgress() {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (progressView != null && progressView.getParent() != null) {
                        ((ViewGroup) progressView.getParent()).removeView(progressView);
                    }
                    progressView = null;
                } catch (Throwable ignored) {
                }
            }
        });
    }

    // ---------- URL capture / note tracking ----------

    private static void onUrl(String url) {
        if (url == null) return;
        try {
            Matcher m = NOTE_ID_RE.matcher(url);
            if (m.find() && (url.contains("video_played") || url.contains("get_danmaku") || url.contains("videofeed"))) {
                String id = m.group(1);
                if (!id.equals(currentNoteId)) {
                    currentNoteId = id;
                    currentNoteAt = System.currentTimeMillis();
                    log("note now " + id);
                }
            }
            String low = url.toLowerCase(Locale.US);
            if (low.contains(".mp4") && low.contains("/stream/")) {
                boolean clean = low.contains("/stream/79/");
                Matcher sm = SEG_RE.matcher(url);
                String seg = sm.find() ? sm.group(1) : null;
                Cand added = null;
                synchronized (cands) {
                    for (Cand c : cands) {
                        if (c.url.equals(url)) return;
                        if (seg != null && seg.equals(c.seg)) {
                            c.url = url; // same file, fresher signature
                            return;
                        }
                    }
                    added = new Cand(url, System.currentTimeMillis(), clean, seg);
                    cands.add(added);
                    while (cands.size() > 60) cands.remove(0);
                }
                log("cand clean79=" + clean + " " + url);
            }
        } catch (Throwable ignored) {
        }
    }

    private static volatile String pickFailReason = "none";
    private static final java.util.concurrent.atomic.AtomicBoolean SAVING =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private static List<String> pickCandidatesBlocking(boolean audioOnly) {
        long deadline = System.currentTimeMillis() + 3500;
        while (true) {
            List<String> srcs = pickList(audioOnly);
            if (!srcs.isEmpty()) return srcs;
            if ("encrypted".equals(pickFailReason)) return srcs;
            if (System.currentTimeMillis() >= deadline) return srcs;
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                return srcs;
            }
        }
    }

    private static int prefixScore(String seg, String noteId) {
        if (seg == null || noteId == null || noteId.length() < 8) return 0;
        String key = seg.substring(3); // strip "01e"
        String id = noteId.substring(1);
        int n = Math.min(key.length(), id.length());
        int i = 0;
        while (i < n && key.charAt(i) == id.charAt(i)) i++;
        return i;
    }

    private static int renditionOf(String url) {
        try {
            int u = url.lastIndexOf('_');
            int d = url.indexOf(".mp4", u);
            if (u > 0 && d > u) return Integer.parseInt(url.substring(u + 1, d));
        } catch (Throwable ignored) {
        }
        return 0;
    }

    // The note's stream family, best first. A family can hold a combined
    // file, an audio-only file and an encrypted file side by side, so the
    // caller tries candidates in order until one fits the request.
    private static List<String> pickList(boolean audioOnly) {
        final String noteId = currentNoteId;
        long now = System.currentTimeMillis();
        synchronized (cands) {
            List<Cand> scored = new ArrayList<>();
            int top = 0;
            for (Cand c : cands) {
                if (now - c.at > 300000) continue;
                int sc = prefixScore(c.seg, noteId);
                top = Math.max(top, sc);
                if (sc >= 4) scored.add(c);
            }
            List<String> out = new ArrayList<>();
            if (scored.isEmpty()) {
                pickFailReason = "none(topScore=" + top + ")";
                return out;
            }
            scored.sort(new java.util.Comparator<Cand>() {
                @Override
                public int compare(Cand x, Cand y) {
                    int sx = prefixScore(x.seg, noteId);
                    int sy = prefixScore(y.seg, noteId);
                    if (sx != sy) return sy - sx;
                    if (x.clean79 != y.clean79) return x.clean79 ? -1 : 1;
                    int rx = renditionOf(x.url);
                    int ry = renditionOf(y.url);
                    if (rx != ry) return ry - rx;
                    return (int) (y.at - x.at);
                }
            });
            if (!audioOnly) {
                boolean anyClean = false;
                for (Cand c : scored) {
                    if (c.clean79) {
                        anyClean = true;
                        break;
                    }
                }
                if (!anyClean) {
                    pickFailReason = "encrypted";
                    return out;
                }
                for (Cand c : scored) {
                    if (c.clean79) out.add(c.url);
                }
            } else {
                for (Cand c : scored) out.add(c.url);
            }
            while (out.size() > 3) out.remove(out.size() - 1);
            log("pick list audio=" + audioOnly + " n=" + out.size());
            return out;
        }
    }

    private static void hookUrlConstructor() {
        try {
            XposedBridge.hookAllConstructors(URL.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.thisObject != null) onUrl(param.thisObject.toString());
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            log("URL hook failed: " + t);
        }
    }

    private static void hookOkHttp(ClassLoader cl) {
        try {
            Class<?> client = Class.forName("okhttp3.OkHttpClient", false, cl);
            XposedBridge.hookAllMethods(client, "newCall", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args == null || param.args.length == 0 || param.args[0] == null) return;
                        Method urlMethod = param.args[0].getClass().getMethod("url");
                        Object httpUrl = urlMethod.invoke(param.args[0]);
                        if (httpUrl != null) onUrl(httpUrl.toString());
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            log("OkHttp hook failed: " + t);
        }
    }

    // ---------- share-panel button injection ----------

    private static void onPlayerUrl(String url) {
        if (url == null) return;
        String low = url.toLowerCase(Locale.US);
        if (!low.contains("/stream/")) return;
        if (!low.contains(".mp4") && !low.contains(".m4s")) return;
        synchronized (playerHits) {
            if (!playerHits.isEmpty() && playerHits.get(playerHits.size() - 1).url.equals(url)) return;
            playerHits.add(new Cand(url, System.currentTimeMillis(), low.contains("/stream/79/"), null));
            while (playerHits.size() > 30) playerHits.remove(0);
        }
        log("player hit clean79=" + low.contains("/stream/79/") + " " + url);
    }

    // The player's own data source is the ground truth for "what is on
    // screen now" — URL guessing from the candidate pool mixed up notes.
    private static void hookPlayer(ClassLoader cl) {
        String[] dataSpecNames = {
                "com.google.android.exoplayer2.upstream.DataSpec",
                "androidx.media3.datasource.DataSpec"};
        for (String name : dataSpecNames) {
            try {
                Class<?> c = Class.forName(name, false, cl);
                XposedBridge.hookAllConstructors(c, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            Object uri = param.thisObject.getClass().getField("uri").get(param.thisObject);
                            if (uri != null) onPlayerUrl(uri.toString());
                        } catch (Throwable ignored) {
                        }
                    }
                });
                log("hooked DataSpec: " + name);
            } catch (Throwable ignored) {
            }
        }
        try {
            XposedBridge.hookAllMethods(android.media.MediaPlayer.class, "setDataSource", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        for (Object a : param.args) {
                            if (a instanceof String) onPlayerUrl((String) a);
                            else if (a instanceof android.net.Uri) onPlayerUrl(a.toString());
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static void hookActivityResume() {
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        lastActivity = (Activity) param.thisObject;
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            log("Activity hook failed: " + t);
        }
    }

    private static boolean blockToastShown = false;

    // The screenshot-share sheet (截屏分享至) is dismissed on sight,
    // the same treatment Douyin's copy-success sheet gets.
    private static boolean isScreenshotSheet(View root) {
        return treeHasText(root, "截屏分享至") || treeHasText(root, "复制口令");
    }

    private static boolean updateToastShown = false;

    // In-app update prompts are dismissed on sight too, so the app stays
    // on the version this module was built for. Strong phrases only, to
    // avoid false positives (e.g. VIP "升级会员" dialogs must survive).
    private static boolean isUpdatePrompt(View root) {
        if (treeHasText(root, "发现新版本") || treeHasText(root, "立即更新")
                || treeHasText(root, "立即升级") || treeHasText(root, "马上更新")
                || treeHasText(root, "Update Now") || treeHasText(root, "New Version")) {
            return true;
        }
        return treeHasText(root, "新版本") && treeHasText(root, "更新");
    }

    private static void scheduleBlockChecks(final View root, final Runnable dismiss) {
        if (root == null) return;
        Runnable check = new Runnable() {
            @Override
            public void run() {
                try {
                    if (isScreenshotSheet(root)) {
                        dismiss.run();
                        log("screenshot-share popup dismissed");
                        if (!blockToastShown) {
                            blockToastShown = true;
                            toast("Zen已屏蔽截屏分享弹窗");
                        }
                    } else if (isUpdatePrompt(root)) {
                        dismiss.run();
                        log("update prompt dismissed");
                        if (!updateToastShown) {
                            updateToastShown = true;
                            toast("Zen：已屏蔽小红书更新提示");
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        };
        check.run(); // synchronous: may beat the first drawn frame
        Handler h = new Handler(Looper.getMainLooper());
        long[] delays = {60, 160, 400, 900};
        for (long d : delays) h.postDelayed(check, d);
    }

    private static void hookDialogShow() {
        try {
            XposedBridge.hookAllMethods(Dialog.class, "show", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        final Dialog d = (Dialog) param.thisObject;
                        if (d.getWindow() != null) {
                            scheduleScans(d.getWindow().getDecorView(), "dialog");
                            scheduleBlockChecks(d.getWindow().getDecorView(), new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        d.dismiss();
                                    } catch (Throwable ignored) {
                                    }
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

    private static void hookPopupShow() {
        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    final PopupWindow pw = (PopupWindow) param.thisObject;
                    View content = pw.getContentView();
                    if (content != null) {
                        scheduleScans(topmost(content), "popup");
                        scheduleBlockChecks(topmost(content), new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    pw.dismiss();
                                } catch (Throwable ignored) {
                                }
                            }
                        });
                    }
                } catch (Throwable ignored) {
                }
            }
        };
        try {
            XposedBridge.hookAllMethods(PopupWindow.class, "showAtLocation", hook);
            XposedBridge.hookAllMethods(PopupWindow.class, "showAsDropDown", hook);
        } catch (Throwable ignored) {
        }
    }

    private static View topmost(View v) {
        View cur = v;
        while (cur.getParent() instanceof View) cur = (View) cur.getParent();
        return cur;
    }

    private static void scheduleScans(final View root, final String origin) {
        if (root == null) return;
        Handler h = new Handler(Looper.getMainLooper());
        long[] delays = {400, 1000, 2000};
        for (long d : delays) {
            h.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        tryInject(root, origin);
                    } catch (Throwable ignored) {
                    }
                }
            }, d);
        }
    }

    private static void hookFragmentResume(ClassLoader cl) {
        String[] names = {"androidx.fragment.app.Fragment", "android.app.Fragment"};
        for (String name : names) {
            try {
                Class<?> c = Class.forName(name, false, cl);
                XposedBridge.hookAllMethods(c, "onResume", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        scheduleInjectScans();
                    }
                });
                log("hooked fragment onResume: " + name);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void scheduleInjectScans() {
        final Activity a = lastActivity;
        if (a == null || a.getWindow() == null) return;
        scheduleScans(a.getWindow().getDecorView(), "decor");
    }

    private static boolean treeHasText(View v, String needle) {
        if (v == null) return false;
        if (v instanceof TextView) {
            CharSequence t = ((TextView) v).getText();
            if (t != null && t.toString().contains(needle)) return true;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                if (treeHasText(g.getChildAt(i), needle)) return true;
            }
        }
        return false;
    }

    private static boolean isPanelRoot(ViewGroup g) {
        if (g.getHeight() < 150) return false;
        return treeHasText(g, "复制链接") || treeHasText(g, "微信") || treeHasText(g, "朋友圈");
    }

    private static View findPanelRoot(View v, int depth) {
        if (v == null || depth > 16) return null;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findPanelRoot(g.getChildAt(i), depth + 1);
                if (r != null) return r;
            }
            if (isPanelRoot(g)) return g;
        }
        return null;
    }

    private static boolean treeHasTag(View v, String tag) {
        if (v == null) return false;
        Object t = v.getTag();
        if (t != null && tag.equals(t.toString())) return true;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                if (treeHasTag(g.getChildAt(i), tag)) return true;
            }
        }
        return false;
    }

    private static void collectTexts(View v, StringBuilder sb, int[] count) {
        if (v == null || count[0] > 14) return;
        if (v instanceof TextView) {
            CharSequence t = ((TextView) v).getText();
            if (t != null && t.length() > 0) {
                if (sb.length() > 0) sb.append(" | ");
                sb.append(t.toString().replace("\n", " "));
                count[0]++;
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectTexts(g.getChildAt(i), sb, count);
        }
    }

    private static long lastFailLogAt = 0;

    private static View findTextView(View v, String needle) {
        if (v == null) return null;
        if (v instanceof TextView) {
            CharSequence t = ((TextView) v).getText();
            if (t != null && t.toString().contains(needle)) return v;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findTextView(g.getChildAt(i), needle);
                if (r != null) return r;
            }
        }
        return null;
    }

    // The share-targets row: deepest group holding both 微信好友 and 朋友圈.
    private static ViewGroup findTargetsRow(View v, int depth) {
        if (v == null || depth > 16) return null;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                ViewGroup r = findTargetsRow(g.getChildAt(i), depth + 1);
                if (r != null) return r;
            }
            if (treeHasText(g, "微信好友") && treeHasText(g, "朋友圈")) return g;
        }
        return null;
    }

    // Direct child of row whose subtree contains the needle text.
    private static View itemChild(ViewGroup row, String needle) {
        for (int i = 0; i < row.getChildCount(); i++) {
            View c = row.getChildAt(i);
            if (findTextView(c, needle) != null) return c;
        }
        return null;
    }

    private static int drawableColor(Drawable bg) {
        if (bg == null) return -1;
        if (bg instanceof ColorDrawable) return ((ColorDrawable) bg).getColor();
        try {
            Object csl = bg.getClass().getMethod("getColor").invoke(bg);
            if (csl instanceof android.content.res.ColorStateList) {
                return ((android.content.res.ColorStateList) csl).getDefaultColor();
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    // Finds the background color of a native round avatar/icon circle in
    // the panel (friends row first, then the share-targets row), so the
    // Zen buttons can use exactly the same color.
    private static int sampleCircleColor(View root) {
        String[] rowNeedles = {"小红薯", "私信好友"};
        for (String needle : rowNeedles) {
            View tv = findTextView(root, needle);
            if (tv == null) continue;
            View item = tv;
            for (int i = 0; i < 3 && item.getParent() instanceof View; i++) {
                item = (View) item.getParent();
                int c = circleColorIn(item);
                if (c != -1) return c;
            }
        }
        return -1;
    }

    private static int circleColorIn(View item) {
        if (!(item instanceof ViewGroup)) return -1;
        ViewGroup g = (ViewGroup) item;
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            int col = drawableColor(c.getBackground());
            if (col != -1 && c.getWidth() >= 40 && Math.abs(c.getWidth() - c.getHeight()) <= 8) {
                return col;
            }
            if (c instanceof ViewGroup) {
                int inner = circleColorIn(c);
                if (inner != -1) return inner;
            }
        }
        return -1;
    }

    // Places the two buttons in the empty space right of 朋友圈 inside the
    // share-targets row (Zen's chosen spot), as a decor-level overlay
    // positioned from real on-screen coordinates. Buttons keep the exact
    // v3.5 pill styling, stacked to fit the band without shrinking text.
    private static boolean overlayPlace(View root, ViewGroup targetsRow, LinearLayout ignored, Context ctx) {
        try {
            View decor = topmost(root);
            if (!(decor instanceof ViewGroup)) return false;
            View lastItem = itemChild(targetsRow, "朋友圈");
            if (lastItem == null) lastItem = targetsRow;

            int[] dLoc = new int[2];
            int[] rLoc = new int[2];
            int[] iLoc = new int[2];
            decor.getLocationInWindow(dLoc);
            targetsRow.getLocationInWindow(rLoc);
            lastItem.getLocationInWindow(iLoc);
            int itemRight = iLoc[0] + lastItem.getWidth() - dLoc[0];
            int rowTop = rLoc[1] - dLoc[1];
            int avail = decor.getWidth() - itemRight - dp(ctx, 12);
            if (avail < dp(ctx, 110)) {
                log("overlay: only " + avail + "px available, falling back");
                return false;
            }

            LinearLayout col = new LinearLayout(ctx);
            col.setTag(ROW_TAG);
            col.setOrientation(LinearLayout.VERTICAL);
            TextView au = makeButton(ctx, "Zen · 保存音频");
            au.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    startSave();
                }
            });
            int circle = sampleCircleColor(root);
            log("sampled circle color=" + (circle == -1 ? "none" : Integer.toHexString(circle)));
            if (circle != -1) {
                for (TextView b : new TextView[]{au}) {
                    android.graphics.drawable.GradientDrawable gd =
                            new android.graphics.drawable.GradientDrawable();
                    gd.setColor(circle);
                    gd.setCornerRadius(dp(ctx, 10));
                    b.setBackground(gd);
                }
            }
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            col.addView(au, blp);

            android.widget.FrameLayout.LayoutParams flp = new android.widget.FrameLayout.LayoutParams(
                    avail - dp(ctx, 10), ViewGroup.LayoutParams.WRAP_CONTENT);
            flp.gravity = Gravity.TOP | Gravity.LEFT;
            flp.leftMargin = itemRight + dp(ctx, 10);
            flp.topMargin = rowTop + dp(ctx, 4);
            ((ViewGroup) decor).addView(col, flp);
            log("row overlay-placed right of targets row, avail=" + avail);
            if (!injectToastShown) {
                injectToastShown = true;
                toast("Zen按钮已就位");
            }
            return true;
        } catch (Throwable t) {
            log("overlayPlace failed: " + t);
            return false;
        }
    }

    private static void tryInject(View root, String origin) {
        if (root == null) return;
        if (treeHasTag(root, ROW_TAG)) return;
        if (treeHasText(root, "截屏分享至") || treeHasText(root, "复制口令")) return;
        ViewGroup targetsRow = findTargetsRow(root, 0);
        if (targetsRow != null && lastActivity != null) {
            if (overlayPlace(root, targetsRow, null, lastActivity)) {
                lastPanelWindow = topmost(root);
                return;
            }
        }
        View panel = findPanelRoot(root, 0);
        if (panel == null) {
            long now = System.currentTimeMillis();
            if (now - lastFailLogAt > 5000) {
                lastFailLogAt = now;
                StringBuilder sb = new StringBuilder();
                collectTexts(root, sb, new int[]{0});
                log("scan-miss origin=" + origin + " root=" + root.getClass().getName()
                        + " texts=[" + sb.toString() + "]");
            }
            return;
        }
        if (!(panel instanceof ViewGroup)) return;
        final Activity a = lastActivity;
        if (a == null) return;

        LinearLayout row = new LinearLayout(a);
        row.setTag(ROW_TAG);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        row.setPadding(dp(a, 16), dp(a, 10), dp(a, 16), dp(a, 14));
        row.setBackgroundColor(Color.TRANSPARENT);

        TextView au = makeButton(a, "Zen · 保存音频");
        au.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startSave();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(a, 6), 0, dp(a, 6), 0);
        row.addView(au, lp);
        if (!placeRow(panel, row, a)) return;
        lastPanelWindow = topmost(root);
        log("buttons injected origin=" + origin + " panel=" + panel.getClass().getName());
        if (!injectToastShown) {
            injectToastShown = true;
            toast("Zen按钮已就位");
        }
    }

    private static int dp(Context ctx, float v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }

    private static TextView makeButton(Context ctx, String text) {
        TextView b = new TextView(ctx);
        b.setText(text);
        b.setTextSize(12.5f);
        b.setTextColor(0xFF333333);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        b.setPadding(dp(ctx, 12), dp(ctx, 13), dp(ctx, 12), dp(ctx, 13));
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(dp(ctx, 10));
        b.setBackground(bg);
        return b;
    }

    private static int sampleBgColor(View v) {
        View cur = v;
        while (cur != null) {
            Drawable bg = cur.getBackground();
            if (bg instanceof ColorDrawable) return ((ColorDrawable) bg).getColor();
            cur = cur.getParent() instanceof View ? (View) cur.getParent() : null;
        }
        return Color.WHITE;
    }

    // Places the Zen row so it stacks full-width inside the share panel:
    // 1) append to the highest vertical LinearLayout ancestor (the sheet
    //    stack), or 2) constrain it below the matched container inside the
    //    sheet ConstraintLayout, or 3) sibling-insert as a last resort.
    // The row background is sampled from the panel itself so colors match.
    private static boolean placeRow(View panel, LinearLayout row, Context ctx) {
        try {
            List<View> chain = new ArrayList<>();
            View cur = panel;
            while (cur != null && chain.size() < 10) {
                chain.add(cur);
                cur = cur.getParent() instanceof View ? (View) cur.getParent() : null;
            }
            StringBuilder sb = new StringBuilder();
            for (View v : chain) {
                if (sb.length() > 0) sb.append(" <- ");
                sb.append(v.getClass().getSimpleName());
                if (v instanceof LinearLayout) {
                    sb.append(((LinearLayout) v).getOrientation() == LinearLayout.VERTICAL ? "(V)" : "(H)");
                }
            }
            log("panel chain: " + sb.toString());

            int bgc = sampleBgColor(panel);
            row.setBackgroundColor(bgc);
            int pill = bgc == Color.WHITE ? 0xFFF2F2F2 : Color.WHITE;
            for (int i = 0; i < row.getChildCount(); i++) {
                View child = row.getChildAt(i);
                android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
                gd.setColor(pill);
                gd.setCornerRadius(dp(ctx, 10));
                child.setBackground(gd);
            }

            LinearLayout vStack = null;
            for (View v : chain) {
                if (v instanceof LinearLayout
                        && ((LinearLayout) v).getOrientation() == LinearLayout.VERTICAL) {
                    vStack = (LinearLayout) v;
                }
            }
            if (vStack != null) {
                vStack.addView(row, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                log("row appended to vertical stack " + vStack.getClass().getName());
                return true;
            }

            View sheet = null;
            for (View v : chain) {
                if (v.getClass().getName().contains("ConstraintLayout")) sheet = v;
            }
            if (sheet instanceof ViewGroup) {
                if (panel.getId() == View.NO_ID) panel.setId(View.generateViewId());
                Class<?> lpCls = Class.forName(
                        "androidx.constraintlayout.widget.ConstraintLayout$LayoutParams");
                Object clp = lpCls.getConstructor(int.class, int.class).newInstance(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT);
                lpCls.getField("leftToLeft").setInt(clp, 0);
                lpCls.getField("rightToRight").setInt(clp, 0);
                lpCls.getField("topToBottom").setInt(clp, panel.getId());
                ((ViewGroup) sheet).addView(row, (ViewGroup.LayoutParams) clp);
                log("row constrained below panel in sheet " + sheet.getClass().getName());
                return true;
            }

            ViewGroup parent = panel.getParent() instanceof ViewGroup ? (ViewGroup) panel.getParent() : null;
            if (parent != null) {
                int idx = parent.indexOfChild(panel);
                parent.addView(row, idx + 1, new ViewGroup.MarginLayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                log("row placed as sibling in " + parent.getClass().getName());
                return true;
            }
            log("placeRow: no placement found");
            return false;
        } catch (Throwable t) {
            log("placeRow failed: " + t);
            return false;
        }
    }

    // ---------- saving ----------

    private static void startSave() {
        final Activity a = lastActivity;
        if (a == null) {
            return;
        }
        if (!SAVING.compareAndSet(false, true)) {
            toast("Zen：上一个还在保存，等它完成再点");
            return;
        }
        final String noteId = currentNoteId != null ? currentNoteId : "unknown";
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    showProgress("Zen：正在定位当前这条的流…");
                    pickFailReason = "none";
                    dumpPool(noteId);
                    List<String> srcs = pickCandidatesBlocking(true);
                    boolean saved = false;
                    Throwable lastErr = null;
                    int attempt = 0;
                    for (String src : srcs) {
                        attempt++;
                        try {
                            if (attempt > 1) updateProgress("Zen：换一个流重试（第" + attempt + "个）…");
                            log("save try audio=true note=" + noteId + " src=" + src);
                            File f = new File(a.getCacheDir(), "zen_xhs_" + noteId + "_p" + attempt + ".mp4");
                            download(src, f, "Zen：下载音频");
                            if (!isMp4(f)) {
                                f.delete();
                                throw new Exception("download is not an mp4 (bad response)");
                            }
                            if (!hasAudioTrack(f)) {
                                log("candidate has no audio track, trying next");
                                f.delete();
                                continue;
                            }
                            updateProgress("Zen：正在处理音频…");
                            File m4a = new File(a.getCacheDir(), "zen_xhs_" + noteId + ".m4a");
                            boolean enhanced = false;
                            try {
                                enhanced = enhanceAudioXhs(f, m4a, a.getCacheDir());
                            } catch (Throwable t) {
                                log("enhance failed, falling back to remux: " + t);
                            }
                            if (!enhanced) extractAudio(f, m4a);
                            String suffix = "_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new java.util.Date());
                            saveToGallery(a, m4a, "audio/mp4",
                                    Environment.DIRECTORY_MUSIC + "/Xiaohongshu",
                                    "XHS_" + noteId + suffix + ".m4a");
                            saved = true;
                            break;
                        } catch (Throwable t) {
                            lastErr = t;
                            log("save attempt " + attempt + " failed: " + t);
                        }
                    }
                    if (!saved) {
                        hideProgress();
                        if (srcs.isEmpty()) {
                            log("save refused: note=" + noteId + " audio=true reason=" + pickFailReason);
                            toast("Zen：还没定位到当前这条的流，已取消（避免存错），多播两秒再试");
                            return;
                        }
                        throw lastErr != null ? lastErr : new Exception("save failed");
                    }
                    log("save done audio=true note=" + noteId);
                    toast("Zen：音频已保存到 音乐/Xiaohongshu");
                } catch (Throwable t) {
                    log("save failed: " + t);
                    toast("Zen：保存失败（" + t.getClass().getSimpleName() + "），把Download里的ZenXhsDiag.txt发我");
                } finally {
                    hideProgress();
                    SAVING.set(false);
                }
            }
        }, "zen-xhs-save").start();
    }

    private static boolean hasAudioTrack(File f) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/")) return true;
            }
        } catch (Throwable ignored) {
        } finally {
            try {
                ex.release();
            } catch (Throwable ignored) {
            }
        }
        return false;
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

    private static void download(String url, File out) throws Exception {
        download(url, out, null);
    }

    private static void download(String url, File out, String label) throws Exception {
        String u = url.startsWith("http://") ? "https://" + url.substring(7) : url;
        HttpURLConnection conn = (HttpURLConnection) new URL(u).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(60000);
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
                        updateProgress(label + " " + pct + "% · 还剩约" + Math.max(1, eta) + "秒");
                    } else {
                        updateProgress(label + " 已下" + String.format(Locale.US, "%.1f", total / 1048576.0)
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

    private static void extractAudio(File mp4, File m4a) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        ex.setDataSource(mp4.getAbsolutePath());
        int audioTrack = -1;
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) {
                audioTrack = i;
                break;
            }
        }
        if (audioTrack < 0) throw new Exception("no audio track");
        ex.selectTrack(audioTrack);
        MediaMuxer muxer = new MediaMuxer(m4a.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int outTrack = muxer.addTrack(ex.getTrackFormat(audioTrack));
        muxer.start();
        ByteBuffer buffer = ByteBuffer.allocate(1024 * 1024);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            int size = ex.readSampleData(buffer, 0);
            if (size < 0) break;
            info.offset = 0;
            info.size = size;
            info.presentationTimeUs = ex.getSampleTime();
            info.flags = ex.getSampleFlags();
            muxer.writeSampleData(outTrack, buffer, info);
            ex.advance();
        }
        muxer.stop();
        muxer.release();
        ex.release();
    }

    // Same loudness recipe Zen approved on the Douyin side: decode to PCM,
    // measure RMS, lift toward RMS 0.30 (gain capped at 10x) with a tanh
    // soft limiter above 0.90, re-encode AAC-LC 192k (stereo) / 128k (mono).
    // Returns false when no lift is needed; caller falls back to remux.
    private static boolean enhanceAudioXhs(File video, File out, File cacheDir) throws Exception {
        updateProgress("Zen：正在处理音频…");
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
            return false;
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

        File pcmFile = new File(cacheDir, "xhs_pcm_" + System.currentTimeMillis() + ".pcm");
        ByteArrayOutputStream pcmMem = new ByteArrayOutputStream();
        FileOutputStream pcmOut = null; // non-null once PCM spills to disk
        long peak = 0;
        double sumSq = 0;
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
                if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                    sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                    channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            } else if (oidx >= 0) {
                ByteBuffer ob = decoder.getOutputBuffer(oidx);
                if (info.size > 0 && ob != null) {
                    ob.position(info.offset);
                    ob.limit(info.offset + info.size);
                    int n = info.size;
                    while (n > 0) {
                        int r = Math.min(n, chunk.length);
                        ob.get(chunk, 0, r);
                        if (pcmOut != null) {
                            pcmOut.write(chunk, 0, r);
                        } else if (pcmMem.size() + r <= 48 * 1024 * 1024) {
                            pcmMem.write(chunk, 0, r);
                        } else {
                            pcmOut = new FileOutputStream(pcmFile);
                            pcmMem.writeTo(pcmOut);
                            pcmMem = null;
                            pcmOut.write(chunk, 0, r);
                        }
                        for (int i = 0; i + 1 < r; i += 2) {
                            int smp = (chunk[i] & 0xff) | (chunk[i + 1] << 8);
                            int a = smp < 0 ? -smp : smp;
                            if (a > peak) peak = a;
                            sumSq += (double) smp * (double) smp;
                            totalSamples++;
                        }
                        n -= r;
                    }
                }
                decoder.releaseOutputBuffer(oidx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true;
            }
        }
        decoder.stop();
        decoder.release();
        ex.release();
        if (pcmOut != null) pcmOut.close();

        if (totalSamples == 0 || peak == 0) {
            pcmFile.delete();
            return false;
        }
        double peakN = peak / 32768.0;
        double rmsN = Math.sqrt(sumSq / totalSamples) / 32768.0;
        double gain = Math.min(0.30 / rmsN, 10.0);
        log("xhs levels peak=" + peakN + " rms=" + rmsN + " gain=" + gain);
        if (peakN >= 0.98 && gain <= 2.0) {
            log("xhs enhance skipped: already loud (peak=" + peakN + " gain=" + gain + ")");
            pcmFile.delete();
            return false;
        }
        if (gain < 1.2) {
            // Already loud enough: a full re-encode buys almost nothing
            // and costs the most time. Caller falls back to lossless remux.
            pcmFile.delete();
            return false;
        }

        MediaFormat outFmt = MediaFormat.createAudioFormat("audio/mp4a-latm", sampleRate, channels);
        outFmt.setInteger(MediaFormat.KEY_BIT_RATE, channels >= 2 ? 192000 : 128000);
        outFmt.setInteger(MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        outFmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 262144);
        MediaCodec encoder = MediaCodec.createEncoderByType("audio/mp4a-latm");
        encoder.configure(outFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        MediaMuxer muxer = new MediaMuxer(out.getAbsolutePath(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        encoder.start();
        final byte[] pcmBytes = pcmMem != null ? pcmMem.toByteArray() : null;
        final int[] pcmPos = {0};
        FileInputStream fis = pcmBytes == null ? new FileInputStream(pcmFile) : null;
        boolean inDone2 = false, outDone2 = false, muxerStarted = false;
        int outTrack = -1;
        long framesQueued = 0;
        final long totalFramesEnc = totalSamples / Math.max(1, channels);
        long lastPct = -1;
        final long encT0 = System.currentTimeMillis();
        byte[] inChunk = new byte[131072];
        while (!outDone2) {
            if (!inDone2) {
                int idx = encoder.dequeueInputBuffer(10000);
                if (idx >= 0) {
                    ByteBuffer ib = encoder.getInputBuffer(idx);
                    int want = Math.min(inChunk.length, ib.remaining());
                    int rd;
                    if (pcmBytes != null) {
                        int left = pcmBytes.length - pcmPos[0];
                        if (left <= 0) {
                            rd = -1;
                        } else {
                            rd = Math.min(want, left);
                            System.arraycopy(pcmBytes, pcmPos[0], inChunk, 0, rd);
                            pcmPos[0] += rd;
                        }
                    } else {
                        rd = fis.read(inChunk, 0, want);
                    }
                    if (rd < 0) {
                        encoder.queueInputBuffer(idx, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inDone2 = true;
                    } else {
                        for (int i = 0; i + 1 < rd; i += 2) {
                            int smp = (inChunk[i] & 0xff) | (inChunk[i + 1] << 8);
                            double v = (smp / 32768.0) * gain;
                            double a = Math.abs(v);
                            if (a > 0.90) {
                                v = Math.signum(v) * (0.90 + 0.10 * Math.tanh((a - 0.90) / 0.10));
                            }
                            int o = (int) (v * 32767);
                            if (o > 32767) o = 32767;
                            if (o < -32768) o = -32768;
                            inChunk[i] = (byte) (o & 0xff);
                            inChunk[i + 1] = (byte) ((o >> 8) & 0xff);
                        }
                        ib.clear();
                        ib.put(inChunk, 0, rd);
                        long pts = framesQueued * 1000000L / sampleRate;
                        encoder.queueInputBuffer(idx, 0, rd, pts, 0);
                        framesQueued += (rd / 2) / Math.max(1, channels);
                        if (totalFramesEnc > 0) {
                            long pct = framesQueued * 100 / totalFramesEnc;
                            if (pct >= lastPct + 5 && pct <= 100) {
                                lastPct = pct;
                                String etaTxt = "";
                                long elapsedMs = System.currentTimeMillis() - encT0;
                                if (pct >= 10 && framesQueued > 0 && elapsedMs > 500) {
                                    long etaSec = Math.max(1, Math.round(
                                            (elapsedMs / 1000.0) * (totalFramesEnc - framesQueued) / framesQueued));
                                    etaTxt = " · 还剩约" + etaSec + "秒";
                                }
                                updateProgress("Zen：处理音频中 " + pct + "%" + etaTxt);
                            }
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
                if (info.size > 0 && muxerStarted && ob != null) {
                    ob.position(info.offset);
                    ob.limit(info.offset + info.size);
                    muxer.writeSampleData(outTrack, ob, info);
                }
                encoder.releaseOutputBuffer(oidx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone2 = true;
            }
        }
        if (fis != null) fis.close();
        encoder.stop();
        encoder.release();
        if (muxerStarted) muxer.stop();
        muxer.release();
        pcmFile.delete();
        return muxerStarted && out.length() > 0;
    }

    private static void saveToGallery(Context ctx, File file, String mime, String relDir, String name) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, relDir);
            Uri collection = mime.startsWith("video")
                    ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    : MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
            ContentResolver cr = ctx.getContentResolver();
            Uri item = cr.insert(collection, cv);
            if (item == null) {
                // Some ROMs reject a duplicate display name outright; retry
                // once with a disambiguated name before giving up.
                String name2 = name.replaceFirst("(\\.[^.]+)$", "_2$1");
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name2);
                item = cr.insert(collection, cv);
                log("insert retry as " + name2 + " -> " + item);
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
                    mime.startsWith("video") ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_MUSIC), "Xiaohongshu");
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
