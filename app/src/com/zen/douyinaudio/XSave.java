package com.zen.douyinaudio;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// X video save pipeline (1.5bug1). Runs in the module process.
// Resolves the exact status id + video index copied by X's own menu,
// picks the highest-bitrate MP4 variant, loudness-enhances via the
// shared Saver pipeline, publishes to Movies/X. Original file is kept
// whenever loudness processing fails.
final class XSave {
    private static final String TAG = "ZenX: ";
    private static final Pattern STATUS_URL = Pattern.compile(
            "/status/(\\d+)(?:/video/(\\d+))?");

    // 1.6bug45: Zen wants REMAINING seconds, not elapsed count-up.
    // Download shows real % only (no ETA, Zen 2026-12-24). Stages without a
    // measurable total (resolve / loudness) show no fake seconds.
    private static volatile String dlLabel = "下载";
    private static void startTicker(final String label) {
        XHook.progressNote("Zen：" + label + "中…");
    }
    private static void stopTicker() { }

    // 1.6bug49: enhance-stage % + remaining seconds (Zen: audio save
    // showed no remaining seconds — download is fast, the 7s enhance
    // stage only said 处理音频中…).
    private static final Saver.EnhanceProgress ENHANCE_PROGRESS =
            new Saver.EnhanceProgress() {
        @Override public void onProgress(int pct, long etaSec) {
            XHook.progressNote("Zen：处理音频 " + pct + "%"
                    + (etaSec >= 0 ? XHook.etaText(etaSec) : ""));
        }
    };

    // Enhance with one retry on the other container path: directMux
    // first, ADTS remux second (both force stereo for mono sources).
    // Returns true only when the output carries a real audio track.
    private static boolean enhanceWithRetry(Context ctx, File tmp,
            File loud, double[] gainOut) {
        try {
            if (Saver.enhanceAudio(ctx, tmp, loud, gainOut, true,
                    true, true, ENHANCE_PROGRESS)
                    && Saver.hasAudioTrack(loud)) return true;
        } catch (Throwable t) {
            XDiag.send(ctx, "x enhance directMux failed: " + t
                    + " " + Saver.lastEnhanceDiag);
        }
        try {
            if (loud.exists()) loud.delete();
            boolean ok = Saver.enhanceAudio(ctx, tmp, loud, gainOut, true,
                    false, true, ENHANCE_PROGRESS);
            XDiag.send(ctx, "x enhance adts retry ok=" + ok
                    + " " + Saver.lastEnhanceDiag);
            return ok && Saver.hasAudioTrack(loud);
        } catch (Throwable t) {
            XDiag.send(ctx, "x enhance adts retry failed: " + t);
            return false;
        }
    }

    static String run(Context ctx, String statusUrl) throws Exception {
        startTicker("解析视频");
        Matcher m = STATUS_URL.matcher(statusUrl);
        String id;
        int index = 1;
        java.util.List<String> candidates;
        if (m.find()) {
            id = m.group(1);
            index = m.group(2) == null ? 1 : Integer.parseInt(m.group(2));
            candidates = resolveAll(id, index);
        } else if (statusUrl.contains(".mp4")) {
            id = String.valueOf(Math.abs(statusUrl.hashCode()));
            candidates = new java.util.ArrayList<String>();
            candidates.add(statusUrl);
        } else {
            throw new Exception("链接里没有帖子ID");
        }
        if (candidates.isEmpty()) throw new Exception("解析不到视频地址");
        File tmp = new File(ctx.getCacheDir(), "x_" + id + "_" + index + ".mp4");
        stopTicker();
        dlLabel = "下载视频";
        XHook.progressNote("Zen：下载视频 0%");
        downloadAny(ctx, candidates, tmp);
        startTicker("处理音频");
        if (tmp.length() < 1024 || !(Saver.hasVideoTrack(tmp) || hasFtyp(tmp))) {
            long len = tmp.length();
            tmp.delete();
            throw new Exception("下载内容无效(" + len + "字节)");
        }
        File out = tmp;
        boolean loudnessApplied = false;
        try {
            File loudAudio = new File(ctx.getCacheDir(), "x_" + id + "_loud.m4a");
            double[] gainOut = new double[]{-1};
            boolean origAudio = Saver.hasAudioTrack(tmp);
            if (enhanceWithRetry(ctx, tmp, loudAudio, gainOut)) {
                // 1.6bug46: measure enhanced audio BEFORE mux.
                // bug45 rejected mux when audioRms(muxed) returned
                // -1 — that is measurement failure (decode produced
                // nothing / exception), NOT measured silence, so a
                // good enhanced mux was discarded (applied=false).
                double loudRms = Saver.audioRms(loudAudio);
                String loudRmsErr = Saver.lastAudioRmsError;
                File muxed = new File(ctx.getCacheDir(), "x_" + id + "_mux.mp4");
                Saver.muxVideoWithAudio(tmp, loudAudio, muxed);
                double muxRms = Saver.audioRms(muxed);
                String muxRmsErr = Saver.lastAudioRmsError;
                boolean structural = muxed.length() > 0
                        && Saver.hasVideoTrack(muxed)
                        && Saver.hasAudioTrack(muxed)
                        && Saver.lastMuxAudioSamples > 0;
                // 1.6bug47: audioRms has NEVER produced a measurement
                // on this phone (zeroSamples on loud + mux, bug46 diag
                // ver=1.6bug46 loaded) — Kuaishou dropped it as a gate
                // in 1.5bug63 for the same reason. Gate on structure:
                // enhance succeeded with gain, loud file non-empty,
                // mux carries >0 audio samples. Reject only a
                // MEASURED near-zero mux RMS (true silence); a failed
                // measurement (-1) no longer discards the enhancement.
                boolean measuredSilent = muxRms >= 0 && muxRms <= 0.001;
                boolean audioOk = structural
                        && loudAudio.length() > 0
                        && gainOut[0] > 0
                        && !measuredSilent;
                XDiag.send(ctx, "video id=" + id + " origAudio=" + origAudio
                        + " muxAudioSamples=" + Saver.lastMuxAudioSamples
                        + " loudBytes=" + loudAudio.length()
                        + " csdSynth=" + Saver.lastAudioCsdSynthesized
                        + " loudRms=" + loudRms + " loudRmsErr=" + loudRmsErr
                        + " muxRms=" + muxRms + " muxRmsErr=" + muxRmsErr
                        + " inRms=" + Saver.lastInRms
                        + " audioOk=" + audioOk
                        + " " + Saver.lastEnhanceDiag);
                if (audioOk) {
                    out = muxed;
                    loudnessApplied = true;
                    Saver.lastVideoGain = gainOut[0];
                } else {
                    muxed.delete();
                    out = tmp;
                }
            }
            loudAudio.delete();
            XDiag.send(ctx, "video id=" + id + " gain=" + gainOut[0] + " applied=" + loudnessApplied);
        } catch (Throwable t) {
            XDiag.send(ctx, "video id=" + id + " loudnessErr=" + t);
            XLog.log(TAG + "loudness failed, original kept: " + t);
            out = tmp;
        }
        String name = "X_" + id + "_" + index + "_" + System.currentTimeMillis() + ".mp4";
        publish(ctx, out, name);
        if (out != tmp) out.delete();
        tmp.delete();
        stopTicker();
        XHook.progressNote(loudnessApplied
                ? "✓ 视频已保存 · 已增强\nMovies/X"
                : "✓ 视频已保存\nMovies/X");
        XHook.hideProgressDelayed();
        XLog.log(TAG + "saved Movies/X/" + name);
        return name;
    }



    static String runAudio(Context ctx, String statusUrl) throws Exception {
        long t0 = System.currentTimeMillis();
        startTicker("解析音频");
        Matcher m = STATUS_URL.matcher(statusUrl);
        if (!m.find()) throw new Exception("链接里没有帖子ID");
        String id = m.group(1);
        int index = m.group(2) == null ? 1 : Integer.parseInt(m.group(2));
        java.util.List<String> candidates = resolveAll(id, index);
        if (candidates.isEmpty()) throw new Exception("解析不到视频地址");
        long tResolve = System.currentTimeMillis();
        File tmp = new File(ctx.getCacheDir(), "x_" + id + "_a.mp4");
        stopTicker();
        dlLabel = "下载音频";
        XHook.progressNote("Zen：下载音频 0%");
        downloadAny(ctx, candidates, tmp);
        startTicker("处理音频");
        long tDownload = System.currentTimeMillis();
        if (tmp.length() < 1024 || !(Saver.hasVideoTrack(tmp) || hasFtyp(tmp))) {
            tmp.delete();
            throw new Exception("下载内容无效");
        }
        File loud = new File(ctx.getCacheDir(), "x_" + id + "_audio.m4a");
        double[] gainOut = new double[]{-1};
        boolean ok = enhanceWithRetry(ctx, tmp, loud, gainOut);
        if (!ok) {
            try {
                Saver.extractAudio(tmp, loud);
                ok = loud.length() > 0;
            } catch (Throwable t) {
                ok = false;
            }
        }
        tmp.delete();
        if (!ok || loud.length() == 0) {
            loud.delete();
            throw new Exception("没有音频轨");
        }
        long tEnhance = System.currentTimeMillis();
        XDiag.send(ctx, "audio id=" + id
                + " resolveMs=" + (tResolve - t0)
                + " downloadMs=" + (tDownload - tResolve)
                + " enhanceMs=" + (tEnhance - tDownload)
                + " totalMs=" + (tEnhance - t0)
                + " gain=" + gainOut[0] + " ok=" + ok
                + " loudBytes=" + loud.length()
                + " loudTrack=" + Saver.hasAudioTrack(loud)
                + " " + Saver.lastEnhanceDiag);
        String name = "X_" + id + "_" + index + "_" + System.currentTimeMillis() + ".m4a";
        publishAudio(ctx, loud, name);
        loud.delete();
        stopTicker();
        XHook.progressNote("✓ 音频已保存 · 已增强\nMusic/X");
        XHook.hideProgressDelayed();
        return name;
    }

    private static void publishAudio(Context ctx, File audio, String name)
            throws Exception {
        ContentResolver r = ctx.getContentResolver();
        for (int attempt = 0; attempt < 2; attempt++) {
            String tryName = attempt == 0 ? name
                    : name.replace(".m4a", "_" + System.currentTimeMillis() + ".m4a");
            ContentValues v = new ContentValues();
            v.put(MediaStore.Audio.Media.DISPLAY_NAME, tryName);
            v.put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4");
            v.put(MediaStore.Audio.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_MUSIC + "/X");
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
        throw new Exception("保存到 Music/X 失败");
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

    // Both resolvers, deduped: if the first source's CDN host is
    // unreachable, the second source's URL is tried instead of failing.
    private static java.util.List<String> resolveAll(String id, int index) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        String a = resolveSyndication(id, index);
        if (a != null) out.add(https(a));
        String b = resolveFx(id, index);
        if (b != null && !out.contains(https(b))) out.add(https(b));
        return out;
    }

    private static String https(String url) {
        return url != null && url.startsWith("http://")
                ? "https://" + url.substring(7) : url;
    }

    private static void downloadAny(Context ctx,
            java.util.List<String> candidates, File tmp) throws Exception {
        Exception last = null;
        for (int i = 0; i < candidates.size(); i++) {
            try {
                download(candidates.get(i), tmp);
                if (tmp.length() >= 1024
                        && (Saver.hasVideoTrack(tmp) || hasFtyp(tmp))) {
                    XDiag.send(ctx, "x download ok src=" + i
                            + " bytes=" + tmp.length());
                    return;
                }
                last = new Exception("下载内容无效(" + tmp.length() + "字节)");
            } catch (Exception e) {
                last = e;
                XDiag.send(ctx, "x download src=" + i + " failed: " + e);
            }
            if (tmp.exists()) tmp.delete();
        }
        throw last != null ? last : new Exception("下载失败");
    }

    private static String resolveSyndication(String id, int index) {
        try {
            String api = "https://cdn.syndication.twimg.com/tweet-result?id=" + id
                    + "&lang=en&token=a";
            JSONObject root = new JSONObject(httpGet(api));
            JSONArray media = root.optJSONArray("mediaDetails");
            if (media == null) return null;
            int seen = 0;
            for (int i = 0; i < media.length(); i++) {
                JSONObject item = media.getJSONObject(i);
                String type = item.optString("type", "");
                if (!"video".equals(type) && !"animated_gif".equals(type)) continue;
                seen++;
                if (seen != index) continue;
                JSONObject info = item.optJSONObject("video_info");
                JSONArray variants = info == null ? null : info.optJSONArray("variants");
                return bestMp4(variants, "content_type");
            }
            // Index past the end but exactly one video: use it.
            if (seen == 1 && index > 1) return resolveSyndication(id, 1);
        } catch (Throwable t) {
            XLog.log(TAG + "syndication failed: " + t);
        }
        return null;
    }

    private static String resolveFx(String id, int index) {
        try {
            JSONObject root = new JSONObject(
                    httpGet("https://api.fxtwitter.com/status/" + id));
            JSONObject tweet = root.optJSONObject("tweet");
            JSONObject media = tweet == null ? null : tweet.optJSONObject("media");
            JSONArray videos = media == null ? null : media.optJSONArray("videos");
            if (videos == null || videos.length() == 0) return null;
            int pick = Math.min(index, videos.length()) - 1;
            JSONObject video = videos.getJSONObject(pick);
            JSONArray formats = video.optJSONArray("formats");
            String best = bestMp4(formats, "container");
            if (best != null) return best;
            String url = video.optString("url", "");
            return url.contains(".mp4") ? url : null;
        } catch (Throwable t) {
            XLog.log(TAG + "fxtwitter failed: " + t);
            return null;
        }
    }

    private static String bestMp4(JSONArray variants, String typeKey) throws Exception {
        if (variants == null) return null;
        String best = null;
        long bestRate = -1;
        for (int i = 0; i < variants.length(); i++) {
            JSONObject v = variants.getJSONObject(i);
            String type = v.optString(typeKey, "");
            String url = v.optString("url", "");
            if (url.length() == 0) continue;
            boolean mp4 = "video/mp4".equals(type) || "mp4".equals(type)
                    || url.contains(".mp4");
            if (!mp4 || url.contains(".m3u8")) continue;
            long rate = v.optLong("bitrate", 0);
            if (rate > bestRate) {
                bestRate = rate;
                best = url;
            }
        }
        return best;
    }

    private static String httpGet(String url) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return httpGetOnce(https(url));
            } catch (Exception e) {
                last = e;
                if (attempt < 2) Thread.sleep(800L * (attempt + 1));
            }
        }
        throw last;
    }

    private static String httpGetOnce(String url) throws Exception {
        HttpURLConnection c = open(url);
        try {
            int code = c.getResponseCode();
            InputStream in = code >= 200 && code < 300
                    ? c.getInputStream() : c.getErrorStream();
            if (in == null) throw new Exception("HTTP " + code);
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(in, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) sb.append(line);
            reader.close();
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }

    // 3 attempts with backoff; a truncated body (fewer bytes than
    // Content-Length) counts as failure and is retried, never saved.
    private static void download(String url, File out) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                downloadOnce(https(url), out);
                return;
            } catch (Exception e) {
                last = e;
                XLog.log(TAG + "download attempt " + (attempt + 1)
                        + " failed: " + e);
                if (out.exists()) out.delete();
                if (attempt < 2) Thread.sleep(800L * (attempt + 1));
            }
        }
        throw last;
    }

    private static void downloadOnce(String url, File out) throws Exception {
        HttpURLConnection c = open(url);
        try {
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) throw new Exception("下载 HTTP " + code);
            long expected = c.getContentLengthLong();
            InputStream in = c.getInputStream();
            FileOutputStream fos = new FileOutputStream(out);
            byte[] buf = new byte[65536];
            long total = 0;
            int n;
            long dlT0 = System.currentTimeMillis();
            double speedEma = -1, etaEma = -1;
            while ((n = in.read(buf)) > 0) {
                fos.write(buf, 0, n);
                total += n;
                if (expected > 0) {
                    int pct = (int) Math.min(100, total * 100 / expected);
                    long elapsed = System.currentTimeMillis() - dlT0;
                    double speed = elapsed > 0 ? total * 1000.0 / elapsed : 0;
                    speedEma = speedEma < 0 ? speed : speedEma * 0.7 + speed * 0.3;
                    double etaRaw = speedEma > 1 ? (expected - total) / speedEma : -1;
                    if (etaRaw >= 0)
                        etaEma = etaEma < 0 ? etaRaw : etaEma * 0.7 + etaRaw * 0.3;
                    String eta = (total >= 65536 && elapsed >= 1000 && pct >= 1)
                            ? XHook.etaText(etaEma) : "";
                    XHook.progressNote("Zen：" + dlLabel + " " + pct + "%" + eta);
                } else {
                    XHook.progressNote("Zen：" + dlLabel + "中 "
                            + String.format("%.1f", total / 1048576.0) + "MB");
                }
            }
            fos.close();
            in.close();
            if (expected > 0 && total < expected)
                throw new Exception("下载不完整 " + total + "/" + expected);
        } finally {
            c.disconnect();
        }
    }

    private static HttpURLConnection open(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
        return c;
    }

    private static void publish(Context ctx, File video, String name) throws Exception {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            ContentResolver r = ctx.getContentResolver();
            for (int attempt = 0; attempt < 2; attempt++) {
                String tryName = attempt == 0 ? name
                        : name.replace(".mp4", "_" + System.currentTimeMillis() + ".mp4");
                ContentValues v = new ContentValues();
                v.put(MediaStore.Video.Media.DISPLAY_NAME, tryName);
                v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                v.put(MediaStore.Video.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_MOVIES + "/X");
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
        File dir = new File(ctx.getExternalFilesDir(null), "X");
        if (!dir.exists()) dir.mkdirs();
        File outFile = new File(dir, name);
        FileInputStream fis = new FileInputStream(video);
        FileOutputStream fos = new FileOutputStream(outFile);
        byte[] buf = new byte[65536];
        int n;
        while ((n = fis.read(buf)) > 0) fos.write(buf, 0, n);
        fis.close();
        fos.close();
    }
}
