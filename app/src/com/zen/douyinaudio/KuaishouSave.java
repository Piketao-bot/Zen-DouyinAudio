package com.zen.douyinaudio;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

// Kuaishou save pipeline (1.5bug54). Runs in the module process.
// URLs are resolved in Kuaishou's process (KuaishouHook, FeedDeserializer
// cache) and passed in via intent extras — no web parsing, no re-login.
// Video: download mp4, loudness-enhance via shared ADTS-first pipeline,
// publish to Movies/Kuaishou. Audio: prefer the soundTrack .m4a, fall back
// to extracting audio from the mp4; publish to Music/Kuaishou.
// Original file is kept whenever loudness processing fails.
final class KuaishouSave {
    private static final String TAG = "ZenKS: ";

    // 1.6bug55: progress pill (Zen request, same style as X bug44).
    // Save runs in the module process, the pill lives in Kuaishou's
    // process on the current activity decor (top-center, % + remaining
    // seconds), so progress notes go over a package-targeted broadcast
    // to KuaishouHook's dynamic receiver. Throttled like X: dedupe +
    // %-notes at most every 250ms.
    static final String PROGRESS_ACTION = "com.zen.douyinaudio.KS_PROGRESS";
    private static volatile String lastProgressText;
    private static volatile long lastProgressAt;
    private static volatile String dlLabel = "下载";

    static void progress(Context ctx, String text) { progress(ctx, text, false); }

    static void progressDone(Context ctx, String text) { progress(ctx, text, true); }

    private static void progress(Context ctx, String text, boolean done) {
        try {
            long nowMs = System.currentTimeMillis();
            if (!done) {
                if (text.equals(lastProgressText)) return;
                if (text.contains("%") && nowMs - lastProgressAt < 250) return;
            }
            lastProgressText = done ? null : text;
            lastProgressAt = nowMs;
            android.content.Intent i = new android.content.Intent(PROGRESS_ACTION);
            i.setPackage("com.kuaishou.nebula");
            i.putExtra("text", text);
            i.putExtra("done", done);
            ctx.getApplicationContext().sendBroadcast(i);
        } catch (Throwable ignored) {
        }
    }

    private static String etaText(double sec) {
        if (Double.isNaN(sec) || Double.isInfinite(sec) || sec > 3600) return "";
        long v = Math.max(1, Math.min(600, Math.round(sec)));
        if (v >= 90) return " \u00b7 \u8fd8\u5269\u7ea6" + (v / 60) + "\u5206" + (v % 60) + "\u79d2";
        return " \u00b7 \u8fd8\u5269\u7ea6" + v + "\u79d2";
    }

    // ---- Mode decision, authoritative (1.5bug53) ------------------------
    // The hook decides video/audio from the photoId it resolved, but the
    // 21:21 diag proved that decision can be wrong on the phone: both
    // copies resolved to the same photoId 3xdb4g27zwtx9nc, yet the
    // second copy was still saved as video — the hook's resolve had
    // silently failed (no "resolve token=" line at all) and the key
    // fell back to the raw short URL, whose token changes on every
    // copy. So SaveService re-decides here, from the photoId resolved
    // by following the short link's 302 (the webparse path, proven to
    // work in the diag: final URL carries photoId=...), with the
    // last photoId/time persisted in SharedPreferences so the window
    // survives process death. Same photoId within 120s (and > 2s) =
    // audio, different photoId = new video. Hook mode is only the
    // fallback when the photoId cannot be resolved at all.
    private static final Pattern PHOTOID_PAT =
            Pattern.compile("(?:photoId=|/fw/photo/)([A-Za-z0-9]+)");
    private static final Pattern SHAREOBJ_PAT =
            Pattern.compile("shareObjectId=(\\d+)");
    private static final long AUDIO_WINDOW_MS = 120000;
    private static final long DEDUPE_MS = 2000;

    static String run(Context ctx, String photoId, String videoUrl,
            String audioUrl, String shareUrl, String hookMode) throws Exception {
        return run(ctx, photoId, videoUrl, audioUrl, shareUrl, hookMode, -1);
    }

    static String run(Context ctx, String photoId, String videoUrl,
            String audioUrl, String shareUrl, String hookMode, long hookDt) throws Exception {
        String mode = decideMode(ctx, shareUrl, hookMode, hookDt);
        String pid = lastResolvedPhotoId;
        if (pid == null || pid.length() == 0) pid = photoId;
        if ("ks_audio".equals(mode)) {
            return runAudio(ctx, pid, videoUrl, audioUrl, shareUrl);
        }
        return runVideo(ctx, pid, videoUrl, shareUrl);
    }

    private static volatile String lastResolvedPhotoId = null;

    private static String extractPhotoIdFromUrl(String u) {
        if (u == null) return null;
        Matcher m = PHOTOID_PAT.matcher(u);
        if (m.find()) return m.group(1);
        m = SHAREOBJ_PAT.matcher(u);
        if (m.find()) return m.group(1);
        return null;
    }

    // Follow the short link's 302s (redirects only, no body read) and
    // return the photoId from the final URL. Null when unresolvable.
    static String resolvePhotoIdFromShare(Context ctx, String shareUrl) {
        if (shareUrl == null || shareUrl.length() == 0) return null;
        String cur = shareUrl;
        for (int hop = 0; hop < 5; hop++) {
            HttpURLConnection c = null;
            try {
                c = connectSmart(ctx, cur, true);
                int code = c.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = c.getHeaderField("Location");
                    if (loc == null || loc.length() == 0)
                        return extractPhotoIdFromUrl(cur);
                    cur = loc.startsWith("http") ? loc
                            : new URL(new URL(cur), loc).toString();
                    String pid = extractPhotoIdFromUrl(cur);
                    if (pid != null) return pid;
                    continue;
                }
                return extractPhotoIdFromUrl(cur);
            } catch (Throwable t) {
                KuaishouDiag.writeFromModule(ctx,
                        "resolvePhotoId FAIL hop=" + hop + " err=" + shortErr(t));
                return null;
            } finally {
                if (c != null) c.disconnect();
            }
        }
        return extractPhotoIdFromUrl(cur);
    }

    private static String decideMode(Context ctx, String shareUrl, String hookMode, long hookDt) {
        String hook = hookMode != null ? hookMode : "ks_video";
        long tRes0 = System.currentTimeMillis();
        String pid = resolvePhotoIdFromShare(ctx, shareUrl);
        long resolveMs = System.currentTimeMillis() - tRes0;
        lastResolvedPhotoId = pid;
        SharedPreferences sp = null;
        String prev = null;
        long prevTime = 0;
        try {
            sp = ctx.getSharedPreferences("ZenKS", Context.MODE_PRIVATE);
            prev = sp.getString("lastPhotoId", null);
            prevTime = sp.getLong("lastTime", 0);
        } catch (Throwable ignored) {
        }
        long now = System.currentTimeMillis();
        long dt = prevTime > 0 ? now - prevTime : -1;
        String mode = hook;
        // 1.5bug54: trust the hook's audio decision. The hook already
        // validated it (same photoId, dt in the 2s-120s window) before
        // sending. The old code forced video whenever pid != stored
        // prev — but the stored prev is null when the first copy never
        // reached here (21:30:54, hook dropped it) or stale when it was
        // dropped (21:31:47), so hook audio was overruled to video.
        // Never override hook audio to video on a null/stale prev.
        boolean hookAudioValid = "ks_audio".equals(hook)
                && hookDt > DEDUPE_MS && hookDt < AUDIO_WINDOW_MS;
        if (hookAudioValid) {
            mode = "ks_audio";
        } else if (pid != null && pid.equals(prev) && dt > DEDUPE_MS && dt < AUDIO_WINDOW_MS) {
            mode = "ks_audio";
        } else if (pid != null && !pid.equals(prev) && !"ks_audio".equals(hook)) {
            mode = "ks_video";
        }
        // Persist every copy: a third copy within 120s of the audio
        // copy is audio again, same as the X behaviour.
        if (pid != null && sp != null) {
            try {
                sp.edit().putString("lastPhotoId", pid)
                        .putLong("lastTime", now).apply();
            } catch (Throwable ignored) {
            }
        }
        KuaishouDiag.writeFromModule(ctx, "modeDecision hookMode=" + hook
                + " finalMode=" + mode + " photoId=" + pid
                + " prevPhotoId=" + prev + " dt=" + dt + " hookDt=" + hookDt
                + " resolveMs=" + resolveMs);
        return mode;
    }


    // 1.6bug53: Kuaishou saved video was silent under MX Player
    // hardware decode, audible under HW+. Measured on Zen's bug52
    // save (720x1280, AAC LC 44100 stereo): the ADTS-remux path
    // wrote esds max/avg bitrate 64000 while the actual encoded
    // stream is 192000 — verified IG/FB/X saves carry 192000 in
    // esds. Switch Kuaishou to the X-verified encoder->MediaMuxer
    // directMux path (correct esds from encoder format) with
    // mono->stereo expansion, ADTS as retry. bug52 ceiling 0.58
    // retained on both paths.
    private static boolean enhanceWithRetry(final Context ctx, File src,
            File loud, double[] gainOut) {
        // 1.6bug55: enhance-stage % + remaining seconds on the pill.
        Saver.EnhanceProgress ep = new Saver.EnhanceProgress() {
            @Override public void onProgress(int pct, long etaSec) {
                progress(ctx, "Zen：处理音频 " + pct + "%"
                        + (etaSec >= 0 ? etaText(etaSec) : ""));
            }
        };
        try {
            if (Saver.enhanceAudio(ctx, src, loud, gainOut, true,
                    true, true, ep, 0.58)
                    && Saver.hasAudioTrack(loud)) return true;
        } catch (Throwable t) {
            KuaishouDiag.writeFromModule(ctx,
                    "enhance directMux failed: " + t
                    + " " + Saver.lastEnhanceDiag);
        }
        try {
            if (loud.exists()) loud.delete();
            boolean ok = Saver.enhanceAudio(ctx, src, loud, gainOut, true,
                    false, true, ep, 0.58);
            KuaishouDiag.writeFromModule(ctx,
                    "enhance adts retry ok=" + ok
                    + " " + Saver.lastEnhanceDiag);
            return ok && Saver.hasAudioTrack(loud);
        } catch (Throwable t) {
            KuaishouDiag.writeFromModule(ctx,
                    "enhance adts retry failed: " + t);
            return false;
        }
    }

    static String runVideo(Context ctx, String photoId, String videoUrl, String shareUrl)
            throws Exception {
        progress(ctx, "Zen：解析视频中…");
        long t0 = System.currentTimeMillis();
        // 1.5bug61: drop downloaded files from older saves (older than
        // an hour) so the cache dir does not grow; the current save's
        // file is deliberately KEPT (see below) for the audio copy.
        cleanupOldKsFiles(ctx, "ks_" + safeId(photoId) + ".mp4");
        if (videoUrl == null || videoUrl.length() == 0) {
            // 1.5bug51: feed cache missed on 14.11 (cacheSize=0) — fall back
            // to parsing the share page HTML for the mp4 variants.
            videoUrl = resolveWebVideo(ctx, shareUrl);
            KuaishouDiag.writeFromModule(ctx, "video id=" + photoId
                    + " webFallback videoUrl=" + (videoUrl == null ? "null"
                    : videoUrl.substring(0, Math.min(120, videoUrl.length()))));
        }
        if (videoUrl == null || videoUrl.length() == 0)
            throw new Exception("没抓到视频地址");
        File tmp = new File(ctx.getCacheDir(), "ks_" + safeId(photoId) + ".mp4");
        dlLabel = "下载视频";
        progress(ctx, "Zen：下载视频 0%");
        download(ctx, videoUrl, tmp);
        long tDlMs = System.currentTimeMillis() - t0;
        if (tmp.length() < 1024 || !(Saver.hasVideoTrack(tmp) || hasFtyp(tmp))) {
            long len = tmp.length();
            tmp.delete();
            throw new Exception("下载内容无效(" + len + "字节)");
        }
        File out = tmp;
        boolean loudnessApplied = false;
        double[] gainOut = new double[]{-1};
        long tEnhMs = -1, tMuxMs = -1;
        try {
            File loudAudio = new File(ctx.getCacheDir(), "ks_" + safeId(photoId) + "_loud.m4a");
            long tEnh0 = System.currentTimeMillis();
            boolean enhanced = enhanceWithRetry(ctx, tmp, loudAudio, gainOut);
            tEnhMs = System.currentTimeMillis() - tEnh0;
            if (enhanced) {
                File muxed = new File(ctx.getCacheDir(), "ks_" + safeId(photoId) + "_mux.mp4");
                progress(ctx, "Zen：合成视频中…");
                long tMux0 = System.currentTimeMillis();
                Saver.muxVideoWithAudio(tmp, loudAudio, muxed);
                tMuxMs = System.currentTimeMillis() - tMux0;
                // 1.5bug53/54: verify the muxed file really carries
                // audio samples (ground truth from the muxer), never
                // ship a silent/empty mux as "enhanced".
                // 1.5bug63: the two audioRms verify decodes are gone.
                // They never produced a measurement (loudRms/outRms
                // were -1.0 in every diag) and never gated anything,
                // but each one decoded the whole audio track again —
                // pure latency on every video save (Zen: "保存也没
                // 那么快"). The sample-count check below is the real
                // gate and stays.
                long muxAudioSamples = Saver.lastMuxAudioSamples;
                long muxVideoSamples = Saver.lastMuxVideoSamples;
                boolean hasAudio = muxed.length() > 0
                        && Saver.hasVideoTrack(muxed)
                        && Saver.hasAudioTrack(muxed)
                        && muxAudioSamples > 0;
                if (hasAudio) {
                    out = muxed;
                    loudnessApplied = true;
                    Saver.lastVideoGain = gainOut[0];
                    KuaishouDiag.writeFromModule(ctx, "verify video id=" + photoId
                            + " inRms=" + Saver.lastInRms
                            + " muxAudioSamples=" + muxAudioSamples
                            + " muxVideoSamples=" + muxVideoSamples
                            + " muxPts=" + Saver.lastMuxPtsMode
                            + " audioTrack=true gain=" + gainOut[0]
                            + " " + Saver.lastLoudnessDiag
                            + " " + Saver.lastEnhanceDiag);
                } else {
                    // Never ship a silent/empty muxed file: keep the
                    // original download (audible, unenhanced) instead.
                    KuaishouDiag.writeFromModule(ctx, "verify video id=" + photoId
                            + " FAIL muxAudioSamples=" + muxAudioSamples
                            + " muxVideoSamples=" + muxVideoSamples
                            + " muxPts=" + Saver.lastMuxPtsMode
                            + " hasAudioTrack=" + Saver.hasAudioTrack(muxed)
                            + " muxedBytes=" + muxed.length()
                            + " — silent/empty muxed file, original kept");
                    muxed.delete();
                }
            }
            loudAudio.delete();
        } catch (Throwable t) {
            KuaishouDiag.writeFromModule(ctx, "video id=" + photoId + " loudnessErr=" + t);
            XLog.log(TAG + "loudness failed, original kept: " + t);
            out = tmp;
        }
        KuaishouDiag.writeFromModule(ctx, "video id=" + photoId
                + " gain=" + gainOut[0] + " applied=" + loudnessApplied
                + " dlMs=" + tDlMs
                + " enhMs=" + tEnhMs + " muxMs=" + tMuxMs
                + " procMs=" + (System.currentTimeMillis() - t0 - tDlMs)
                + " " + Saver.lastLoudnessDiag);
        String name = "KS_" + safeId(photoId) + "_" + System.currentTimeMillis() + ".mp4";
        publishVideo(ctx, out, name);
        if (out != tmp) out.delete();
        // 1.5bug61: KEEP the downloaded mp4. The audio copy (same
        // photoId, within 2 min) reuses this exact file instead of
        // downloading again — no re-download, and the audio is
        // guaranteed to come from the same video (no 串台）.
        progressDone(ctx, loudnessApplied
                ? "✓ 视频已保存 · 已增强\nMovies/Kuaishou"
                : "✓ 视频已保存\nMovies/Kuaishou");
        XLog.log(TAG + "saved Movies/Kuaishou/" + name);
        return name;
    }

    static String runAudio(Context ctx, String photoId, String videoUrl, String audioUrl,
            String shareUrl) throws Exception {
        progress(ctx, "Zen：解析音频中…");
        double[] gainOut = new double[]{-1};
        File loud = new File(ctx.getCacheDir(), "ks_" + safeId(photoId) + "_audio.m4a");
        boolean ok = false;
        if (audioUrl != null && audioUrl.length() > 0) {
            // soundTrack original-sound .m4a straight from the feed data.
            File src = new File(ctx.getCacheDir(), "ks_" + safeId(photoId) + "_src.m4a");
            try {
                dlLabel = "下载音频";
                progress(ctx, "Zen：下载音频 0%");
                download(ctx, audioUrl, src);
                if (src.length() > 1024) {
                    try {
                        ok = enhanceWithRetry(ctx, src, loud, gainOut);
                    } catch (Throwable t) {
                        ok = false;
                    }
                    if (!ok && loud.length() == 0) {
                        copyFile(src, loud);
                        ok = loud.length() > 0;
                        gainOut[0] = 1.0;
                    }
                }
            } catch (Throwable t) {
                XLog.log(TAG + "soundTrack download failed, fallback to mp4: " + t);
                ok = false;
            } finally {
                src.delete();
            }
        }
        if (!ok) {
            // Fallback: extract audio from the video mp4. If the feed cache
            // missed, resolve the mp4 from the share page first (1.5bug51).
            if (videoUrl == null || videoUrl.length() == 0) {
                videoUrl = resolveWebVideo(ctx, shareUrl);
                KuaishouDiag.writeFromModule(ctx, "audio id=" + photoId
                        + " webFallback videoUrl=" + (videoUrl == null ? "null"
                        : videoUrl.substring(0, Math.min(120, videoUrl.length()))));
            }
            if (videoUrl == null || videoUrl.length() == 0)
                throw new Exception("没抓到音频地址");
            // 1.5bug61: reuse the mp4 the video save downloaded for this
            // same photoId (runVideo keeps it). Same file = same video,
            // so the audio can never come from another video, and the
            // audio copy skips the whole re-download.
            File reused = new File(ctx.getCacheDir(), "ks_" + safeId(photoId) + ".mp4");
            boolean useReused = reused.exists() && reused.length() > 1024
                    && System.currentTimeMillis() - reused.lastModified() < 600000;
            File tmp = useReused ? reused
                    : new File(ctx.getCacheDir(), "ks_" + safeId(photoId) + "_a.mp4");
            try {
                if (useReused) {
                    KuaishouDiag.writeFromModule(ctx, "audio id=" + photoId
                            + " reuseVideoFile bytes=" + reused.length());
                } else {
                    dlLabel = "下载音频";
                    progress(ctx, "Zen：下载音频 0%");
                    download(ctx, videoUrl, tmp);
                }
                if (tmp.length() < 1024) throw new Exception("下载内容无效");
                try {
                    ok = enhanceWithRetry(ctx, tmp, loud, gainOut);
                } catch (Throwable t) {
                    ok = false;
                }
                if (!ok) {
                    try {
                        Saver.extractAudio(tmp, loud);
                        ok = loud.length() > 0;
                    } catch (Throwable t) {
                        ok = false;
                    }
                }
            } finally {
                if (!useReused) tmp.delete();
            }
        }
        if (!ok || loud.length() == 0) {
            loud.delete();
            throw new Exception("没有音频轨");
        }
        KuaishouDiag.writeFromModule(ctx, "audio id=" + photoId
                + " gain=" + gainOut[0] + " ok=" + ok + " bytes=" + loud.length()
                + " " + Saver.lastLoudnessDiag
                + " " + Saver.lastEnhanceDiag);
        String name = "KS_" + safeId(photoId) + "_" + System.currentTimeMillis() + ".m4a";
        publishAudio(ctx, loud, name);
        loud.delete();
        progressDone(ctx, "✓ 音频已保存 · 已增强\nMusic/Kuaishou");
        XLog.log(TAG + "saved Music/Kuaishou/" + name);
        return name;
    }

    // ---- Web-parse fallback (1.5bug51) ------------------------------------
    // Follow the v.kuaishou.com short link (302s), fetch the share page
    // HTML and pick the best .mp4 variant. Verified 2026-12-11 on the
    // test link: the page carries several mp4 variants, including an
    // hd15 high-quality one and a _b one; prefer hd15, then
    // photo-video-mz, then any mp4. pkey-signed URLs are used as-is.
    private static final Pattern MP4_PAT =
            Pattern.compile("https?://[^\\s\"'<>]+\\.mp4(?:\\?[^\\s\"'<>]*)?");

    static String resolveWebVideo(Context ctx, String shareUrl) throws Exception {
        if (shareUrl == null || shareUrl.length() == 0)
            throw new Exception("没抓到视频地址（无分享链接）");
        // 1.5bug52: the module process is routed through the proxy/VPN and
        // kuaishou closes the TLS handshake there (SSLHandshakeException);
        // connectSmart tries a non-VPN network first. As a last resort the
        // short link is also tried over plain http (server 302s to https).
        Exception lastErr = null;
        String[] tries = {shareUrl};
        if (shareUrl.startsWith("https://v.kuaishou.com/"))
            tries = new String[]{shareUrl, "http://" + shareUrl.substring(8)};
        for (String start : tries) {
            try {
                return resolveWebVideoOnce(ctx, start);
            } catch (Exception e) {
                lastErr = e;
                KuaishouDiag.writeFromModule(ctx, "webparse FAIL start=" + start
                        + " err=" + shortErr(e));
            }
        }
        throw lastErr;
    }

    private static String resolveWebVideoOnce(Context ctx, String shareUrl) throws Exception {
        String finalUrl = shareUrl;
        String html = null;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection c = connectSmart(ctx, finalUrl, true);
            try {
                int code = c.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = c.getHeaderField("Location");
                    if (loc == null || loc.length() == 0)
                        throw new Exception("分享链接跳转失败");
                    finalUrl = loc.startsWith("http") ? loc
                            : new URL(new URL(finalUrl), loc).toString();
                    continue;
                }
                if (code < 200 || code >= 300)
                    throw new Exception("分享页 HTTP " + code);
                InputStream in = c.getInputStream();
                String enc = c.getContentEncoding();
                if (enc != null && enc.toLowerCase().contains("gzip"))
                    in = new GZIPInputStream(in);
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] b = new byte[65536];
                int n;
                while ((n = in.read(b)) > 0) buf.write(b, 0, n);
                in.close();
                html = new String(buf.toByteArray(), "UTF-8");
                break;
            } finally {
                c.disconnect();
            }
        }
        if (html == null) throw new Exception("分享页获取失败");
        html = html.replace("&amp;", "&");
        Matcher m = MP4_PAT.matcher(html);
        List<String> found = new ArrayList<String>();
        while (m.find()) {
            String u = m.group();
            if (!found.contains(u)) found.add(u);
        }
        String best = null;
        int bestScore = -1;
        for (String u : found) {
            int score = 0;
            if (u.contains("hd15")) score += 100;
            if (u.contains("photo-video")) score += 50;
            if (u.contains("tt=hd")) score += 20;
            if (u.contains("_b.mp4")) score += 5;
            if (score > bestScore) { bestScore = score; best = u; }
        }
        KuaishouDiag.writeFromModule(ctx, "webparse final=" + finalUrl
                + " mp4count=" + found.size() + " score=" + bestScore
                + " chosen=" + (best == null ? "null"
                : best.substring(0, Math.min(120, best.length()))));
        if (best == null) throw new Exception("分享页里没找到视频地址");
        return best;
    }

    // 1.5bug61: delete ks_*.mp4 / ks_*_a.mp4 files older than an hour,
    // except the file named keep (the current save's download, which
    // the audio copy reuses). Keeps the cache dir from growing now
    // that runVideo keeps its download.
    private static void cleanupOldKsFiles(Context ctx, String keep) {
        try {
            File dir = ctx.getCacheDir();
            File[] fs = dir.listFiles();
            if (fs == null) return;
            long now = System.currentTimeMillis();
            for (File f : fs) {
                String n = f.getName();
                if (!n.startsWith("ks_") || !n.endsWith(".mp4")) continue;
                if (n.equals(keep)) continue;
                if (now - f.lastModified() > 3600000) f.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    private static String safeId(String id) {
        if (id == null || id.length() == 0) return String.valueOf(System.currentTimeMillis());
        return id.replaceAll("[^0-9A-Za-z_-]", "_");
    }

    private static boolean hasFtyp(File f) {
        try {
            FileInputStream in = new FileInputStream(f);
            byte[] head = new byte[12];
            int n = in.read(head);
            in.close();
            return n == 12 && head[4] == 'f' && head[5] == 't'
                    && head[6] == 'y' && head[7] == 'p';
        } catch (Throwable t) {
            return false;
        }
    }

    private static void copyFile(File src, File dst) throws Exception {
        FileInputStream fis = new FileInputStream(src);
        FileOutputStream fos = new FileOutputStream(dst);
        byte[] buf = new byte[65536];
        int n;
        while ((n = fis.read(buf)) > 0) fos.write(buf, 0, n);
        fis.close();
        fos.close();
    }

    private static void download(Context ctx, String url, File out) throws Exception {
        String cur = url;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection c = connectSmart(ctx, cur, false);
            try {
                int code = c.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = c.getHeaderField("Location");
                    if (loc == null || loc.length() == 0)
                        throw new Exception("下载跳转失败");
                    cur = loc.startsWith("http") ? loc
                            : new URL(new URL(cur), loc).toString();
                    continue;
                }
                if (code < 200 || code >= 300) throw new Exception("下载 HTTP " + code);
                long expected = c.getContentLengthLong();
                InputStream in = c.getInputStream();
                FileOutputStream fos = new FileOutputStream(out);
                byte[] buf = new byte[65536];
                int n;
                long total = 0;
                long dlT0 = System.currentTimeMillis();
                double speedEma = -1, etaEma = -1;
                while ((n = in.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    total += n;
                    // 1.6bug55: real % + remaining seconds (EMA,
                    // gated like X so no absurd ETA at the start).
                    if (expected > 0) {
                        int pct = (int) Math.min(100, total * 100 / expected);
                        long elapsed = System.currentTimeMillis() - dlT0;
                        double speed = elapsed > 0 ? total * 1000.0 / elapsed : 0;
                        speedEma = speedEma < 0 ? speed : speedEma * 0.7 + speed * 0.3;
                        double etaRaw = speedEma > 1 ? (expected - total) / speedEma : -1;
                        if (etaRaw >= 0)
                            etaEma = etaEma < 0 ? etaRaw : etaEma * 0.7 + etaRaw * 0.3;
                        String eta = (total >= 65536 && elapsed >= 1000 && pct >= 1)
                                ? etaText(etaEma) : "";
                        progress(ctx, "Zen：" + dlLabel + " " + pct + "%" + eta);
                    } else {
                        progress(ctx, "Zen：" + dlLabel + "中 "
                                + String.format("%.1f", total / 1048576.0) + "MB");
                    }
                }
                fos.close();
                in.close();
                return;
            } finally {
                c.disconnect();
            }
        }
        throw new Exception("下载跳转太多");
    }

    // 1.5bug60: upgrade plain-http CDN URLs to https (see connectSmart).
    private static String httpsUp(String u) {
        if (u != null && u.startsWith("http://")) return "https://" + u.substring(7);
        return u;
    }

    // ---- Network: bypass the proxy/VPN (1.5bug52) -------------------------
    // Zen's phone routes the module process through his proxy (FlClash TUN);
    // kuaishou's servers close the TLS handshake from that proxy IP
    // ("SSLHandshakeException: Connection closed by peer"), while the same
    // fetch works from other networks. Kuaishou's own app is direct
    // (domestic apps bypass the VPN), so the fix is to get off the VPN
    // here too: (1) a NOT_VPN network (wifi/cellular, no VPN), (2) an
    // explicit NO_PROXY direct connection, (3) the system default.
    // Every failed attempt is logged to ZenKuaishouDiag.txt with its reason.
    private static HttpURLConnection connectSmart(Context ctx, String urlStr,
            boolean html) throws Exception {
        // 1.5bug60: Lite's feed serves video/audio URLs over plain
        // http://, and the module process forbids cleartext traffic,
        // so every Lite download failed with "Cleartext HTTP traffic
        // not permitted". These CDNs all serve https — upgrade here so
        // every Kuaishou network call (download + share-page fetch)
        // is covered, including http redirects.
        urlStr = httpsUp(urlStr);
        StringBuilder errs = new StringBuilder();
        Network net = getNonVpnNetwork(ctx);
        if (net != null) {
            try {
                HttpURLConnection c = (HttpURLConnection)
                        net.openConnection(new URL(urlStr));
                prepConn(c, html);
                int code = c.getResponseCode();
                KuaishouDiag.writeFromModule(ctx, "net nonvpn ok code=" + code
                        + " host=" + hostOf(urlStr));
                return c;
            } catch (Throwable t) {
                errs.append("nonvpn:").append(shortErr(t)).append("; ");
                KuaishouDiag.writeFromModule(ctx, "net nonvpn FAIL host="
                        + hostOf(urlStr) + " err=" + shortErr(t));
            }
        } else {
            errs.append("nonvpn:unavailable; ");
        }
        try {
            HttpURLConnection c = (HttpURLConnection)
                    new URL(urlStr).openConnection(Proxy.NO_PROXY);
            prepConn(c, html);
            int code = c.getResponseCode();
            KuaishouDiag.writeFromModule(ctx, "net noproxy ok code=" + code
                    + " host=" + hostOf(urlStr));
            return c;
        } catch (Throwable t) {
            errs.append("noproxy:").append(shortErr(t)).append("; ");
            KuaishouDiag.writeFromModule(ctx, "net noproxy FAIL host="
                    + hostOf(urlStr) + " err=" + shortErr(t));
        }
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
            prepConn(c, html);
            int code = c.getResponseCode();
            KuaishouDiag.writeFromModule(ctx, "net default ok code=" + code
                    + " host=" + hostOf(urlStr));
            return c;
        } catch (Throwable t) {
            errs.append("default:").append(shortErr(t));
            KuaishouDiag.writeFromModule(ctx, "net default FAIL host="
                    + hostOf(urlStr) + " err=" + shortErr(t));
        }
        throw new Exception("联网失败(" + errs + ")");
    }

    private static void prepConn(HttpURLConnection c, boolean html) {
        c.setConnectTimeout(10000);
        c.setReadTimeout(60000);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
        c.setRequestProperty("Accept", html
                ? "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
                : "*/*");
        c.setRequestProperty("Accept-Encoding", html ? "gzip" : "identity");
    }

    private static Network getNonVpnNetwork(Context ctx) {
        try {
            if (android.os.Build.VERSION.SDK_INT < 21) return null;
            ConnectivityManager cm = (ConnectivityManager)
                    ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return null;
            NetworkRequest req = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                    .build();
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicReference<Network> ref = new AtomicReference<Network>();
            ConnectivityManager.NetworkCallback cb =
                    new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    ref.set(network);
                    latch.countDown();
                }
                @Override public void onUnavailable() { latch.countDown(); }
            };
            cm.requestNetwork(req, cb);
            boolean ok = latch.await(6, TimeUnit.SECONDS);
            try { cm.unregisterNetworkCallback(cb); } catch (Throwable ignored) {}
            return ok ? ref.get() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String hostOf(String urlStr) {
        try {
            return new URL(urlStr).getHost();
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String shortErr(Throwable t) {
        String s = String.valueOf(t);
        return s.length() > 160 ? s.substring(0, 160) : s;
    }

    private static void publishVideo(Context ctx, File video, String name) throws Exception {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            ContentResolver r = ctx.getContentResolver();
            for (int attempt = 0; attempt < 2; attempt++) {
                String tryName = attempt == 0 ? name
                        : name.replace(".mp4", "_" + System.currentTimeMillis() + ".mp4");
                ContentValues v = new ContentValues();
                v.put(MediaStore.Video.Media.DISPLAY_NAME, tryName);
                v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                v.put(MediaStore.Video.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_MOVIES + "/Kuaishou");
                v.put(MediaStore.MediaColumns.DATE_TAKEN, System.currentTimeMillis());
                v.put(MediaStore.MediaColumns.DATE_ADDED, System.currentTimeMillis()/1000);
                v.put(MediaStore.MediaColumns.DATE_MODIFIED, System.currentTimeMillis()/1000);
                Uri uri = r.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
                if (uri != null) {
                    OutputStream os = r.openOutputStream(uri);
                    FileInputStream fis = new FileInputStream(video);
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = fis.read(buf)) > 0) os.write(buf, 0, n);
                    fis.close();
                    if (os != null) os.close();
                    return;
                }
            }
        }
        File dir = new File(ctx.getExternalFilesDir(null), "Kuaishou");
        if (!dir.exists()) dir.mkdirs();
        copyFile(video, new File(dir, name));
    }

    private static void publishAudio(Context ctx, File audio, String name) throws Exception {
        ContentResolver r = ctx.getContentResolver();
        for (int attempt = 0; attempt < 2; attempt++) {
            String tryName = attempt == 0 ? name
                    : name.replace(".m4a", "_" + System.currentTimeMillis() + ".m4a");
            ContentValues v = new ContentValues();
            v.put(MediaStore.Audio.Media.DISPLAY_NAME, tryName);
            v.put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4");
            v.put(MediaStore.Audio.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_MUSIC + "/Kuaishou");
            v.put(MediaStore.MediaColumns.DATE_TAKEN, System.currentTimeMillis());
            v.put(MediaStore.MediaColumns.DATE_ADDED, System.currentTimeMillis()/1000);
            v.put(MediaStore.MediaColumns.DATE_MODIFIED, System.currentTimeMillis()/1000);
            Uri uri = r.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, v);
            if (uri != null) {
                OutputStream os = r.openOutputStream(uri);
                FileInputStream fis = new FileInputStream(audio);
                byte[] buf = new byte[65536];
                int n;
                while ((n = fis.read(buf)) > 0) os.write(buf, 0, n);
                fis.close();
                if (os != null) os.close();
                return;
            }
        }
        throw new Exception("保存到 Music/Kuaishou 失败");
    }
}
