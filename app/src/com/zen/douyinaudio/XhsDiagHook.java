package com.zen.douyinaudio;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.PopupWindow;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

// Diagnostic-only hook for Xiaohongshu (com.xingin.xhs), fully isolated from
// the Douyin code paths. Round 2 (2026-12-06): keeps round-1 URL/activity
// capture and adds (a) clipboard capture, (b) dialog/popup dumps so the
// share panel's structure and the hosting activity's intent extras can be
// inspected, and (c) a one-shot on-device download of the first fresh
// progressive .mp4 stream to Download/ZenXhsTest.mp4 for watermark checks.
public final class XhsDiagHook {
    private static final String TAG = "ZenXhsDiag: ";
    private static final Set<String> seen = new HashSet<>();
    private static volatile boolean toastLoadedShown = false;
    private static volatile boolean toastCaptureShown = false;
    private static volatile Context toastContext;
    private static volatile Activity lastActivity;

    private XhsDiagHook() {
    }

    public static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!lpparam.packageName.equals(lpparam.processName)) return;
        XposedBridge.log(TAG + "loaded into " + lpparam.processName);
        hookUrlConstructor();
        hookOkHttp(lpparam.classLoader);
        hookExoDataSpec(lpparam.classLoader);
        hookMediaPlayer();
        hookActivityResume();
        hookClipboard(lpparam);
        hookDialogShow();
        hookPopupShow();
    }

    // ---------- capture plumbing ----------

    private static boolean interesting(String u) {
        if (u == null) return false;
        String s = u.toLowerCase(Locale.US);
        if (!s.startsWith("http://") && !s.startsWith("https://")) return false;
        if (s.contains(".mp4") || s.contains("/stream/") || s.contains("sns-video")) return true;
        if ((s.contains("rednotecdn") || s.contains("xhscdn")) && s.contains("video")) return true;
        return s.contains("/api/") && s.contains("note");
    }

    private static String stamp() {
        return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
    }

    private static void writeLine(String line) {
        XposedBridge.log(TAG + line);
        try {
            File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            File f = new File(dir, "ZenXhsDiag.txt");
            FileWriter w = new FileWriter(f, true);
            w.write(line);
            w.write("\n");
            w.close();
        } catch (Throwable ignored) {
        }
    }

    private static synchronized void record(String source, String url) {
        if (!interesting(url)) return;
        String key = source + "|" + url;
        synchronized (seen) {
            if (!seen.add(key)) return;
        }
        writeLine(stamp() + " [" + source + "] " + url);
        if (!toastCaptureShown && (url.contains(".mp4") || url.contains("/stream/"))) {
            toastCaptureShown = true;
            toast("Zen诊断：抓到视频地址 ✓");
        }
        maybeDownloadTestVideo(url);
    }

    private static synchronized void recordActivity(String className) {
        String key = "ACT|" + className;
        synchronized (seen) {
            if (!seen.add(key)) return;
        }
        writeLine(stamp() + " [activity] " + className);
    }

    private static void toast(final String msg) {
        final Context ctx = toastContext;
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

    // ---------- one-shot on-device test downloads ----------

    private static final AtomicBoolean dl79Started = new AtomicBoolean(false);
    private static final AtomicBoolean dlSegStarted = new AtomicBoolean(false);

    private static void maybeDownloadTestVideo(String url) {
        if (url == null) return;
        String s = url.toLowerCase(Locale.US);
        if (s.contains("/stream/79/") && s.contains(".mp4")) {
            if (dl79Started.compareAndSet(false, true)) {
                downloadTo(url, "ZenXhsTest79.mp4", "无水印候选视频");
            }
        } else if (s.contains(".m4s")) {
            if (dlSegStarted.compareAndSet(false, true)) {
                downloadTo(url, "ZenXhsSeg.m4s", "视频分片");
            }
        }
    }

    private static void downloadTo(String url, final String fileName, final String label) {
        final String httpsUrl = url.startsWith("http://") ? "https://" + url.substring(7) : url;
        writeLine(stamp() + " [testdl-start] " + fileName + " <- " + httpsUrl);
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    HttpURLConnection conn = (HttpURLConnection) new URL(httpsUrl).openConnection();
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(60000);
                    conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36");
                    InputStream in = conn.getInputStream();
                    File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    File out = new File(dir, fileName);
                    FileOutputStream fos = new FileOutputStream(out);
                    byte[] buf = new byte[65536];
                    long total = 0;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        fos.write(buf, 0, n);
                        total += n;
                        if (total > 300L * 1024 * 1024) break;
                    }
                    fos.close();
                    in.close();
                    writeLine(stamp() + " [testdl-done] " + fileName + " bytes=" + total);
                    toast("Zen诊断：" + label + "已存到 Download/" + fileName);
                } catch (Throwable t) {
                    writeLine(stamp() + " [testdl-fail] " + fileName + " " + t);
                }
            }
        }, "zen-xhs-testdl").start();
    }

    // ---------- clipboard ----------

    private static void hookClipboard(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            XposedHelpers.findAndHookMethod(android.content.ClipboardManager.class,
                    "setPrimaryClip", ClipData.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                ClipData clip = (ClipData) param.args[0];
                                if (clip != null && clip.getItemCount() > 0 && clip.getItemAt(0) != null) {
                                    CharSequence txt = clip.getItemAt(0).getText();
                                    if (txt != null) writeLine(stamp() + " [clip] " + txt.toString());
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            XposedBridge.log(TAG + "hooked ClipboardManager (xhs)");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "clipboard hook failed: " + t);
        }
        try {
            Class<?> proxy = Class.forName("android.content.IClipboard$Stub$Proxy", false, lpparam.classLoader);
            XposedBridge.hookAllMethods(proxy, "setPrimaryClip", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        for (Object a : param.args) {
                            if (a instanceof ClipData) {
                                ClipData clip = (ClipData) a;
                                if (clip.getItemCount() > 0 && clip.getItemAt(0) != null) {
                                    CharSequence txt = clip.getItemAt(0).getText();
                                    if (txt != null) writeLine(stamp() + " [clip-proxy] " + txt.toString());
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.log(TAG + "hooked IClipboard proxy (xhs)");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "clipboard proxy hook failed: " + t);
        }
    }

    // ---------- dialog / popup dumps (share panel research) ----------

    private static void dumpTexts(View v, StringBuilder sb, int[] count) {
        if (v == null || count[0] > 60) return;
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
            for (int i = 0; i < g.getChildCount(); i++) dumpTexts(g.getChildAt(i), sb, count);
        }
    }

    private static void dumpTree(View v, StringBuilder sb, int[] count, int depth) {
        if (v == null || count[0] > 80) return;
        count[0]++;
        for (int i = 0; i < depth; i++) sb.append("  ");
        sb.append(v.getClass().getName());
        if (v instanceof TextView) {
            CharSequence t = ((TextView) v).getText();
            if (t != null && t.length() > 0) sb.append(" text='").append(t.toString().replace("\n", " ")).append("'");
        }
        if (v.isClickable()) sb.append(" [clickable]");
        sb.append("\n");
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) dumpTree(g.getChildAt(i), sb, count, depth + 1);
        }
    }

    private static void dumpIntentExtras() {
        try {
            Activity a = lastActivity;
            if (a == null) return;
            Intent intent = a.getIntent();
            if (intent == null) return;
            StringBuilder sb = new StringBuilder();
            sb.append(stamp()).append(" [intent] ").append(a.getClass().getName());
            if (intent.getData() != null) sb.append(" data=").append(intent.getData().toString());
            Bundle b = intent.getExtras();
            if (b != null) {
                for (String k : b.keySet()) {
                    Object v = null;
                    try {
                        v = b.get(k);
                    } catch (Throwable ignored) {
                    }
                    String vs = String.valueOf(v);
                    if (vs.length() > 300) vs = vs.substring(0, 300) + "…";
                    sb.append("\n    ").append(k).append(" = ").append(vs);
                }
            }
            writeLine(sb.toString());
        } catch (Throwable ignored) {
        }
    }

    private static void hookDialogShow() {
        try {
            XposedBridge.hookAllMethods(Dialog.class, "show", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Dialog d = (Dialog) param.thisObject;
                        writeLine(stamp() + " [dialog] " + d.getClass().getName());
                        if (d.getWindow() != null) {
                            StringBuilder sb = new StringBuilder();
                            dumpTexts(d.getWindow().getDecorView(), sb, new int[]{0});
                            if (sb.length() > 0) writeLine(stamp() + " [dialog-texts] " + sb.toString());
                        }
                        dumpIntentExtras();
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.log(TAG + "hooked Dialog.show");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "dialog hook failed: " + t);
        }
    }

    private static void hookPopupShow() {
        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    PopupWindow pw = (PopupWindow) param.thisObject;
                    writeLine(stamp() + " [popup] " + pw.getClass().getName());
                    View content = pw.getContentView();
                    if (content != null) {
                        StringBuilder sb = new StringBuilder();
                        dumpTexts(content, sb, new int[]{0});
                        if (sb.length() > 0) writeLine(stamp() + " [popup-texts] " + sb.toString());
                    }
                    dumpIntentExtras();
                    final PopupWindow fpw = pw;
                    new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                View c2 = fpw.getContentView();
                                if (c2 != null) {
                                    StringBuilder sb2 = new StringBuilder();
                                    dumpTree(c2, sb2, new int[]{0}, 0);
                                    writeLine(stamp() + " [popup-tree] " + sb2.toString());
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    }, 700);
                } catch (Throwable ignored) {
                }
            }
        };
        try {
            XposedBridge.hookAllMethods(PopupWindow.class, "showAtLocation", hook);
            XposedBridge.hookAllMethods(PopupWindow.class, "showAsDropDown", hook);
            XposedBridge.log(TAG + "hooked PopupWindow show");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "popup hook failed: " + t);
        }
    }

    // ---------- round-1 hooks (unchanged) ----------

    private static void hookUrlConstructor() {
        try {
            XposedBridge.hookAllConstructors(URL.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object o = param.thisObject;
                        if (o != null) record("URL", o.toString());
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.log(TAG + "hooked URL constructors");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "URL hook failed: " + t);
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
                        Object request = param.args[0];
                        Method urlMethod = request.getClass().getMethod("url");
                        Object httpUrl = urlMethod.invoke(request);
                        if (httpUrl != null) record("OkHttp", httpUrl.toString());
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.log(TAG + "hooked OkHttpClient.newCall");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "OkHttp hook failed: " + t);
        }
    }

    private static void hookExoDataSpec(ClassLoader cl) {
        String[] candidates = {
                "com.google.android.exoplayer2.upstream.DataSpec",
                "com.google.android.exoplayer2.upstream.DataSpec$Builder"
        };
        for (String name : candidates) {
            try {
                Class<?> c = Class.forName(name, false, cl);
                XposedBridge.hookAllConstructors(c, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            Object spec = param.thisObject;
                            Object uri = null;
                            try {
                                Field f = spec.getClass().getDeclaredField("uri");
                                f.setAccessible(true);
                                uri = f.get(spec);
                            } catch (Throwable ignored) {
                            }
                            if (uri == null) {
                                try {
                                    Method m = spec.getClass().getMethod("getUri");
                                    uri = m.invoke(spec);
                                } catch (Throwable ignored) {
                                }
                            }
                            if (uri != null) record("ExoDataSpec", uri.toString());
                        } catch (Throwable ignored) {
                        }
                    }
                });
                XposedBridge.log(TAG + "hooked " + name);
            } catch (Throwable t) {
                XposedBridge.log(TAG + "DataSpec hook failed for " + name + ": " + t);
            }
        }
    }

    private static void hookMediaPlayer() {
        try {
            XposedHelpers.findAndHookMethod(android.media.MediaPlayer.class, "setDataSource",
                    String.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.args[0] != null) record("MediaPlayer", param.args[0].toString());
                        }
                    });
            XposedBridge.log(TAG + "hooked MediaPlayer.setDataSource(String)");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "MediaPlayer(String) hook failed: " + t);
        }
        try {
            XposedHelpers.findAndHookMethod(android.media.MediaPlayer.class, "setDataSource",
                    Context.class, Uri.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.args[1] != null) record("MediaPlayer", param.args[1].toString());
                        }
                    });
            XposedBridge.log(TAG + "hooked MediaPlayer.setDataSource(Context,Uri)");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "MediaPlayer(Uri) hook failed: " + t);
        }
    }

    private static void hookActivityResume() {
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Activity a = (Activity) param.thisObject;
                        toastContext = a;
                        lastActivity = a;
                        recordActivity(a.getClass().getName());
                        if (!toastLoadedShown) {
                            toastLoadedShown = true;
                            toast("Zen诊断：小红书已加载 ✓");
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.log(TAG + "hooked Activity.onResume");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Activity hook failed: " + t);
        }
    }
}
