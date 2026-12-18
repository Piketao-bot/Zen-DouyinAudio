package com.zen.douyinaudio;

import android.app.Application;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

// Bilibili via PiliBro (org.BroTech.gege.pilibro, Flutter third-party
// client, 3.0.1 on Zen's phone), added 2026-12-12 (1.5bug72) at Zen's
// request: "用它这个做一个复制链接那个功能" — copy once = save video,
// copy same video again within 120s = save audio, loudness enhanced,
// same as Kuaishou/X.
//
// PiliBro is Flutter: its logic is AOT-compiled Dart, there are no app
// classes to hook. The copy-link feature needs none — Flutter's
// Clipboard.setData goes through the platform channel into
// ClipboardManager.setPrimaryClip, so the system clipboard hook (same
// as Kuaishou's) sees every copied link. The module process then
// resolves the BV id against Bilibili's public web API and downloads
// the DASH streams itself (BiliSave). Nothing of PiliBro's code is
// touched; if the clipboard hook misses, the diag shows it.
final class BiliHook {
private static final String TAG = "ZenBili: ";
private static final Pattern BV_PAT = Pattern.compile("BV[0-9A-Za-z]{10}");
private static final Pattern B23_PAT = Pattern.compile("https?://b23\\.tv/[0-9A-Za-z]+");
private static final Pattern AV_PAT = Pattern.compile("bilibili\\.com/video/av([0-9]+)");
private static final Pattern PAGE_PAT = Pattern.compile("[?&]p=([0-9]+)");
private static final long AUDIO_WINDOW_MS = 120000;
private static final long DEDUPE_MS = 2000;

private static volatile String lastKey = "";
private static volatile long lastTrigger = 0;
private static volatile String lastRawText = "";
private static volatile long lastRawTime = 0;

static void init(XC_LoadPackage.LoadPackageParam lpparam) {
if (!lpparam.packageName.equals(lpparam.processName)) return;
XposedBridge.log(TAG + "loaded 1.5");
BiliDiag.send(currentContext(), "hook init ver=1.6");
hookProgressPill();
hookSystemClipboard(lpparam);
}

private static void hookSystemClipboard(XC_LoadPackage.LoadPackageParam lpparam) {
try {
XposedHelpers.findAndHookMethod(android.content.ClipboardManager.class,
"setPrimaryClip", ClipData.class, new XC_MethodHook() {
@Override protected void afterHookedMethod(MethodHookParam param) {
ClipData clip = (ClipData) param.args[0];
if (clip != null && clip.getItemCount() > 0) {
CharSequence t = clip.getItemAt(0).getText();
if (t != null) handleCopied(t.toString());
}
}
});
} catch (Throwable t) {
XposedBridge.log(TAG + "system clipboard hook failed: " + t);
}
try {
Class<?> proxy = Class.forName("android.content.IClipboard$Stub$Proxy",
false, lpparam.classLoader);
XposedBridge.hookAllMethods(proxy, "setPrimaryClip", new XC_MethodHook() {
@Override protected void afterHookedMethod(MethodHookParam param) {
for (Object a : param.args) {
if (a instanceof ClipData) {
ClipData clip = (ClipData) a;
if (clip.getItemCount() > 0) {
CharSequence t = clip.getItemAt(0).getText();
if (t != null) handleCopied(t.toString());
}
break;
}
}
}
});
} catch (Throwable ignored) {}
}

private static void handleCopied(String text) {
try {
if (text == null) return;
// One copy can fire both clipboard hooks — dedupe raw text first.
long now = System.currentTimeMillis();
if (text.equals(lastRawText) && now - lastRawTime < 1000) return;
lastRawText = text;
lastRawTime = now;

String bvid = null;
Matcher m = BV_PAT.matcher(text);
if (m.find()) bvid = m.group();
String b23 = null;
Matcher m23 = B23_PAT.matcher(text);
if (m23.find()) b23 = m23.group();
String aid = null;
Matcher mav = AV_PAT.matcher(text);
if (mav.find()) aid = mav.group(1);
if (bvid == null && b23 == null && aid == null) return;

int page = 1;
Matcher mp = PAGE_PAT.matcher(text);
if (mp.find()) {
try { page = Integer.parseInt(mp.group(1)); } catch (Throwable ignored) {}
if (page < 1) page = 1;
}

// Key: BV id when known (stable across copies of the same video).
// b23.tv tokens may change per copy; BiliSave resolves them and its
// own window decision is authoritative there.
String key = bvid != null ? "bv:" + bvid
        : (aid != null ? "av:" + aid : "b23:" + b23);
long dt = lastTrigger > 0 ? now - lastTrigger : -1;
if (key.equals(lastKey) && dt >= 0 && dt < DEDUPE_MS) return;
boolean audio = key.equals(lastKey) && dt >= 0 && dt < AUDIO_WINDOW_MS;
BiliDiag.send(currentContext(), "hook ver 1.6 copy key=" + key
        + " page=" + page + " mode=" + (audio ? "audio" : "video")
        + " dt=" + dt);
lastKey = key;
lastTrigger = now;

Context ctx = currentContext();
if (ctx == null) {
XposedBridge.log(TAG + "no context for save");
return;
}
String cookie = findCookie(ctx);
BiliDiag.send(ctx, "cookie " + (cookie != null
        ? "found len=" + cookie.length() : "none"));
// 1.6bug59: save in the host process -- no foreground
// service, no notification-bar entry, pill only (Zen).
// Host is foreground while copying and not proxy-
// whitelisted; BiliSave connectSmart keeps traffic off
// the VPN exactly as it did from the module process.
final Context app = ctx.getApplicationContext();
final String fbvid = bvid, faid = aid, fb23 = b23;
final int fpage = page;
final boolean faudio = audio;
final String fcookie = cookie;
final long fdt = dt;
new Thread(new Runnable() {
@Override public void run() {
try {
String name = BiliSave.run(app, fbvid, faid, fb23, fpage,
faudio ? "bili_audio" : "bili_video", fdt, fcookie);
BiliDiag.send(app, "saved: " + name);
} catch (Throwable ex) {
BiliDiag.send(app, "save FAILED: " + ex);
BiliSave.progressDone(app, "Zen：保存失败："
+ Saver.shortReason(ex));
}
}
}, "ZenBiliSave").start();
BiliDiag.send(ctx, "dispatch in-process ver=1.6 mode=" + (audio ? "bili_audio" : "bili_video")
        + " key=" + key + " dt=" + dt);
} catch (Throwable t) {
XposedBridge.log(TAG + "handleCopied failed: " + t);
}
}

// 1.5bug72: Zen is logged into PiliBro (no premium) and wants 1080P.
// Unauthenticated playurl caps at 720P; with his own SESSDATA cookie
// the same API returns 1080P. The cookie lives in PiliBro's private
// storage (shared_preferences / hive); this hook runs in PiliBro's
// process so it can read those files. The value is passed only to
// the module's own SaveService and sent only to api.bilibili.com;
// diag logs presence/length, never the value.
private static volatile String cachedCookie = null;
private static volatile long cachedCookieTime = 0;
// Hive binary storage puts type/length bytes between cookie name
// and value, so the separator must swallow arbitrary bytes.
private static final Pattern SESS_PAT = Pattern.compile(
"SESSDATA.{0,16}?([0-9A-Za-z%_\\-\\*]{24,})", Pattern.DOTALL);
private static final Pattern JCT_PAT = Pattern.compile(
"bili_jct.{0,16}?([0-9a-fA-F]{32})", Pattern.DOTALL);
private static final Pattern UID_PAT = Pattern.compile(
"DedeUserID.{0,16}?([0-9]{4,})", Pattern.DOTALL);

private static String findCookie(Context ctx) {
try {
long now = System.currentTimeMillis();
if (cachedCookie != null && now - cachedCookieTime < 60000)
return cachedCookie;
String dataDir = ctx.getApplicationInfo().dataDir;
String[] found = new String[3]; // sess, jct, uid
long[] budget = new long[]{8 * 1024 * 1024};
scanDir(new java.io.File(dataDir, "files"), 0, found, budget);
if (found[0] == null)
scanDir(new java.io.File(dataDir, "shared_prefs"), 0, found, budget);
if (found[0] == null)
scanDir(new java.io.File(dataDir, "app_flutter"), 0, found, budget);
if (found[0] == null) {
StringBuilder dirs = new StringBuilder();
java.io.File[] top = new java.io.File(dataDir).listFiles();
if (top != null) {
for (java.io.File f : top) {
if (dirs.length() > 0) dirs.append(',');
dirs.append(f.getName());
if (f.isDirectory()) {
java.io.File[] sub = f.listFiles();
dirs.append('(').append(sub == null ? 0 : sub.length).append(')');
}
}
}
BiliDiag.send(ctx, "cookie scan miss dirs=" + dirs);
return null;
}
StringBuilder sb = new StringBuilder("SESSDATA=").append(found[0]);
if (found[1] != null) sb.append("; bili_jct=").append(found[1]);
if (found[2] != null) sb.append("; DedeUserID=").append(found[2]);
cachedCookie = sb.toString();
cachedCookieTime = now;
return cachedCookie;
} catch (Throwable t) {
XposedBridge.log(TAG + "findCookie failed: " + t);
return null;
}
}

private static void scanDir(java.io.File dir, int depth,
String[] found, long[] budget) {
if (depth > 3 || budget[0] <= 0) return;
java.io.File[] fs = dir.listFiles();
if (fs == null) return;
for (java.io.File f : fs) {
if (budget[0] <= 0) return;
if (f.isDirectory()) {
scanDir(f, depth + 1, found, budget);
continue;
}
long len = f.length();
if (len == 0 || len > 6 * 1024 * 1024) continue;
budget[0] -= len;
try {
byte[] buf = new byte[(int) len];
java.io.FileInputStream fis = new java.io.FileInputStream(f);
int off = 0, n;
while (off < buf.length
&& (n = fis.read(buf, off, buf.length - off)) > 0) off += n;
fis.close();
String s = new String(buf, 0, off, "ISO-8859-1");
if (found[0] == null) {
Matcher m = SESS_PAT.matcher(s);
if (m.find() && m.group(1).length() >= 16) found[0] = m.group(1);
}
if (found[1] == null) {
Matcher m = JCT_PAT.matcher(s);
if (m.find()) found[1] = m.group(1);
}
if (found[2] == null) {
Matcher m = UID_PAT.matcher(s);
if (m.find()) found[2] = m.group(1);
}
if (found[0] != null && found[1] != null && found[2] != null) return;
} catch (Throwable ignored) {}
}
}


// ---- Progress pill (1.6bug59, same centred style as Douyin) ----
// Save runs in this process; notes arrive by broadcast
// (BiliSave.progress) and render top-center: % + remaining.
private static volatile java.lang.ref.WeakReference<android.app.Activity> lastAct;
private static android.widget.TextView progressView;
private static android.widget.FrameLayout progressHost;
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
synchronized (BiliHook.class) {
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
BiliSave.PROGRESS_ACTION));
progressReceiverOn = true;
BiliDiag.send(app, "progress pill receiver registered ver=1.6");
} catch (Throwable t) {
XposedBridge.log(TAG + "progress receiver failed: " + t);
}
}
}

private static void progressNote(final String text, final boolean done) {
new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
@Override public void run() {
try {
progressGen++;
android.app.Activity act =
lastAct == null ? null : lastAct.get();
if (act == null || act.getWindow() == null) return;
android.view.View host = act.getWindow().getDecorView();
if (!(host instanceof android.view.ViewGroup)) return;
Context octx = host.getContext();
float density = octx.getResources()
.getDisplayMetrics().density;
if (progressView == null) {
progressView = new android.widget.TextView(octx);
progressView.setTextColor(0xFFFFFFFF);
progressView.setTextSize(13);
progressView.setSingleLine(false); progressView.setMaxLines(2); // 1.6bug60 wrap, no truncation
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
if (progressHost == null) {
progressHost = new android.widget.FrameLayout(octx);
progressHost.setPadding(0, 0, 0, 0);
}
if (progressView.getParent() != progressHost) {
if (progressView.getParent() != null)
((android.view.ViewGroup) progressView.getParent())
.removeView(progressView);
android.widget.FrameLayout.LayoutParams plp =
new android.widget.FrameLayout.LayoutParams(
android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
plp.gravity = android.view.Gravity.TOP
| android.view.Gravity.CENTER_HORIZONTAL;
progressHost.addView(progressView, plp);
}
if (progressHost.getParent() != host) {
if (progressHost.getParent() != null)
((android.view.ViewGroup) progressHost.getParent())
.removeView(progressHost);
android.widget.FrameLayout.LayoutParams hlp =
new android.widget.FrameLayout.LayoutParams(
android.view.ViewGroup.LayoutParams.MATCH_PARENT,
android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
hlp.gravity = android.view.Gravity.TOP
| android.view.Gravity.CENTER_HORIZONTAL;
hlp.topMargin = Math.round(112 * density) /*1.6bug60 below search/top bar*/;
hlp.leftMargin = 0;
hlp.rightMargin = 0;
((android.view.ViewGroup) host).addView(progressHost, hlp);
}
progressView.setTranslationX(0f);
progressView.setTranslationY(0f);
int hostW = host.getWidth();
if (hostW > 0)
progressView.setMaxWidth((int) (hostW * 0.86f));
progressView.setText(text);
progressView.setVisibility(android.view.View.VISIBLE);
progressHost.setVisibility(android.view.View.VISIBLE);
progressHost.bringToFront();
progressHost.requestLayout();
progressView.invalidate();
final android.view.View fhost = host;
progressView.post(new Runnable() {
@Override public void run() {
try {
if (progressView == null || progressHost == null) return;
int hw = fhost.getWidth();
int pw = progressView.getWidth();
if (hw <= 0 || pw <= 0) return;
int[] loc = new int[2];
progressView.getLocationOnScreen(loc);
int[] hloc = new int[2];
fhost.getLocationOnScreen(hloc);
float dx = (hloc[0] + hw / 2f) - (loc[0] + pw / 2f);
if (Math.abs(dx) > 1f)
progressView.setTranslationX(
progressView.getTranslationX() + dx);
} catch (Throwable ignored) {
}
}
});
final int gen = progressGen;
new android.os.Handler(android.os.Looper.getMainLooper())
.postDelayed(new Runnable() {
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
((android.view.ViewGroup) progressHost.getParent())
.removeView(progressHost);
else if (progressView != null && progressView.getParent() != null)
((android.view.ViewGroup) progressView.getParent())
.removeView(progressView);
} catch (Throwable ignored) {}
progressView = null;
progressHost = null;
}

private static Context currentContext() {
try {
Object app = XposedHelpers.callStaticMethod(
Class.forName("android.app.ActivityThread"),
"currentApplication");
return app instanceof Application ? (Application) app : null;
} catch (Throwable t) {
return null;
}
}
}
