package com.zen.douyinaudio;

import android.app.Application;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

// Kuaishou （快手） 14.11.20.51705, 1.5. Analysis was done on 14.5.20.48596
// (see ~/workspace/kuaishou-apk/ANALYSIS-14.5.md); obfuscated single-letter
// names may have shifted, so every hook below is discovered at runtime and
// fails open (logs, never crashes) if a class/method is missing.
//
// Save flow — same as X:
// copy link once -> save video
// copy same link again within 120s -> save audio (dedupe < 2s)
// The copied text is e.g. "https://v.kuaishou.com/n7f972uL @杨小萍 发了一个快手
// 作品，一起来看！点击链接，打开直接观看！" — only the URL is used,
// the "分享朋友" text is stripped, never sent anywhere.
// Deterministic binding: the video/audio URLs come from the feed data layer
// (FeedDeserializer cache, keyed by numeric photoId), resolved in Kuaishou's
// own process and passed to SaveService as intent extras.
//
// 1.5bug52 correction — Kuaishou mints a NEW short-link token on EVERY copy
// (diag 20:31: same video, tokens JaYF4Jnb then nMdWE2f2 8s apart), so the
// raw short URL must NEVER be the dedupe/audio key. Each short link is
// resolved to its photoId first (302 redirect carries photoId=...), and the
// photoId is the key: same photoId within 120s = audio, different = video.
final class KuaishouHook {
private static final String TAG = "ZenKS: ";
private static final Pattern URL_PAT = Pattern.compile("https?://[^\\s\\u3000]+");
private static final Pattern NUM_ID_PAT = Pattern.compile("(?<![0-9])([0-9]{15,19})(?![0-9])");
private static final long AUDIO_WINDOW_MS = 120000;
private static final long DEDUPE_MS = 2000;

private static volatile String lastKey = "";
private static volatile String lastPhotoId = null;
private static volatile long lastTrigger = 0;
private static volatile String lastRawText = "";
private static volatile long lastRawTime = 0;

private static volatile boolean feedHookOk = false;
private static volatile boolean clipHookOk = false;

private static final class Entry {
final String photoId;
final String videoUrl;
final String audioUrl;
final String webUrl;
final long time;
Entry(String p, String v, String a, long t) { this(p, v, a, null, t); }
Entry(String p, String v, String a, String w, long t) {
photoId = p; videoUrl = v; audioUrl = a; webUrl = w; time = t;}
}

// photoId -> feed entry, insertion-ordered, capped.
private static final Map<String, Entry> CACHE = new LinkedHashMap<String, Entry>() {
@Override protected boolean removeEldestEntry(Map.Entry<String, Entry> e) {
return size() > 50;
}
};
private static volatile Entry lastEntry = null;

static void init(XC_LoadPackage.LoadPackageParam lpparam) {
if (!lpparam.packageName.equals(lpparam.processName)) return;
// 1.5: Lite (com.kuaishou.nebula) shares this hook. Flavor tags
// the diag lines so regular vs Lite can be told apart.
flavor = "com.kuaishou.nebula".equals(lpparam.packageName) ? "lite" : "ks";
XposedBridge.log(TAG + "loaded 1.5 " + flavor);
// Write the build into the diag file: the 21:21 diag proved the
// phone can run a stale build (its nocache line format did not
// exist in 1.5bug52's source), so the version must be visible here.
KuaishouDiag.send(currentContext(), "hook init 1.5");
hookFeedDeserializer(lpparam);
hookQPhotoCache(lpparam);
hookClipboardInterceptor(lpparam);
hookSystemClipboard(lpparam);
hookToast();
hookCopyBanner();
hookPromoLabel();
hookProgressPill();
}

// ---- Cached reflection (1.5bug55) --------------------------------------
// The feed/QPhoto hooks fire on Kuaishou's UI/feed threads, many times
// a second while scrolling. getMethod/findField/Class.forName on every
// call plus a diag broadcast per item stalled the feed (grey avatars,
// heavy lag). Cache every reflective lookup once; fast-path out when
// the work is already done.
private static volatile Method cachedPhotoIdMethod = null;
private static volatile Method cachedPhotoTypeFromInt = null;
private static volatile Method cachedIsAdMethod = null;
private static volatile Class<?> cachedPhotoTypeClass = null;
private static final java.util.Map<Class<?>, Field> cachedMUrlField =
        new java.util.HashMap<Class<?>, Field>();
private static final java.util.Map<Class<?>, Field> cachedMUrlsField =
        new java.util.HashMap<Class<?>, Field>();
private static final java.util.Map<Class<?>, Field> cachedMUrlSingleField =
        new java.util.HashMap<Class<?>, Field>();
// 1.5: the player calls getVideoUrls()/getSoundTrack() on the
// same QPhoto object over and over while a video plays. Cache the
// photoId per QPhoto instance so getPhotoId() is reflected-invoked
// once per object instead of once per call. Weak keys: entries die
// with the QPhoto object, no leak. "" sentinel = getPhotoId gave null.
private static final java.util.WeakHashMap<Object, String> qphotoPidCache =
        new java.util.WeakHashMap<Object, String>();

private static Method photoIdMethodFor(Object photo) {
    Method m = cachedPhotoIdMethod;
    if (m != null) return m;
    try {
        m = photo.getClass().getMethod("getPhotoId");
        cachedPhotoIdMethod = m;
        return m;
    } catch (Throwable t) {
        return null;
    }
}

private static Field cachedField(java.util.Map<Class<?>, Field> cache,
        Class<?> c, String name) {
    Field f = cache.get(c);
    if (f != null) return f;
    f = findField(c, name);
    if (f != null) cache.put(c, f);
    return f;
}

// ---- Feed data layer: cache URLs + filter ads -------------------------

private static volatile int feedCalls = 0;
private static volatile boolean verLogged = false;
private static volatile String flavor = "ks";

private static void hookFeedDeserializer(XC_LoadPackage.LoadPackageParam lp) {
try {
Class<?> cls = Class.forName(
"com.kuaishou.android.model.feed.FeedDeserializer", false, lp.classLoader);
XposedBridge.hookAllMethods(cls, "deserialize", new XC_MethodHook() {
@Override protected void afterHookedMethod(MethodHookParam param) {
try {
int n = ++feedCalls;
if (param.args.length == 0 || param.args[0] == null) {
if (n <= 5) KuaishouDiag.send(currentContext(), "feed call#" + n + " noargs");
return;
}
Object json = jCall(param.args[0], "getAsJsonObject");
if (json == null && param.args[0] != null
&& param.args[0].getClass().getName().contains("JsonObject")) {
json = param.args[0];
}
if (n <= 5) KuaishouDiag.send(currentContext(), "feed call#" + n
+ " arg=" + (param.args[0]==null?"null":param.args[0].getClass().getName())
+ " result=" + (param.getResult()==null?"null":param.getResult().getClass().getName())
+ " json=" + (json!=null)
+ " keys=" + jsonKeys(json)
+ " mAd=" + (fieldVal(param.getResult(), "mAd") != null));
// 1.6bug50: Lite promo ads leaked because json parse failed
// (diag: every feed call nojson) so the ad filter never ran.
// Check the deserialized result itself, json or not.
if (param.getResult() != null && isAdResult(param.getResult())) {
param.setResult(null);
KuaishouDiag.send(currentContext(), "ad dropped (result) call#" + n);
return;
}
if (json == null) return;
String photoId = jsonLongStr(json, "photo_id");
if (n <= 5 || n % 50 == 0) {
KuaishouDiag.send(currentContext(), "feed call#" + n
+ " photoId=" + photoId
+ " hasMainMv=" + jHas(json, "main_mv_urls")
+ " hasSound=" + jHas(json, "soundTrack")
+ " hasAd=" + jHas(json, "ad")
+ " type=" + jsonLong(json, "type", -1));
}
if (photoId == null) return;
if (isAd(json, param.getResult())) {
// Ad / merchant / commodity item: drop it from the
// feed the same way X drops promoted items.
param.setResult(null);
XposedBridge.log(TAG + "ad dropped photoId=" + photoId);
return;
}
String videoUrl = firstUrl(json, "main_mv_urls");
String audioUrl = null;
try {
Object st = jGet(json, "soundTrack");
if (st!= null) audioUrl = firstUrl(st, "audioUrls");
} catch (Throwable ignored) {}
if (videoUrl == null && audioUrl == null) return;
Entry e = new Entry(photoId, videoUrl, audioUrl,
System.currentTimeMillis());
synchronized (CACHE) { CACHE.put(photoId, e);}
lastEntry = e;
KuaishouDiag.send(currentContext(),
"feed photoId=" + photoId
+ " video=" + (videoUrl!= null)
+ " audio=" + (audioUrl!= null));
} catch (Throwable t) {
XposedBridge.log(TAG + "feed hook err " + t);
}
}
});
XposedBridge.log(TAG + "FeedDeserializer hooked");
feedHookOk = true;
KuaishouDiag.send(currentContext(), "feedHook ok");
} catch (Throwable t) {
XposedBridge.log(TAG + "FeedDeserializer install err " + t);
KuaishouDiag.send(currentContext(), "feedHook FAIL " + t);
}
}

private static boolean isAd(Object json, Object result) {
try {
// Marker 1: non-null top-level "ad" object in feed JSON.
Object ad = jGet(json, "ad");
if (ad!= null &&!isJsonNull(ad)) return true;
long type = jsonLong(json, "type", -1);
// 1.5bug55 fast path: type 1 is a normal photo/video item and there
// is no "ad" object — skip the PhotoType enum + isAd() reflection
// entirely. That reflection ran on every feed item on the feed/UI
// thread and was a large part of the lag.
// 1.6bug50: promo videos are type 1 too; do not bypass isAd.
// Marker 2: PhotoType name for the item's type int (cached Method).
if (type >= 0) {
try {
if (cachedPhotoTypeClass == null) {
cachedPhotoTypeClass = Class.forName(
"com.kuaishou.android.model.feed.PhotoType");
cachedPhotoTypeFromInt =
cachedPhotoTypeClass.getMethod("fromInt", int.class);
}
Object en = cachedPhotoTypeFromInt.invoke(null, (int) type);
if (en!= null) {
String name = ((Enum<?>) en).name();
if (name.startsWith("AD") || name.contains("MERCHANT")
|| name.contains("COMMODITY")) return true;
}
} catch (Throwable ignored) {}
}
// Marker 3: QPhoto/BaseFeed isAd() (cached Method lookup).
if (result!= null) {
try {
if (cachedIsAdMethod == null
|| !cachedIsAdMethod.getDeclaringClass()
.isAssignableFrom(result.getClass())) {
cachedIsAdMethod = result.getClass().getMethod("isAd");
}
Object v = cachedIsAdMethod.invoke(result);
if (Boolean.TRUE.equals(v)) return true;
} catch (Throwable ignored) {}
}
} catch (Throwable ignored) {}
return false;
}


// 1.6bug51: diag 20:28 proved bug50 never fired: 150 feed calls,
// no ad dropped, json keys photo_id/main_mv_urls/ad/type all absent.
// Dex check (Lite 14.11.30 classes11): VideoFeed/ImageFeed have NO
// isAd()/getAdvertisement()/getPhotoType() methods at all — only a
// field mAd (PhotoAdvertisementPlaceHolder). PromotionCardFeed has
// mPromotionCardModel. QPhoto (player layer) has getAdvertisement().
// So check the fields directly.
private static volatile int adDropped = 0;

private static Object fieldVal(Object o, String name) {
if (o == null) return null;
try {
Field f = findField(o.getClass(), name);
if (f == null) return null;
f.setAccessible(true);
return f.get(o);
} catch (Throwable t) {
return null;
}
}

private static String jsonKeys(Object json) {
if (json == null) return "null";
try {
Method m = json.getClass().getMethod("keySet");
Object ks = m.invoke(json);
String s = String.valueOf(ks);
return s.length() > 300 ? s.substring(0, 300) : s;
} catch (Throwable t) {
return "err:" + t;
}
}

private static boolean isAdResult(Object result) {
try {
if (fieldVal(result, "mAd") != null) return true;
if (fieldVal(result, "mPromotionCardModel") != null) return true;
String cn = result.getClass().getSimpleName();
if (cn.contains("Promotion") || cn.contains("Advertisement")) return true;
try {
Method m = result.getClass().getMethod("isAd");
if (Boolean.TRUE.equals(m.invoke(result))) return true;
} catch (Throwable ignored) {}
try {
Method m = result.getClass().getMethod("getKIsAd");
Object v = m.invoke(result);
if (Boolean.TRUE.equals(v)) return true;
} catch (Throwable ignored) {}
try {
Method m = result.getClass().getMethod("getAdvertisement");
if (m.invoke(result) != null) return true;
} catch (Throwable ignored) {}
try {
Method m = result.getClass().getMethod("getPhotoType");
Object en = m.invoke(result);
if (en instanceof Enum) {
String name = ((Enum<?>) en).name();
if (name.startsWith("AD") || name.contains("MERCHANT")
|| name.contains("COMMODITY") || name.contains("PROMOT"))
return true;
}
} catch (Throwable ignored) {}
} catch (Throwable ignored) {}
return false;
}

// 1.6bug50 view-layer fallback: exact promo label on screen ->
// jump the vertical pager one page. Only exact short labels,
// throttled, and only when the label is actually visible.
private static volatile long lastAdSkip = 0;
private static void hookPromoLabel() {
try {
XposedHelpers.findAndHookMethod(TextView.class, "setText",
CharSequence.class, TextView.BufferType.class, new XC_MethodHook() {
@Override protected void afterHookedMethod(MethodHookParam param) {
try {
if (param.args.length == 0 || !(param.args[0] instanceof CharSequence)) return;
String t = param.args[0].toString().trim();
// 1.6bug51: exact match never fired in diag; label may carry
// suffixes. Short text starting with promo words only, and
// log what was seen so a miss is diagnosable.
if (t.length() > 8) return;
if (!t.startsWith("推广") && !t.startsWith("广告")
&& !t.startsWith("赞助")) return;
KuaishouDiag.send(currentContext(), "promo label seen text=" + t);
final TextView tv = (TextView) param.thisObject;
tv.postDelayed(new Runnable() {
@Override public void run() {
try {
if (!tv.isShown()) return;
long now = System.currentTimeMillis();
if (now - lastAdSkip < 3000) return;
lastAdSkip = now;
View root = tv.getRootView();
boolean jumped = jumpPager(root, 0);
KuaishouDiag.send(currentContext(),
"promo label skip jumped=" + jumped);
} catch (Throwable ignored) {}
}
}, 300);
} catch (Throwable ignored) {}
}
});
} catch (Throwable ignored) {}
}

private static boolean jumpPager(View v, int depth) {
if (v == null || depth > 12) return false;
String cn = v.getClass().getName();
if ((cn.contains("RecyclerView") || cn.contains("ViewPager"))
&& v.getHeight() > 1000) {
try {
Method m = v.getClass().getMethod("smoothScrollBy", int.class, int.class);
m.invoke(v, 0, v.getHeight());
return true;
} catch (Throwable ignored) {}
try { v.scrollBy(0, v.getHeight()); return true; }
catch (Throwable ignored) {}
}
if (v instanceof ViewGroup) {
ViewGroup g = (ViewGroup) v;
for (int i = 0; i < g.getChildCount(); i++)
if (jumpPager(g.getChildAt(i), depth + 1)) return true;
}
return false;
}

// ---- QPhoto cache source (1.5bug52) --------------------------------------
// FeedDeserializer never fired on 14.11 (cacheSize=0, no "feed photoId="
// lines) even though feedHook=true. The player itself calls
// QPhoto.getVideoUrls()/getSoundTrack() when a video plays, so cache from
// there too — same photoId-keyed entries, merged with feed entries.
private static void hookQPhotoCache(XC_LoadPackage.LoadPackageParam lp) {
try {
Class<?> q = Class.forName("com.yxcorp.gifshow.entity.QPhoto",
false, lp.classLoader);
XC_MethodHook h = new XC_MethodHook() {
@Override protected void afterHookedMethod(MethodHookParam param) {
try {
Object photo = param.thisObject;
if (photo == null) return;
String pid;
synchronized (qphotoPidCache) { pid = qphotoPidCache.get(photo); }
if (pid == null) {
Method gm = photoIdMethodFor(photo);
if (gm == null) return;
try {
Object v = gm.invoke(photo);
pid = v instanceof String ? (String) v : "";
} catch (Throwable t) {
return;
}
synchronized (qphotoPidCache) { qphotoPidCache.put(photo, pid); }
}
if (pid.length() == 0) return;
// 1.5bug55 fast path: the player calls these getters repeatedly
// for the same video while it plays (7 cache lines in 1s in the
// 21:44 diag). If this photo already has both URLs, do nothing.
synchronized (CACHE) {
Entry have = CACHE.get(pid);
if (have != null && have.videoUrl != null && have.audioUrl != null) return;
}
String videoUrl = null;
String audioUrl = null;
String m = param.method.getName();
if ("getVideoUrls".equals(m) && param.getResult() != null)
videoUrl = firstCdnUrl(param.getResult());
else if ("getSoundTrack".equals(m) && param.getResult() != null)
audioUrl = firstMusicUrl(param.getResult());
if (videoUrl == null && audioUrl == null) return;
synchronized (CACHE) {
Entry old = CACHE.get(pid);
String v = videoUrl != null ? videoUrl : (old != null ? old.videoUrl : null);
String a = audioUrl != null ? audioUrl : (old != null ? old.audioUrl : null);
boolean fresh = old == null
|| (videoUrl != null && old.videoUrl == null)
|| (audioUrl != null && old.audioUrl == null);
Entry e = new Entry(pid, v, a, System.currentTimeMillis());
CACHE.put(pid, e);
lastEntry = e;
if (fresh) KuaishouDiag.send(currentContext(),
"qphoto cache photoId=" + pid
+ " video=" + (v != null) + " audio=" + (a != null));
}
} catch (Throwable ignored) {}
}
};
XposedBridge.hookAllMethods(q, "getVideoUrls", h);
XposedBridge.hookAllMethods(q, "getSoundTrack", h);
XposedBridge.log(TAG + "QPhoto cache hooked");
KuaishouDiag.send(currentContext(), "qphotoHook ok");
} catch (Throwable t) {
XposedBridge.log(TAG + "QPhoto install err " + t);
KuaishouDiag.send(currentContext(), "qphotoHook FAIL " + t);
}
}

private static String callStringGetter(Object o, String name) {
try {
Method m = o.getClass().getMethod(name);
Object v = m.invoke(o);
return v instanceof String ? (String) v : null;
} catch (Throwable t) {
return null;
}
}

// First .mp4/.m4a URL out of a CDNUrl[] (field mUrl, cached per class).
private static String firstCdnUrl(Object arr) {
try {
int n = Array.getLength(arr);
for (int i = 0; i < n; i++) {
Object cdn = Array.get(arr, i);
if (cdn == null) continue;
Field f = cachedField(cachedMUrlField, cdn.getClass(), "mUrl");
if (f == null) continue;
f.setAccessible(true);
Object u = f.get(cdn);
if (u instanceof String && ((String) u).length() > 0) return (String) u;
}
} catch (Throwable ignored) {}
return null;
}

// Music.mUrls (CDNUrl[]) -> first audio URL.
private static String firstMusicUrl(Object music) {
try {
Field f = cachedField(cachedMUrlsField, music.getClass(), "mUrls");
if (f == null) return null;
f.setAccessible(true);
Object arr = f.get(music);
if (arr != null) return firstCdnUrl(arr);
Field u = cachedField(cachedMUrlSingleField, music.getClass(), "mUrl");
if (u == null) return null;
u.setAccessible(true);
Object v = u.get(music);
return v instanceof String ? (String) v : null;
} catch (Throwable ignored) {}
return null;
}

private static Field findField(Class<?> c, String name) {
while (c != null) {
try {
return c.getDeclaredField(name);
} catch (Throwable t) {
c = c.getSuperclass();
}
}
return null;
}

// ---- Clipboard: Kuaishou's own choke point ----------------------------

private static void hookClipboardInterceptor(XC_LoadPackage.LoadPackageParam lp) {
try {
Class<?> cls = Class.forName(
"com.kwai.privacykit.interceptor.ClipboardInterceptor",
false, lp.classLoader);
XC_MethodHook h = new XC_MethodHook() {
@Override protected void afterHookedMethod(MethodHookParam param) {
try {
for (Object a: param.args) {
if (a instanceof ClipData) {
ClipData clip = (ClipData) a;
if (clip.getItemCount() > 0) {
CharSequence t = clip.getItemAt(0).getText();
if (t!= null) handleCopied(t.toString());
}
} else if (a instanceof CharSequence) {
handleCopied(a.toString());
}
}
} catch (Throwable t) {
XposedBridge.log(TAG + "interceptor err " + t);
}
}
};
XposedBridge.hookAllMethods(cls, "d", h);
XposedBridge.hookAllMethods(cls, "e", h);
XposedBridge.log(TAG + "ClipboardInterceptor hooked");
clipHookOk = true;
KuaishouDiag.send(currentContext(), "clipHook ok");
} catch (Throwable t) {
XposedBridge.log(TAG + "ClipboardInterceptor install err " + t);
KuaishouDiag.send(currentContext(), "clipHook FAIL " + t);
}
}

// Fallback: system clipboard (same as XHook). Dedupe in handleCopied
// makes double-firing harmless.
private static void hookSystemClipboard(XC_LoadPackage.LoadPackageParam lpparam) {
try {
XposedHelpers.findAndHookMethod(android.content.ClipboardManager.class,
"setPrimaryClip", ClipData.class, new XC_MethodHook() {
@Override protected void afterHookedMethod(MethodHookParam param) {
ClipData clip = (ClipData) param.args[0];
if (clip!= null && clip.getItemCount() > 0) {
CharSequence t = clip.getItemAt(0).getText();
if (t!= null) handleCopied(t.toString());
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
for (Object a: param.args) {
if (a instanceof ClipData) {
ClipData clip = (ClipData) a;
if (clip.getItemCount() > 0) {
CharSequence t = clip.getItemAt(0).getText();
if (t!= null) handleCopied(t.toString());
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
// 1.5bug55: one copy fires 3-4 clipboard hooks (Interceptor d/e,
// system ClipboardManager, IClipboard proxy) — the 21:30 diag shows
// the same token resolved 3x. Dedupe the raw text here, BEFORE
// spawning a worker thread, so only one resolve runs per copy.
long now = System.currentTimeMillis();
if (text.equals(lastRawText) && now - lastRawTime < 1000) return;
lastRawText = text;
lastRawTime = now;
// Strip everything except the link: the "@xxx 发了一个快手作品…"
// friend-share text is discarded, only the URL is used.
final String url = extractUrl(text);
final String numId = extractNumId(text);
if (url == null && numId == null) return;
// Resolve on a worker thread: the 302 redirect carries the photoId, and
// the short token changes on every copy, so the key must be the photoId.
// Network here runs in Kuaishou's own (direct, unproxied) process.
new Thread(new Runnable() {
@Override public void run() { handleCopiedResolved(url, numId); }
}, "ZenKSResolve").start();
} catch (Throwable t) {
XposedBridge.log(TAG + "handleCopied failed: " + t);
}
}

// photoId extracted from a share/redirect URL: photoId=base62, or the
// numeric shareObjectId, or /fw/photo/<id>.
private static final Pattern PHOTOID_PAT =
Pattern.compile("(?:photoId=|/fw/photo/)([A-Za-z0-9]+)");
private static final Pattern SHAREOBJ_PAT =
Pattern.compile("shareObjectId=(\\d+)");

private static String extractPhotoIdFromUrl(String u) {
if (u == null) return null;
Matcher m = PHOTOID_PAT.matcher(u);
if (m.find()) return m.group(1);
m = SHAREOBJ_PAT.matcher(u);
if (m.find()) return m.group(1);
return null;
}

// Follow the short link's 302s and return {photoId, numericId}.
// The short id (3xm5...) is what the share URL carries; the numeric
// id is the shareObjectId in the same redirect URL — and the numeric
// id is what the feed/QPhoto cache is keyed by. 1.5: before this
// fix only the short id was returned, so the cache lookup always
// missed and every Lite save fell through to lastEntry — the most
// recently deserialized feed item, often a DIFFERENT (preloaded)
// video. That is the 06:32 串台： the short dance clip copied, a
// 4-minute video saved. The numeric id makes the binding exact.
private static String[] resolveShortLinkIds(String url) {
if (url == null) return new String[]{null, null};
String cur = url;
String pid = null, num = null;
for (int hop = 0; hop < 5; hop++) {
HttpURLConnection c = null;
try {
c = (HttpURLConnection) new URL(cur).openConnection();
c.setInstanceFollowRedirects(false);
c.setConnectTimeout(3000);
c.setReadTimeout(3000);
c.setRequestProperty("User-Agent",
"Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
int code = c.getResponseCode();
if (code >= 300 && code < 400) {
String loc = c.getHeaderField("Location");
if (loc == null || loc.length() == 0) break;
cur = loc.startsWith("http") ? loc : new URL(new URL(cur), loc).toString();
String p = extractPhotoIdFromUrl(cur);
if (p != null) pid = p;
Matcher sm = SHAREOBJ_PAT.matcher(cur);
if (sm.find()) num = sm.group(1);
if (pid != null && num != null) return new String[]{pid, num};
continue;
}
break;
} catch (Throwable t) {
KuaishouDiag.send(currentContext(), "resolve FAIL url=" + cur + " err=" + t);
return new String[]{pid, num};
} finally {
if (c != null) c.disconnect();
}
}
if (pid == null) pid = extractPhotoIdFromUrl(cur);
if (num == null) {
Matcher sm = SHAREOBJ_PAT.matcher(cur);
if (sm.find()) num = sm.group(1);
}
return new String[]{pid, num};
}

private static synchronized void handleCopiedResolved(String url, String numId) {
try {
// 1.5: the "hook init" line never reached the diag (context is
// null at hook-install time, and send() drops null-context lines),
// so no diag ever proved which build was running. Log the version
// here instead, once, where context is available.
if (!verLogged) {
verLogged = true;
KuaishouDiag.send(currentContext(), "hook ver 1.6bug55 " + flavor);
}
String photoId = numId;
if (photoId == null && url != null) {
String[] ids = resolveShortLinkIds(url);
photoId = ids[0];
// 1.5: the numeric id (shareObjectId) is the feed-cache key.
if (numId == null) numId = ids[1];
}
// 1.5bug53: ALWAYS log the resolve outcome. The 21:21 diag had no
// "resolve token=" line at all, which left it ambiguous whether the
// resolve had failed or the phone was simply running a stale build.
KuaishouDiag.send(currentContext(), "resolve token="
+ (url != null ? url.substring(url.lastIndexOf('/') + 1) : "?")
+ " photoId=" + photoId + " numId=" + numId);
// Key is the photoId when known — never the raw short URL, whose token
// changes on every copy of the same video. Audio is decided from this
// key alone, so a failed first (video) save can never block the audio
// copy: same photoId again within 120s = audio, regardless of the
// first save's outcome.
String key = photoId != null ? "pid:" + photoId : (url != null ? url : "id:" + numId);
long now = System.currentTimeMillis();
long dt = lastTrigger > 0 ? now - lastTrigger : -1;
if (key.equals(lastKey) && dt >= 0 && dt < DEDUPE_MS) return;
boolean audio = key.equals(lastKey) && dt >= 0 && dt < AUDIO_WINDOW_MS;
// 1.5bug53: log the hook-side mode decision with photoId, so a
// wrong decision is visible in the diag even before SaveService
// re-decides (KuaishouSave.modeDecision is authoritative).
KuaishouDiag.send(currentContext(), "mode=" + (audio ? "audio" : "video")
+ " photoId=" + photoId + " prevPhotoId=" + lastPhotoId + " dt=" + dt);
lastKey = key;
lastPhotoId = photoId;
lastTrigger = now;
Entry e = resolveEntry(photoId, numId);
Context ctx = currentContext();
if (ctx == null) {
XposedBridge.log(TAG + "no context for save");
return;
}
if (e == null) {
// 1.5bug51: feed cache missed on 14.11 (cacheSize=0) — do not abort.
// Fall through to the web-parse fallback in KuaishouSave, which
// resolves the mp4 from the share page HTML itself.
if (url == null) {
Saver.toast(ctx, "没抓到这条视频的地址，先刷到它再复制一次");
KuaishouDiag.send(ctx, "nocache key=" + key
+ " cacheSize=" + CACHE.size()
+ " feedHook=" + feedHookOk + " clipHook=" + clipHookOk
+ " noUrl=1");
XposedBridge.log(TAG + "no cache entry for " + key);
return;
}
String token = url.substring(url.lastIndexOf('/') + 1);
String id = photoId != null ? photoId
: (numId != null ? numId : token);
if (id.length() == 0) id = token;
e = new Entry(id, null, null, url, now);
KuaishouDiag.send(ctx, "nocache key=" + key
+ " cacheSize=" + CACHE.size()
+ " feedHook=" + feedHookOk + " clipHook=" + clipHookOk
+ " webFallback=1 photoId=" + id + " audio=" + audio);
XposedBridge.log(TAG + "no cache entry for " + key + ", web fallback");
}
// 1.5bug54: a cache entry that only has the OTHER mode's URL must NOT
// drop the copy. 21:30:54 diag: the first copy's fallback lastEntry had
// audio=true video=false, so the video copy was toasted away right here
// and never reached SaveService (no persist, no save, no log at all).
// Repair it into a web-fallback entry instead; drop only when there is
// truly no URL and no share link to fall back on, and log the reason.
boolean needVideo = !audio && e.videoUrl == null && e.webUrl == null;
boolean needAudio = audio && e.audioUrl == null && e.videoUrl == null && e.webUrl == null;
if (needVideo || needAudio) {
if (url == null) {
Saver.toast(ctx, "没抓到这条视频的地址，先刷到它再复制一次");
KuaishouDiag.send(ctx, "drop reason=noUrlForMode mode=" + (audio ? "audio" : "video")
+ " photoId=" + photoId + " entryVideo=" + (e.videoUrl != null)
+ " entryAudio=" + (e.audioUrl != null));
return;
}
String token = url.substring(url.lastIndexOf('/') + 1);
String id = photoId != null ? photoId : (numId != null ? numId : token);
if (id.length() == 0) id = token;
e = new Entry(id, e.videoUrl, e.audioUrl, url, now);
KuaishouDiag.send(ctx, "webFallbackEntry photoId=" + id + " audio=" + audio
+ " keptVideo=" + (e.videoUrl != null) + " keptAudio=" + (e.audioUrl != null));
}
// 1.6bug59: save in Kuaishou's own process -- no foreground
// service, no notification-bar entry, pill only (Zen).
// Kuaishou is foreground while copying and not proxy-
// whitelisted, so downloads go direct as before; pill
// broadcasts and diag routing already target this process /
// the module receiver respectively.
final Context app = ctx.getApplicationContext();
final Entry fe = e;
final boolean fa = audio;
final long fdt = dt;
final String furl = url;
new Thread(new Runnable() {
@Override public void run() {
try {
String name = KuaishouSave.run(app, fe.photoId, fe.videoUrl,
fe.audioUrl, furl, fa ? "ks_audio" : "ks_video", fdt);
KuaishouDiag.send(app, "saved: " + name);
} catch (Throwable ex) {
KuaishouDiag.send(app, "save FAILED: " + ex);
KuaishouSave.progressDone(app, "Zen：保存失败："
+ Saver.shortReason(ex));
}
}
}, "ZenKSSave").start();
KuaishouDiag.send(ctx, "dispatch in-process ver=1.6 mode=" + (audio ? "ks_audio" : "ks_video")
+ " photoId=" + e.photoId + " dt=" + dt);
XposedBridge.log(TAG + "save triggered " + key + " audio=" + audio
+ " photoId=" + e.photoId);
} catch (Throwable t) {
XposedBridge.log(TAG + "handleCopied failed: " + t);
}
}

private static Entry resolveEntry(String photoId, String numId) {
if (numId != null) {
synchronized (CACHE) {
Entry e = CACHE.get(numId);
if (e != null) return e;
}
}
if (photoId != null && !photoId.equals(numId)) {
synchronized (CACHE) {
Entry e = CACHE.get(photoId);
if (e != null) return e;
}
}
// 1.5: NO lastEntry fallback any more. lastEntry is the most
// recently deserialized feed item — in Lite that is often a preloaded
// NEXT video, not the one on screen — and it caused the 06:32 串台
// (short clip copied, 4-minute video saved). No cache hit means the
// caller builds a web-fallback entry and KuaishouSave resolves the
// mp4 from the share page, which is bound to this photoId.
return null;
}

private static String extractUrl(String text) {
Matcher m = URL_PAT.matcher(text);
if (!m.find()) return null;
String u = m.group();
while (u.length() > 0 && ".,;!?，。！？）】」\"'".indexOf(u.charAt(u.length() - 1)) >= 0)
u = u.substring(0, u.length() - 1);
return u.length() > 0? u: null;
}

private static String extractNumId(String text) {
Matcher m = NUM_ID_PAT.matcher(text);
return m.find()? m.group(1): null;
}

// ---- Gson JsonObject access via reflection (Gson is not on our classpath)
// 1.5bug55: getMethod on every JSON access ran on the feed thread per
// item — cache the Method objects once.
private static volatile Method cachedJsonGet = null;
private static volatile Method cachedJsonIsNull = null;
private static volatile Method cachedJsonGetAsJsonObject = null;
private static volatile Method cachedJsonGetAsJsonArray = null;
private static volatile Method cachedJsonGetAsLong = null;
private static volatile Method cachedJsonGetAsString = null;
private static volatile Method cachedJsonArraySize = null;
private static volatile Method cachedJsonArrayGet = null;

private static Method gsonMethod(Object o, String name, Class<?>... params) {
    try {
        return o.getClass().getMethod(name, params);
    } catch (Throwable t) {
        return null;
    }
}

private static boolean jHas(Object jsonObj, String key) {
try {
Object el = jGet(jsonObj, key);
return el != null && !isJsonNull(el);
} catch (Throwable t) {
return false;
}
}

private static Object jGet(Object jsonObj, String key) {
try {
if (cachedJsonGet == null) cachedJsonGet = gsonMethod(jsonObj, "get", String.class);
if (cachedJsonGet == null) return null;
return cachedJsonGet.invoke(jsonObj, key);
} catch (Throwable t) {
return null;
}
}

private static boolean isJsonNull(Object el) {
try {
if (cachedJsonIsNull == null) cachedJsonIsNull = gsonMethod(el, "isJsonNull");
if (cachedJsonIsNull == null) return false;
return Boolean.TRUE.equals(cachedJsonIsNull.invoke(el));
} catch (Throwable t) {
return false;
}
}

private static Object jCall(Object o, String method) {
try {
if ("getAsJsonObject".equals(method)) {
if (cachedJsonGetAsJsonObject == null)
cachedJsonGetAsJsonObject = gsonMethod(o, method);
if (cachedJsonGetAsJsonObject == null) return null;
return cachedJsonGetAsJsonObject.invoke(o);
}
if ("getAsJsonArray".equals(method)) {
if (cachedJsonGetAsJsonArray == null)
cachedJsonGetAsJsonArray = gsonMethod(o, method);
if (cachedJsonGetAsJsonArray == null) return null;
return cachedJsonGetAsJsonArray.invoke(o);
}
Method m = o.getClass().getMethod(method);
return m.invoke(o);
} catch (Throwable t) {
return null;
}
}

private static String jsonLongStr(Object jsonObj, String key) {
try {
Object el = jGet(jsonObj, key);
if (el == null || isJsonNull(el)) return null;
if (cachedJsonGetAsLong == null) cachedJsonGetAsLong = gsonMethod(el, "getAsLong");
if (cachedJsonGetAsLong == null) return null;
return String.valueOf(cachedJsonGetAsLong.invoke(el));
} catch (Throwable t) {
return null;
}
}

private static long jsonLong(Object jsonObj, String key, long def) {
try {
Object el = jGet(jsonObj, key);
if (el == null || isJsonNull(el)) return def;
if (cachedJsonGetAsLong == null) cachedJsonGetAsLong = gsonMethod(el, "getAsLong");
if (cachedJsonGetAsLong == null) return def;
return ((Number) cachedJsonGetAsLong.invoke(el)).longValue();
} catch (Throwable t) {
return def;
}
}

private static String firstUrl(Object jsonObj, String arrayKey) {
try {
Object arrEl = jGet(jsonObj, arrayKey);
if (arrEl == null || isJsonNull(arrEl)) return null;
Object arr = jCall(arrEl, "getAsJsonArray");
if (arr == null) return null;
// 1.5: size/get lookups ran on every feed item; cache them.
if (cachedJsonArraySize == null)
cachedJsonArraySize = arr.getClass().getMethod("size");
if (cachedJsonArrayGet == null)
cachedJsonArrayGet = arr.getClass().getMethod("get", int.class);
Method sizeM = cachedJsonArraySize;
Method getM = cachedJsonArrayGet;
int n = ((Number) sizeM.invoke(arr)).intValue();
String fallback = null;
for (int i = 0; i < n; i++) {
Object item = jCall(getM.invoke(arr, i), "getAsJsonObject");
if (item == null) continue;
Object urlEl = jGet(item, "url");
if (urlEl == null || isJsonNull(urlEl)) continue;
if (cachedJsonGetAsString == null)
cachedJsonGetAsString = gsonMethod(urlEl, "getAsString");
if (cachedJsonGetAsString == null) continue;
String u = (String) cachedJsonGetAsString.invoke(urlEl);
if (u == null || u.length() == 0) continue;
if (fallback == null) fallback = u;
if (u.contains(".mp4") || u.contains(".m4a")) return u;
}
return fallback;
} catch (Throwable t) {
return null;
}
}

// ---- Progress pill (1.6bug55, same style as X bug44) -------------------
// Save runs in the module process; progress notes arrive by broadcast
// (KuaishouSave.progress) and render as a top-center dark pill on the
// current activity decor: % + remaining seconds, result stays 2.5s,
// 30s watchdog removes it if notes stop.
private static volatile java.lang.ref.WeakReference<android.app.Activity> lastAct;
private static TextView progressView;
private static int progressGen;
private static volatile boolean progressReceiverOn = false;

private static void hookProgressPill() {
try {
XposedHelpers.findAndHookMethod(android.app.Activity.class,
"onResume", new XC_MethodHook() {
@Override protected void afterHookedMethod(MethodHookParam param) {
android.app.Activity act = (android.app.Activity) param.thisObject;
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
synchronized (KuaishouHook.class) {
if (progressReceiverOn) return;
try {
android.content.BroadcastReceiver r = new android.content.BroadcastReceiver() {
@Override public void onReceive(Context c, Intent i) {
if (i == null) return;
String text = i.getStringExtra("text");
if (text == null) return;
progressNote(text, i.getBooleanExtra("done", false));
}
};
app.registerReceiver(r, new android.content.IntentFilter(
KuaishouSave.PROGRESS_ACTION));
progressReceiverOn = true;
KuaishouDiag.send(app, "progress pill receiver registered");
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
android.app.Activity act = lastAct == null ? null : lastAct.get();
if (act == null || act.getWindow() == null) return;
View host = act.getWindow().getDecorView();
if (!(host instanceof ViewGroup)) return;
Context octx = host.getContext();
float density = octx.getResources().getDisplayMetrics().density;
if (progressView == null) {
progressView = new TextView(octx);
progressView.setTextColor(0xFFFFFFFF);
progressView.setTextSize(13);
progressView.setSingleLine(false); progressView.setMaxLines(2); // 1.6bug60 wrap, no truncation
progressView.setGravity(android.view.Gravity.CENTER);
progressView.setEllipsize(android.text.TextUtils.TruncateAt.END);
progressView.setPadding(Math.round(14 * density), Math.round(8 * density),
Math.round(14 * density), Math.round(8 * density));
android.graphics.drawable.GradientDrawable bg =
new android.graphics.drawable.GradientDrawable();
bg.setColor(0xCC222222);
bg.setCornerRadius(16 * density);
progressView.setBackground(bg);
progressView.setElevation(12 * density);
}
if (progressView.getParent() != host) {
if (progressView.getParent() != null)
((ViewGroup) progressView.getParent()).removeView(progressView);
((ViewGroup) host).addView(progressView);
}
progressView.setTranslationX(0f);
progressView.setTranslationY(0f);
if (host.getWidth() > 0) progressView.setMaxWidth((int) (host.getWidth() * 0.86f));
if (host instanceof android.widget.FrameLayout) {
android.widget.FrameLayout.LayoutParams lp =
new android.widget.FrameLayout.LayoutParams(
ViewGroup.LayoutParams.WRAP_CONTENT,
ViewGroup.LayoutParams.WRAP_CONTENT);
lp.gravity = android.view.Gravity.TOP
| android.view.Gravity.CENTER_HORIZONTAL;
lp.topMargin = Math.round(112 * density) /*1.6bug60 below search/top bar*/;
progressView.setLayoutParams(lp);
}
progressView.setText(text);
progressView.setVisibility(View.VISIBLE);
progressView.bringToFront();
progressView.requestLayout();
progressView.invalidate();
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
if (progressView != null && progressView.getParent() != null)
((ViewGroup) progressView.getParent()).removeView(progressView);
} catch (Throwable ignored) {}
progressView = null;
}

private static Context currentContext() {
try {
Object app = XposedHelpers.callStaticMethod(
Class.forName("android.app.ActivityThread"),
"currentApplication");
return app instanceof Application? (Application) app: null;
} catch (Throwable t) {
return null;
}
}

// Swallow Kuaishou's own copy prompt ("链接复制成功，快去分享给朋友吧"
// — seen in Zen's 11:12 screen recording, a dark pill banner in Lite).
// 1.5 removed the old 4s-after-trigger window (lastTrigger is
// set after the network resolve, the toast fires at copy time, so it
// almost always showed) — but the banner still appeared, so either
// the running module was stale or the text is not reachable from the
// toast's view tree. 1.5 therefore also hooks the two places
// the text enters a Toast — makeText and setText — and marks such
// toasts for blocking in show(). Every block is logged to the diag:
// if the banner still shows with NO "copyToast blocked" line, it is
// a fully custom banner (no Toast at all) and needs another way in.
// Our own save toasts come from the module process, never here.
private static final java.util.Set<Object> copyToasts =
        java.util.Collections.newSetFromMap(
                new java.util.WeakHashMap<Object, Boolean>());

private static boolean isCopyText(CharSequence t) {
if (t == null) return false;
String s = t.toString();
return s.contains("复制") || s.contains("链接已")
        || s.toLowerCase().contains("copied");
}

private static void hookToast() {
try {
XposedBridge.hookAllMethods(Toast.class, "makeText", new XC_MethodHook() {
@Override protected void afterHookedMethod(MethodHookParam param) {
try {
Object toast = param.getResult();
if (toast == null) return;
for (Object a : param.args) {
if (a instanceof CharSequence && isCopyText((CharSequence) a)) {
synchronized (copyToasts) { copyToasts.add(toast); }
KuaishouDiag.send(currentContext(),
"copyToast makeText marked text=" + a);
}
}
} catch (Throwable ignored) {}
}
});
XposedHelpers.findAndHookMethod(Toast.class, "setText", CharSequence.class,
new XC_MethodHook() {
@Override protected void beforeHookedMethod(MethodHookParam param) {
try {
if (param.args.length > 0
&& param.args[0] instanceof CharSequence
&& isCopyText((CharSequence) param.args[0])) {
synchronized (copyToasts) { copyToasts.add(param.thisObject); }
KuaishouDiag.send(currentContext(),
"copyToast setText marked text=" + param.args[0]);
}
} catch (Throwable ignored) {}
}
});
XposedHelpers.findAndHookMethod(Toast.class, "show", new XC_MethodHook() {
@Override protected void beforeHookedMethod(MethodHookParam param) {
try {
boolean marked;
synchronized (copyToasts) { marked = copyToasts.contains(param.thisObject); }
if (marked) {
param.setResult(null);
KuaishouDiag.send(currentContext(), "copyToast blocked (marked)");
return;
}
Toast toast = (Toast) param.thisObject;
View view = toast.getView();
String texts = collectTexts(view);
if (isCopyText(texts)) {
param.setResult(null);
KuaishouDiag.send(currentContext(),
"copyToast blocked text=" + texts.trim());
}
} catch (Throwable ignored) {}
}
});
} catch (Throwable ignored) {}
}

private static String collectTexts(View v) {
StringBuilder sb = new StringBuilder();
collect(v, sb, 0);
return sb.toString();
}

// 1.5: the "链接复制成功，快去分享给朋友吧" banner is NOT a
// Toast at all — the 11:15 diag proves bug65 was running and no
// makeText/setText/show copy-toast hook ever fired. It is Kuaishou's
// own overlay banner. The text still has to land in a TextView, so
// intercept it there: when copy-success text is set, clear it, hide
// the TextView, and hide the pill container above it (ancestors
// with at most 2 children, at most 3 levels, never the decor view
// or the content root). The ancestor chain is logged to the diag
// so a miss is diagnosable from evidence, not guesswork. The check
// is two contains() on short strings — feed setText calls stay
// cheap (length guard first).
private static void hookCopyBanner() {
try {
XposedHelpers.findAndHookMethod(TextView.class, "setText",
CharSequence.class, TextView.BufferType.class, new XC_MethodHook() {
@Override protected void beforeHookedMethod(MethodHookParam param) {
try {
if (param.args.length == 0 || !(param.args[0] instanceof CharSequence))
return;
CharSequence cs = (CharSequence) param.args[0];
if (cs.length() == 0 || cs.length() > 40) return;
String s = cs.toString();
if (!s.contains("链接复制成功") && !s.contains("复制成功")) return;
param.args[0] = "";
final TextView tv = (TextView) param.thisObject;
tv.post(new Runnable() {
@Override public void run() {
try {
StringBuilder chain = new StringBuilder();
View v = tv;
for (int level = 0; level < 4 && v != null; level++) {
chain.append(v.getClass().getSimpleName());
if (v instanceof ViewGroup)
chain.append('(').append(((ViewGroup) v).getChildCount()).append(')');
chain.append(" h=").append(v.getHeight()).append(" > ");
// Level 0 is the TextView itself; level 1 is the pill
// container. Higher ancestors are hidden only when they
// are banner-sized (height 1-500px) — never risk hiding
// a container that also holds the main UI.
boolean hide = level == 0
|| (v.getId() != android.R.id.content
&& v.getParent() != null
&& v.getParent().getParent() != null
&& (level == 1
|| (v.getHeight() >= 1 && v.getHeight() <= 500)));
if (hide) v.setVisibility(View.GONE);
android.view.ViewParent p = v.getParent();
if (!(p instanceof View)) break;
View pv = (View) p;
if (pv instanceof ViewGroup
&& ((ViewGroup) pv).getChildCount() > 2) break;
v = pv;
}
KuaishouDiag.send(currentContext(),
"copyBanner hidden chain=" + chain);
} catch (Throwable ignored) {}
}
});
} catch (Throwable ignored) {}
}
});
} catch (Throwable ignored) {}
}

private static void collect(View v, StringBuilder sb, int depth) {
if (v == null || depth > 6) return;
if (v instanceof TextView) {
CharSequence t = ((TextView) v).getText();
if (t!= null) sb.append(t).append(' ');
}
if (v instanceof ViewGroup) {
ViewGroup g = (ViewGroup) v;
for (int i = 0; i < g.getChildCount(); i++)
collect(g.getChildAt(i), sb, depth + 1);
}
}
}
