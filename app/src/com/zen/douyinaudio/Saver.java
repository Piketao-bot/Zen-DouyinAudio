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
            enhanced = enhanceAudio(ctx, tmp, audioTmp);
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

    // Races iteminfo / bugpk / tikwm in parallel; priority iteminfo > bugpk > tikwm.
    private static String[] fetchVideoInfo(final String shareUrl, final String videoId) {
        final String[][] results = new String[3][];
        final CountDownLatch latch = new CountDownLatch(3);
        Runnable[] jobs = new Runnable[]{
                new Runnable() {
                    @Override
                    public void run() {
                        try {
                            results[0] = fetchViaIteminfo(videoId);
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
                            results[1] = pickVideoInfo(new JSONObject(httpGet(api)));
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
                            results[2] = pickVideoInfo(new JSONObject(httpGet(api)));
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
        for (int i = 0; i < results.length; i++) {
            if (results[i] != null) return results[i];
        }
        return null;
    }

    private static String[] fetchViaIteminfo(String videoId) throws Exception {
        String api = "https://www.iesdouyin.com/web/api/v2/aweme/iteminfo/?item_ids=" + videoId;
        JSONObject root = new JSONObject(httpGet(api));
        JSONArray items = root.optJSONArray("item_list");
        if (items == null || items.length() == 0) return null;
        JSONObject item = items.getJSONObject(0);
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

    private static String[] pickVideoInfo(JSONObject root) {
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

    private static void extractAudio(File video, File out) throws Exception {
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
    private static boolean enhanceAudio(Context ctx, File video, File out) throws Exception {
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
        long peak = 0;
        double sumSq = 0;
        long totalSamples = 0;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inDone = false, outDone = false;
        byte[] chunk = new byte[262144];
        while (!outDone) {
            if (!inDone) {
                int idx = decoder.dequeueInputBuffer(10000);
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
            int oidx = decoder.dequeueOutputBuffer(info, 10000);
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
                        for (int i = 0; i + 1 < r; i += 2) {
                            int s = (chunk[i] & 0xff) | (chunk[i + 1] << 8);
                            int a = s < 0 ? -s : s;
                            if (a > peak) peak = a;
                            sumSq += (double) s * (double) s;
                            totalSamples++;
                        }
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

        if (totalSamples == 0 || peak == 0) {
            pcmFile.delete();
            return false;
        }
        double peakN = peak / 32768.0;
        double rmsN = Math.sqrt(sumSq / totalSamples) / 32768.0;
        double gain = Math.min(0.30 / rmsN, 10.0);
        XLog.log(TAG + "levels peak=" + peakN + " rms=" + rmsN + " gain=" + gain);
        if (gain < 1.1) {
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
        MediaMuxer muxer = new MediaMuxer(out.getAbsolutePath(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        encoder.start();
        FileInputStream fis = new FileInputStream(pcmFile);
        boolean inDone2 = false, outDone2 = false, muxerStarted = false;
        int outTrack = -1;
        long framesQueued = 0;
        byte[] inChunk = new byte[16384];
        while (!outDone2) {
            if (!inDone2) {
                int idx = encoder.dequeueInputBuffer(10000);
                if (idx >= 0) {
                    ByteBuffer ib = encoder.getInputBuffer(idx);
                    int want = Math.min(inChunk.length, ib.remaining());
                    int rd = fis.read(inChunk, 0, want);
                    if (rd < 0) {
                        encoder.queueInputBuffer(idx, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inDone2 = true;
                    } else {
                        for (int i = 0; i + 1 < rd; i += 2) {
                            int s = (inChunk[i] & 0xff) | (inChunk[i + 1] << 8);
                            double v = (s / 32768.0) * gain;
                            double a = Math.abs(v);
                            if (a > 0.90) {
                                v = Math.signum(v) * (0.90 + 0.10 * Math.tanh((a - 0.90) / 0.10));
                            }
                            int o = (int) (v * 32767);
                            if (o > 32767) o = 32767;
                            if (o < -32768) o = -32768;
                            inChunk[i] = (byte) (o & 0xff);
                            inChunk[i + 1] = (byte) ((o >> 8) & 0xff);
                        }
                        ib.clear();
                        ib.put(inChunk, 0, rd);
                        long pts = framesQueued * 1000000L / sampleRate;
                        encoder.queueInputBuffer(idx, 0, rd, pts, 0);
                        framesQueued += (rd / 2) / Math.max(1, channels);
                    }
                }
            }
            int oidx = encoder.dequeueOutputBuffer(info, 10000);
            if (oidx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                outTrack = muxer.addTrack(encoder.getOutputFormat());
                muxer.start();
                muxerStarted = true;
            } else if (oidx >= 0) {
                ByteBuffer ob = encoder.getOutputBuffer(oidx);
                if (info.size > 0 && muxerStarted && ob != null) {
                    ob.position(info.offset);
                    ob.limit(info.offset + info.size);
                    muxer.writeSampleData(outTrack, ob, info);
                }
                encoder.releaseOutputBuffer(oidx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone2 = true;
            }
        }
        fis.close();
        encoder.stop();
        encoder.release();
        if (muxerStarted) muxer.stop();
        muxer.release();
        pcmFile.delete();
        return muxerStarted && out.length() > 0;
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
