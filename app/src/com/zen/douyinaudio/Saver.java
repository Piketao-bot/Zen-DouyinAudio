package com.zen.douyinaudio;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// The whole save pipeline. Runs either inside Douyin (legacy fallback) or in
// the module's own SaveService process — so it must not touch Xposed APIs;
// logging goes through XLog.
public final class Saver {
    private static final String TAG = "DyAudio: ";
    // Gain applied by the most recent video save (>1 = enhanced),
    // read by SaveService for the done notification.
    public static volatile double lastVideoGain = -1;
    // Input analysis of the most recent enhanceAudio call (plan diag
    // line, e.g. "loudness class=mixed rms=0.1800 ... gain=1.99"),
    // and the input RMS, so callers can log in/out loudness.
    public static volatile String lastLoudnessDiag = "";
    public static volatile double lastInRms = -1;
    // 1.5bug54: ground-truth counters for the Kuaishou verify line.
    public static volatile long lastMuxAudioSamples = 0;
    public static volatile long lastMuxVideoSamples = 0;
    // 1.5bug58: which pts mode the last mux actually used — "preserve"
    // (original B-frame pts) or "fallback" (monotonic +1). Read by the
    // Kuaishou verify line so the diag proves which path ran.
    public static volatile String lastMuxPtsMode = "?";
    public static volatile long lastAudioRmsSamples = 0;

    // 1.6 double-copy state (module process): last video id saved via
    // copy, and whether the most recent copy job became audio.
    private static volatile String lastCopyId = null;
    private static volatile long lastCopyAt = 0;
    public static volatile boolean lastCopyWasAudio = false;

    // Douyin copy entry: first copy saves video, copying the same
    // video again within 2 minutes saves audio (same as X/Kuaishou/
    // PiliPlus). Decided by resolved id — share tokens may differ
    // between copies of the same video.
    public static String runCopy(Context ctx, String shareUrl) throws Exception {
        String id = resolveVideoId(shareUrl);
        long now = System.currentTimeMillis();
        boolean audio = id != null && id.equals(lastCopyId)
                && now - lastCopyAt >= 2000 && now - lastCopyAt < 120000;
        diag(ctx, "copy id=" + id + " mode=" + (audio ? "audio" : "video")
                + " dt=" + (lastCopyId == null ? -1 : now - lastCopyAt));
        lastCopyWasAudio = audio;
        if (audio) {
            lastCopyId = null;
            return run(ctx, shareUrl);
        }
        lastCopyId = id;
        lastCopyAt = now;
        return runVideo(ctx, shareUrl);
    }

    // Full job: resolve, fetch best source, download, enhance/remux, publish.
    // Toasts start/success itself; throws on failure (caller toasts/notifies).
    public static String run(Context ctx, String shareUrl) throws Exception {
        toast(ctx, "正在保存音频…");
        String id = resolveVideoId(shareUrl);
        String[] info = fetchVideoInfo(shareUrl, id);
        if (info == null) throw new Exception("解析不到视频地址");
        File tmp = new File(ctx.getCacheDir(), "dy_" + id + ".mp4");
        download(info[0], tmp);
        File audioTmp = new File(ctx.getCacheDir(), "dy_" + id + "_audio.m4a");
        boolean enhanced = false;
        try {
            enhanced = enhanceAudio(ctx, tmp, audioTmp, null, false);
        } catch (Throwable t) {
            XLog.log(TAG + "enhance failed, remux fallback: " + t);
        }
        if (!enhanced) extractAudio(tmp, audioTmp);
        tmp.delete();
        String savedName = publishAudio(ctx, audioTmp, id, info[1]);
        audioTmp.delete();
        toast(ctx, "音频已保存到 音乐/DouyinAudio");
        XLog.log(TAG + "saved Music/DouyinAudio/" + savedName);
        return savedName;
    }

    // TEST 1.3-test1: watermark-free video save. Same sources as audio
    // (already watermark-free MP4), loudness lift on audio track with
    // original-file fallback, publish to Movies/DouyinVideo.
    public static String runVideo(Context ctx, String shareUrl) throws Exception {
        toast(ctx, "正在保存视频…");
        String id = resolveVideoId(shareUrl);
        // Source fallback + one full retry (test3: first video failed,
        // later ones worked). Try every resolved source in priority
        // order; if all fail, re-resolve fresh URLs and try once more.
        File tmp = new File(ctx.getCacheDir(), "dyv_" + id + ".mp4");
        String[] info = null;
        boolean[] imagePost = new boolean[1];
        lastVideoGain = -1;
        String lastError = "解析不到视频地址";
        for (int round = 0; round < 2 && info == null; round++) {
            java.util.List<String[]> candidates = fetchVideoInfos(shareUrl, id, imagePost);
            if (candidates.isEmpty()) {
                lastError = imagePost[0] ? "图文没有视频" : "解析不到视频地址";
                XLog.log(TAG + "video round " + round + ": no source resolved");
            }
            for (String[] cand : candidates) {
                try {
                    if (tmp.exists()) tmp.delete();
                    download(cand[0], tmp);
                    if (tmp.length() < 10240 || !hasVideoTrack(tmp)) {
                        throw new Exception("下载内容无效(" + tmp.length() + "B)");
                    }
                    info = cand;
                    XLog.log(TAG + "video source ok round=" + round
                            + " bytes=" + tmp.length());
                    break;
                } catch (Throwable t) {
                    lastError = shortReason(t);
                    XLog.log(TAG + "video source failed round=" + round
                            + ": " + t);
                    if (tmp.exists()) tmp.delete();
                }
            }
            if (info == null && round == 0) {
                try { Thread.sleep(800); } catch (Throwable ignored) { }
            }
        }
        if (info == null) throw new Exception(lastError);
        File out = tmp;
        boolean loudnessApplied = false;
        try {
            File loudAudio = new File(ctx.getCacheDir(), "dyv_" + id + "_loud.m4a");
            double[] gainOut = new double[]{-1};
            if (enhanceAudio(ctx, tmp, loudAudio, gainOut, true)) {
                File muxed = new File(ctx.getCacheDir(), "dyv_" + id + "_mux.mp4");
                muxVideoWithAudio(tmp, loudAudio, muxed);
                if (muxed.length() > 0 && hasVideoTrack(muxed)) {
                    out = muxed;
                    loudnessApplied = true;
                    lastVideoGain = gainOut[0];
                    diag(ctx, "video loudness applied gain="
                            + fmtGain(gainOut[0]));
                } else {
                    muxed.delete();
                    diag(ctx, "video loudness mux invalid gain="
                            + fmtGain(gainOut[0]) + ", original kept");
                }
            } else {
                diag(ctx, "video loudness skipped gain="
                        + fmtGain(gainOut[0])
                        + " (already at target/no audio), original kept");
            }
            loudAudio.delete();
        } catch (Throwable t) {
            diag(ctx, "video loudness failed, original kept: " + t);
            out = tmp;
        }
        String savedName = publishVideo(ctx, out, id, info[1]);
        if (out != tmp) out.delete();
        tmp.delete();
        toast(ctx, loudnessApplied
                ? "视频已保存到 Movies/DouyinVideo（音量已增强）"
                : "视频已保存到 Movies/DouyinVideo");
        XLog.log(TAG + "saved Movies/DouyinVideo/" + savedName);
        return savedName;
    }

    private static String fmtGain(double g) {
        return String.format(java.util.Locale.US, "%.2f", g);
    }

    // Diag line to Download/ZenDouyinDiag.txt via the module process
    // (works whether runVideo runs in SaveService or Douyin fallback).
    private static void diag(Context ctx, String line) {
        XLog.log(TAG + line);
        try {
            DouyinDiag.send(ctx, line);
        } catch (Throwable ignored) {
        }
    }

    static boolean hasVideoTrack(File f) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) return true;
            }
            return false;
        } catch (Throwable t) {
            return false;
        } finally {
            ex.release();
        }
    }

    static boolean hasAudioTrack(File f) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) return true;
            }
            return false;
        } catch (Throwable t) {
            return false;
        } finally {
            ex.release();
        }
    }

    // RMS of a file's audio track, decoded to PCM and measured with
    // the same analyzer as enhanceAudio. -1 when there is no audio
    // track or decoding fails. Used to verify a muxed video really
    // carries the enhanced track (1.5bug53).
    // 1.5bug61: audioRms is a verify-only measurement (KuaishouSave) —
    // cap it at a 30s prefix instead of decoding whole tracks.
    private static final long AUDIO_RMS_MAX_US = 30_000_000L;

    static double audioRms(File f) {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec decoder = null;
        try {
            ex.setDataSource(f.getAbsolutePath());
            int track = -1;
            MediaFormat srcFmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat fmt = ex.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    track = i;
                    srcFmt = fmt;
                    break;
                }
            }
            if (track < 0) return -1;
            ex.selectTrack(track);
            String mime = srcFmt.getString(MediaFormat.KEY_MIME);
            decoder = MediaCodec.createDecoderByType(mime);
            decoder.configure(srcFmt, null, null, 0);
            decoder.start();
            int sampleRate = srcFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? srcFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
            int channels = srcFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? srcFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
            Loudness.Analyzer analyzer = new Loudness.Analyzer();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inDone = false, outDone = false;
            byte[] chunk = new byte[262144];
            long decodedSamples = 0;
            while (!outDone) {
                if (!inDone) {
                    int idx = decoder.dequeueInputBuffer(1000);
                    if (idx >= 0) {
                        ByteBuffer ib = decoder.getInputBuffer(idx);
                        int sz = ex.readSampleData(ib, 0);
                        if (sz < 0) {
                            decoder.queueInputBuffer(idx, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else if (ex.getSampleTime() > AUDIO_RMS_MAX_US) {
                            // 1.5bug61: verify only needs a representative
                            // prefix. Decoding a whole 4-minute track
                            // twice per video save (loudAudio + muxed)
                            // added tens of seconds to every save.
                            decoder.queueInputBuffer(idx, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            decoder.queueInputBuffer(idx, 0, sz,
                                    ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int oidx = decoder.dequeueOutputBuffer(info, 1000);
                if (oidx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = decoder.getOutputFormat();
                    if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                        sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                        channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                } else if (oidx >= 0) {
                    ByteBuffer ob = decoder.getOutputBuffer(oidx);
                    if (info.size > 0 && ob != null) {
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        int n = info.size;
                        while (n > 0) {
                            int r = Math.min(n, chunk.length);
                            ob.get(chunk, 0, r);
                            analyzer.addPcm(chunk, r, channels, sampleRate);
                            decodedSamples += r / (2 * Math.max(1, channels));
                            n -= r;
                        }
                    }
                    decoder.releaseOutputBuffer(oidx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0)
                        outDone = true;
                }
            }
            // 1.5bug54: zero decoded samples is NOT a measured RMS of
            // 0.0 (true silence) — it means the decode produced nothing
            // (empty/silent track, bad csd, ...). Return -1 so the
            // verify line cannot mistake it for a real measurement.
            lastAudioRmsSamples = decodedSamples;
            if (decodedSamples == 0) return -1;
            return analyzer.finish().rms;
        } catch (Throwable t) {
            // 1.5bug61: log the reason — the verify lines have shown
            // loudRms/outRms=-1.0 for days with no clue why.
            XLog.log(TAG + "audioRms failed on " + f.getName() + ": " + t);
            lastAudioRmsSamples = 0;
            return -1;
        } finally {
            try {
                if (decoder != null) {
                    decoder.stop();
                    decoder.release();
                }
            } catch (Throwable ignored) {
            }
            ex.release();
        }
    }

    // Original video track copied sample-for-sample + enhanced audio,
    // interleaved by PTS (same approach as Threads video save).
    static void muxVideoWithAudio(File original, File enhancedAudio,
                                          File out) throws Exception {
        try {
            muxVideoWithAudioImpl(original, enhancedAudio, out, true);
            lastMuxPtsMode = "preserve";
        } catch (Exception e) {
            // Preserve-pts failed (muxer rejected out-of-order B-frame pts):
            // fall back to the old monotonic behaviour rather than no file.
            XLog.log(TAG + "mux preservePts failed, retry monotonic: " + e);
            lastMuxPtsMode = "fallback";
            if (out.exists()) out.delete();
            muxVideoWithAudioImpl(original, enhancedAudio, out, false);
        }
    }

    static void muxVideoWithAudioImpl(File original, File enhancedAudio,
                                          File out, boolean preserveVideoPts) throws Exception {
        MediaExtractor vEx = new MediaExtractor();
        MediaExtractor aEx = new MediaExtractor();
        MediaMuxer muxer = null;
        boolean started = false;
        try {
            vEx.setDataSource(original.getAbsolutePath());
            aEx.setDataSource(enhancedAudio.getAbsolutePath());
            int vTrack = -1, aTrack = -1;
            MediaFormat vFmt = null, aFmt = null;
            for (int i = 0; i < vEx.getTrackCount(); i++) {
                MediaFormat f = vEx.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    vTrack = i; vFmt = f; break;
                }
            }
            for (int i = 0; i < aEx.getTrackCount(); i++) {
                MediaFormat f = aEx.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    aTrack = i; aFmt = f; break;
                }
            }
            if (vTrack < 0 || aTrack < 0) throw new Exception("missing track");
            vEx.selectTrack(vTrack);
            aEx.selectTrack(aTrack);
            muxer = new MediaMuxer(out.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (vFmt.containsKey("rotation-degrees")) {
                int r = vFmt.getInteger("rotation-degrees");
                if (r == 90 || r == 180 || r == 270) muxer.setOrientationHint(r);
            }
            int outV = muxer.addTrack(vFmt);
            int outA = muxer.addTrack(aFmt);
            muxer.start();
            started = true;
            ByteBuffer buffer = ByteBuffer.allocate(4 * 1024 * 1024);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long written = 0;
            long writtenVideo = 0, writtenAudio = 0;
            long vBase = -1, aBase = -1, lastV = -1, lastA = -1;
            while (true) {
                long vTime = vEx.getSampleTime();
                long aTime = aEx.getSampleTime();
                if (vTime < 0 && aTime < 0) break;
                boolean takeVideo = aTime < 0 || (vTime >= 0 && vTime <= aTime);
                MediaExtractor src = takeVideo ? vEx : aEx;
                int size = src.readSampleData(buffer, 0);
                if (size < 0) {
                    if (!src.advance()) break;
                    continue;
                }
                info.offset = 0;
                info.size = size;
                long pts = src.getSampleTime();
                if (takeVideo) {
                    if (vBase < 0) vBase = pts; pts -= vBase;
                    // HEVC/H.264 with B-frames delivers samples in decode
                    // order, so pts runs backwards inside a GOP. Forcing
                    // monotonic pts (lastV+1) collapses a whole GOP onto
                    // one timestamp and the saved video stutters. Pass the
                    // original pts through so the muxer can build correct
                    // composition offsets; only force monotonic in fallback.
                    if (!preserveVideoPts && pts <= lastV) pts = lastV + 1;
                    lastV = pts;
                }
                else { if (aBase < 0) aBase = pts; pts -= aBase; if (pts <= lastA) pts = lastA + 1; lastA = pts; }
                info.presentationTimeUs = pts;
                info.flags = src.getSampleFlags();
                muxer.writeSampleData(takeVideo ? outV : outA, buffer, info);
                written++;
                if (takeVideo) writtenVideo++; else writtenAudio++;
                src.advance();
            }
            lastMuxVideoSamples = writtenVideo;
            lastMuxAudioSamples = writtenAudio;
            if (written == 0) throw new Exception("mux wrote no samples");
            try { muxer.stop(); } catch (Throwable stopErr) {
                XLog.log(TAG + "mux stop err, checking output: " + stopErr);
            }
            started = false;
        } finally {
            if (muxer != null) {
                if (started) {
                    try { muxer.stop(); } catch (Throwable ignored) { }
                }
                try { muxer.release(); } catch (Throwable ignored) { }
            }
            vEx.release();
            aEx.release();
        }
        if (out.length() == 0) throw new Exception("mux output empty");
    }

    private static String publishVideo(Context ctx, File video, String id, String title)
            throws Exception {
        String base = sanitizeName(title);
        if (base.length() == 0) {
            base = "Douyin_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss",
                    java.util.Locale.US).format(new java.util.Date());
        }
        String name = base + ".mp4";
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            ContentResolver r = ctx.getContentResolver();
            for (int attempt = 0; attempt < 2; attempt++) {
                String tryName = attempt == 0 ? name : base + "_2.mp4";
                ContentValues v = new ContentValues();
                v.put(MediaStore.Video.Media.DISPLAY_NAME, tryName);
                v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                v.put(MediaStore.Video.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_MOVIES + "/DouyinVideo");
                Uri uri = r.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
                if (uri != null) {
                    OutputStream os = r.openOutputStream(uri);
                    FileInputStream fis = new FileInputStream(video);
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = fis.read(buf)) > 0) os.write(buf, 0, n);
                    fis.close();
                    if (os != null) os.close();
                    return tryName;
                }
            }
            XLog.log(TAG + "video MediaStore insert returned null, falling back");
        }
        File dir = new File(ctx.getExternalFilesDir(null), "DouyinVideo");
        if (!dir.exists()) dir.mkdirs();
        File outFile = new File(dir, name);
        FileInputStream fis = new FileInputStream(video);
        FileOutputStream fos = new FileOutputStream(outFile);
        byte[] buf = new byte[65536];
        int n;
        while ((n = fis.read(buf)) > 0) fos.write(buf, 0, n);
        fis.close();
        fos.close();
        return name;
    }

    private static String resolveVideoId(String shareUrl) {
        try {
            HttpURLConnection c = open(shareUrl, 6000, 8000);
            c.setInstanceFollowRedirects(true);
            c.getResponseCode();
            String finalUrl = c.getURL().toString();
            c.disconnect();
            Matcher m = Pattern.compile("/video/(\\d+)").matcher(finalUrl);
            if (m.find()) return m.group(1);
        } catch (Throwable ignored) {
        }
        return String.valueOf(System.currentTimeMillis() / 1000);
    }

    private static String[] fetchVideoInfo(final String shareUrl, final String videoId) {
        java.util.List<String[]> all = fetchVideoInfos(shareUrl, videoId, null);
        return all.isEmpty() ? null : all.get(0);
    }

    // Short human-readable failure reason for toasts/notifications.
    public static String shortReason(Throwable t) {
        String m = t == null ? null : t.getMessage();
        if (m == null || m.trim().length() == 0)
            m = t == null ? "未知错误" : t.getClass().getSimpleName();
        m = m.trim();
        return m.length() > 60 ? m.substring(0, 60) : m;
    }

    // Races iteminfo / bugpk / tikwm in parallel; priority iteminfo > bugpk
    // > tikwm. Returns every resolved source (deduped by URL) so the video
    // pipeline can fall back when the first source's download fails.
    private static java.util.List<String[]> fetchVideoInfos(
            final String shareUrl, final String videoId,
            final boolean[] imagePost) {
        final String[][] results = new String[3][];
        final CountDownLatch latch = new CountDownLatch(3);
        Runnable[] jobs = new Runnable[]{
                new Runnable() {
                    @Override
                    public void run() {
                        try {
                            results[0] = fetchViaIteminfo(videoId, imagePost);
                        } catch (Throwable t) {
                            XLog.log(TAG + "iteminfo failed: " + t);
                        }
                        latch.countDown();
                    }
                },
                new Runnable() {
                    @Override
                    public void run() {
                        try {
                            String api = "https://api.bugpk.com/api/douyin?url="
                                    + URLEncoder.encode(shareUrl, "UTF-8");
                            results[1] = pickVideoInfo(new JSONObject(httpGet(api)), imagePost);
                        } catch (Throwable t) {
                            XLog.log(TAG + "bugpk failed: " + t);
                        }
                        latch.countDown();
                    }
                },
                new Runnable() {
                    @Override
                    public void run() {
                        try {
                            String api = "https://www.tikwm.com/api/?url="
                                    + URLEncoder.encode(shareUrl, "UTF-8");
                            results[2] = pickVideoInfo(new JSONObject(httpGet(api)), imagePost);
                        } catch (Throwable t) {
                            XLog.log(TAG + "tikwm failed: " + t);
                        }
                        latch.countDown();
                    }
                }
        };
        for (Runnable j : jobs) new Thread(j, "DyAudioFetch").start();
        try {
            latch.await(12, TimeUnit.SECONDS);
        } catch (Throwable ignored) {
        }
        java.util.List<String[]> out = new java.util.ArrayList<String[]>();
        java.util.Set<String> seen = new java.util.HashSet<String>();
        for (int i = 0; i < results.length; i++) {
            if (results[i] != null && results[i][0] != null
                    && seen.add(results[i][0])) {
                out.add(results[i]);
            }
        }
        return out;
    }

    private static String[] fetchViaIteminfo(String videoId,
            boolean[] imagePost) throws Exception {
        String api = "https://www.iesdouyin.com/web/api/v2/aweme/iteminfo/?item_ids=" + videoId;
        JSONObject root = new JSONObject(httpGet(api));
        JSONArray items = root.optJSONArray("item_list");
        if (items == null || items.length() == 0) return null;
        JSONObject item = items.getJSONObject(0);
        if (imagePost != null) {
            JSONArray imgs = item.optJSONArray("images");
            if (imgs != null && imgs.length() > 0) imagePost[0] = true;
        }
        String title = item.optString("desc", "");
        JSONObject video = item.optJSONObject("video");
        if (video == null) return null;
        String bestUrl = null;
        int bestRate = -1;
        JSONArray rates = video.optJSONArray("bit_rate");
        if (rates != null) {
            for (int i = 0; i < rates.length(); i++) {
                JSONObject r = rates.getJSONObject(i);
                int br = r.optInt("bit_rate", 0);
                JSONObject pa = r.optJSONObject("play_addr");
                JSONArray urls = pa == null ? null : pa.optJSONArray("url_list");
                if (urls != null && urls.length() > 0 && br > bestRate) {
                    bestRate = br;
                    bestUrl = urls.getString(0);
                }
            }
        }
        if (bestUrl == null) {
            JSONObject pa = video.optJSONObject("play_addr");
            JSONArray urls = pa == null ? null : pa.optJSONArray("url_list");
            if (urls != null && urls.length() > 0) bestUrl = urls.getString(0);
        }
        if (bestUrl == null) return null;
        XLog.log(TAG + "iteminfo ok, bit_rate=" + bestRate);
        return new String[]{bestUrl, title};
    }

    private static String[] pickVideoInfo(JSONObject root, boolean[] imagePost) {
        if (imagePost != null) {
            JSONObject data = root.optJSONObject("data");
            if (data != null) {
                JSONArray imgs = data.optJSONArray("images");
                if ("image".equals(data.optString("type", ""))
                        || (imgs != null && imgs.length() > 0)) {
                    imagePost[0] = true;
                }
            }
        }
        String[] best = new String[1];
        int[] bestScore = new int[1];
        String[] title = new String[1];
        walkJson(root, best, bestScore, title);
        if (best[0] == null) return null;
        return new String[]{best[0], title[0] == null ? "" : title[0]};
    }

    private static void walkJson(Object node, String[] best, int[] bestScore, String[] title) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            JSONArray names = o.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    String key = names.optString(i);
                    Object v = o.opt(key);
                    if (title[0] == null && v instanceof String
                            && ("desc".equals(key) || "title".equals(key))
                            && ((String) v).trim().length() > 0) {
                        title[0] = (String) v;
                    }
                    if (v instanceof String) {
                        scoreUrl(key, (String) v, best, bestScore);
                    } else {
                        walkJson(v, best, bestScore, title);
                    }
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) walkJson(a.opt(i), best, bestScore, title);
        } else if (node instanceof String) {
            scoreUrl(null, (String) node, best, bestScore);
        }
    }

    private static void scoreUrl(String key, String s, String[] best, int[] bestScore) {
        if (!s.startsWith("http")) return;
        String low = s.toLowerCase();
        if (low.contains(".jpg") || low.contains(".png") || low.contains(".webp")
                || low.contains("cover")) return;
        int score = 0;
        if (low.contains("douyinvod")) score += 4;
        if (low.contains("video_mp4") || low.contains(".mp4")) score += 3;
        if (low.contains("zjcdn")) score += 2;
        if (low.contains("/video/")) score += 1;
        if (key != null) {
            String k = key.toLowerCase();
            if (k.contains("hdplay")) score += 8;
            else if (k.equals("play")) score += 2;
            else if (k.startsWith("wm")) score -= 2;
        }
        if (score > bestScore[0]) {
            bestScore[0] = score;
            best[0] = s;
        }
    }

    private static HttpURLConnection open(String url, int connectMs, int readMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(connectMs);
        c.setReadTimeout(readMs);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36");
        return c;
    }

    private static String httpGet(String url) throws Exception {
        HttpURLConnection c = open(url, 6000, 10000);
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        StringBuilder sb = new StringBuilder();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, "UTF-8"));
        in.close();
        c.disconnect();
        return sb.toString();
    }

    private static void download(String url, File out) throws Exception {
        HttpURLConnection c = open(url, 8000, 60000);
        c.setRequestProperty("Referer", "https://www.douyin.com/");
        int code = c.getResponseCode();
        if (code >= 400) throw new Exception("download http " + code);
        InputStream in = c.getInputStream();
        FileOutputStream fos = new FileOutputStream(out);
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
        fos.close();
        in.close();
        c.disconnect();
    }

    private static String sanitizeName(String s) {
        if (s == null) return "";
        s = s.replaceAll("[\\\\/:*?\"<>|#\n\r\t]", " ").trim();
        if (s.length() > 60) s = s.substring(0, 60).trim();
        return s;
    }

    private static String publishAudio(Context ctx, File audio, String id, String title)
            throws Exception {
        String base = sanitizeName(title);
        if (base.length() == 0) base = id;
        String name = base + ".m4a";
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            ContentResolver r = ctx.getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.Audio.Media.DISPLAY_NAME, name);
            v.put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4");
            v.put(MediaStore.Audio.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_MUSIC + "/DouyinAudio");
            Uri uri = r.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, v);
            if (uri != null) {
                OutputStream os = r.openOutputStream(uri);
                FileInputStream fis = new FileInputStream(audio);
                byte[] buf = new byte[65536];
                int n;
                while ((n = fis.read(buf)) > 0) os.write(buf, 0, n);
                fis.close();
                if (os != null) os.close();
                return name;
            }
            XLog.log(TAG + "MediaStore insert returned null, falling back");
        }
        File dir = new File(ctx.getExternalFilesDir(null), "DouyinAudio");
        if (!dir.exists()) dir.mkdirs();
        File out = new File(dir, name);
        FileInputStream fis = new FileInputStream(audio);
        FileOutputStream fos = new FileOutputStream(out);
        byte[] buf = new byte[65536];
        int n;
        while ((n = fis.read(buf)) > 0) fos.write(buf, 0, n);
        fis.close();
        fos.close();
        return name;
    }

    static void extractAudio(File video, File out) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        ex.setDataSource(video.getAbsolutePath());
        int audioTrack = -1;
        MediaFormat fmt = null;
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) {
                audioTrack = i;
                fmt = f;
                break;
            }
        }
        if (audioTrack < 0) throw new Exception("视频里没有音频轨道");
        ex.selectTrack(audioTrack);
        MediaMuxer muxer = new MediaMuxer(out.getAbsolutePath(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int outTrack = muxer.addTrack(fmt);
        muxer.start();
        ByteBuffer buffer = ByteBuffer.allocate(1024 * 1024);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            int size = ex.readSampleData(buffer, 0);
            if (size < 0) break;
            info.offset = 0;
            info.size = size;
            info.presentationTimeUs = ex.getSampleTime();
            info.flags = ex.getSampleFlags();
            muxer.writeSampleData(outTrack, buffer, info);
            ex.advance();
        }
        muxer.stop();
        muxer.release();
        ex.release();
    }

    // Decodes the audio track to PCM, measures peak/RMS, and re-encodes to AAC
    // with a loudness lift (RMS target 0.30, tanh soft limiter above 0.90).
    // Returns false when no lift is needed; caller then falls back to remux.
    // Audio save (aggressive=false): skip gain < 1.1, as before.
    // Video save (aggressive=true, Zen rule 最大音量不破坏): enhance
    // unless already at the RMS 0.30 target (gain <= 1.01).
    // gainOut[0] receives the computed gain (-1 = no audio track).
    static boolean enhanceAudio(Context ctx, File video, File out,
            double[] gainOut, boolean aggressive) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        ex.setDataSource(video.getAbsolutePath());
        int track = -1;
        MediaFormat srcFmt = null;
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) {
                track = i;
                srcFmt = f;
                break;
            }
        }
        if (track < 0) {
            ex.release();
            return false;
        }
        ex.selectTrack(track);
        String mime = srcFmt.getString(MediaFormat.KEY_MIME);
        MediaCodec decoder = MediaCodec.createDecoderByType(mime);
        decoder.configure(srcFmt, null, null, 0);
        decoder.start();

        int sampleRate = srcFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                ? srcFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
        int channels = srcFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                ? srcFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;

        File pcmFile = new File(ctx.getCacheDir(), "dy_pcm_" + System.currentTimeMillis() + ".pcm");
        FileOutputStream pcmOut = new FileOutputStream(pcmFile);
        Loudness.Analyzer analyzer = new Loudness.Analyzer();
        long totalSamples = 0;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inDone = false, outDone = false;
        byte[] chunk = new byte[262144];
        while (!outDone) {
            if (!inDone) {
                int idx = decoder.dequeueInputBuffer(1000);
                if (idx >= 0) {
                    ByteBuffer ib = decoder.getInputBuffer(idx);
                    int sz = ex.readSampleData(ib, 0);
                    if (sz < 0) {
                        decoder.queueInputBuffer(idx, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inDone = true;
                    } else {
                        decoder.queueInputBuffer(idx, 0, sz, ex.getSampleTime(), 0);
                        ex.advance();
                    }
                }
            }
            int oidx = decoder.dequeueOutputBuffer(info, 1000);
            if (oidx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat of = decoder.getOutputFormat();
                if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                    sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                    channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            } else if (oidx >= 0) {
                ByteBuffer ob = decoder.getOutputBuffer(oidx);
                if (info.size > 0 && ob != null) {
                    ob.position(info.offset);
                    ob.limit(info.offset + info.size);
                    int n = info.size;
                    while (n > 0) {
                        int r = Math.min(n, chunk.length);
                        ob.get(chunk, 0, r);
                        pcmOut.write(chunk, 0, r);
                        analyzer.addPcm(chunk, r, channels, sampleRate);
                        totalSamples += r / 2;
                        n -= r;
                    }
                }
                decoder.releaseOutputBuffer(oidx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true;
            }
        }
        decoder.stop();
        decoder.release();
        ex.release();
        pcmOut.close();

        Loudness.Plan plan = analyzer.finish();
        double gain = plan.gain;
        XLog.log(TAG + plan.diag());
        lastLoudnessDiag = plan.diag();
        lastInRms = plan.rms;
        if (gainOut != null) gainOut[0] = gain;
        if (totalSamples == 0 || plan.skip) {
            pcmFile.delete();
            return false;
        }

        MediaFormat outFmt = MediaFormat.createAudioFormat("audio/mp4a-latm", sampleRate, channels);
        outFmt.setInteger(MediaFormat.KEY_BIT_RATE, channels >= 2 ? 192000 : 128000);
        outFmt.setInteger(MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        outFmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 262144);
        MediaCodec encoder = MediaCodec.createEncoderByType("audio/mp4a-latm");
        encoder.configure(outFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        File adtsFile = new File(ctx.getCacheDir(), "dy_aac_" + System.currentTimeMillis() + ".aac");
        FileOutputStream adtsOut = new FileOutputStream(adtsFile);
        encoder.start();
        FileInputStream fis = new FileInputStream(pcmFile);
        boolean inDone2 = false, outDone2 = false;
        long framesQueued = 0;
        byte[] inChunk = new byte[65536];
        int[] freqTable = {96000,88200,64000,48000,44100,32000,24000,22050,16000,12000,11025,8000,7350};
        int freqIdx = 4;
        for (int i = 0; i < freqTable.length; i++) if (freqTable[i] == sampleRate) freqIdx = i;
        while (!outDone2) {
            if (!inDone2) {
                int idx = encoder.dequeueInputBuffer(1000);
                if (idx >= 0) {
                    ByteBuffer ib = encoder.getInputBuffer(idx);
                    int want = Math.min(inChunk.length, ib.remaining());
                    int rd = fis.read(inChunk, 0, want);
                    if (rd < 0) {
                        encoder.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inDone2 = true;
                    } else {
                        Loudness.apply(inChunk, rd, plan);
                        ib.clear();
                        ib.put(inChunk, 0, rd);
                        long pts = framesQueued * 1000000L / sampleRate;
                        encoder.queueInputBuffer(idx, 0, rd, pts, 0);
                        framesQueued += (rd / 2) / Math.max(1, channels);
                    }
                }
            }
            int oidx = encoder.dequeueOutputBuffer(info, 1000);
            if (oidx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            } else if (oidx >= 0) {
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    // 1.5bug56: the AAC encoder's first output buffer
                    // carries the AudioSpecificConfig (2 bytes, e.g.
                    // 0x12 0x10 for LC/44.1k/stereo), NOT an audio
                    // frame. Writing it as an ADTS frame put a 9-byte
                    // corrupt first "frame" in every enhanced file —
                    // ffmpeg: "Input buffer exhausted before END
                    // element found"; on-phone MediaCodec decoding of
                    // the enhanced file then returned zero samples
                    // (loudRms/outRms -1), so the saved video could
                    // not be verified as enhanced. Skip codec-config
                    // buffers entirely; they are not audio.
                    encoder.releaseOutputBuffer(oidx, false);
                } else {
                    ByteBuffer ob = encoder.getOutputBuffer(oidx);
                    if (info.size > 0 && ob != null) {
                        byte[] frame = new byte[info.size];
                        ob.position(info.offset); ob.limit(info.offset + info.size); ob.get(frame);
                        int len = frame.length + 7;
                        byte[] hdr = new byte[7];
                        hdr[0] = (byte)0xFF; hdr[1] = (byte)0xF1;
                        hdr[2] = (byte)(((2 - 1) << 6) | (freqIdx << 2) | (channels >> 2));
                        hdr[3] = (byte)(((channels & 3) << 6) | (len >> 11));
                        hdr[4] = (byte)((len >> 3) & 0xFF);
                        hdr[5] = (byte)(((len & 7) << 5) | 0x1F);
                        hdr[6] = (byte)0xFC;
                        adtsOut.write(hdr); adtsOut.write(frame);
                    }
                    encoder.releaseOutputBuffer(oidx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone2 = true;
                }
            }
        }
        fis.close();
        try { encoder.stop(); } catch (Throwable e) { XLog.log(TAG + "enhance encoder stop err: " + e); }
        try { encoder.release(); } catch (Throwable ignored) {}
        adtsOut.close();
        pcmFile.delete();
        if (adtsFile.length() == 0) return false;
        // Remux ADTS -> MP4 by sample copy (no encoder muxer).
        try {
            MediaExtractor rex = new MediaExtractor();
            rex.setDataSource(adtsFile.getAbsolutePath());
            int rTrack = -1; MediaFormat rFmt = null;
            for (int i = 0; i < rex.getTrackCount(); i++) {
                MediaFormat f = rex.getTrackFormat(i);
                if (f.getString(MediaFormat.KEY_MIME) != null && f.getString(MediaFormat.KEY_MIME).startsWith("audio/")) { rTrack = i; rFmt = f; break; }
            }
            if (rTrack < 0) throw new Exception("adts no audio track");
            rex.selectTrack(rTrack);
            MediaMuxer muxer = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int outTrack = muxer.addTrack(rFmt);
            muxer.start();
            ByteBuffer buf = ByteBuffer.allocate(1024 * 1024);
            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            long base = -1, last = -1;
            while (true) {
                int sz = rex.readSampleData(buf, 0);
                if (sz < 0) break;
                long pts = rex.getSampleTime();
                if (base < 0) base = pts; pts -= base; if (pts <= last) pts = last + 1; last = pts;
                bi.offset = 0; bi.size = sz; bi.presentationTimeUs = pts; bi.flags = rex.getSampleFlags();
                muxer.writeSampleData(outTrack, buf, bi);
                rex.advance();
            }
            try { muxer.stop(); } catch (Throwable e) { XLog.log(TAG + "remux mux stop err: " + e); }
            try { muxer.release(); } catch (Throwable ignored) {}
            rex.release();
        } catch (Throwable t) {
            XLog.log(TAG + "remux err: " + t);
            // Fall back to ADTS itself so the audio is at least playable.
            try { java.nio.file.Files.copy(adtsFile.toPath(), out.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING); } catch (Throwable ignored) {}
        }
        adtsFile.delete();
        return out.length() > 0;
    }

    public static void toast(final Context ctx, final String msg) {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) {
                }
            }
        });
    }
}
