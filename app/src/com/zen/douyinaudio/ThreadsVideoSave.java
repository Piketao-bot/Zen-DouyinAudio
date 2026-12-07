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
// NESTED MEDIA (v3.34) — verified against the real 457 dex, offline:
//   * Media has exactly ONE no-arg accessor returning a Media: A32,
//     reading the Pando field "carousel_parent" (hash 1658869865 =
//     "carousel_parent".hashCode(); Pando field hashes are Java
//     String hashCodes — verified against video_versions 713258463
//     and carousel_media). It is the parent of a carousel child,
//     NOT a repost source.
//   * Media has NO accessor for a reposted/quoted post: no Media
//     method references "reposted_post"/"quoted_post" or loads their
//     hashes (-1962612851 / 1226924311), and its backing schema X.5bQ
//     has exactly one Media field (A2p = carousel_parent). The
//     reposted/quoted Medias live one level UP, on the Thread/Post
//     model (interface X/8wq; Pando impl X.1k9, JSON impl X.9nA):
//     three no-arg Media accessors CU4 (own media), CU8 (quoted
//     post's media), CYp (reposted post's media) — verified two ways
//     (X.1k9.Ea2 reads the quoted_post/reposted_post tree hashes
//     into fields A01/A02; the X.9ln JSON parser feeds the
//     reposted_post Media into the ctor slot read by CYp).
//
// REPOST / QUOTE BRIDGE (v3.34, this fix) — the v3.34 note above said
// "Media has no back-pointer to its owning post". That was WRONG:
// the bridge exists, and the app itself uses it on exactly the Media
// the save hook receives. In X.9YX.A08(Qmr)->Qgr (the ... menu's
// per-item builder, classes9.dex) the app does, on DKy.A00 — the
// same Media A1v hands to SaveRepository.A0O:
//     Media.A35() -> X.8xn   ("text_post_app_info", Pando hash
//                              -1198382791 = "text_post_app_info"
//                              .hashCode(), verified in Java)
//     X.8xn.Che() -> X.8wq   (the Thread/Post model; Pando impl
//                              X.8xm.Che() reads field A0v, JSON impl
//                              X.1j7.Che() reads field A0E — in both
//                              impls the ONLY X.8wq field/method)
//     X.8wq.CYp() -> reposted post's Media
//     X.8wq.CU8() -> quoted post's media
//     X.8wq.CU4() -> own media (= the save Media itself)
// So NO menu capture / short-lived holder is needed: the save path
// resolves the post model straight from its Media argument. The
// repost that v3.33 could not save (william_maple0514, video
// watermarked p_yukkirinrin_j) is a repost whose video lives in
// CYp()'s Media; a quote's video lives in CU8()'s Media.
//   * Discovery is shape-based, never hard-coded names: the
//     post-info accessor is the no-arg Media method whose result
//     has a no-arg method returning an object with exactly three
//     no-arg Media accessors (the post model — both impls have
//     exactly CU4/CU8/CYp, superclasses add none). Roles are
//     assigned from the post model's Media FIELDS in declaration
//     order [own, quoted, reposted] (dex-verified: X.1k9 A00/A01/A02,
//     X.9nA A02/A03/A04; both superclasses hold no Media fields) and
//     validated at runtime: the field holding the save Media itself
//     is the own one; of the other two, the last in field order is
//     the reposted one. Fields — unlike methods — are returned in
//     declaration order by reflection, so this is the reliable
//     signal; method order is deliberately NOT used (getMethods()
//     order is not guaranteed, and the JVM test proved HotSpot
//     shuffles it). If a future version changes the field count,
//     the three accessors are used instead, same position logic.
//     Methods are cached after first success.
//   * Order in extractVideoUrls: direct Media -> reposted Media ->
//     quoted Media -> nested fallback. The 60s dedup key stays the
//     OUTER post's id, and the "no video" toast fires only when
//     direct + reposted + quoted + nested are all empty. Fail-safe:
//     a null post-info / post model / missing accessor behaves
//     exactly as before (nested fallback, then toast).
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
import java.lang.reflect.Field;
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
    // Package-visible so the JVM tests can inject fake Media classes.
    static volatile Class<?> mediaClass;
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
    // Package-visible so the JVM tests can inject fakes.
    static volatile Method videoVersionsMethod;
    static volatile Method carouselMethod;
    private static volatile boolean accessorsResolved;

    // Nested-Media fallback accessors (v3.34), resolved lazily by
    // shape (see header): the single no-arg accessor returning a
    // Media (457: A32, the carousel parent), plus any no-arg List
    // accessor whose elements turn out to be Media instances at use
    // time (457: only A8G = carousel_media, already handled as
    // carousel — the scan still runs so a future version's List
    // nesting is picked up). Package-visible so the JVM tests can
    // reset/inject them.
    static volatile boolean nestedMediaResolved;
    static volatile Method nestedSingleAccessor;
    static volatile List<Method> nestedListAccessors;

    // Post-model bridge (repost/quote fix, v3.34) — see header.
    // Discovered by shape on first use, then cached. Package-visible
    // so the JVM tests can reset/inject them.
    static volatile boolean postBridgeResolved;
    static volatile boolean postBridgeScanLogged;
    static volatile Method postInfoMethod;   // Media -> post-info (457: A35)
    static volatile Method postModelMethod;  // post-info -> post model (457: Che)
    static volatile List<Method> postMediaAccessors; // 3 no-arg Media methods on the model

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

    // Full URL extraction for one post: the Media's own video_versions
    // and carousel children first; if both are empty, the post-model
    // bridge (reposted, then quoted); if that is empty too, one level
    // of nested Media (v3.34 fallback — see header). Still empty means
    // a true non-video post (the caller toasts "该帖子没有视频").
    // Package-visible so the JVM tests can drive it with fake Medias.
    static List<String> extractVideoUrls(Object media) {
        List<String> urls = extractDirectVideoUrls(media);
        if (!urls.isEmpty() || media == null) return urls;
        urls = extractPostModelVideoUrls(media);
        if (!urls.isEmpty()) return urls;
        resolveNestedMediaAccessors();
        List<Object> nested = extractNestedMedias(media, nestedSingleAccessor,
                nestedListAccessors, mediaClass);
        for (Object n : nested) {
            if (urls.size() >= MAX_VIDEOS) break;
            for (String u : extractDirectVideoUrls(n)) {
                if (u != null && !urls.contains(u)) urls.add(u);
            }
        }
        if (!urls.isEmpty()) {
            log("save: video found via nested media (" + nested.size() + " nested)");
        }
        return urls;
    }

    // The Media's OWN videos: video_versions (best rendition) plus
    // each carousel child's best rendition. No nesting is followed
    // here — that is extractVideoUrls' job, one level up.
    private static List<String> extractDirectVideoUrls(Object media) {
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
                        if (mediaClass == null || !mediaClass.isInstance(kid)) continue;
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

    // ---------- post-model bridge: reposted / quoted Media ----------

    // Holder for one resolved bridge: the post-info object, the post
    // model, and the model's three no-arg Media accessors in the
    // order reflection returned them (dex order on the real app:
    // own, quoted, reposted). Package-visible for the JVM tests.
    static class PostBridge {
        final Object postInfo;
        final Object postModel;
        final List<Method> mediaAccessors;
        PostBridge(Object info, Object model, List<Method> accs) {
            postInfo = info;
            postModel = model;
            mediaAccessors = accs;
        }
    }

    // Resolve the post-model bridge for one Media: Media -> post-info
    // -> post model. Cached Methods are reused when present; otherwise
    // the chain is discovered by shape (see header). Returns null when
    // the chain cannot be resolved for this Media (fail-safe: the
    // caller falls through to the nested fallback). Never throws.
    // Package-visible so the JVM tests can drive it with fake Medias.
    static PostBridge resolvePostBridge(Object media) {
        if (media == null || mediaClass == null) return null;
        try {
            if (postBridgeResolved && postInfoMethod != null
                    && postModelMethod != null && postMediaAccessors != null) {
                Object info = postInfoMethod.invoke(media);
                if (info == null) return null;
                Object model = postModelMethod.invoke(info);
                if (model == null) return null;
                return new PostBridge(info, model, postMediaAccessors);
            }
            return discoverPostBridge(media);
        } catch (Throwable t) {
            log("post model bridge failed: " + t);
            return null;
        }
    }

    // First-use discovery: scan the Media's no-arg methods for the
    // post-info accessor — a method whose non-null result carries a
    // no-arg method returning an object with exactly three no-arg
    // Media accessors (the post model). On success the Methods are
    // cached for later saves. A failed scan logs once (a text post's
    // Media may simply have no post info; a later repost still
    // retries the scan). Never throws.
    private static PostBridge discoverPostBridge(Object media) {
        for (Method cand : media.getClass().getMethods()) {
            if (!isBridgeCandidate(cand, mediaClass)) continue;
            Object info;
            try {
                info = cand.invoke(media);
            } catch (Throwable ignored) {
                continue;
            }
            if (info == null) continue;
            for (Method modelCand : info.getClass().getMethods()) {
                if (!isBridgeCandidate(modelCand, mediaClass)) continue;
                Object model;
                try {
                    model = modelCand.invoke(info);
                } catch (Throwable ignored) {
                    continue;
                }
                if (model == null) continue;
                List<Method> accs = findPostModelMediaAccessors(model);
                if (accs == null) continue;
                cand.setAccessible(true);
                modelCand.setAccessible(true);
                for (Method a : accs) a.setAccessible(true);
                postInfoMethod = cand;
                postModelMethod = modelCand;
                postMediaAccessors = accs;
                postBridgeResolved = true;
                log("post model bridge: info=" + cand.getName()
                        + " model=" + modelCand.getName()
                        + " mediaAccessors=" + methodNames(accs));
                return new PostBridge(info, model, accs);
            }
        }
        if (!postBridgeScanLogged) {
            postBridgeScanLogged = true;
            log("post model bridge: not found on this Media");
        }
        return null;
    }

    // A bridge-candidate method: no-arg, instance, returns a model
    // object (an app class, not a JDK type, not String/List/Media).
    // Pure logic, JVM-testable.
    static boolean isBridgeCandidate(Method m, Class<?> mediaCls) {
        if (m == null) return false;
        if (Modifier.isStatic(m.getModifiers())) return false;
        if (m.isSynthetic()) return false;
        if (m.getDeclaringClass() == Object.class) return false;
        if (m.getParameterTypes().length != 0) return false;
        Class<?> ret = m.getReturnType();
        if (ret.isPrimitive() || ret.isArray() || ret.isEnum()) return false;
        if (ret == String.class || ret == Object.class) return false;
        if (ret == List.class || java.util.Collection.class.isAssignableFrom(ret)
                || java.util.Map.class.isAssignableFrom(ret)) return false;
        if (mediaCls != null && ret == mediaCls) return false;
        if (ret.getName().startsWith("java.")) return false;
        if (ret == Boolean.class || ret == Byte.class || ret == Character.class
                || ret == Short.class || ret == Integer.class || ret == Long.class
                || ret == Float.class || ret == Double.class) return false;
        return true;
    }

    // The post model's no-arg Media accessors: exactly three are
    // required (own, quoted, reposted — dex order). Any other count
    // means "not the post model" (fail-safe). Pure logic, JVM-testable.
    static List<Method> findPostModelMediaAccessors(Object postModel) {
        if (postModel == null || mediaClass == null) return null;
        List<Method> out = new ArrayList<Method>();
        for (Method m : postModel.getClass().getMethods()) {
            if (Modifier.isStatic(m.getModifiers())) continue;
            if (m.isSynthetic()) continue;
            if (m.getDeclaringClass() == Object.class) continue;
            if (m.getParameterTypes().length != 0) continue;
            if (m.getReturnType() != mediaClass) continue;
            out.add(m);
        }
        return out.size() == 3 ? out : null;
    }

    // Same post Media: identical object, or the same stable media id
    // (A7P). The id fallback matters because Pando may hand back a
    // fresh wrapper for the same node. Never throws. Pure logic
    // apart from reflection, JVM-testable.
    static boolean sameMedia(Object a, Object b) {
        if (a == null || b == null) return false;
        if (a == b) return true;
        try {
            Method m = mediaIdMethod;
            if (m != null) {
                Object ia = m.invoke(a);
                Object ib = m.invoke(b);
                if (ia instanceof String && ib instanceof String
                        && ((String) ia).length() > 0) {
                    return ia.equals(ib);
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // The post model's Media-typed declared fields, in declaration
    // order (impl class first, then superclasses). Fields — unlike
    // methods — are returned in declaration order by reflection on
    // both runtimes, so this order is the reliable role signal (see
    // header). Pure logic, JVM-testable.
    static List<Field> findPostModelMediaFields(Object postModel) {
        List<Field> out = new ArrayList<Field>();
        if (postModel == null || mediaClass == null) return out;
        Class<?> c = postModel.getClass();
        while (c != null && c != Object.class) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getType() == mediaClass) {
                    try {
                        f.setAccessible(true);
                    } catch (Throwable ignored) {
                    }
                    out.add(f);
                }
            }
            c = c.getSuperclass();
        }
        return out;
    }

    // Split the post model's three Medias into reposted / quoted.
    // Roles come from the Media FIELDS in declaration order (dex:
    // own, quoted, reposted — X.1k9 A00/A01/A02, X.9nA A02/A03/A04;
    // superclasses hold no Media fields). The field holding the save
    // Media itself is the own one (identity, else the stable media
    // id); of the other two, the one at the highest field position
    // is the reposted one. If the field count is not three (a future
    // version adds a Media field), the three Media accessors are
    // used instead, same position logic, best effort. Method order
    // is deliberately NOT used: getMethods() order is not
    // guaranteed, and the JVM test proved HotSpot shuffles it.
    // Returns {reposted, quoted}; either may be null. Pure logic
    // apart from reflection, JVM-testable.
    static Object[] resolveRepostedQuoted(PostBridge b, Object saveMedia) {
        Object[] out = new Object[]{null, null};
        if (b == null || b.postModel == null) return out;
        List<Object> medias = new ArrayList<Object>();
        List<Field> fields = findPostModelMediaFields(b.postModel);
        if (fields.size() == 3) {
            for (Field f : fields) {
                Object v = null;
                try {
                    v = f.get(b.postModel);
                } catch (Throwable ignored) {
                }
                medias.add(v);
            }
        } else if (b.mediaAccessors != null && b.mediaAccessors.size() == 3) {
            for (Method m : b.mediaAccessors) {
                Object v = null;
                try {
                    v = m.invoke(b.postModel);
                } catch (Throwable ignored) {
                }
                medias.add(v);
            }
        } else {
            return out;
        }
        int ownIdx = -1;
        for (int i = 0; i < medias.size(); i++) {
            Object v = medias.get(i);
            if (v == null) continue;
            if (sameMedia(v, saveMedia)) {
                ownIdx = i;
                break;
            }
        }
        if (ownIdx < 0) ownIdx = 0; // order fallback: first is own
        int repostedIdx = -1;
        int quotedIdx = -1;
        for (int i = medias.size() - 1; i >= 0; i--) {
            if (i == ownIdx) continue;
            if (repostedIdx < 0) repostedIdx = i;
            else if (quotedIdx < 0) quotedIdx = i;
        }
        if (repostedIdx >= 0) out[0] = medias.get(repostedIdx);
        if (quotedIdx >= 0) out[1] = medias.get(quotedIdx);
        return out;
    }

    // Video URLs via the post-model bridge: the reposted Media first,
    // then the quoted Media. Each is resolved with the same direct
    // extraction (video_versions + carousel children). Logs which
    // path fired. Package-visible so the JVM tests can drive it.
    static List<String> extractPostModelVideoUrls(Object media) {
        List<String> urls = new ArrayList<String>();
        try {
            PostBridge b = resolvePostBridge(media);
            if (b == null) return urls;
            Object[] rq = resolveRepostedQuoted(b, media);
            Object reposted = rq[0];
            Object quoted = rq[1];
            if (reposted != null && reposted != media && !sameMedia(reposted, media)) {
                for (String u : extractDirectVideoUrls(reposted)) {
                    if (u != null && !urls.contains(u)) urls.add(u);
                }
                if (!urls.isEmpty()) {
                    log("save: video found via reposted media");
                    return urls;
                }
            }
            if (quoted != null && quoted != media && !sameMedia(quoted, media)) {
                for (String u : extractDirectVideoUrls(quoted)) {
                    if (u != null && !urls.contains(u)) urls.add(u);
                }
                if (!urls.isEmpty()) {
                    log("save: video found via quoted media");
                    return urls;
                }
            }
        } catch (Throwable t) {
            log("post model bridge failed: " + t);
        }
        return urls;
    }

    private static String methodNames(List<Method> ms) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ms.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(ms.get(i).getName());
        }
        return sb.toString();
    }

    // Shape of the single nested-Media accessor: no-arg, instance,
    // returns the Media class itself. Exactly one match is required —
    // zero or several means "no single nested accessor" (fail-safe:
    // never guess between several). The known video/carousel
    // accessors are excluded by identity. Pure logic, JVM-testable.
    static Method findSingleNestedMediaAccessor(Class<?> mediaCls,
            Method videoVersions, Method carousel) {
        if (mediaCls == null) return null;
        Method found = null;
        for (Method m : mediaCls.getDeclaredMethods()) {
            // Method instances from different reflective calls are
            // not identical — compare by equals, never by ==.
            if (m.equals(videoVersions) || m.equals(carousel)) continue;
            if (Modifier.isStatic(m.getModifiers())) continue;
            if (Modifier.isAbstract(m.getModifiers())) continue;
            if (m.isSynthetic()) continue;
            if (m.getDeclaringClass() == Object.class) continue;
            if (m.getParameterTypes().length != 0) continue;
            if (m.getReturnType() != mediaCls) continue;
            if (found != null) return null; // ambiguous: do not guess
            found = m;
        }
        return found;
    }

    // Shape of child-Media list accessors: no-arg, instance, returns
    // List. Element types are NOT checked here (generics are erased);
    // extractNestedMedias keeps only Media-typed elements at use
    // time. The known video/carousel accessors are excluded by
    // identity. Pure logic, JVM-testable.
    static List<Method> findChildMediaListAccessors(Class<?> mediaCls,
            Method videoVersions, Method carousel) {
        List<Method> out = new ArrayList<Method>();
        if (mediaCls == null) return out;
        for (Method m : mediaCls.getDeclaredMethods()) {
            // Method instances from different reflective calls are
            // not identical — compare by equals, never by ==.
            if (m.equals(videoVersions) || m.equals(carousel)) continue;
            if (Modifier.isStatic(m.getModifiers())) continue;
            if (Modifier.isAbstract(m.getModifiers())) continue;
            if (m.isSynthetic()) continue;
            if (m.getDeclaringClass() == Object.class) continue;
            if (m.getParameterTypes().length != 0) continue;
            if (m.getReturnType() != List.class) continue;
            out.add(m);
        }
        return out;
    }

    // Resolve + cache the nested-Media accessors by shape (lazy; safe
    // to call repeatedly; runs on the save thread). Never hard-codes
    // obfuscated method names — a rename across Threads updates is
    // tolerated as long as the shapes hold.
    private static void resolveNestedMediaAccessors() {
        if (nestedMediaResolved || mediaClass == null) return;
        nestedMediaResolved = true;
        try {
            nestedSingleAccessor = findSingleNestedMediaAccessor(mediaClass,
                    videoVersionsMethod, carouselMethod);
            nestedListAccessors = findChildMediaListAccessors(mediaClass,
                    videoVersionsMethod, carouselMethod);
            log("nested media accessors: single="
                    + (nestedSingleAccessor == null ? null : nestedSingleAccessor.getName())
                    + " lists=" + nestedListAccessors.size());
        } catch (Throwable t) {
            log("nested media accessors failed: " + t);
        }
    }

    // The nested Medias of one Media object, one level only: the
    // single nested accessor (if any) plus the Media-typed elements
    // of any child-Media list accessor. Self-references and
    // duplicates are skipped, so a cyclic Media graph cannot loop.
    // A List accessor whose elements are NOT Media instances is
    // ignored (most List accessors on Media return stickers, users
    // or strings — only Media elements count; Pando lists are
    // homogeneous, so the first non-null element decides the list).
    // Pure logic apart from reflection, JVM-testable.
    static List<Object> extractNestedMedias(Object media, Method single,
            List<Method> listAccessors, Class<?> mediaCls) {
        List<Object> out = new ArrayList<Object>();
        if (media == null || mediaCls == null) return out;
        try {
            if (single != null) {
                Object n = single.invoke(media);
                if (n != null && n != media && mediaCls.isInstance(n)) out.add(n);
            }
        } catch (Throwable ignored) {
        }
        if (listAccessors != null) {
            for (Method m : listAccessors) {
                if (m == null || out.size() >= MAX_VIDEOS) break;
                try {
                    List<?> kids = asList(m.invoke(media));
                    if (kids == null || kids.isEmpty()) continue;
                    Object probe = null;
                    for (Object k : kids) {
                        if (k != null) { probe = k; break; }
                    }
                    if (probe == null || !mediaCls.isInstance(probe)) continue;
                    for (Object kid : kids) {
                        if (kid == null || out.size() >= MAX_VIDEOS) continue;
                        if (kid == media || !mediaCls.isInstance(kid)) continue;
                        boolean dup = false;
                        for (Object o : out) {
                            if (o == kid) { dup = true; break; }
                        }
                        if (!dup) out.add(kid);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return out;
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
