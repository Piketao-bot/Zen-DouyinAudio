// Threads video download (v3.30). Separate hook class; Douyin and
// Xiaohongshu code untouched.
//
// TRIGGER (v3.33) — the post ... menu's "Save" item, NOT "Copy link"
// and NOT an injected button. The menu's Save funnels into
// com.instagram.barcelona.save.data.SaveRepository (457, class name
// unobfuscated): the toggle entry A0O (instance, void) starts the
// save coroutine, and the save operation A0N (instance, 10 params,
// returns Boolean) does the work. BOTH are hooked by shape (never
// hard-coded names) and BOTH are replaced: the toggle entry is void
// so blocking it is trivially safe; the save op returns Boolean —
// its callers unbox the result (check-cast + booleanValue), so the
// replacement value MUST be Boolean.FALSE, never null (null would
// NPE in the folder-assignment path; FALSE makes it exit cleanly).
// The bookmark function is REPLACED, not preserved (user: "I don't
// need collections"): tapping Save downloads the video and never
// bookmarks, never opens a folder sheet. On a text/image post the
// tap toasts "该帖子没有视频". "Copy link" is plain copy again
// (its hook was removed in v3.33).
//
// Hooking either point gives the exact post's Media — no shortcode
// decoding, no feed-pool binding. A 60s per-post dedup stops the
// two hooks (and a later folder-confirm) from saving the same post
// twice; the dedup key is the Media id accessor (scan-discovered
// by the "logging_info_token" marker, 457: A7P), else the shortcode,
// else the Media object's identity hash.
//
// VIDEO URL STRUCTURE (verified against the real 457 dex, offline):
//   Media = com.instagram.feed.media.Media (unobfuscated, Pando-backed)
//   Media.AA8() -> List   // code references "video_versions"
//   Media.A8G() -> List   // code references "carousel_media"
// The video_versions list holds one element per rendition; each
// element is a Pando tree wrapper (type X.4jK in 457) exposing the
// URL through a no-arg String accessor (getUrl() on the
// VideoVersion interface, or TreeJNI getStringValue("url"), or any
// no-arg String method returning an http URL). Renditions are picked
// by the largest no-arg Integer accessor (width/height) and, failing
// that, by list order (IG sorts video_versions ascending, so the last
// element is the largest). Carousel posts: A8G gives the child Media
// list; each child is resolved the same way (up to 10 videos).
// The accessor method NAMES are not pinned: ThreadsDexScan finds
// them at runtime by shape (no-arg, returns List, code references
// "video_versions" / "carousel_media"), so a rename across Threads
// updates is tolerated. If the copy-link use case loses its Media
// param in a future version, the hook simply does not install
// (fail-safe, logged to ZenThreadsDiag.txt).
//
// WATERMARK: the video_versions URLs are the same progressive MP4s
// the in-app player fetches to play the post (the player plays the
// raw file; the "Sponsored" label is a UI overlay, not burned in).
// No burned-in watermark is expected — confirm on-device by viewing
// a saved file. No watermark handling is done here.
//
// SAVE FLOW (reuses the proven XHS patterns): one save at a time,
// verified download (HTTP 200, Content-Length, ftyp magic),
// MediaStore Video collection, Movies/Threads, filename
// Threads_<shortcode>_<ts>.mp4 (shortcode from the copied post URL;
// _2 retry on insert-null, same ROM quirk as XHS), progress pill
// delayed ~1.2s (appears only if still running) with % + ETA in the
// download phase, success toast. No loudness processing (video).
package com.zen.douyinaudio;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

public class ThreadsVideoSave {

    private static final String TAG = "ZenThreads: ";
    private static final String MEDIA_CLASS = "com.instagram.feed.media.Media";
    // The ... menu's Save item funnels into this class (457: name
    // unobfuscated). Hooked by shape, never by obfuscated method name.
    private static final String SAVE_REPO_CLASS =
            "com.instagram.barcelona.save.data.SaveRepository";
    private static final String DIAG_FILE = "ZenThreadsDiag.txt";
    private static final String REL_DIR = "Movies/Threads";
    private static final int MAX_VIDEOS = 10;
    // Per-post dedup window: one tap can reach both save hooks, and a
    // folder-confirm could reach the save op again — same post saves
    // at most once per window (mirrors the Douyin 15s rule, widened).
    private static final long DEDUP_WINDOW_MS = 60000;

    private static volatile ClassLoader loader;
    private static volatile Class<?> mediaClass;
    private static volatile boolean inited;
    private static volatile boolean saveToggleInstalled;
    private static volatile boolean saveOpInstalled;

    // Which Context source supplied the app Context first (diag only).
    private static final java.util.concurrent.atomic.AtomicBoolean contextSourceLogged =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    static boolean isSaveHookInstalled() {
        return saveToggleInstalled || saveOpInstalled;
    }
    private static volatile Activity lastActivity;

    // Media video accessors, resolved lazily (see header). Method
    // names come from ThreadsDexScan at runtime (457: AA8 / A8G).
    private static volatile Method videoVersionsMethod;
    private static volatile Method carouselMethod;
    private static volatile boolean accessorsResolved;

    private static final AtomicBoolean SAVING = new AtomicBoolean(false);

    // ---------- init ----------

    // Idempotent; safe to call again from ThreadsHook's discovery
    // completion as a retry if the first attempt failed.
    public static void init(ClassLoader cl) {
        if (cl == null) return;
        loader = cl;
        if (!inited) {
            inited = true;
            hookActivityResume();
        }
        installSaveHook();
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

    // ---------- trigger: the ... menu's Save item (v3.33) ----------

    // Media id accessor, resolved lazily from the dex scan (method
    // name from the "logging_info_token" marker, 457: A7P). A stable
    // per-post id string for the dedup key; may stay null (dedup
    // then falls back to shortcode / object identity). Package-visible
    // so the JVM tests can inject a fake.
    static volatile Method mediaIdMethod;

    // Per-post dedup: key -> timestamp of the last save request.
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> recentSaves =
            new java.util.concurrent.ConcurrentHashMap<String, Long>();

    // Toggle entry shape (457: A0O): instance, void, 8 params, Media
    // at index 1, boolean last, 3 Strings at 4-6. Pure logic,
    // JVM-testable.
    static boolean isSaveToggleShape(Method m, Class<?> mediaCls) {
        if (m == null || mediaCls == null) return false;
        if (Modifier.isStatic(m.getModifiers())) return false;
        if (m.getReturnType() != void.class) return false;
        Class<?>[] p = m.getParameterTypes();
        if (p.length != 8) return false;
        if (p[1] != mediaCls) return false;
        if (p[7] != boolean.class) return false;
        if (p[4] != String.class || p[5] != String.class
                || p[6] != String.class) return false;
        return true;
    }

    // Save operation shape (457: A0N): instance (NOT static — the
    // research brief said static, the dex proves otherwise), Object,
    // 10 params, Media at index 3, 4 Strings at 5-8. The 9-param
    // static unsave op (A00, Media at 4) must NOT match: wrong count
    // and static. Pure logic, JVM-testable.
    static boolean isSaveOpShape(Method m, Class<?> mediaCls) {
        if (m == null || mediaCls == null) return false;
        if (Modifier.isStatic(m.getModifiers())) return false;
        if (m.getReturnType() != Object.class) return false;
        Class<?>[] p = m.getParameterTypes();
        if (p.length != 10) return false;
        if (p[3] != mediaCls) return false;
        if (p[5] != String.class || p[6] != String.class
                || p[7] != String.class || p[8] != String.class) return false;
        return true;
    }

    // Install both save hooks (idempotent per target; safe to retry
    // from discovery completion). Discovery is shape-based: the
    // SaveRepository class by name first, else the dex scan's
    // shape-discovered candidates (covers a future version where the
    // class name is obfuscated). Exactly one shape match per target
    // is required — ambiguity means "do not install that target".
    private static void installSaveHook() {
        try {
            Class<?> repo = null;
            try {
                repo = Class.forName(SAVE_REPO_CLASS, false, loader);
            } catch (Throwable ignored) {
            }
            if (repo == null) {
                String fromScan = scanSaveRepoClassName();
                if (fromScan != null) {
                    try {
                        repo = Class.forName(fromScan, false, loader);
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (repo == null) {
                log("save hook: SaveRepository class not found");
                return;
            }
            if (mediaClass == null) {
                try {
                    mediaClass = Class.forName(MEDIA_CLASS, false, loader);
                } catch (Throwable t) {
                    log("save hook: Media class not found: " + t);
                    return;
                }
            }
            resolveMediaIdMethod();
            Method toggle = null;
            Method op = null;
            for (Method m : repo.getDeclaredMethods()) {
                if (toggle == null && isSaveToggleShape(m, mediaClass)) toggle = m;
                if (op == null && isSaveOpShape(m, mediaClass)) op = m;
            }
            // Ambiguity guard: if a second method matches a shape,
            // skip that target (fail-safe). Reflection has no cheap
            // "find all" here, so re-scan for a second match.
            if (toggle != null && hasSecondMatch(repo, true)) {
                log("save toggle: ambiguous, not installing");
                toggle = null;
            }
            if (op != null && hasSecondMatch(repo, false)) {
                log("save op: ambiguous, not installing");
                op = null;
            }
            if (toggle != null && !saveToggleInstalled) {
                final Method hookMethod = toggle;
                // v3.31: pass one combined Object[] (see hookWithParams).
                ThreadsHook.hookWithParams(repo, hookMethod.getName(),
                        hookMethod.getParameterTypes(), new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        // The toggle entry is void: replacing it is
                        // trivially safe, and it stops the save
                        // coroutine (and any folder sheet) from ever
                        // starting. Download first, then block.
                        if (onSaveTap(param, 1)) {
                            param.setResult(null);
                        }
                    }
                });
                saveToggleInstalled = true;
                log("save toggle installed: " + methodSig(repo, hookMethod));
            } else if (toggle == null && !saveToggleInstalled) {
                log("save toggle: no match on " + repo.getName());
            }
            if (op != null && !saveOpInstalled) {
                final Method hookMethod = op;
                ThreadsHook.hookWithParams(repo, hookMethod.getName(),
                        hookMethod.getParameterTypes(), new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        // Backup for any path reaching the save op
                        // without the toggle entry (e.g. a folder
                        // confirm). The op returns Boolean and its
                        // callers unbox it (check-cast + booleanValue)
                        // — the replacement MUST be Boolean.FALSE,
                        // never null (null NPEs in the folder path;
                        // FALSE makes it exit cleanly as "failed").
                        // The toggle caller discards the result after
                        // the COROUTINE_SUSPENDED check, so FALSE is
                        // safe there too.
                        if (onSaveTap(param, 3)) {
                            param.setResult(Boolean.FALSE);
                        }
                    }
                });
                saveOpInstalled = true;
                log("save hook installed: " + methodSig(repo, hookMethod));
            } else if (op == null && !saveOpInstalled) {
                log("save op: no match on " + repo.getName());
            }
        } catch (Throwable t) {
            log("save hook failed: " + t);
        }
    }

    private static boolean hasSecondMatch(Class<?> repo, boolean toggle) {
        int count = 0;
        for (Method m : repo.getDeclaredMethods()) {
            boolean hit = toggle ? isSaveToggleShape(m, mediaClass)
                    : isSaveOpShape(m, mediaClass);
            if (hit && ++count > 1) return true;
        }
        return false;
    }

    private static String methodSig(Class<?> repo, Method m) {
        StringBuilder sb = new StringBuilder(repo.getName());
        sb.append('.').append(m.getName()).append('(');
        Class<?>[] p = m.getParameterTypes();
        for (int i = 0; i < p.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(p[i].getSimpleName());
        }
        sb.append(")->").append(m.getReturnType().getSimpleName());
        return sb.toString();
    }

    // Class name for SaveRepository from the dex scan's shape
    // candidates (null when the scan found none, or ambiguous).
    private static String scanSaveRepoClassName() {
        try {
            ThreadsDexScan.Result r = ThreadsHook.scanResult;
            if (r == null) return null;
            String cls = null;
            if (r.saveToggleCandidates.size() == 1) {
                cls = r.saveToggleCandidates.get(0).className;
            }
            if (r.saveOpCandidates.size() == 1) {
                String opCls = r.saveOpCandidates.get(0).className;
                if (cls == null) cls = opCls;
                else if (!cls.equals(opCls)) return null; // disagree
            }
            return cls;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void resolveMediaIdMethod() {
        if (mediaIdMethod != null) return;
        try {
            ThreadsDexScan.Result r = ThreadsHook.scanResult;
            if (r == null || r.mediaIdMethod == null) return;
            Method m = mediaClass.getDeclaredMethod(r.mediaIdMethod);
            if (m.getParameterTypes().length == 0
                    && m.getReturnType() == String.class) {
                m.setAccessible(true);
                mediaIdMethod = m;
                log("media id accessor: " + r.mediaIdMethod);
            }
        } catch (Throwable ignored) {
        }
    }

    // Shared tap handler for both save hooks. Extracts the post's
    // Media (at the given param index) and any shortcode candidates
    // from the String args, then requests the download. Returns true
    // when the tap was handled (caller blocks the original method);
    // false when there is no Media arg (let the original run — stock
    // behaviour for a call the hook cannot interpret).
    private static boolean onSaveTap(XC_MethodHook.MethodHookParam param, int mediaIndex) {
        try {
            if (param.args == null || mediaIndex >= param.args.length) return false;
            Object media = param.args[mediaIndex];
            if (media == null || !mediaClass.isInstance(media)) {
                log("save fired but no Media arg");
                return false;
            }
            String shortcode = null;
            for (Object a : param.args) {
                if (!(a instanceof String)) continue;
                String sc = extractShortcode((String) a);
                if (sc != null) shortcode = sc;
            }
            requestSave(media, shortcode);
            return true;
        } catch (Throwable t) {
            log("save tap error: " + t);
            return false;
        }
    }

    // Dedup gate + save entry. A repeat tap on the same post within
    // the window is silently skipped (the first tap already saved or
    // is saving it). The key is recorded only when a real download
    // starts (inside startSave), so no-video posts are NOT recorded
    // and every tap on them still toasts "该帖子没有视频".
    private static void requestSave(Object media, String shortcode) {
        try {
            String key = computeDedupKey(media, shortcode);
            if (key != null && isRecentlySaved(key, System.currentTimeMillis())) {
                log("save skipped: already saved");
                return;
            }
            startSave(media, shortcode, key);
        } catch (Throwable t) {
            log("requestSave error: " + t);
        }
    }

    // True when this key was recorded within the dedup window.
    // Expired entries are pruned on each check. Pure logic apart
    // from the clock, JVM-testable.
    static boolean isRecentlySaved(String key, long nowMs) {
        if (key == null) return false;
        Long prev = recentSaves.get(key);
        java.util.Iterator<java.util.Map.Entry<String, Long>> it =
                recentSaves.entrySet().iterator();
        while (it.hasNext()) {
            java.util.Map.Entry<String, Long> e = it.next();
            if (nowMs - e.getValue().longValue() >= DEDUP_WINDOW_MS) it.remove();
        }
        return prev != null && nowMs - prev.longValue() < DEDUP_WINDOW_MS;
    }

    static void recordDedup(String key, long nowMs) {
        if (key == null) return;
        recentSaves.put(key, Long.valueOf(nowMs));
    }

    // Dedup key for a post, best source first: the Media id accessor
    // (stable per post), the shortcode from a URL arg, else the
    // Media object's identity (same instance across repeat taps on
    // one post in a session). Never throws.
    static String computeDedupKey(Object media, String shortcode) {
        try {
            Method m = mediaIdMethod;
            if (m != null && media != null) {
                Object v = m.invoke(media);
                if (v instanceof String && ((String) v).length() > 0) {
                    return "id:" + v;
                }
            }
        } catch (Throwable ignored) {
        }
        if (shortcode != null) return "sc:" + shortcode;
        if (media != null) return "obj:" + System.identityHashCode(media);
        return null;
    }

    // Post URL forms: www.threads.net/@user/post/<shortcode>[/slug],
    // threads.net/t/<shortcode>, threads.com variants. Query strings
    // and fragments are stripped first; a bare "/post/<shortcode>"
    // path (no host) also matches. Pure logic, JVM-testable.
    static String extractShortcode(String s) {
        if (s == null) return null;
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        int h = s.indexOf('#');
        if (h >= 0) s = s.substring(0, h);
        Matcher m = Pattern.compile("(?:threads\\.net|threads\\.com)/(?:[^/]+/)?post/([A-Za-z0-9_-]{4,64})")
                .matcher(s);
        if (m.find()) return m.group(1);
        Matcher m2 = Pattern.compile("(?:threads\\.net|threads\\.com)/t/([A-Za-z0-9_-]{4,64})").matcher(s);
        if (m2.find()) return m2.group(1);
        Matcher m3 = Pattern.compile("/post/([A-Za-z0-9_-]{4,64})").matcher(s);
        if (m3.find()) return m3.group(1);
        return null;
    }

    // ---------- media accessors (runtime discovery) ----------

    private static void resolveMediaAccessors() {
        if (accessorsResolved) return;
        accessorsResolved = true;
        try {
            ThreadsDexScan.Result r = ThreadsHook.scanResult;
            if (r == null) {
                Context ctx = appContext();
                if (ctx != null) r = ThreadsDexScan.scanApk(ThreadsHook.apkPaths(ctx));
            }
            if (r == null) {
                log("media accessors: no scan result");
                return;
            }
            if (r.mediaVideoVersionsMethod != null) {
                videoVersionsMethod = mediaClass.getDeclaredMethod(r.mediaVideoVersionsMethod);
                videoVersionsMethod.setAccessible(true);
            }
            if (r.mediaCarouselMethod != null) {
                carouselMethod = mediaClass.getDeclaredMethod(r.mediaCarouselMethod);
                carouselMethod.setAccessible(true);
            }
            log("media accessors: videoVersions=" + r.mediaVideoVersionsMethod
                    + " carousel=" + r.mediaCarouselMethod);
        } catch (Throwable t) {
            log("media accessors failed: " + t);
        }
    }

    // ---------- URL extraction ----------

    private static List<String> extractVideoUrls(Object media) {
        List<String> urls = new ArrayList<String>();
        try {
            if (videoVersionsMethod != null) {
                String best = pickBestRendition(asList(videoVersionsMethod.invoke(media)));
                if (best != null) urls.add(best);
            }
            if (carouselMethod != null) {
                List<?> kids = asList(carouselMethod.invoke(media));
                if (kids != null) {
                    for (Object kid : kids) {
                        if (kid == null || urls.size() >= MAX_VIDEOS) continue;
                        if (!mediaClass.isInstance(kid)) continue;
                        String best = pickBestRendition(asList(videoVersionsMethod.invoke(kid)));
                        if (best != null && !urls.contains(best)) urls.add(best);
                    }
                }
            }
        } catch (Throwable t) {
            log("extractVideoUrls failed: " + t);
        }
        return urls;
    }

    @SuppressWarnings("unchecked")
    private static List<?> asList(Object o) {
        return o instanceof List ? (List<?>) o : null;
    }

    // Pick the best rendition URL from a video_versions list.
    // Pure logic apart from reflection on the elements, JVM-testable.
    static String pickBestRendition(List<?> renditions) {
        if (renditions == null || renditions.isEmpty()) return null;
        String bestUrl = null;
        long bestScore = -1;
        for (int i = 0; i < renditions.size(); i++) {
            Object el = renditions.get(i);
            if (el == null) continue;
            String url = extractRenditionUrl(el);
            if (url == null) continue;
            long score = renditionScore(el, i);
            if (score >= bestScore) { // ties -> later (larger) wins
                bestScore = score;
                bestUrl = url;
            }
        }
        return bestUrl;
    }

    // The rendition URL, via (a) getUrl(), (b) TreeJNI
    // getStringValue("url"), (c) any no-arg String method returning
    // an http URL (prefer .mp4).
    static String extractRenditionUrl(Object el) {
        try {
            Method m = el.getClass().getMethod("getUrl");
            if (m.getReturnType() == String.class && m.getParameterTypes().length == 0) {
                Object v = m.invoke(el);
                if (v instanceof String && ((String) v).startsWith("http")) return (String) v;
            }
        } catch (Throwable ignored) {
        }
        try {
            Method m = el.getClass().getMethod("getStringValue", String.class);
            if (m.getReturnType() == String.class) {
                Object v = m.invoke(el, "url");
                if (v instanceof String && ((String) v).startsWith("http")) return (String) v;
            }
        } catch (Throwable ignored) {
        }
        String fallback = null;
        try {
            for (Method m : el.getClass().getMethods()) {
                if (m.getParameterTypes().length != 0) continue;
                if (m.getReturnType() != String.class) continue;
                if (Modifier.isStatic(m.getModifiers())) continue;
                if (m.getDeclaringClass() == Object.class) continue; // toString etc.
                Object v = m.invoke(el);
                if (!(v instanceof String)) continue;
                String s = (String) v;
                if (!s.startsWith("http")) continue;
                if (s.contains(".mp4")) return s;
                if (fallback == null) fallback = s;
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    // Quality score: largest no-arg Integer accessor (width/height),
    // else list index. IG sorts video_versions ascending, so the
    // last element is the largest when no dimension is readable.
    static long renditionScore(Object el, int index) {
        long best = -1;
        try {
            for (Method m : el.getClass().getMethods()) {
                if (m.getParameterTypes().length != 0) continue;
                if (m.getReturnType() != Integer.class && m.getReturnType() != int.class) continue;
                if (Modifier.isStatic(m.getModifiers())) continue;
                // hashCode() returns int too — exclude Object methods.
                if (m.getDeclaringClass() == Object.class) continue;
                Object v = m.invoke(el);
                if (v instanceof Number) {
                    long n = ((Number) v).longValue();
                    if (n > best) best = n;
                }
            }
        } catch (Throwable ignored) {
        }
        return best >= 0 ? best * 1000L + index : index;
    }

    // Threads_<shortcode>_<ts>.mp4; without a shortcode the name is
    // timestamp-only (Threads_<ts>.mp4) — never null, never "null".
    // Carousel videos add _<n> before the timestamp. (The url
    // parameter is kept for signature stability; the name no longer
    // depends on it.)
    static String buildFilename(String shortcode, String url, int index) {
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String suffix = index > 0 ? "_" + index : "";
        if (shortcode != null) return "Threads_" + shortcode + suffix + "_" + ts + ".mp4";
        return "Threads_" + ts + suffix + ".mp4";
    }

    // ---------- save pipeline ----------

    private static void startSave(final Object media, final String shortcode,
                              final String dedupKey) {
        if (!SAVING.compareAndSet(false, true)) {
            toast("Zen：上一个视频还在保存，等它完成再点");
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    showProgress("Zen：正在定位视频…");
                    resolveMediaAccessors();
                    List<String> urls = extractVideoUrls(media);
                    if (urls.isEmpty()) {
                        // Text/image post: nothing to save — and the
                        // tap is visibly acknowledged (v3.33: the menu
                        // Save is the download trigger now, so a
                        // silent skip would look broken). The dedup
                        // key is NOT recorded, so repeat taps re-toast.
                        hideProgress();
                        log("save skipped: no video in this post (shortcode=" + shortcode + ")");
                        toast("Zen：该帖子没有视频");
                        return;
                    }
                    if (dedupKey != null) {
                        // Record now (a real download is starting), so
                        // a second hook firing for the same tap — or a
                        // later folder-confirm — is deduped even if
                        // the first save is still running.
                        recordDedup(dedupKey, System.currentTimeMillis());
                    }
                    log("save fired, shortcode=" + shortcode);
                    log("save: " + urls.size() + " video(s), shortcode=" + shortcode);
                    Context ctx = appContext();
                    if (ctx == null) throw new Exception("no app context");
                    int done = 0;
                    for (int i = 0; i < urls.size(); i++) {
                        String url = urls.get(i);
                        String label = "Zen：下载视频"
                                + (urls.size() > 1 ? " " + (i + 1) + "/" + urls.size() : "");
                        try {
                            File tmp = new File(ctx.getCacheDir(),
                                    "zen_threads_v" + i + "_" + System.currentTimeMillis() + ".mp4");
                            download(url, tmp, label);
                            if (!isMp4(tmp)) {
                                tmp.delete();
                                throw new Exception("not an mp4");
                            }
                            String name = buildFilename(shortcode, url,
                                    urls.size() > 1 ? i + 1 : 0);
                            saveToGallery(ctx, tmp, name);
                            tmp.delete();
                            done++;
                            log("saved video " + (i + 1) + "/" + urls.size() + " -> " + name);
                        } catch (Throwable t) {
                            log("video " + (i + 1) + " failed: " + t);
                        }
                    }
                    hideProgress();
                    if (done > 0) {
                        toast("Zen：视频已保存到 Movies/Threads"
                                + (done > 1 ? "（" + done + "个）" : ""));
                    } else {
                        toast("Zen：视频保存失败，把Download里的ZenThreadsDiag.txt发我");
                    }
                } catch (Throwable t) {
                    hideProgress();
                    log("save failed: " + t);
                    toast("Zen：视频保存失败，把Download里的ZenThreadsDiag.txt发我");
                } finally {
                    SAVING.set(false);
                }
            }
        }, "zen-threads-video").start();
    }

    // Same verified-download pattern as XHS: HTTP 200, Content-Length,
    // truncated check, 500MB cap, progress with % + ETA.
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

    // MediaStore Video collection, Movies/Threads; _2 retry on
    // insert-null (same ROM quirk as XHS).
    private static void saveToGallery(Context ctx, File file, String name) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, REL_DIR);
            ContentResolver cr = ctx.getContentResolver();
            Uri item = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
            if (item == null) {
                String name2 = name.replaceFirst("(\\.[^.]+)$", "_2$1");
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name2);
                item = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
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
                    Environment.DIRECTORY_MOVIES), "Threads");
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

    // ---------- save-progress overlay (XHS pattern) ----------

    private static TextView progressView;

    private static View progressHost() {
        try {
            Activity a = lastActivity;
            if (a != null && a.getWindow() != null) return a.getWindow().getDecorView();
        } catch (Throwable ignored) {
        }
        return null;
    }

    // The pill only appears if the save is still running after ~1.2s:
    // quick saves finish with just the success toast, no flashing UI.
    private static volatile int progressGen = 0;
    private static volatile String progressLatest = null;
    private static volatile boolean progressShown = false;

    private static void showProgress(final String text) {
        progressLatest = text;
        progressShown = false;
        final int gen = ++progressGen;
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                if (gen != progressGen) return; // superseded or already hidden
                attachProgress(progressLatest);
            }
        }, 1200);
    }

    private static void attachProgress(String text) {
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
            progressShown = true;
        } catch (Throwable ignored) {
        }
    }

    private static void updateProgress(final String text) {
        progressLatest = text;
        if (!progressShown) return; // pill not up yet; latest text is remembered
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (progressView != null && progressView.getParent() != null) {
                        progressView.setText(text);
                    }
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private static void hideProgress() {
        progressGen++; // cancel any pending delayed show
        progressShown = false;
        progressLatest = null;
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

    // ---------- helpers ----------

    private static int dp(Context ctx, float v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }

    private static void toast(final String msg) {
        Context ctx = lastActivity;
        if (ctx == null) ctx = appContext();
        if (ctx == null) return;
        final Context c = ctx;
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(c, msg, Toast.LENGTH_LONG).show();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    // v3.32: resolve the app Context from several sources, in order.
    // AndroidAppHelper.currentApplication() alone returned null in the
    // Threads process on-device (v3.31 save failed "no app context"
    // even though discovery — which also tries the ActivityThread
    // fallback — worked). First source: the Application object
    // captured directly by ThreadsHook's attach/onCreate hook
    // (guaranteed non-null, no reflection, no hidden-API risk).
    // Second: the last resumed Activity (an Activity IS a Context).
    // Then the two Xposed-helper routes (same as MainHook/ThreadsHook).
    // The winning source is logged once to the diag.
    private static Context appContext() {
        Context c = null;
        String src = null;
        try {
            c = ThreadsHook.capturedAppContext();
            if (c != null) src = "Application.onCreate";
        } catch (Throwable ignored) {
        }
        if (c == null) {
            try {
                Activity a = lastActivity;
                if (a != null) {
                    c = a.getApplicationContext();
                    if (c != null) src = "lastActivity";
                }
            } catch (Throwable ignored) {
            }
        }
        if (c == null) {
            try {
                android.app.Application app =
                        de.robv.android.xposed.AndroidAppHelper.currentApplication();
                if (app != null) {
                    c = app;
                    src = "AndroidAppHelper";
                }
            } catch (Throwable ignored) {
            }
        }
        if (c == null) {
            try {
                Class<?> at = Class.forName("android.app.ActivityThread");
                Object app = XposedHelpers.callStaticMethod(at, "currentApplication");
                if (app instanceof Context) {
                    c = (Context) app;
                    src = "ActivityThread";
                }
            } catch (Throwable ignored) {
            }
        }
        if (c != null && contextSourceLogged.compareAndSet(false, true)) {
            log("app context via " + src);
        }
        return c;
    }

    static void log(String line) {
        XposedBridge.log(TAG + line);
        String stamped = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date())
                + " [formal] " + line + "\n";
        try {
            File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            FileWriter w = new FileWriter(new File(dir, DIAG_FILE), true);
            w.write(stamped);
            w.close();
        } catch (Throwable ignored) {
        }
        try {
            Context c = lastActivity;
            if (c != null) {
                File d2 = c.getExternalFilesDir(null);
                if (d2 != null) {
                    FileWriter w2 = new FileWriter(new File(d2, DIAG_FILE), true);
                    w2.write(stamped);
                    w2.close();
                }
            }
        } catch (Throwable ignored) {
        }
    }
}
