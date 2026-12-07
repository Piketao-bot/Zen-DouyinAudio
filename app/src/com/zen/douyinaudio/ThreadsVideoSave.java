// Threads video download (v3.30). Separate hook class; Douyin and
// Xiaohongshu code untouched.
//
// TRIGGER — "Copy link" (share sheet or the post's ... menu), NOT a
// button injected into the share sheet: Threads' share sheet is
// Compose (PostShareSheetViewModel / PostShareSheetItem), there is no
// Dialog/View hierarchy to inject into, and "Copy link" has no dex
// const-string (labels come from resources, like "Sponsored").
// The hookable point is the copy-link use case itself:
//   com.instagram.barcelona.share.usecase.CopyToClipboardUseCase
//   A00(Context, ..., Media, ..., String x5, ..., boolean x3) -> Object
// (457; class name unobfuscated, single method taking a Media param).
// Hooking it gives the exact post's Media — no shortcode decoding,
// no feed-pool binding. Copying a link on a video post downloads the
// video; on a text/image post the hook is a silent no-op (the copy
// itself proceeds normally — the hook never blocks or alters it).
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
    private static final String COPY_LINK_CLASS =
            "com.instagram.barcelona.share.usecase.CopyToClipboardUseCase";
    private static final String DIAG_FILE = "ZenThreadsDiag.txt";
    private static final String REL_DIR = "Movies/Threads";
    private static final int MAX_VIDEOS = 10;

    private static volatile ClassLoader loader;
    private static volatile Class<?> mediaClass;
    private static volatile boolean inited;
    private static volatile boolean copyLinkInstalled;

    static boolean isCopyLinkInstalled() {
        return copyLinkInstalled;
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
        if (!copyLinkInstalled) installCopyLinkHook();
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

    // ---------- trigger: CopyToClipboardUseCase ----------

    private static void installCopyLinkHook() {
        try {
            Class<?> useCase = Class.forName(COPY_LINK_CLASS, false, loader);
            mediaClass = Class.forName(MEDIA_CLASS, false, loader);
            // Find the method that takes the post's Media: exact-type
            // match first; assignable-from as a fallback. Exactly one
            // match is required — ambiguity means "do not install".
            Method target = findMediaMethod(useCase, true);
            if (target == null) target = findMediaMethod(useCase, false);
            if (target == null) {
                log("copy-link: no Media method on " + COPY_LINK_CLASS);
                return;
            }
            final Method hookMethod = target;
            // v3.31: do NOT call findAndHookMethod(useCase, name,
            // getParameterTypes(), hook) — javac packs the Class[]
            // plus the hook into Object[]{Class[], hook} and
            // XposedHelpers then rejects the array as a parameter
            // type (v3.30 on-device failure). ThreadsHook.hookWithParams
            // passes one combined Object[] instead.
            ThreadsHook.hookWithParams(useCase, hookMethod.getName(),
                    hookMethod.getParameterTypes(), new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    onCopyLink(param);
                }
            });
            copyLinkInstalled = true;
            log("copy-link hook installed: " + hookMethod.getName()
                    + " (" + hookMethod.getParameterTypes().length + " args)");
        } catch (Throwable t) {
            log("copy-link hook failed: " + t);
        }
    }

    private static Method findMediaMethod(Class<?> useCase, boolean exact) {
        Method found = null;
        for (Method m : useCase.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers())) continue;
            for (Class<?> p : m.getParameterTypes()) {
                boolean match = exact ? p == mediaClass : p.isAssignableFrom(mediaClass);
                if (!match) continue;
                if (found != null) return null; // ambiguous
                found = m;
            }
        }
        return found;
    }

    private static void onCopyLink(XC_MethodHook.MethodHookParam param) {
        try {
            Object media = null;
            String shortcode = null;
            for (Object a : param.args) {
                if (a == null) continue;
                if (media == null && mediaClass.isInstance(a)) media = a;
                if (a instanceof String) {
                    String sc = extractShortcode((String) a);
                    if (sc != null) shortcode = sc;
                }
            }
            if (media == null) {
                log("copy-link fired but no Media arg");
                return;
            }
            log("copy-link fired, shortcode=" + shortcode);
            startSave(media, shortcode);
        } catch (Throwable t) {
            log("copy-link error: " + t);
        }
    }

    // Post URL forms: www.threads.net/@user/post/<shortcode>[/slug],
    // threads.net/t/<shortcode>. Pure logic, JVM-testable.
    static String extractShortcode(String s) {
        if (s == null) return null;
        Matcher m = Pattern.compile("threads\\.net/(?:[^/]+/)?post/([A-Za-z0-9_-]{4,64})")
                .matcher(s);
        if (m.find()) return m.group(1);
        Matcher m2 = Pattern.compile("threads\\.net/t/([A-Za-z0-9_-]{4,64})").matcher(s);
        if (m2.find()) return m2.group(1);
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

    static String buildFilename(String shortcode, String url, int index) {
        String id = shortcode != null ? shortcode
                : Integer.toHexString(url == null ? 0 : url.hashCode());
        String suffix = index > 0 ? "_" + index : "";
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        return "Threads_" + id + suffix + "_" + ts + ".mp4";
    }

    // ---------- save pipeline ----------

    private static void startSave(final Object media, final String shortcode) {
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
                        // Text/image post: nothing to save, and the
                        // link copy itself already went through.
                        hideProgress();
                        log("save skipped: no video in this post (shortcode=" + shortcode + ")");
                        return;
                    }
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

    private static Context appContext() {
        try {
            return de.robv.android.xposed.AndroidAppHelper.currentApplication();
        } catch (Throwable t) {
            return null;
        }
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
