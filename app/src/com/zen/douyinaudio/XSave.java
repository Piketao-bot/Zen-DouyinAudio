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

    static String run(Context ctx, String statusUrl) throws Exception {
        Saver.toast(ctx, "正在保存视频…");
        Matcher m = STATUS_URL.matcher(statusUrl);
        String id;
        int index = 1;
        String direct;
        if (m.find()) {
            id = m.group(1);
            index = m.group(2) == null ? 1 : Integer.parseInt(m.group(2));
            direct = resolve(id, index);
        } else if (statusUrl.contains(".mp4")) {
            id = String.valueOf(Math.abs(statusUrl.hashCode()));
            direct = statusUrl;
        } else {
            throw new Exception("链接里没有帖子ID");
        }
        if (direct == null) throw new Exception("解析不到视频地址");
        File tmp = new File(ctx.getCacheDir(), "x_" + id + "_" + index + ".mp4");
        download(direct, tmp);
        if (tmp.length() < 1024 || !(Saver.hasVideoTrack(tmp) || hasFtyp(tmp))) {
            String alt = resolveFx(id, index);
            if (alt != null && !alt.equals(direct)) {
                download(alt, tmp);
            }
        }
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
            if (Saver.enhanceAudio(ctx, tmp, loudAudio, gainOut, true)) {
                File muxed = new File(ctx.getCacheDir(), "x_" + id + "_mux.mp4");
                Saver.muxVideoWithAudio(tmp, loudAudio, muxed);
                if (muxed.length() > 0 && Saver.hasVideoTrack(muxed)) {
                    out = muxed;
                    loudnessApplied = true;
                    Saver.lastVideoGain = gainOut[0];
                } else {
                    muxed.delete();
                }
            }
            loudAudio.delete();
            XDiag.writeFromModule(ctx, "video id=" + id + " gain=" + gainOut[0] + " applied=" + loudnessApplied);
        } catch (Throwable t) {
            XDiag.writeFromModule(ctx, "video id=" + id + " loudnessErr=" + t);
            XLog.log(TAG + "loudness failed, original kept: " + t);
            out = tmp;
        }
        String name = "X_" + id + "_" + index + "_" + System.currentTimeMillis() + ".mp4";
        publish(ctx, out, name);
        if (out != tmp) out.delete();
        tmp.delete();
        Saver.toast(ctx, loudnessApplied
                ? "视频已保存到 Movies/X（音量已增强）"
                : "视频已保存到 Movies/X");
        XLog.log(TAG + "saved Movies/X/" + name);
        return name;
    }



    static String runAudio(Context ctx, String statusUrl) throws Exception {
        long t0 = System.currentTimeMillis();
        Saver.toast(ctx, "正在保存音频…");
        Matcher m = STATUS_URL.matcher(statusUrl);
        if (!m.find()) throw new Exception("链接里没有帖子ID");
        String id = m.group(1);
        int index = m.group(2) == null ? 1 : Integer.parseInt(m.group(2));
        String direct = resolve(id, index);
        if (direct == null) throw new Exception("解析不到视频地址");
        long tResolve = System.currentTimeMillis();
        File tmp = new File(ctx.getCacheDir(), "x_" + id + "_a.mp4");
        download(direct, tmp);
        long tDownload = System.currentTimeMillis();
        if (tmp.length() < 1024 || !(Saver.hasVideoTrack(tmp) || hasFtyp(tmp))) {
            tmp.delete();
            throw new Exception("下载内容无效");
        }
        File loud = new File(ctx.getCacheDir(), "x_" + id + "_audio.m4a");
        double[] gainOut = new double[]{-1};
        boolean ok;
        try {
            ok = Saver.enhanceAudio(ctx, tmp, loud, gainOut, true);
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
        tmp.delete();
        if (!ok || loud.length() == 0) {
            loud.delete();
            throw new Exception("没有音频轨");
        }
        long tEnhance = System.currentTimeMillis();
        XDiag.writeFromModule(ctx, "audio id=" + id
                + " resolveMs=" + (tResolve - t0)
                + " downloadMs=" + (tDownload - tResolve)
                + " enhanceMs=" + (tEnhance - tDownload)
                + " totalMs=" + (tEnhance - t0)
                + " gain=" + gainOut[0] + " ok=" + ok
                + " loudBytes=" + loud.length());
        String name = "X_" + id + "_" + index + "_" + System.currentTimeMillis() + ".m4a";
        publishAudio(ctx, loud, name);
        loud.delete();
        Saver.toast(ctx, "音频已保存到 Music/X（音量已增强）");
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

    private static String resolve(String id, int index) {
        String url = resolveSyndication(id, index);
        if (url != null) return url;
        return resolveFx(id, index);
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

    private static void download(String url, File out) throws Exception {
        HttpURLConnection c = open(url);
        try {
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) throw new Exception("下载 HTTP " + code);
            InputStream in = c.getInputStream();
            FileOutputStream fos = new FileOutputStream(out);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
            fos.close();
            in.close();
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
