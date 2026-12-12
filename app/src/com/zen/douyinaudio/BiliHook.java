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
BiliDiag.send(currentContext(), "hook init 1.5");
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
BiliDiag.send(currentContext(), "hook ver 1.5 copy key=" + key
        + " page=" + page + " mode=" + (audio ? "audio" : "video")
        + " dt=" + dt);
lastKey = key;
lastTrigger = now;

Context ctx = currentContext();
if (ctx == null) {
XposedBridge.log(TAG + "no context for save");
return;
}
Intent intent = new Intent();
intent.setClassName("com.zen.douyinaudio",
        "com.zen.douyinaudio.SaveService");
intent.putExtra("url", b23 != null ? b23 : "");
intent.putExtra("bvid", bvid);
intent.putExtra("aid", aid);
intent.putExtra("page", page);
intent.putExtra("mode", audio ? "bili_audio" : "bili_video");
intent.putExtra("hookDt", dt);
String cookie = findCookie(ctx);
BiliDiag.send(ctx, "cookie " + (cookie != null
        ? "found len=" + cookie.length() : "none"));
if (cookie != null) intent.putExtra("cookie", cookie);
try {
if (android.os.Build.VERSION.SDK_INT >= 26)
ctx.startForegroundService(intent);
else
ctx.startService(intent);
} catch (Throwable t) {
XposedBridge.log(TAG + "start service failed, in-process fallback: " + t);
BiliDiag.send(ctx, "startService FAIL err=" + t
        + " mode=" + (audio ? "bili_audio" : "bili_video") + " key=" + key);
final Context app = ctx.getApplicationContext();
final String fbvid = bvid, faid = aid, fb23 = b23;
final int fpage = page;
final boolean faudio = audio;
final long fdt = dt;
final String fcookie = cookie;
new Thread(new Runnable() {
@Override public void run() {
try {
BiliSave.run(app, fbvid, faid, fb23, fpage,
        faudio ? "bili_audio" : "bili_video", fdt, fcookie);
} catch (Throwable ex) {
Saver.toast(app, "保存失败：" + Saver.shortReason(ex));
}
}
}, "ZenBiliSave").start();
}
BiliDiag.send(ctx, "dispatch mode=" + (audio ? "bili_audio" : "bili_video")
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
