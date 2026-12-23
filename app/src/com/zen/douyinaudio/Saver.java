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
    public static volatile String lastAudioRmsError = "";
    // 1.6bug47: whether the last mux/enhance audio format lacked
    // csd-0 and had one synthesized (diag proof).
    public static volatile boolean lastAudioCsdSynthesized = false;
    // 1.6bug49: proof line for the last enhanceAudio call (X diag):
    // source rate/channels, encoded channels, mux samples written,
    // whether the output really carries an audio track.
    public static volatile String lastEnhanceDiag = "";

    // 1.6bug56: Douyin progress pill (Zen request, same style as
    // X bug44 / Kuaishou bug55). Save runs in the module process;
    // notes go by package-targeted broadcast to MainHook's receiver
    // in Douyin's process: % + remaining seconds, never elapsed.
    static final String PROGRESS_ACTION = "com.zen.douyinaudio.DY_PROGRESS";
    private static volatile String lastProgressText;
    private static volatile long lastProgressAt;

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
            i.setPackage("com.ss.android.ugc.aweme");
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

    private static EnhanceProgress enhanceProgress(final Context ctx) {
        return new EnhanceProgress() {
            @Override public void onProgress(int pct, long etaSec) {
                progress(ctx, "Zen\uff1a\u5904\u7406\u97f3\u9891 " + pct + "%"
                        + (etaSec >= 0 ? etaText(etaSec) : ""));
            }
        };
    }

    // 1.6bug49: enhance progress for the X pill (Zen wants remaining
    // seconds during audio processing too, not only download).
    interface EnhanceProgress {
        void onProgress(int pct, long etaSec);
    }

    // 1.6bug63: per-app diag sink so XHS/Bilibili can reuse the
    // Douyin-verified enhance/publish paths without writing into
    // the Douyin diag file.
    interface DiagSink {
        void log(String line);
    }

    // 1.6bug47: AAC track formats coming from an ADTS extractor may
    // carry no csd-0 (AudioSpecificConfig). MediaMuxer then writes an
    // esds the phone decoder cannot initialise from: audioRms decode
    // returns zeroSamples and gallery playback can be silent, even
    // though the AAC frames themselves are fine (ffmpeg measures
    // them loud). Synthesize the 2-byte ASC (AAC LC) from the
    // format's sample rate / channels when csd-0 is absent. No-op
    // when csd-0 already exists, so verified apps are untouched.
    static void ensureAacCsd(MediaFormat fmt) {
        try {
            String mime = fmt.getString(MediaFormat.KEY_MIME);
            if (mime == null || !mime.contains("mp4a")) return;
            if (fmt.getByteBuffer("csd-0") != null) return;
            int sampleRate = fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
            int channels = fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
            int[] freqTable = {96000,88200,64000,48000,44100,32000,24000,22050,16000,12000,11025,8000,7350};
            int freqIdx = 4;
            for (int i = 0; i < freqTable.length; i++)
                if (freqTable[i] == sampleRate) freqIdx = i;
            int asc = (2 << 11) | (freqIdx << 7) | (channels << 3);
            fmt.setByteBuffer("csd-0",
                    ByteBuffer.wrap(new byte[]{(byte) (asc >> 8), (byte) asc}));
            lastAudioCsdSynthesized = true;
        } catch (Throwable ignored) {
        }
    }

    // 1.6 double-copy state (module process): last video id saved via
    // copy, and whether the most recent copy job became audio.
    private static volatile String lastCopyId = null;
    private static volatile long lastCopyAt = 0;
    public static volatile boolean lastCopyWasAudio = false;

    // Douyin copy entry: first copy saves video, copying the same
    // video again within 2 minutes saves audio (same as X/Kuaishou/
    // PiliPlus). Decided by resolved id — share tokens may differ
    // between copies of the same video.
    public static synchronized String runCopy(Context ctx, String shareUrl) throws Exception {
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


    // 1.6bug57: Douyin bug56 save applied gain yet silent — same
    // ADTS-remux esds incompatibility Kuaishou bug53 fixed (esds
    // bitrate guessed 64k vs actual 192k, hardware decode silent).
    // Douyin now uses the X/KS-verified encoder->MediaMuxer
    // directMux path with mono->stereo expansion, ADTS as retry.
    // Loudness plan/ceiling unchanged (default 0.89).
    private static boolean enhanceDouyin(final Context ctx, File src, File out,
            double[] gainOut, boolean aggressive) {
        return enhanceVerified(ctx, src, out, gainOut, aggressive,
                enhanceProgress(ctx), new DiagSink() {
                    public void log(String line) { diag(ctx, line); }
                });
    }

    // 1.6bug63: verified enhance shared by Douyin/XHS/Bilibili:
    // encoder directMux (correct esds, mono->stereo) first,
    // decode-verify RMS>0 before accepting, ADTS retry second.
    // Returns false on skip (already loud) or failure; caller
    // falls back to original audio and must not claim enhanced.
    static boolean enhanceVerified(Context ctx, File src, File out,
            double[] gainOut, boolean aggressive,
            EnhanceProgress progress, DiagSink sink) {
        return enhanceVerified(ctx, src, out, gainOut, aggressive,
                progress, sink, 0);
    }

    // 1.6: ceiling>0 (Bilibili only) forces the lowered
    // limiter ceiling for every content kind. Zen's bug63 Bili
    // save BV19RkDzdERE measured -7.94 LUFS but true peak
    // +0.21 dBTP (sample peak 1.024) at the default 0.89 PCM
    // ceiling — AAC overshoot into clipping. The Kuaishou
    // bug52 ceiling is gated to voice / crest>=4.5, which a
    // music/mixed Bili clip may not trip, so Bili must not
    // reuse that gate. Douyin/XHS pass ceiling=0 and keep the
    // verified 0.89 ceiling/levels untouched.
    static boolean enhanceVerified(Context ctx, File src, File out,
            double[] gainOut, boolean aggressive,
            EnhanceProgress progress, DiagSink sink, double ceiling) {
        if (!hasAudioTrack(src)) {
            sink.log("enhance skipped: source has no audio track");
            return false;
        }
        lastEnhanceDiag = "";
        try {
            if (enhanceAudio(ctx, src, out, gainOut, aggressive,
                    true, true, progress, ceiling, ceiling > 0)
                    && hasAudioTrack(out)) {
                double rms = audioRms(out);
                sink.log("enhance ok " + lastEnhanceDiag
                        + " verifyRms=" + rms);
                if (rms > 0) return true;
                sink.log("enhance directMux silent (rms=" + rms
                        + " err=" + lastAudioRmsError + "), ADTS retry");
            } else {
                sink.log("enhance directMux no-track/skip "
                        + lastEnhanceDiag + " " + lastLoudnessDiag);
                // plan.skip (already loud) also lands here: do not
                // burn an ADTS retry that would skip again.
                if (lastLoudnessDiag.contains("skip=true")) return false;
            }
        } catch (Throwable t) {
            sink.log("enhance directMux failed: " + t + " " + lastEnhanceDiag);
        }
        try {
            if (out.exists()) out.delete();
            boolean ok = enhanceAudio(ctx, src, out, gainOut, aggressive,
                    false, true, progress, ceiling, ceiling > 0);
            double rms = ok && hasAudioTrack(out) ? audioRms(out) : -1;
            sink.log("enhance adts retry ok=" + ok + " " + lastEnhanceDiag
                    + " verifyRms=" + rms);
            return ok && rms > 0;
        } catch (Throwable t) {
            sink.log("enhance adts retry failed: " + t);
            return false;
        }
    }

    // Full job: resolve, fetch best source, download, enhance/remux, publish.
    // Toasts start/success itself; throws on failure (caller toasts/notifies).
    public static String run(Context ctx, String shareUrl) throws Exception {
        progress(ctx, "Zen\uff1a\u89e3\u6790\u97f3\u9891\u4e2d\u2026");
        String id = resolveVideoId(shareUrl);
        // 1.6bug58: audio path gets the same candidate fallback as
        // video (bug56/57 took only the first source; one failed or
        // truncated download ended the save with no 720p/old-source
        // retry, and the download was never validated).
        File tmp = new File(ctx.getCacheDir(), "dy_" + id + ".mp4");
        String[] info = null;
        boolean[] imagePost = new boolean[1];
        String lastError = "解析不到视频地址";
        for (int round = 0; round < 2 && info == null; round++) {
            java.util.List<String[]> candidates =
                    fetchVideoInfos(ctx, shareUrl, id, imagePost);
            if (candidates.isEmpty()) {
                lastError = imagePost[0] ? "图文没有视频" : "解析不到视频地址";
            }
            for (int ci = 0; ci < candidates.size(); ci++) {
                String[] cand = candidates.get(ci);
                try {
                    if (tmp.exists()) tmp.delete();
                    download(ctx, cand[0], tmp, "\u4e0b\u8f7d\u97f3\u9891");
                    if (tmp.length() < 10240 || !hasAudioTrack(tmp)) {
                        throw new Exception("下载内容无效(" + tmp.length() + "B)");
                    }
                    info = cand;
                    diag(ctx, "audio source ok round=" + round
                            + " cand=" + ci + " " + sourceTag(cand[0])
                            + " bytes=" + tmp.length());
                    break;
                } catch (Throwable t) {
                    lastError = shortReason(t);
                    diag(ctx, "audio source failed round=" + round
                            + " cand=" + ci + " " + sourceTag(cand[0])
                            + ": " + t);
                    if (tmp.exists()) tmp.delete();
                }
            }
            if (info == null && round == 0) {
                try { Thread.sleep(800); } catch (Throwable ignored) { }
            }
        }
        if (info == null) throw new Exception(lastError);
        File audioTmp = new File(ctx.getCacheDir(), "dy_" + id + "_audio.m4a");
        boolean enhanced = false;
        try {
            enhanced = enhanceDouyin(ctx, tmp, audioTmp, null, false);
        } catch (Throwable t) {
            XLog.log(TAG + "enhance failed, remux fallback: " + t);
        }
        if (!enhanced) {
            progress(ctx, "Zen\uff1a\u5904\u7406\u97f3\u9891\u4e2d\u2026");
            extractAudio(tmp, audioTmp);
        }
        tmp.delete();
        String savedName = publishAudio(ctx, audioTmp, id, info[1]);
        audioTmp.delete();
        progressDone(ctx, "\u2713 \u97f3\u9891\u5df2\u4fdd\u5b58\nMusic/DouyinAudio/" + savedName);
        XLog.log(TAG + "saved Music/DouyinAudio/" + savedName);
        return savedName;
    }

    // TEST 1.3-test1: watermark-free video save. Same sources as audio
    // (already watermark-free MP4), loudness lift on audio track with
    // original-file fallback, publish to Movies/DouyinVideo.
    public static String runVideo(Context ctx, String shareUrl) throws Exception {
        progress(ctx, "Zen\uff1a\u89e3\u6790\u89c6\u9891\u4e2d\u2026");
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
            java.util.List<String[]> candidates = fetchVideoInfos(ctx, shareUrl, id, imagePost);
            if (candidates.isEmpty()) {
                lastError = imagePost[0] ? "图文没有视频" : "解析不到视频地址";
                XLog.log(TAG + "video round " + round + ": no source resolved");
            }
            for (int ci = 0; ci < candidates.size(); ci++) {
                String[] cand = candidates.get(ci);
                try {
                    if (tmp.exists()) tmp.delete();
                    download(ctx, cand[0], tmp, "\u4e0b\u8f7d\u89c6\u9891");
                    if (tmp.length() < 10240 || !hasVideoTrack(tmp)) {
                        throw new Exception("下载内容无效(" + tmp.length() + "B)");
                    }
                    info = cand;
                    diag(ctx, "video source ok round=" + round
                            + " cand=" + ci + " " + sourceTag(cand[0])
                            + " mime=" + videoMime(tmp)
                            + " bytes=" + tmp.length());
                    break;
                } catch (Throwable t) {
                    lastError = shortReason(t);
                    diag(ctx, "video source failed round=" + round
                            + " cand=" + ci + " " + sourceTag(cand[0])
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
            if (enhanceDouyin(ctx, tmp, loudAudio, gainOut, true)) {
                File muxed = new File(ctx.getCacheDir(), "dyv_" + id + "_mux.mp4");
                progress(ctx, "Zen\uff1a\u5408\u6210\u89c6\u9891\u4e2d\u2026");
                muxVideoWithAudio(tmp, loudAudio, muxed);
                double muxRms = muxed.length() > 0 && hasAudioTrack(muxed)
                        ? audioRms(muxed) : -1;
                diag(ctx, "video mux verifyRms=" + muxRms
                        + " err=" + lastAudioRmsError);
                if (muxed.length() > 0 && hasVideoTrack(muxed)
                        && hasAudioTrack(muxed) && muxRms > 0) {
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
        progressDone(ctx, loudnessApplied
                ? "\u2713 \u89c6\u9891\u5df2\u4fdd\u5b58 \u00b7 \u5df2\u589e\u5f3a\nMovies/DouyinVideo"
                : "\u2713 \u89c6\u9891\u5df2\u4fdd\u5b58\nMovies/DouyinVideo");
        XLog.log(TAG + "saved Movies/DouyinVideo/" + savedName);
        return savedName;
    }

    private static String fmtGain(double g) {
        return String.format(java.util.Locale.US, "%.2f", g);
    }

    // Short source identity for diag proof lines (never the full
    // signed URL): play-endpoint ratio or the CDN host.
    private static String sourceTag(String url) {
        if (url == null) return "src=?";
        int r = url.indexOf("ratio=");
        if (r >= 0) {
            int e = url.indexOf('&', r);
            return "src=sharepage:"
                    + url.substring(r, e < 0 ? url.length() : e);
        }
        try {
            return "src=" + new URL(url).getHost();
        } catch (Throwable t) {
            return "src=?";
        }
    }

    private static String videoMime(File f) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String mime = ex.getTrackFormat(i)
                        .getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) return mime;
            }
        } catch (Throwable ignored) {
        } finally {
            ex.release();
        }
        return "?";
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
            long rmsDeadline = System.currentTimeMillis() + 15000;
            byte[] chunk = new byte[262144];
            long decodedSamples = 0;
            while (!outDone) {
                if (System.currentTimeMillis() > rmsDeadline) {
                    lastAudioRmsError = "timeout";
                    lastAudioRmsSamples = decodedSamples;
                    return decodedSamples > 0 ? analyzer.finish().rms : -1;
                }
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
            if (decodedSamples == 0) { lastAudioRmsError = "zeroSamples"; return -1; }
            lastAudioRmsError = "";
            return analyzer.finish().rms;
        } catch (Throwable t) {
            // 1.5bug61: log the reason — the verify lines have shown
            // loudRms/outRms=-1.0 for days with no clue why.
            XLog.log(TAG + "audioRms failed on " + f.getName() + ": " + t);
            lastAudioRmsError = String.valueOf(t);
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
            ensureAacCsd(aFmt);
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


    // 1.6bug62: SIZE column lags after write (bug61 diag: size=0
    // written=26582402/340110, both real files deleted by the
    // verify-fail path). Insert IS_PENDING=1, clear it after
    // close, poll SIZE, and trust written + fd statSize over the
    // lagging SIZE column. 1.6bug61: owner-collision retries.
    // Since bug59 saves run in Douyin's process; a same-name file
    // owned by the module (old SaveService saves) makes MediaStore
    // insert return null. publishAudio had no rename retry and fell
    // back to Douyin's private external dir while still reporting
    // Music/DouyinAudio success — file "saved" but nowhere visible.
    // Now: try name, _2.._20, verify written bytes + MediaStore
    // SIZE/DISPLAY_NAME/RELATIVE_PATH, delete partial rows, and
    // throw instead of silently landing in a private dir.
    private static String publishMedia(final Context ctx, File src, Uri collection,
            String base, String ext, String mime, String relPath,
            String kind) throws Exception {
        return publishMedia(ctx, src, collection, base, ext, mime, relPath,
                kind, new DiagSink() {
                    public void log(String line) { diag(ctx, line); }
                });
    }

    // 1.6bug63: same verified publish for Bilibili/XHS (same-name
    // _2.._20 retry, IS_PENDING, written/stat verification, no
    // private-dir fake success). Returns actual published name.
    static String publishMediaVerified(Context ctx, File src, Uri collection,
            String base, String ext, String mime, String relPath,
            String kind, DiagSink sink) throws Exception {
        return publishMedia(ctx, src, collection, base, ext, mime, relPath,
                kind, sink);
    }

    private static String publishMedia(Context ctx, File src, Uri collection,
            String base, String ext, String mime, String relPath,
            String kind, DiagSink sink) throws Exception {
        if (src == null || src.length() == 0)
            throw new Exception("发布文件为空");
        if (android.os.Build.VERSION.SDK_INT < 29)
            throw new Exception("系统版本不支持发布到" + relPath);
        ContentResolver r = ctx.getContentResolver();
        for (int attempt = 0; attempt < 20; attempt++) {
            String tryName = attempt == 0 ? base + ext
                    : base + "_" + (attempt + 1) + ext;
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, tryName);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, relPath);
            v.put(MediaStore.MediaColumns.DATE_TAKEN, System.currentTimeMillis());
            v.put(MediaStore.MediaColumns.DATE_ADDED, System.currentTimeMillis()/1000);
            v.put(MediaStore.MediaColumns.DATE_MODIFIED, System.currentTimeMillis()/1000);
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = null;
            try { uri = r.insert(collection, v); }
            catch (Throwable t) {
                sink.log("publish " + kind + " insert failed name="
                        + tryName + " err=" + t);
            }
            if (uri == null) {
                sink.log("publish " + kind + " insert null name="
                        + tryName + " (owner collision?) retry");
                continue;
            }
            try {
                long written = 0;
                OutputStream os = r.openOutputStream(uri, "wt");
                if (os == null) throw new Exception("openOutputStream null");
                FileInputStream fis = new FileInputStream(src);
                byte[] buf = new byte[65536]; int n;
                while ((n = fis.read(buf)) > 0) { os.write(buf, 0, n); written += n; }
                fis.close(); os.flush(); os.close();
                if (written != src.length())
                    throw new Exception("写入不完整 " + written + "/" + src.length());
                // Publish: clearing IS_PENDING is what makes
                // MediaProvider finalise the row (and its SIZE).
                // bug61 queried SIZE right after close, before any
                // pending clear, got size=0 on fully written files,
                // then deleted them as "verify failed".
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                int upd = -1;
                try { upd = r.update(uri, done, null, null); }
                catch (Throwable t) {
                    sink.log("publish " + kind + " pending clear failed err=" + t);
                }
                // Verify the row the user will actually see. SIZE
                // can still lag the clear, so poll briefly; the
                // authoritative checks are written bytes (above)
                // and the fd statSize of the published file.
                String qName = null, qPath = null; long qSize = -1;
                for (int q = 0; q < 8; q++) {
                    android.database.Cursor c = r.query(uri, new String[]{
                            MediaStore.MediaColumns.DISPLAY_NAME,
                            MediaStore.MediaColumns.RELATIVE_PATH,
                            MediaStore.MediaColumns.SIZE}, null, null, null);
                    if (c != null) {
                        if (c.moveToFirst()) {
                            qName = c.getString(0); qPath = c.getString(1);
                            qSize = c.getLong(2);
                        }
                        c.close();
                    }
                    if (qSize == src.length()) break;
                    try { Thread.sleep(250); } catch (Throwable ignored) { }
                }
                long statSize = -1;
                try {
                    android.os.ParcelFileDescriptor pfd =
                            r.openFileDescriptor(uri, "r");
                    if (pfd != null) {
                        statSize = pfd.getStatSize(); pfd.close();
                    }
                } catch (Throwable ignored) { }
                sink.log("publish ok kind=" + kind + " uri=" + uri
                        + " name=" + qName + " path=" + qPath
                        + " size=" + qSize + " stat=" + statSize
                        + " written=" + written + " pendingUpd=" + upd);
                if (qName == null || qPath == null
                        || !qPath.contains(relPath)
                        || (statSize >= 0 && statSize != src.length()))
                    throw new Exception("发布验证失败 size=" + qSize
                            + " stat=" + statSize
                            + " name=" + qName + " path=" + qPath);
                return qName;
            } catch (Throwable t) {
                sink.log("publish " + kind + " failed name=" + tryName
                        + " err=" + t);
                try { r.delete(uri, null, null); } catch (Throwable ignored) { }
                if (t instanceof Exception
                        && String.valueOf(t.getMessage()).contains("验证"))
                    throw (Exception) t;
            }
        }
        throw new Exception("发布失败：同名文件冲突或无权限 " + relPath);
    }

    private static String publishVideo(Context ctx, File video, String id, String title)
            throws Exception {
        String base = sanitizeName(title);
        if (base.length() == 0) {
            base = "Douyin_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss",
                    java.util.Locale.US).format(new java.util.Date());
        }
        return publishMedia(ctx, video,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, base, ".mp4",
                "video/mp4", Environment.DIRECTORY_MOVIES + "/DouyinVideo",
                "video");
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

    // Short human-readable failure reason for toasts/notifications.
    public static String shortReason(Throwable t) {
        String m = t == null ? null : t.getMessage();
        if (m == null || m.trim().length() == 0)
            m = t == null ? "未知错误" : t.getClass().getSimpleName();
        m = m.trim();
        return m.length() > 60 ? m.substring(0, 60) : m;
    }

    // Races sharepage / iteminfo / bugpk / tikwm in parallel;
    // priority in that order. Returns every resolved source
    // (deduped by URL) so video and audio can fall back when the
    // first source's download fails.
    private static java.util.List<String[]> fetchVideoInfos(
            final Context ctx, final String shareUrl, final String videoId,
            final boolean[] imagePost) {
        final String[][] results = new String[4][];
        final CountDownLatch latch = new CountDownLatch(4);
        Runnable[] jobs = new Runnable[]{
                new Runnable() {
                    @Override
                    public void run() {
                        try {
                            results[0] = fetchViaSharePage(ctx, videoId, imagePost);
                        } catch (Throwable t) {
                            diag(ctx, "sharepage failed: " + t);
                        }
                        latch.countDown();
                    }
                },
                new Runnable() {
                    @Override
                    public void run() {
                        try {
                            results[1] = fetchViaIteminfo(videoId, imagePost);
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
                            results[2] = pickVideoInfo(new JSONObject(httpGet(api)), imagePost);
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
                            results[3] = pickVideoInfo(new JSONObject(httpGet(api)), imagePost);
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
        // Snapshot: after a latch timeout late jobs may still write
        // results[]; they must not mutate the candidate list mid-use.
        String[][] snap = results.clone();
        java.util.List<String[]> out = new java.util.ArrayList<String[]>();
        java.util.Set<String> seen = new java.util.HashSet<String>();
        for (int i = 0; i < snap.length; i++) {
            if (snap[i] != null && snap[i][0] != null
                    && seen.add(snap[i][0])) {
                out.add(snap[i]);
                // Share-page play URL is ratio=default (original);
                // queue the 1080p then 720p transcodes next so an
                // original download failure falls back in quality
                // order before the old sources.
                if (i == 0 && snap[i][0].contains("ratio=default")) {
                    String[] ratios = {"ratio=1080p", "ratio=720p"};
                    for (String ratio : ratios) {
                        String alt = snap[i][0].replace("ratio=default", ratio);
                        if (seen.add(alt)) out.add(new String[]{alt, snap[i][1]});
                    }
                }
            }
        }
        return out;
    }

    // 1.6bug56: iteminfo now returns status_code 11110
    // encrypt_data_miss and bugpk/tikwm both fail on Zen's
    // 2026-12-18 video (id 7719548181536591155, diag copy
    // 06:06 video+audio both 解析不到视频地址; reproduced offline
    // same morning). The iesdouyin share page still embeds
    // window._ROUTER_DATA with video.play_addr.uri; the
    // watermark-free play endpoint (play, not playwm).
    // 1.6bug58 quality fix, measured offline on that same video:
    // ratio=1080p is a transcode downgrade (2534x1080 30fps,
    // video 1.94Mbps, audio 51kbps, 3.5MB) while ratio=default
    // is the original (2534x1080 60fps, video 14.98Mbps, audio
    // 199kbps, 26.6MB, no watermark). Quality-first: default
    // first, 1080p/720p only as download fallbacks.
    private static String[] fetchViaSharePage(Context ctx, String videoId,
            boolean[] imagePost) throws Exception {
        String page = httpGet("https://www.iesdouyin.com/share/video/"
                + videoId + "/");
        int at = page.indexOf("window._ROUTER_DATA");
        if (at < 0) return null;
        int brace = page.indexOf('{', at);
        int end = page.indexOf("</script>", brace);
        if (brace < 0 || end < 0) return null;
        JSONObject root = new JSONObject(page.substring(brace, end).trim());
        String[] found = new String[2]; // uri, desc
        // Bind to the copied aweme_id first; only if no node
        // carries it fall back to the first play_addr anywhere
        // (related-item nodes must not win over the copied video).
        findShareVideo(root, found, imagePost, videoId, true);
        if (found[0] == null)
            findShareVideo(root, found, imagePost, videoId, false);
        if (found[0] == null) return null;
        String url = "https://aweme.snssdk.com/aweme/v1/play/?video_id="
                + URLEncoder.encode(found[0], "UTF-8")
                + "&ratio=default&line=0";
        diag(ctx, "sharepage ok uri=" + found[0] + " ratio=default");
        return new String[]{url, found[1] == null ? "" : found[1]};
    }

    private static void findShareVideo(Object node, String[] found,
            boolean[] imagePost, String wantId, boolean requireMatch) {
        if (found[0] != null) return;
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            JSONObject video = o.optJSONObject("video");
            JSONObject pa = video == null ? null
                    : video.optJSONObject("play_addr");
            String uri = pa == null ? "" : pa.optString("uri", "");
            if (imagePost != null && !requireMatch) {
                JSONArray imgs = o.optJSONArray("images");
                if (imgs != null && imgs.length() > 0
                        && uri.length() == 0) {
                    imagePost[0] = true;
                }
            }
            if (uri.length() > 0
                    && (!requireMatch
                        || wantId.equals(o.optString("aweme_id", "")))) {
                found[0] = uri;
                found[1] = o.optString("desc", "");
                return;
            }
            JSONArray names = o.names();
            if (names != null) {
                for (int i = 0; i < names.length() && found[0] == null; i++) {
                    findShareVideo(o.opt(names.optString(i)), found,
                            imagePost, wantId, requireMatch);
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length() && found[0] == null; i++) {
                findShareVideo(a.opt(i), found, imagePost,
                        wantId, requireMatch);
            }
        }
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
        if (in == null) throw new Exception("http " + code + " no body");
        // Decode once at the end: per-chunk UTF-8 decoding corrupts
        // multibyte characters split across the 8KB boundary.
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        try {
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        } finally {
            in.close();
            c.disconnect();
        }
        return new String(bos.toByteArray(), "UTF-8");
    }

    private static void download(String url, File out) throws Exception {
        download(null, url, out, null);
    }

    // 1.6bug56: download % + remaining seconds on the pill
    // (EMA speed, gated like X/Kuaishou so no absurd ETAs).
    private static void download(Context ctx, String url, File out,
            String label) throws Exception {
        HttpURLConnection c = open(url, 8000, 60000);
        c.setRequestProperty("Referer", "https://www.douyin.com/");
        int code = c.getResponseCode();
        if (code >= 400) throw new Exception("download http " + code);
        long total = c.getContentLengthLong();
        InputStream in = c.getInputStream();
        FileOutputStream fos = new FileOutputStream(out);
        byte[] buf = new byte[65536];
        int n;
        long got = 0;
        long t0 = System.currentTimeMillis();
        double emaBps = 0;
        long lastAt = t0;
        long lastGot = 0;
        try {
        while ((n = in.read(buf)) > 0) {
            fos.write(buf, 0, n);
            got += n;
            if (ctx != null && label != null) {
                long now = System.currentTimeMillis();
                if (now - lastAt >= 250) {
                    double inst = (got - lastGot) * 1000.0
                            / Math.max(1, now - lastAt);
                    emaBps = emaBps == 0 ? inst : emaBps * 0.7 + inst * 0.3;
                    lastAt = now;
                    lastGot = got;
                }
                if (total > 0) {
                    int pct = (int) Math.min(99, got * 100 / total);
                    String eta = "";
                    if (got >= 65536 && now - t0 >= 1000 && pct >= 1
                            && emaBps > 0) {
                        eta = etaText((total - got) / emaBps);
                    }
                    progress(ctx, "Zen\uff1a" + label + " " + pct + "%" + eta);
                } else {
                    progress(ctx, "Zen\uff1a" + label + " "
                            + String.format(java.util.Locale.US, "%.1fMB",
                                    got / 1048576.0));
                }
            }
        }
        } finally {
            try { fos.close(); } catch (Throwable ignored) { }
            try { in.close(); } catch (Throwable ignored) { }
            c.disconnect();
        }
        // Content-Length absent (chunked): no truncation verdict
        // possible here; callers validate size + track presence.
        if (total > 0 && got < total) {
            throw new Exception("download truncated " + got + "/" + total);
        }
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
        return publishMedia(ctx, audio,
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, base, ".m4a",
                "audio/mp4", Environment.DIRECTORY_MUSIC + "/DouyinAudio",
                "audio");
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
        return enhanceAudio(ctx, video, out, gainOut, aggressive, false);
    }

    // 1.6bug48: directMux=true (X only) writes encoder output
    // straight into an MP4 MediaMuxer, bypassing the hand-written
    // ADTS + extractor remux. bug47 diag: applied=true yet silent,
    // csdSynth=false, audioRms zeroSamples on loud+mux — the ADTS
    // remux esds is not decodable by this phone for X sources.
    // Encoder->muxer is the standard path and writes a correct
    // esds from the encoder's own output format.
    static boolean enhanceAudio(Context ctx, File video, File out,
            double[] gainOut, boolean aggressive, boolean directMux) throws Exception {
        return enhanceAudio(ctx, video, out, gainOut, aggressive,
                directMux, false, null, 0);
    }

    // 1.6bug52: ceiling>0 (Kuaishou only) lowers the limiter
    // ceiling for voice / high-crest content. Measured on Zen's
    // 2026-12-17 Kuaishou Lite save (voice, rms 0.149, crest 6.70,
    // gain 2.89): PCM ceiling 0.89 still came out of AAC at
    // sample peak 1.02 / true peak +2.41 dBTP, -6.44 LUFS —
    // audible clipping. Offline simulation on the exact source
    // reproduced it (TP +2.25, -6.38 LUFS at 0.89); ceiling 0.58
    // gives TP about -1.0 dBTP, -7.52 LUFS, still +5.1 dB over
    // the original -12.65 LUFS. Music/low-crest Kuaishou and
    // every other app keep the verified 0.89 ceiling/levels.
    static boolean enhanceAudio(Context ctx, File video, File out,
            double[] gainOut, boolean aggressive, double ceiling) throws Exception {
        return enhanceAudio(ctx, video, out, gainOut, aggressive,
                false, false, null, ceiling);
    }

    // 1.6bug49: X source id=2133215239197888953 is MONO 44100 AAC
    // (verified offline against the exact 1037101-byte download).
    // Every verified app enhances stereo; mono AAC through this
    // phone's encoder/MediaMuxer produced esds/channel mismatch:
    // ADTS path applied=true yet silent + audioRms zeroSamples
    // (bug47), directMux file had no extractable audio track at
    // all (bug48 loudnessErr=missing track, audio unplayable).
    // forceStereo (X only) duplicates mono PCM to stereo before
    // encoding so the whole encode/mux/playback chain is the same
    // stereo path IG/FB/Douyin already verified on this phone.
    static boolean enhanceAudio(Context ctx, File video, File out,
            double[] gainOut, boolean aggressive, boolean directMux,
            boolean forceStereo, EnhanceProgress progress) throws Exception {
        return enhanceAudio(ctx, video, out, gainOut, aggressive,
                directMux, forceStereo, progress, 0);
    }

    static boolean enhanceAudio(Context ctx, File video, File out,
            double[] gainOut, boolean aggressive, boolean directMux,
            boolean forceStereo, EnhanceProgress progress,
            double ceiling) throws Exception {
        return enhanceAudio(ctx, video, out, gainOut, aggressive,
                directMux, forceStereo, progress, ceiling, false);
    }

    // 1.6: forceCeiling=true (Bilibili only, via
    // enhanceVerified) applies the lowered ceiling to every
    // content kind; false keeps the bug52 Kuaishou gate
    // (voice / crest>=4.5) and every other app unchanged.
    static boolean enhanceAudio(Context ctx, File video, File out,
            double[] gainOut, boolean aggressive, boolean directMux,
            boolean forceStereo, EnhanceProgress progress,
            double ceiling, boolean forceCeiling) throws Exception {
        long enhanceT0 = System.currentTimeMillis();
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
        long srcDurUs = srcFmt.containsKey(MediaFormat.KEY_DURATION)
                ? srcFmt.getLong(MediaFormat.KEY_DURATION) : 0;
        int srcChannels = channels;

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
                if (progress != null && srcDurUs > 0 && sampleRate > 0) {
                    long frames = totalSamples / Math.max(1, channels);
                    double frac = frames * 1000000.0 / srcDurUs / sampleRate;
                    int pct = (int) Math.min(49, Math.max(1, frac * 50));
                    long elapsed = System.currentTimeMillis() - enhanceT0;
                    long eta = pct >= 5
                            ? Math.round(elapsed / 1000.0 * (100 - pct) / pct) : -1;
                    progress.onProgress(pct, eta);
                }
            }
        }
        decoder.stop();
        decoder.release();
        ex.release();
        pcmOut.close();

        Loudness.Plan plan = analyzer.finish();
        // 1.6bug52: lowered ceiling only where AAC true-peak
        // overshoot actually bites (voice / high crest); see the
        // ceiling overload above. Diag below records the ceiling
        // actually used.
        if (ceiling > 0 && ceiling < plan.ceiling
                && (forceCeiling || "voice".equals(plan.kind)
                        || plan.crest >= 4.5)) {
            plan.ceiling = ceiling;
        }
        double gain = plan.gain;
        XLog.log(TAG + plan.diag());
        lastLoudnessDiag = plan.diag();
        lastInRms = plan.rms;
        if (gainOut != null) gainOut[0] = gain;
        if (totalSamples == 0 || plan.skip) {
            pcmFile.delete();
            return false;
        }

        int encChannels = (forceStereo && channels == 1) ? 2 : channels;
        MediaFormat outFmt = MediaFormat.createAudioFormat("audio/mp4a-latm", sampleRate, encChannels);
        outFmt.setInteger(MediaFormat.KEY_BIT_RATE, encChannels >= 2 ? 192000 : 128000);
        outFmt.setInteger(MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        outFmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 262144);
        MediaCodec encoder = MediaCodec.createEncoderByType("audio/mp4a-latm");
        encoder.configure(outFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        File adtsFile = new File(ctx.getCacheDir(), "dy_aac_" + System.currentTimeMillis() + ".aac");
        FileOutputStream adtsOut = directMux ? null : new FileOutputStream(adtsFile);
        MediaMuxer directMuxer = null;
        int directTrack = -1;
        boolean directStarted = false;
        if (directMux) {
            if (out.exists()) out.delete();
            directMuxer = new MediaMuxer(out.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        }
        encoder.start();
        FileInputStream fis = new FileInputStream(pcmFile);
        boolean inDone2 = false, outDone2 = false;
        long framesQueued = 0;
        long muxSamplesWritten = 0;
        long totalFrames = Math.max(1, totalSamples / Math.max(1, channels));
        byte[] inChunk = new byte[65536];
        int[] freqTable = {96000,88200,64000,48000,44100,32000,24000,22050,16000,12000,11025,8000,7350};
        int freqIdx = 4;
        for (int i = 0; i < freqTable.length; i++) if (freqTable[i] == sampleRate) freqIdx = i;
        while (!outDone2) {
            if (!inDone2) {
                int idx = encoder.dequeueInputBuffer(10000);
                if (idx >= 0) {
                    ByteBuffer ib = encoder.getInputBuffer(idx);
                    // Stereo expansion doubles bytes: read half as much
                    // mono PCM so the expanded chunk fits the buffer.
                    int cap = encChannels > channels
                            ? ib.remaining() / 2 : ib.remaining();
                    int want = Math.min(inChunk.length, cap);
                    want -= want % (2 * Math.max(1, channels));
                    int rd = want > 0 ? fis.read(inChunk, 0, want) : -1;
                    if (rd < 0) {
                        // 1.6bug49: EOS pts = end time, not 0 (IG/FB
                        // verified写法; pts 0 on the final frame can
                        // make MediaMuxer reject/stop-fail the file).
                        encoder.queueInputBuffer(idx, 0, 0,
                                framesQueued * 1000000L / sampleRate,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inDone2 = true;
                    } else {
                        rd -= rd % (2 * Math.max(1, channels));
                        Loudness.apply(inChunk, rd, plan);
                        ib.clear();
                        if (encChannels > channels) {
                            // mono -> stereo duplicate
                            for (int i = 0; i + 1 < rd; i += 2) {
                                ib.put(inChunk[i]); ib.put(inChunk[i + 1]);
                                ib.put(inChunk[i]); ib.put(inChunk[i + 1]);
                            }
                            encoder.queueInputBuffer(idx, 0, rd * 2,
                                    framesQueued * 1000000L / sampleRate, 0);
                        } else {
                            ib.put(inChunk, 0, rd);
                            encoder.queueInputBuffer(idx, 0, rd,
                                    framesQueued * 1000000L / sampleRate, 0);
                        }
                        framesQueued += (rd / 2) / Math.max(1, channels);
                        if (progress != null) {
                            int pct = 50 + (int) Math.min(49,
                                    framesQueued * 50 / totalFrames);
                            long elapsed = System.currentTimeMillis() - enhanceT0;
                            long eta = Math.round(elapsed / 1000.0
                                    * (100 - pct) / Math.max(1, pct));
                            progress.onProgress(pct, eta);
                        }
                    }
                }
            }
            int oidx = encoder.dequeueOutputBuffer(info, 10000);
            if (oidx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (directMux && !directStarted) {
                    directTrack = directMuxer.addTrack(encoder.getOutputFormat());
                    directMuxer.start();
                    directStarted = true;
                }
            } else if (oidx >= 0) {
                if (directMux) {
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                            && info.size > 0 && directStarted) {
                        ByteBuffer ob = encoder.getOutputBuffer(oidx);
                        if (ob != null) {
                            ob.position(info.offset);
                            ob.limit(info.offset + info.size);
                            directMuxer.writeSampleData(directTrack, ob, info);
                            muxSamplesWritten++;
                        }
                    }
                    encoder.releaseOutputBuffer(oidx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone2 = true;
                } else if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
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
                        hdr[2] = (byte)(((2 - 1) << 6) | (freqIdx << 2) | (encChannels >> 2));
                        hdr[3] = (byte)(((encChannels & 3) << 6) | (len >> 11));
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
        if (adtsOut != null) adtsOut.close();
        pcmFile.delete();
        if (directMux) {
            String stopErr = "";
            try { if (directStarted) directMuxer.stop(); } catch (Throwable e) {
                stopErr = String.valueOf(e);
                XLog.log(TAG + "directMux stop err: " + e);
            }
            try { directMuxer.release(); } catch (Throwable ignored) {}
            lastAudioCsdSynthesized = false;
            boolean trackOk = out.length() > 0 && hasAudioTrack(out);
            lastEnhanceDiag = "enhance directMux srcRate=" + sampleRate
                    + " srcCh=" + srcChannels + " encCh=" + encChannels
                    + " samplesWritten=" + muxSamplesWritten
                    + " trackOk=" + trackOk + " outBytes=" + out.length()
                    + (stopErr.length() > 0 ? " stopErr=" + stopErr : "");
            // Never report success for a file with no extractable
            // audio track (bug48 published exactly that): caller
            // retries the ADTS path / falls back to original audio.
            return directStarted && muxSamplesWritten > 0 && trackOk;
        }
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
            ensureAacCsd(rFmt);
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
        boolean trackOk = out.length() > 0 && hasAudioTrack(out);
        lastEnhanceDiag = "enhance adts srcRate=" + sampleRate
                + " srcCh=" + srcChannels + " encCh=" + encChannels
                + " trackOk=" + trackOk + " outBytes=" + out.length();
        return trackOk;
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
