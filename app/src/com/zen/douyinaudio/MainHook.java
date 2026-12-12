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
        // Kuaishou: fully isolated branch, added 2026-12-11 (1.6bug1).
        if ("com.smile.gifmaker".equals(lpparam.packageName)) {
            try {
                KuaishouHook.init(lpparam);
            } catch (Throwable t) {
                XposedBridge.log(TAG + "kuaishou init failed: " + t);
            }
            return;
        }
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
        if (!DOUYIN_PKG.equals(lpparam.packageName)) return;
        if (!lpparam.packageName.equals(lpparam.processName)) return;
        XposedBridge.log(TAG + "loaded into process " + lpparam.processName);
        // TEST 1.3-test1: share-panel 帮上热门 -> 保存视频 (isolated class).
        try {
            DouyinVideoHook.init(lpparam);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "douyin video init failed: " + t);
        }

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
                int route = DouyinVideoHook.routeClipboard(u);
                if (route == DouyinVideoHook.ROUTE_VIDEO) {
                    DouyinVideoHook.diagUrl(u);
                    onShareLink(ctx, u, true);
                } else if (route == DouyinVideoHook.ROUTE_AUDIO) {
                    onShareLink(ctx, u, false);
                }
                // ROUTE_IGNORE: duplicate clipboard event for the link
                // just saved as video; never fall through to audio.
                break;
            }
        }
    }

    // Hands the job to the module's own SaveService so it survives app/page
    // switches. BUT: an app that has never been launched sits in Android's
    // "stopped" state and the system silently refuses to start its service —
    // so check that first and fall back to in-process saving (plus a one-time
    // "tap the Zen icon" hint) when stopped.
    private void onShareLink(final Context ctx, final String shareUrl, final boolean video) {
        long now = System.currentTimeMillis();
        if (!video) {
            if (shareUrl.equals(lastUrl) && now - lastTime < 15000) return;
            lastUrl = shareUrl;
            lastTime = now;
        }
        boolean stopped = false;
        try {
            android.content.pm.ApplicationInfo ai =
                    ctx.getPackageManager().getApplicationInfo("com.zen.douyinaudio", 0);
            stopped = (ai.flags & android.content.pm.ApplicationInfo.FLAG_STOPPED) != 0;
        } catch (Throwable ignored) {
        }
        XposedBridge.log(TAG + "our app stopped=" + stopped);
        if (stopped) {
            Saver.toast(ctx, "先点一下桌面上的 Zen 图标激活一次");
            runInProcess(ctx, shareUrl, video);
            return;
        }
        try {
            Intent i = new Intent();
            i.setClassName("com.zen.douyinaudio", "com.zen.douyinaudio.SaveService");
            i.setAction("com.zen.douyinaudio.SAVE");
            i.putExtra("url", shareUrl);
            i.putExtra("mode", video ? "video" : "audio");
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
            XposedBridge.log(TAG + "handed to SaveService: " + shareUrl);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "service start failed, in-process fallback: " + t);
            runInProcess(ctx, shareUrl, video);
        }
    }

    private void runInProcess(final Context ctx, final String shareUrl, final boolean video) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (video) Saver.runVideo(ctx, shareUrl); else Saver.run(ctx, shareUrl);
                } catch (Throwable e) {
                    XposedBridge.log(TAG + "job failed: " + e);
                    Saver.toast(ctx, video ? "视频保存失败：" + Saver.shortReason(e)
                            : "音频保存失败，看LSPosed日志");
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
}
