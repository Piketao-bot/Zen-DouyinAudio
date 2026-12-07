package com.zen.douyinaudio;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Color;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileWriter;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Pattern;

import de.robv.android.xposed.AndroidAppHelper;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

// Threads translation (v3.27), fully isolated from Douyin/XHS code:
// MainHook dispatches here only for com.instagram.barcelona.
//
// TRIGGER (no fake button): Threads 457's feed is Jetpack Compose — one
// ComposeView, no real TextViews — so there is no reliable view to attach
// a "Translate" button to without the app's APK to inspect. The reliable
// trigger is the app's own "Copy text" action (long-press a post, or the
// post's ••• menu): it puts the post text on the clipboard, which is a
// stable Android API with no obfuscated classes and no version pinning.
// We intercept the clipboard set, translate via Google's free endpoint
// (no key), and show original + translation in a dialog. "Copy link"
// (a bare URL) is ignored, as are short single tokens (usernames).
// If Threads ever removes the copy-text action, this feature silently
// does nothing — it never crashes the app and never shows a dead button.
public final class ThreadsHook {
    private static final String TAG = "ZenThreads: ";
    private static final String THREADS_PKG = "com.instagram.barcelona";
    private static final String GTX_URL =
            "https://translate.googleapis.com/translate_a/single"
            + "?client=gtx&sl=auto&tl=zh-CN&dt=t&q=";
    private static final Pattern URL_ONLY =
            Pattern.compile("(?i)^https?://\\S+$");
    private static final long DEDUP_MS = 15000;

    private static volatile Activity lastActivity;
    private static volatile String lastText = "";
    private static volatile long lastTime = 0;
    private static volatile long suppressUntilMs = 0;
    private static volatile boolean readyToastShown = false;

    private ThreadsHook() {
    }

    public static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!THREADS_PKG.equals(lpparam.packageName)) return;
        if (!lpparam.packageName.equals(lpparam.processName)) return;
        XposedBridge.log(TAG + "loaded into " + lpparam.processName);

        // Track the foreground activity for dialogs/toasts.
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onResume",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                lastActivity = (Activity) param.thisObject;
                            } catch (Throwable ignored) {
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "activity hook failed: " + t);
        }

        // Path 1: modern ClipboardManager.setPrimaryClip
        try {
            XposedHelpers.findAndHookMethod(android.content.ClipboardManager.class,
                    "setPrimaryClip", ClipData.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                ClipData clip = (ClipData) param.args[0];
                                if (clip == null || clip.getItemCount() == 0) return;
                                Context ctx = appContext();
                                if (ctx == null) return;
                                CharSequence cs = clip.getItemAt(0).coerceToText(ctx);
                                if (cs != null) onClipText(cs.toString());
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "clip1 error: " + t);
                            }
                        }
                    });
            XposedBridge.log(TAG + "hooked ClipboardManager");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook1 failed: " + t);
        }

        // Path 2: legacy android.text.ClipboardManager.setText
        try {
            XposedHelpers.findAndHookMethod(android.text.ClipboardManager.class,
                    "setText", CharSequence.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (param.args[0] != null) {
                                    onClipText(param.args[0].toString());
                                }
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "clip2 error: " + t);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook2 failed: " + t);
        }

        // Path 3: IClipboard service proxy (direct binder calls)
        try {
            Class<?> proxy = Class.forName("android.content.IClipboard$Stub$Proxy",
                    false, lpparam.classLoader);
            XposedBridge.hookAllMethods(proxy, "setPrimaryClip", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        for (Object a : param.args) {
                            if (a instanceof ClipData) {
                                ClipData clip = (ClipData) a;
                                if (clip.getItemCount() == 0) return;
                                Context ctx = appContext();
                                if (ctx == null) return;
                                CharSequence cs = clip.getItemAt(0).coerceToText(ctx);
                                if (cs != null) onClipText(cs.toString());
                                break;
                            }
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "clip3 error: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook3 failed: " + t);
        }

        if (!readyToastShown) {
            readyToastShown = true;
            toast("Zen：复制帖子文字即可翻译");
        }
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

    private static void toast(final String msg) {
        final Context ctx = lastActivity != null ? lastActivity : appContext();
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

    // ---------- clipboard -> translate ----------

    private static void onClipText(String text) {
        if (text == null) return;
        long now = System.currentTimeMillis();
        if (now < suppressUntilMs) return; // our own "copy translation" tap
        String t = text.trim();
        if (t.length() < 10) return; // usernames, single words
        if (URL_ONLY.matcher(t).matches()) return; // "Copy link", not text
        boolean hasSpace = t.indexOf(' ') >= 0 || t.indexOf('\n') >= 0;
        boolean hasNonAscii = false;
        for (int i = 0; i < t.length(); i++) {
            if (t.charAt(i) > 127) {
                hasNonAscii = true;
                break;
            }
        }
        if (!hasSpace && !hasNonAscii) return; // single ASCII token
        if (t.equals(lastText) && now - lastTime < DEDUP_MS) return;
        lastText = t;
        lastTime = now;
        log("clip text (" + t.length() + " chars): "
                + (t.length() > 80 ? t.substring(0, 80) + "..." : t));
        toast("Zen：正在翻译…");
        final String req = t.length() > 4500 ? t.substring(0, 4500) : t;
        new Thread(new Runnable() {
            @Override
            public void run() {
                String trans = null;
                String err = null;
                try {
                    trans = translate(req);
                } catch (Throwable e) {
                    err = String.valueOf(e);
                }
                final String fTrans = trans;
                final String fErr = err;
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                    @Override
                    public void run() {
                        if (fTrans == null) {
                            log("translate failed: " + fErr);
                            toast("Zen：翻译失败，请检查网络");
                            return;
                        }
                        if (fTrans.trim().equals(req.trim())) {
                            log("already Chinese, skip dialog");
                            return; // already Chinese: nothing to show
                        }
                        log("translated ok (" + fTrans.length() + " chars)");
                        showDialog(req, fTrans);
                    }
                });
            }
        }, "ZenThreadsTranslate").start();
    }

    // Google free endpoint (no key). Response is a JSON-ish array:
    // [[["译文","原文",null,null,10],["译文2","原文2",...]],null,"en",...]
    // We concatenate every translated segment.
    private static String translate(String text) throws Exception {
        String url = GTX_URL + URLEncoder.encode(text, "UTF-8");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 "
                + "Chrome/120.0 Mobile Safari/537.36");
        c.setInstanceFollowRedirects(true);
        int code = c.getResponseCode();
        if (code != 200) throw new Exception("HTTP " + code);
        InputStream in = c.getInputStream();
        BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[4096];
        int n;
        while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
        r.close();
        String json = sb.toString();
        String out = parseTranslation(json);
        if (out == null || out.length() == 0) {
            throw new Exception("parse failed: "
                    + (json.length() > 120 ? json.substring(0, 120) : json));
        }
        return out;
    }

    // Concatenate the translated segments: after "[[[" repeatedly parse a
    // JSON string, then jump to the next "],[" segment boundary. A raw
    // "],[" cannot occur inside a JSON string value (quotes are escaped),
    // so the boundary search is safe.
    private static String parseTranslation(String json) {
        int i = json.indexOf("[[[\"");
        if (i < 0) return null;
        i += 3; // at the opening quote of the first translated segment
        StringBuilder out = new StringBuilder();
        while (true) {
            int end = parseJsonString(json, i);
            if (end < 0) break;
            out.append(jsonStringValue(json, i, end));
            int next = json.indexOf("],[\"", end);
            if (next < 0) break;
            i = next + 3; // opening quote of the next translated segment
        }
        return out.toString();
    }

    // Parse a JSON string starting at index start (which must be '"').
    // Returns the index just past the closing quote, or -1 on failure.
    private static int parseJsonString(String s, int start) {
        if (start < 0 || start >= s.length() || s.charAt(start) != '"') return -1;
        int i = start + 1;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == '"') return i + 1;
            i++;
        }
        return -1;
    }

    // Unescape the JSON string in s[start..end) (including quotes).
    private static String jsonStringValue(String s, int start, int end) {
        StringBuilder out = new StringBuilder();
        int i = start + 1;
        int stop = end - 1;
        while (i < stop) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < stop) {
                char e = s.charAt(i + 1);
                switch (e) {
                    case 'n':
                        out.append('\n');
                        i += 2;
                        break;
                    case 't':
                        out.append('\t');
                        i += 2;
                        break;
                    case 'r':
                        out.append('\r');
                        i += 2;
                        break;
                    case 'b':
                        out.append('\b');
                        i += 2;
                        break;
                    case 'f':
                        out.append('\f');
                        i += 2;
                        break;
                    case 'u':
                        if (i + 5 < stop) {
                            try {
                                out.append((char) Integer.parseInt(
                                        s.substring(i + 2, i + 6), 16));
                            } catch (Throwable ignored) {
                            }
                            i += 6;
                        } else {
                            i += 2;
                        }
                        break;
                    default:
                        out.append(e);
                        i += 2;
                        break;
                }
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    // ---------- result dialog ----------

    private static void showDialog(final String orig, final String trans) {
        final Activity a = lastActivity;
        if (a == null || a.isFinishing()) {
            toast(trans.length() > 120 ? trans.substring(0, 120) + "…" : trans);
            return;
        }
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (a.isFinishing()) return;
                    ScrollView sv = new ScrollView(a);
                    LinearLayout ll = new LinearLayout(a);
                    ll.setOrientation(LinearLayout.VERTICAL);
                    int pad = dp(a, 18);
                    ll.setPadding(pad, pad, pad, pad);
                    TextView origTv = new TextView(a);
                    origTv.setText(orig);
                    origTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                    origTv.setTextColor(Color.parseColor("#888888"));
                    ll.addView(origTv, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT));
                    TextView sep = new TextView(a);
                    sep.setText("—— 译文 ——");
                    sep.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                    sep.setTextColor(Color.parseColor("#888888"));
                    sep.setPadding(0, dp(a, 12), 0, dp(a, 4));
                    ll.addView(sep, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT));
                    TextView transTv = new TextView(a);
                    transTv.setText(trans);
                    transTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
                    transTv.setTextColor(Color.parseColor("#111111"));
                    ll.addView(transTv, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT));
                    sv.addView(ll);
                    new AlertDialog.Builder(a)
                            .setTitle("Zen 翻译")
                            .setView(sv)
                            .setPositiveButton("复制译文",
                                    new DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(DialogInterface d,
                                                int which) {
                                            try {
                                                suppressUntilMs =
                                                        System.currentTimeMillis() + 3000;
                                                ClipboardManager cm =
                                                        (ClipboardManager) a.getSystemService(
                                                                Context.CLIPBOARD_SERVICE);
                                                cm.setPrimaryClip(ClipData.newPlainText(
                                                        "Zen 翻译", trans));
                                                Toast.makeText(a, "译文已复制",
                                                        Toast.LENGTH_SHORT).show();
                                            } catch (Throwable ignored) {
                                            }
                                        }
                                    })
                            .setNegativeButton("关闭", null)
                            .show();
                } catch (Throwable t) {
                    log("dialog failed: " + t);
                    toast(trans.length() > 120 ? trans.substring(0, 120) + "…" : trans);
                }
            }
        });
    }

    private static int dp(Context c, int v) {
        return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
    }
}
