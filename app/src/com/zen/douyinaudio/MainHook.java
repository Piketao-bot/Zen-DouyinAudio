package com.zen.douyinaudio;

import android.app.Application;
import android.app.Dialog;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.PopupWindow;
import android.widget.TextView;
import android.widget.Toast;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import de.robv.android.xposed.AndroidAppHelper;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {
    private static final String TAG = "DyAudio: ";
    private static final String DOUYIN_PKG = "com.ss.android.ugc.aweme";
    private static final String SHEET_MARK = "链接已复制";
    private static final String SHEET_MARK2 = "去粘贴分享";
    private static String lastUrl = "";
    private static long lastTime = 0;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        // Xiaohongshu diagnostic: fully isolated branch, added 2026-12-06.
        // Douyin code paths below are untouched; XHS runs in its own process.
        if ("com.xingin.xhs".equals(lpparam.packageName)) {
            try {
                XhsHook.init(lpparam);
            } catch (Throwable t) {
                XposedBridge.log(TAG + "xhs init failed: " + t);
            }
            return;
        }
        // Threads ad-block: fully isolated branch, added 2026-12-07 (v3.27
        // translation, replaced by ad-block in v3.28).
        // Douyin/XHS code paths below are untouched; Threads runs in its own process.
        if ("com.instagram.barcelona".equals(lpparam.packageName)) {
            try {
                ThreadsHook.init(lpparam);
            } catch (Throwable t) {
                XposedBridge.log(TAG + "threads init failed: " + t);
            }
            return;
        }
        // Instagram: fully isolated branch, added 2026-12-09 (1.4-test1).
        if ("com.instagram.android".equals(lpparam.packageName)) {
            try {
                InstagramHook.init(lpparam);
            } catch (Throwable t) {
                XposedBridge.log(TAG + "instagram init failed: " + t);
            }
            return;
        }
        // Facebook: fully isolated branch, added 2026-12-10 (1.5-test1).
        if ("com.facebook.katana".equals(lpparam.packageName)) {
            try {
                FacebookHook.init(lpparam);
            } catch (Throwable t) {
                XposedBridge.log(TAG + "facebook init failed: " + t);
            }
            return;
        }
        // X: fully isolated branch, added 2026-12-10 (1.5bug1).
        if ("com.twitter.android".equals(lpparam.packageName)) {
            try {
                XHook.init(lpparam);
            } catch (Throwable t) {
                XposedBridge.log(TAG + "x init failed: " + t);
            }
            return;
        }
        // Kuaishou full app removed 2026-12-17 (1.6bug54): Zen no longer uses it; Lite only.
        // Kuaishou Lite (极速版): same KuaishouHook, added 2026-12-12
        // (1.5bug59). Same codebase/class names as the full app; the
        // hook is defensive (install errors go to the diag), and the
        // "hook ver" line carries the flavor so the phone proves it.
        if ("com.kuaishou.nebula".equals(lpparam.packageName)) {
            try {
                KuaishouHook.init(lpparam);
            } catch (Throwable t) {
                XposedBridge.log(TAG + "kuaishou-lite init failed: " + t);
            }
            return;
        }
        // Bilibili via PiliBro (Flutter third-party client): isolated
        // branch, added 2026-12-12 (1.5bug67). Clipboard copy-link
        // trigger only; no client internals are hooked. PiliPlus
        // (com.example.piliplus) added 1.5bug69 — Zen switched to it
        // because it plays normally where PiliBro hit CDN failures.
        if ("org.BroTech.gege.pilibro".equals(lpparam.packageName)
                || "com.example.piliplus".equals(lpparam.packageName)) {
            try {
                BiliHook.init(lpparam);
            } catch (Throwable t) {
                XposedBridge.log(TAG + "bilibili init failed: " + t);
            }
            return;
        }
        // LINE region spoof: isolated branch, added 2026-12-13 (1.6bug1).
        if ("jp.naver.line.android".equals(lpparam.packageName)) {
            try {
                LineHook.init(lpparam);
            } catch (Throwable t) {
                XposedBridge.log(TAG + "line init failed: " + t);
            }
            return;
        }
        if (!DOUYIN_PKG.equals(lpparam.packageName)) return;
        if (!lpparam.packageName.equals(lpparam.processName)) return;
        XposedBridge.log(TAG + "loaded into process " + lpparam.processName);
        hookProgressPill();
        // 1.7bug1: feed ad + live-recommendation filter,
        // isolated in DouyinAdHook; save logic below untouched.
        try {
            DouyinAdHook.init(lpparam);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "douyin ad init failed: " + t);
        }
        // 1.6: share-panel 保存视频 button removed (帮上热门 restored);
        // Douyin uses copy-once-video / copy-again-audio like the
        // other apps. Decision is service-side in Saver.runCopy.

        // Path 1: modern ClipboardManager.setPrimaryClip
        try {
            XposedHelpers.findAndHookMethod(android.content.ClipboardManager.class,
                    "setPrimaryClip", ClipData.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            ClipData clip = (ClipData) param.args[0];
                            XposedBridge.log(TAG + "path1 ClipboardManager.setPrimaryClip fired");
                            handleClipData(clip);
                        }
                    });
            XposedBridge.log(TAG + "hooked ClipboardManager in Douyin");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook1 failed: " + t);
        }

        // Path 2: legacy android.text.ClipboardManager.setText
        try {
            XposedHelpers.findAndHookMethod(android.text.ClipboardManager.class,
                    "setText", CharSequence.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            XposedBridge.log(TAG + "path2 legacy ClipboardManager.setText fired");
                            if (param.args[0] != null) handleClipText(param.args[0].toString());
                        }
                    });
            XposedBridge.log(TAG + "hooked legacy ClipboardManager");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook2 failed: " + t);
        }

        // Path 3: IClipboard service proxy (direct binder calls)
        try {
            Class<?> proxy = Class.forName("android.content.IClipboard$Stub$Proxy", false, lpparam.classLoader);
            XposedBridge.hookAllMethods(proxy, "setPrimaryClip", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    XposedBridge.log(TAG + "path3 IClipboard proxy setPrimaryClip fired");
                    for (Object a : param.args) {
                        if (a instanceof ClipData) {
                            handleClipData((ClipData) a);
                            break;
                        }
                    }
                }
            });
            XposedBridge.log(TAG + "hooked IClipboard proxy");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook3 failed: " + t);
        }

        // Path 4: swallow Douyin's own "复制成功" toast
        try {
            XposedHelpers.findAndHookMethod(Toast.class, "show", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        String text = toastText((Toast) param.thisObject);
                        if (text == null) return;
                        XposedBridge.log(TAG + "toast seen: " + text);
                        if (text.contains("复制")
                                && (text.contains("成功") || text.contains("已") || text.contains("剪贴板"))) {
                            param.setResult(null);
                            XposedBridge.log(TAG + "toast blocked: " + text);
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "toast hook error: " + t);
                    }
                }
            });
            XposedBridge.log(TAG + "hooked Toast.show");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook4 failed: " + t);
        }

        // Path 5: kill the "链接已复制成功，去粘贴分享" sheet with no visible flash.
        // 5a Dialog: inspect content BEFORE show and block outright; after-dismiss fallback.
        try {
            XposedHelpers.findAndHookMethod(Dialog.class, "show", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Dialog d = (Dialog) param.thisObject;
                        Window w = d.getWindow();
                        if (w == null) return;
                        View decor = w.peekDecorView();
                        if (decor == null) decor = w.getDecorView();
                        String texts = collectTexts(decor);
                        if (texts.contains(SHEET_MARK) || texts.contains(SHEET_MARK2)) {
                            param.setResult(null);
                            XposedBridge.log(TAG + "sheet dialog blocked before show");
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "dialog before error: " + t);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    final Dialog d = (Dialog) param.thisObject;
                    new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                if (!d.isShowing()) return;
                                String texts = d.getWindow() == null ? ""
                                        : collectTexts(d.getWindow().getDecorView());
                                if (texts.contains(SHEET_MARK) || texts.contains(SHEET_MARK2)) {
                                    d.dismiss();
                                    XposedBridge.log(TAG + "sheet dialog dismissed");
                                }
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "dialog check error: " + t);
                            }
                        }
                    }, 60);
                }
            });
            XposedBridge.log(TAG + "hooked Dialog.show");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook5a failed: " + t);
        }

        // 5b PopupWindow: same before-block + after-dismiss pair.
        try {
            XC_MethodHook popupHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        PopupWindow pw = (PopupWindow) param.thisObject;
                        String texts = collectTexts(pw.getContentView());
                        if (texts.contains(SHEET_MARK) || texts.contains(SHEET_MARK2)) {
                            param.setResult(null);
                            XposedBridge.log(TAG + "sheet popup blocked before show");
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "popup before error: " + t);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    final PopupWindow pw = (PopupWindow) param.thisObject;
                    new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                if (!pw.isShowing()) return;
                                String texts = collectTexts(pw.getContentView());
                                if (texts.contains(SHEET_MARK) || texts.contains(SHEET_MARK2)) {
                                    pw.dismiss();
                                    XposedBridge.log(TAG + "sheet popup dismissed");
                                }
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "popup check error: " + t);
                            }
                        }
                    }, 60);
                }
            };
            XposedBridge.hookAllMethods(PopupWindow.class, "showAtLocation", popupHook);
            XposedBridge.hookAllMethods(PopupWindow.class, "showAsDropDown", popupHook);
            XposedBridge.log(TAG + "hooked PopupWindow show");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook5b failed: " + t);
        }

        // 5c In-activity panel: keyed on the title TextView. Pre-hide its top
        // overlay container the moment it attaches (before first draw), then
        // verify by position and keep only the real panel hidden.
        try {
            XposedBridge.hookAllMethods(TextView.class, "setText", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length == 0 || !(param.args[0] instanceof CharSequence)) return;
                        String s = param.args[0].toString();
                        if (!s.contains(SHEET_MARK) && !s.contains(SHEET_MARK2)) return;
                        final TextView tv = (TextView) param.thisObject;
                        XposedBridge.log(TAG + "sheet text seen: " + s);
                        if (tv.isAttachedToWindow()) {
                            tv.post(new Runnable() {
                                @Override
                                public void run() {
                                    finishSheetHide(tv, null);
                                }
                            });
                        } else {
                            tv.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                                @Override
                                public void onViewAttachedToWindow(View v) {
                                    v.removeOnAttachStateChangeListener(this);
                                    final View top = preHideSheet(tv);
                                    tv.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            finishSheetHide(tv, top);
                                        }
                                    });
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
            XposedBridge.log(TAG + "hooked TextView.setText");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook5c failed: " + t);
        }
    }

    private Context appContext() {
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

    private void handleClipData(ClipData clip) {
        try {
            if (clip == null || clip.getItemCount() == 0) {
                XposedBridge.log(TAG + "clip empty");
                return;
            }
            Context ctx = appContext();
            if (ctx == null) {
                XposedBridge.log(TAG + "no context for clip");
                return;
            }
            CharSequence cs = clip.getItemAt(0).coerceToText(ctx);
            String text = cs == null ? "" : cs.toString();
            String snippet = text.length() > 120 ? text.substring(0, 120) : text;
            XposedBridge.log(TAG + "clip seen: " + snippet);
            handleClipText(text);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "clip read failed: " + t);
        }
    }

    private void handleClipText(String text) {
        if (text == null) return;
        Context ctx = appContext();
        if (ctx == null) return;
        Matcher m = Pattern.compile("https?://[^\\s]+").matcher(text);
        while (m.find()) {
            String u = m.group();
            if (u.contains("douyin.com")) {
                long now = System.currentTimeMillis();
                // Clipboard hooks can multi-fire for one copy action;
                // ignore the same URL again within 2s. A deliberate
                // second copy after that means audio (Saver decides
                // by resolved video id, tokens may differ per copy).
                if (u.equals(lastUrl) && now - lastTime < 2000) break;
                lastUrl = u;
                lastTime = now;
                onShareLink(ctx, u, true);
                break;
            }
        }
    }

    // 1.6bug59: Douyin save runs in Douyin's own process (same
    // pattern X settled on in bug42). The module-process
    // foreground service forced a notification-bar entry that
    // IMPORTANCE_MIN only folded into the collapsed group --
    // Zen wants it gone, and Android will not run a foreground
    // service without one. In-process: no service, no
    // notification at all, progress/result on the pill only.
    // Douyin is foreground while copying and its process is
    // not proxy-whitelisted, so downloads go direct exactly as
    // they did from the module process. SaveService is left
    // untouched for Kuaishou/Bilibili.
    private static volatile boolean stoppedHintShown = false;

    private void onShareLink(final Context ctx, final String shareUrl, final boolean video) {
        try {
            android.content.pm.ApplicationInfo ai =
                    ctx.getPackageManager().getApplicationInfo("com.zen.douyinaudio", 0);
            boolean stopped = (ai.flags
                    & android.content.pm.ApplicationInfo.FLAG_STOPPED) != 0;
            if (stopped && !stoppedHintShown) {
                stoppedHintShown = true;
                Saver.toast(ctx, "先点一下桌面上的 Zen 图标激活一次");
            }
        } catch (Throwable ignored) {
        }
        DouyinDiag.send(ctx, "save in-process ver=1.6 mode="
                + (video ? "video" : "audio"));
        runInProcess(ctx, shareUrl, video);
    }

    private void runInProcess(final Context ctx, final String shareUrl, final boolean video) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String name = video ? Saver.runCopy(ctx, shareUrl)
                            : Saver.run(ctx, shareUrl);
                    DouyinDiag.send(ctx, (video ? "video saved: " : "saved: ")
                            + name);
                } catch (Throwable e) {
                    XposedBridge.log(TAG + "job failed: " + e);
                    DouyinDiag.send(ctx, "video save FAILED: " + e);
                    // Pill only -- no duplicate toast/notification.
                    Saver.progressDone(ctx, "Zen：保存失败："
                            + Saver.shortReason(e));
                }
            }
        }, "DyAudioWorker").start();
    }

    private String toastText(Toast t) {
        try {
            return findText(t.getView());
        } catch (Throwable e) {
            return null;
        }
    }

    private String findText(View v) {
        if (v == null) return null;
        if (v instanceof TextView) {
            CharSequence cs = ((TextView) v).getText();
            return cs == null ? null : cs.toString();
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                String s = findText(g.getChildAt(i));
                if (s != null && s.length() > 0) return s;
            }
        }
        return null;
    }

    private String collectTexts(View v) {
        StringBuilder sb = new StringBuilder();
        collectTextsInto(v, sb);
        String s = sb.toString();
        return s.length() > 200 ? s.substring(0, 200) : s;
    }

    private void collectTextsInto(View v, StringBuilder sb) {
        if (v == null) return;
        if (v instanceof TextView) {
            CharSequence cs = ((TextView) v).getText();
            if (cs != null && cs.length() > 0) sb.append(cs).append('|');
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectTextsInto(g.getChildAt(i), sb);
        }
    }

    // Immediately hides the top overlay container of the sheet (the direct
    // child of the window's decor view on the title's ancestor chain).
    private View preHideSheet(View tv) {
        try {
            View cur = tv;
            while (cur.getParent() instanceof View) {
                View parent = (View) cur.getParent();
                if (parent.getClass().getName().contains("DecorView")) break;
                cur = parent;
            }
            cur.setVisibility(View.INVISIBLE);
            XposedBridge.log(TAG + "sheet pre-hidden: " + cur.getClass().getName());
            return cur;
        } catch (Throwable t) {
            XposedBridge.log(TAG + "pre-hide error: " + t);
            return null;
        }
    }

    // Verifies by screen position which ancestor is the bottom panel, keeps
    // that one hidden, and restores the pre-hidden container if it was broader.
    private void finishSheetHide(View tv, View preHidden) {
        try {
            StringBuilder chain = new StringBuilder();
            View panel = null;
            View cur = tv;
            android.util.DisplayMetrics dm = tv.getResources().getDisplayMetrics();
            int sw = dm.widthPixels, sh = dm.heightPixels;
            while (cur.getParent() instanceof View) {
                cur = (View) cur.getParent();
                chain.append(cur.getClass().getSimpleName()).append('>');
                int[] loc = new int[2];
                cur.getLocationOnScreen(loc);
                if (loc[1] > sh * 0.30 && cur.getWidth() >= sw * 0.85) {
                    panel = cur; // keep climbing: highest matching ancestor wins
                }
            }
            XposedBridge.log(TAG + "sheet chain: " + chain);
            if (panel != null) {
                panel.setVisibility(View.GONE);
                XposedBridge.log(TAG + "sheet hidden: " + panel.getClass().getName());
                if (preHidden != null && preHidden != panel) {
                    preHidden.setVisibility(View.VISIBLE);
                }
            } else {
                if (preHidden != null) preHidden.setVisibility(View.VISIBLE);
                XposedBridge.log(TAG + "sheet panel not found");
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "finish sheet hide error: " + t);
            try {
                if (preHidden != null) preHidden.setVisibility(View.VISIBLE);
            } catch (Throwable ignored) {
            }
        }
    }

    // ---- Progress pill (1.6bug56, same style as X bug44/KS bug55) ----
    // Save runs in the module process; notes arrive by broadcast
    // (Saver.progress) and render top-center: % + remaining seconds.
    private static volatile java.lang.ref.WeakReference<android.app.Activity> lastAct;
    private static TextView progressView;
    private static android.widget.FrameLayout progressHost;
    private static boolean pillCenterDiagDone = false;
    private static int progressGen;
    private static volatile boolean progressReceiverOn = false;

    private static void hookProgressPill() {
        try {
            XposedHelpers.findAndHookMethod(android.app.Activity.class,
                    "onResume", new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            android.app.Activity act =
                                    (android.app.Activity) param.thisObject;
                            lastAct = new java.lang.ref.WeakReference<android.app.Activity>(act);
                            registerProgressReceiver(act.getApplicationContext());
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "progress pill hook failed: " + t);
        }
    }

    private static void registerProgressReceiver(Context app) {
        if (progressReceiverOn || app == null) return;
        synchronized (MainHook.class) {
            if (progressReceiverOn) return;
            try {
                android.content.BroadcastReceiver r =
                        new android.content.BroadcastReceiver() {
                    @Override public void onReceive(Context c, Intent i) {
                        if (i == null) return;
                        String text = i.getStringExtra("text");
                        if (text == null) return;
                        progressNote(text, i.getBooleanExtra("done", false));
                    }
                };
                app.registerReceiver(r, new android.content.IntentFilter(
                        Saver.PROGRESS_ACTION));
                progressReceiverOn = true;
                DouyinDiag.send(app, "progress pill receiver registered ver=1.6");
            } catch (Throwable t) {
                XposedBridge.log(TAG + "progress receiver failed: " + t);
            }
        }
    }

    private static void progressNote(final String text, final boolean done) {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                try {
                    progressGen++;
                    android.app.Activity act =
                            lastAct == null ? null : lastAct.get();
                    if (act == null || act.getWindow() == null) return;
                    View host = act.getWindow().getDecorView();
                    if (!(host instanceof ViewGroup)) return;
                    Context octx = host.getContext();
                    float density = octx.getResources()
                            .getDisplayMetrics().density;
                    if (progressView == null) {
                        progressView = new TextView(octx);
                        progressView.setTextColor(0xFFFFFFFF);
                        progressView.setTextSize(13);
                        progressView.setSingleLine(false);
                        progressView.setMaxLines(2);
                        progressView.setGravity(android.view.Gravity.CENTER);
                        progressView.setEllipsize(
                                android.text.TextUtils.TruncateAt.END);
                        progressView.setPadding(Math.round(14 * density),
                                Math.round(8 * density),
                                Math.round(14 * density),
                                Math.round(8 * density));
                        android.graphics.drawable.GradientDrawable bg =
                                new android.graphics.drawable.GradientDrawable();
                        bg.setColor(0xCC222222);
                        bg.setCornerRadius(16 * density);
                        progressView.setBackground(bg);
                        progressView.setElevation(12 * density);
                    }
                    // 1.6bug59: pill looked off-centre hanging
                    // directly on the decor (bug56-58). Hang it in
                    // a full-width transparent host instead and
                    // centre inside that, then verify/correct the
                    // on-screen centre after layout -- centred on
                    // the screen whatever the decor padding is.
                    if (progressHost == null) {
                        progressHost = new android.widget.FrameLayout(octx);
                        progressHost.setPadding(0, 0, 0, 0);
                    }
                    if (progressView.getParent() != progressHost) {
                        if (progressView.getParent() != null)
                            ((ViewGroup) progressView.getParent())
                                    .removeView(progressView);
                        android.widget.FrameLayout.LayoutParams plp =
                                new android.widget.FrameLayout.LayoutParams(
                                        ViewGroup.LayoutParams.WRAP_CONTENT,
                                        ViewGroup.LayoutParams.WRAP_CONTENT);
                        plp.gravity = android.view.Gravity.TOP
                                | android.view.Gravity.CENTER_HORIZONTAL;
                        progressHost.addView(progressView, plp);
                    }
                    if (progressHost.getParent() != host) {
                        if (progressHost.getParent() != null)
                            ((ViewGroup) progressHost.getParent())
                                    .removeView(progressHost);
                        android.widget.FrameLayout.LayoutParams hlp =
                                new android.widget.FrameLayout.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.WRAP_CONTENT);
                        hlp.gravity = android.view.Gravity.TOP
                                | android.view.Gravity.CENTER_HORIZONTAL;
                        hlp.topMargin = Math.round(112 * density) /*1.6bug60 below search/top bar*/;
                        hlp.leftMargin = 0;
                        hlp.rightMargin = 0;
                        ((ViewGroup) host).addView(progressHost, hlp);
                    }
                    progressView.setTranslationX(0f);
                    progressView.setTranslationY(0f);
                    int hostW = host.getWidth();
                    if (hostW > 0)
                        progressView.setMaxWidth((int) (hostW * 0.86f));
                    progressView.setText(text);
                    progressView.setVisibility(View.VISIBLE);
                    progressHost.setVisibility(View.VISIBLE);
                    progressHost.bringToFront();
                    progressHost.requestLayout();
                    progressView.invalidate();
                    final View fhost = host;
                    final Context appCtx = act.getApplicationContext();
                    progressView.post(new Runnable() {
                        @Override public void run() {
                            try {
                                if (progressView == null
                                        || progressHost == null) return;
                                int hw = fhost.getWidth();
                                int pw = progressView.getWidth();
                                if (hw <= 0 || pw <= 0) return;
                                int[] loc = new int[2];
                                progressView.getLocationOnScreen(loc);
                                int[] hloc = new int[2];
                                fhost.getLocationOnScreen(hloc);
                                float want = hloc[0] + hw / 2f;
                                float got = loc[0] + pw / 2f;
                                float dx = want - got;
                                if (Math.abs(dx) > 1f)
                                    progressView.setTranslationX(
                                            progressView.getTranslationX() + dx);
                                if (!pillCenterDiagDone) {
                                    pillCenterDiagDone = true;
                                    DouyinDiag.send(appCtx,
                                            "pill centered hostW=" + hw
                                            + " pillW=" + pw
                                            + " dx=" + Math.round(dx));
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                    final int gen = progressGen;
                    new Handler(Looper.getMainLooper()).postDelayed(
                            new Runnable() {
                        @Override public void run() {
                            if (gen != progressGen) return;
                            removePill();
                        }
                    }, done ? 2500 : 30000);
                } catch (Throwable t) {
                    XposedBridge.log(TAG + "progress pill err " + t);
                }
            }
        });
    }

    private static void removePill() {
        try {
            if (progressHost != null && progressHost.getParent() != null)
                ((ViewGroup) progressHost.getParent()).removeView(progressHost);
            else if (progressView != null && progressView.getParent() != null)
                ((ViewGroup) progressView.getParent()).removeView(progressView);
        } catch (Throwable ignored) {}
        progressView = null;
        progressHost = null;
    }

}
