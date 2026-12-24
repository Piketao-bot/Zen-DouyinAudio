package com.zen.douyinaudio;

import android.content.Context;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.File;
import java.nio.ByteBuffer;

// Shared AV1/VP9 -> AVC transcode (1.6bug15). Extracted verbatim
// from FacebookSave.transcodeToAvc (test9) so Instagram reuses
// the exact same hardware decode->AVC-encode path instead of a
// second copy: same resolution (even-aligned), bitrate headroom
// for AV1/VP9 efficiency, progress by PTS, 12s stall timeout and
// a total deadline instead of hanging. Zen's gallery cannot play
// AV1 MP4s, so a remuxed AV1 file is not a usable save; callers
// transcode first and only fall back to remux/original on
// transcode timeout/failure so a save is never empty-handed.
// Caller deletes the returned file. Log must be non-null;
// progress may be null.
final class AvcTranscoder {
    interface Log { void log(String line); }
    interface Progress { void note(int pct, String label); }

    private AvcTranscoder() {}

    // True for codec strings / mimes the gallery + Android 10
    // MediaMuxer cannot handle as-is: AV1, VP9, VP8.
    static boolean needsTranscode(String mimeOrCodecs) {
        return mimeOrCodecs != null
                && (mimeOrCodecs.contains("av01")
                || mimeOrCodecs.contains("vp09")
                || mimeOrCodecs.contains("vp9")
                || mimeOrCodecs.contains("vp08")
                || mimeOrCodecs.contains("vp8"));
    }

    private static void note(Progress progress, int pct,
            String label) {
        if (progress != null) progress.note(pct, label);
    }

    private static boolean hasVideoTrack(File file) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String mime = ex.getTrackFormat(i)
                        .getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            return false;
        } finally {
            ex.release();
        }
    }

    private static int rotationDegrees(MediaFormat fmt) {
        try {
            if (fmt != null && fmt.containsKey("rotation-degrees")) {
                int r = fmt.getInteger("rotation-degrees");
                if (r == 90 || r == 180 || r == 270) return r;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    // 1.6bug41: retry ladder. Diag 18:44: 1080x1920 AV1
    // 60fps, baseline profile + 6Mbps -> encoder threw
    // CodecException 0x80001001 instantly, caller remuxed
    // AV1 the gallery cannot play. Attempt 1 drops
    // baseline, caps fps hint 30 + bitrate 6Mbps;
    // attempt 2 also drops stride/slice-height, 4Mbps.
    // Same resolution every attempt; only encoder
    // parameters get safer. AV1 remux is last resort.
    static File transcodeToAvc(Context ctx, File in,
            String filePrefix, Log log, Progress progress)
            throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return transcodeOnce(ctx, in, filePrefix,
                        log, progress, attempt);
            } catch (Exception e) {
                last = e;
                log.log("transcode attempt " + attempt
                        + " failed"
                        + (attempt < 2 ? ", retry safer: "
                                : ": ") + e);
            }
        }
        throw last;
    }

    private static File transcodeOnce(Context ctx, File in,
            String filePrefix, Log log, Progress progress,
            int attempt) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        ex.setDataSource(in.getAbsolutePath());
        int track = -1;
        MediaFormat srcFmt = null;
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("video/")) {
                track = i; srcFmt = f; break;
            }
        }
        if (track < 0) { ex.release(); throw new Exception("no video track"); }
        ex.selectTrack(track);
        String mime = srcFmt.getString(MediaFormat.KEY_MIME);
        int width = srcFmt.getInteger(MediaFormat.KEY_WIDTH) & ~1;
        int height = srcFmt.getInteger(MediaFormat.KEY_HEIGHT) & ~1;
        long durUs = srcFmt.containsKey(MediaFormat.KEY_DURATION)
                ? srcFmt.getLong(MediaFormat.KEY_DURATION) : 0;
        int fps = 30;
        try {
            if (srcFmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                fps = Math.round(srcFmt.getFloat(
                        MediaFormat.KEY_FRAME_RATE));
            }
        } catch (Throwable t) {
            try { fps = srcFmt.getInteger(MediaFormat.KEY_FRAME_RATE); }
            catch (Throwable ignored) {}
        }
        fps = Math.max(15, Math.min(60, fps));
        // 1.6bug39: metadata fps lies (diag fps=30, actual
        // 60: 454 frames/7.566s). Count samples for real
        // fps; fixes encoder rate control + progress +
        // deadline frame estimate.
        try {
            long first = -1, last = -1;
            int n = 0;
            while (true) {
                long st = ex.getSampleTime();
                if (st < 0) break;
                if (first < 0) first = st;
                last = st;
                n++;
                if (!ex.advance()) break;
                if (n > 20000) break;
            }
            ex.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
            if (n > 10 && last > first) {
                int real = (int) Math.round(
                        (n - 1) * 1000000.0 / (last - first));
                if (real >= 15 && real <= 120) {
                    log.log("transcode fps meta=" + fps
                            + " real=" + real + " samples=" + n);
                    fps = Math.min(60, real);
                }
            }
        } catch (Throwable ignored) {
            try {
                ex.seekTo(0,
                        MediaExtractor.SEEK_TO_CLOSEST_SYNC);
            } catch (Throwable ignored2) {}
        }
        long bitrate = 0;
        if (srcFmt.containsKey(MediaFormat.KEY_BIT_RATE)) {
            bitrate = srcFmt.getInteger(MediaFormat.KEY_BIT_RATE);
        }
        if (bitrate <= 0 && durUs > 0) {
            bitrate = in.length() * 8L * 1000000L / durUs;
        }
        // AV1/VP9 are more efficient than AVC: give headroom.
        // 1.6bug37: cap 12Mbps (was 20; diag 1080 AV1
        // 8.3Mbps -> 15Mbps AVC). Excess bitrate only
        // loads the HW encoder and inflates the file.
        bitrate = Math.max(500000,
                Math.min(12000000, bitrate * 18 / 10));
        if (attempt == 1) bitrate = Math.min(bitrate, 6000000);
        if (attempt >= 2) bitrate = Math.min(bitrate, 4000000);
        int rotation = rotationDegrees(srcFmt);
        log.log("transcode start mime=" + mime + " " + width + "x"
                + height + " fps=" + fps + " bitrate=" + bitrate
                + " durMs=" + (durUs / 1000));
        note(progress, 72, "Zen：转码视频");

        MediaCodec decoder = MediaCodec.createDecoderByType(mime);
        try {
            srcFmt.setInteger(MediaFormat.KEY_PRIORITY, 1);
            srcFmt.setInteger("operating-rate", Integer.MAX_VALUE);
        } catch (Throwable ignored) {}
        MediaCodec encoder = null;
        int colorFormat = MediaCodecInfo.CodecCapabilities
                .COLOR_FormatYUV420SemiPlanar;
        MediaMuxer muxer = null;
        File out = null;
        try {
        decoder.configure(srcFmt, null, null, 0);

        encoder = MediaCodec.createEncoderByType("video/avc");
        try {
            int[] formats = encoder.getCodecInfo()
                    .getCapabilitiesForType("video/avc").colorFormats;
            boolean semi = false, planar = false, flex = false;
            for (int f : formats) {
                if (f == MediaCodecInfo.CodecCapabilities
                        .COLOR_FormatYUV420SemiPlanar) semi = true;
                if (f == MediaCodecInfo.CodecCapabilities
                        .COLOR_FormatYUV420Planar) planar = true;
                if (f == MediaCodecInfo.CodecCapabilities
                        .COLOR_FormatYUV420Flexible) flex = true;
            }
            colorFormat = semi ? MediaCodecInfo.CodecCapabilities
                    .COLOR_FormatYUV420SemiPlanar
                    : planar ? MediaCodecInfo.CodecCapabilities
                    .COLOR_FormatYUV420Planar
                    : MediaCodecInfo.CodecCapabilities
                    .COLOR_FormatYUV420Flexible;
            log.log("transcode encoder colorFormat=" + colorFormat
                    + " flex=" + flex);
        } catch (Throwable ignored) {}
        MediaFormat encFmt = MediaFormat.createVideoFormat(
                "video/avc", width, height);
        encFmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat);
        encFmt.setInteger(MediaFormat.KEY_BIT_RATE, (int) bitrate);
        // fps is a rate-control hint; pts carry real timing.
        encFmt.setInteger(MediaFormat.KEY_FRAME_RATE,
                attempt == 0 ? fps : Math.min(fps, 30));
        // 1.6bug37: fewer keyframes = faster encode.
        encFmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5);
        try {
            // 1.6bug39: lowest encoder complexity = faster
            // HW encode; AV1 SW decode is the bottleneck
            // (454 frames / 27s diag), every ms counts.
            encFmt.setInteger(MediaFormat.KEY_COMPLEXITY, 0);
            // 1.6bug40: baseline = fastest HW encode, but
            // 1080p60 baseline is rejected on Zen's phone
            // (bug41 diag); retries use default profile.
            if (attempt == 0) {
                encFmt.setInteger(MediaFormat.KEY_PROFILE,
                        MediaCodecInfo.CodecProfileLevel
                                .AVCProfileBaseline);
            }
            encFmt.setInteger(MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities
                            .BITRATE_MODE_VBR);
        } catch (Throwable ignored) {}
        if (attempt < 2
                && colorFormat != MediaCodecInfo
                        .CodecCapabilities
                        .COLOR_FormatYUV420Flexible) {
            encFmt.setInteger(MediaFormat.KEY_STRIDE, width);
            encFmt.setInteger(MediaFormat.KEY_SLICE_HEIGHT, height);
        }
        try {
            encFmt.setInteger(MediaFormat.KEY_PRIORITY, 1);
            encFmt.setInteger("operating-rate", Integer.MAX_VALUE);
        } catch (Throwable ignored) {}
        encoder.configure(encFmt, null, null,
                MediaCodec.CONFIGURE_FLAG_ENCODE);

        out = new File(ctx.getCacheDir(),
                filePrefix + System.currentTimeMillis() + ".mp4");
        muxer = new MediaMuxer(out.getAbsolutePath(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        if (rotation != 0) {
            try { muxer.setOrientationHint(rotation); }
            catch (Throwable ignored) {}
        }
        decoder.start();
        encoder.start();
        } catch (Throwable cfgFail) {
            try { decoder.release(); } catch (Throwable ig) {}
            if (encoder != null) {
                try { encoder.release(); } catch (Throwable ig) {}
            }
            if (muxer != null) {
                try { muxer.release(); } catch (Throwable ig) {}
            }
            if (out != null) out.delete();
            try { ex.release(); } catch (Throwable ig) {}
            if (cfgFail instanceof Exception)
                throw (Exception) cfgFail;
            throw new Exception(cfgFail);
        }
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inDone = false, decDone = false, encDone = false;
        boolean muxStarted = false;
        int outTrack = -1;
        long frames = 0, lastPts = -1, firstPts = -1;
        int lastPct = -1;
        long lastNoteMs = 0;
        long copyNs = 0;
        long lastProgress = System.currentTimeMillis();
        long t0 = lastProgress;
        try {
            // 1.6bug37: adaptive deadline. Diag 12-17
            // 17:51: 1080 AV1 29s/30fps, frames=869 of
            // ~875 at the fixed 45s deadline -- killed a
            // few frames from done, remuxed unplayable
            // AV1. Now: base max(60s, dur*2.2) cap 240s,
            // extended from measured frame rate (estimated
            // total * 1.6 + 10s, cap 300s), and never
            // deadline-killed at >=95% of frames. The 12s
            // stall timeout below still bounds a hung codec.
            long durMs = durUs / 1000L;
            long totalFramesEst = durUs > 0
                    ? Math.max(1, durUs * fps / 1000000L) : 0;
            long deadlineMs = Math.min(240000L, Math.max(60000L,
                    durMs * 22 / 10));
            boolean deadlineLogged = false;
            while (!encDone) {
                long elapsedMs = System.currentTimeMillis() - t0;
                if (elapsedMs > deadlineMs) {
                    boolean nearDone = totalFramesEst > 0
                            && frames >= totalFramesEst * 95 / 100;
                    long extended = deadlineMs;
                    if (frames > 30 && totalFramesEst > frames) {
                        long estTotalMs = elapsedMs
                                * totalFramesEst / frames;
                        extended = Math.min(300000L,
                                Math.max(deadlineMs,
                                        estTotalMs * 16 / 10
                                                + 10000L));
                    }
                    if (nearDone && elapsedMs < 300000L) {
                        extended = Math.max(extended,
                                elapsedMs + 30000L);
                    }
                    if (extended > deadlineMs) {
                        if (!deadlineLogged) {
                            deadlineLogged = true;
                            log.log("transcode deadline extended"
                                    + " frames=" + frames
                                    + "/" + totalFramesEst
                                    + " deadlineMs=" + deadlineMs
                                    + "->" + extended);
                        }
                        deadlineMs = extended;
                    } else {
                        throw new Exception(
                                "transcode deadline frames="
                                + frames + "/" + totalFramesEst
                                + " deadlineMs=" + deadlineMs);
                    }
                }
                if (System.currentTimeMillis() - lastProgress > 12000) {
                    throw new Exception("transcode stalled frames="
                            + frames);
                }
                // Feed decoder. 1.6bug39: fill every free
                // input buffer (AV1 frame-threaded decode
                // needs lookahead; 1/round starved it).
                while (!inDone) {
                    int idx = decoder.dequeueInputBuffer(0);
                    if (idx < 0) break;
                    if (idx >= 0) {
                        ByteBuffer ib = decoder.getInputBuffer(idx);
                        int sz = ex.readSampleData(ib, 0);
                        if (sz < 0) {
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
                // Drain decoder frames -> encoder. 1.7fix4:
                // drain every ready frame per round (was one
                // frame/round, serializing SW decode behind
                // encoder polling); first wait blocks 5ms,
                // the rest are non-blocking.
                boolean firstDrain = true;
                while (!decDone) {
                    int oidx = decoder.dequeueOutputBuffer(info,
                            firstDrain ? 5000 : 0);
                    firstDrain = false;
                    if (oidx < 0) break;
                    if (oidx >= 0) {
                        boolean eos = (info.flags
                                & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        if (info.size > 0) {
                            Image img = decoder.getOutputImage(oidx);
                            if (img == null) {
                                throw new Exception(
                                        "decoder gave no image mime="
                                        + mime);
                            }
                            long pts = info.presentationTimeUs;
                            if (pts < 0) pts = frames * 1000000L / fps;
                            if (firstPts < 0) firstPts = pts;
                            pts = Math.max(0, pts - firstPts);
                            pts = Math.max(pts, lastPts + 1);
                            lastPts = pts;
                            int eidx = -1;
                            while (eidx < 0) {
                                eidx = encoder.dequeueInputBuffer(10000);
                                if (eidx < 0) {
                                    // Make room, then retry.
                                    int[] st = drainEncoder(encoder,
                                            muxer, outTrack, muxStarted);
                                    outTrack = st[0];
                                    muxStarted = st[1] == 1;
                                    if (st[2] == 1) encDone = true;
                                    if (System.currentTimeMillis()
                                            - lastProgress > 12000) {
                                        throw new Exception(
                                                "transcode encoder stalled");
                                    }
                                }
                            }
                            long copyT0 = System.nanoTime();
                            int qsize = fillEncoderInput(encoder, eidx,
                                    img, width, height, colorFormat);
                            copyNs += System.nanoTime() - copyT0;
                            encoder.queueInputBuffer(eidx, 0, qsize,
                                    pts, 0);
                            frames++;
                            lastProgress = System.currentTimeMillis();
                            // 1.6bug39: frame-count pct (pts
                            // pct sat at 72% for 4s while the
                            // SW decoder warmed up).
                            int pct = 72;
                            if (totalFramesEst > 0) {
                                pct = 72 + (int) Math.min(20,
                                        20 * frames
                                                / totalFramesEst);
                            } else if (durUs > 0) {
                                pct = 72 + (int) Math.min(20,
                                        20 * pts / durUs);
                            }
                            // 1.7fix4: heartbeat note at
                            // least 1/s even when pct is
                            // unchanged, so caller progress can
                            // count down instead of freezing
                            // (90% sat ~1min in Zen's clip).
                            long nowMs = System.currentTimeMillis();
                            if (pct != lastPct
                                    || nowMs - lastNoteMs >= 1000) {
                                lastPct = pct;
                                lastNoteMs = nowMs;
                                note(progress, pct,
                                        "Zen：转码视频");
                            }
                        }
                        decoder.releaseOutputBuffer(oidx, false);
                        if (eos) {
                            decDone = true;
                            int eidx = -1;
                            while (eidx < 0) {
                                eidx = encoder.dequeueInputBuffer(10000);
                                if (eidx < 0) {
                                    int[] st = drainEncoder(encoder,
                                            muxer, outTrack, muxStarted);
                                    outTrack = st[0];
                                    muxStarted = st[1] == 1;
                                    if (st[2] == 1) encDone = true;
                                    if (System.currentTimeMillis()
                                            - lastProgress > 12000) {
                                        throw new Exception(
                                                "transcode eos stalled");
                                    }
                                }
                            }
                            encoder.queueInputBuffer(eidx, 0, 0,
                                    Math.max(0, lastPts + 1),
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        }
                    }
                }
                // Drain encoder -> muxer.
                int[] st = drainEncoder(encoder, muxer, outTrack,
                        muxStarted);
                if (st[0] != outTrack || st[3] == 1) {
                    lastProgress = System.currentTimeMillis();
                }
                outTrack = st[0];
                muxStarted = st[1] == 1;
                if (st[2] == 1) encDone = true;
            }
        } finally {
            try { decoder.stop(); } catch (Throwable ignored) {}
            try { decoder.release(); } catch (Throwable ignored) {}
            try { encoder.stop(); } catch (Throwable ignored) {}
            try { encoder.release(); } catch (Throwable ignored) {}
            ex.release();
            if (muxStarted) {
                try { muxer.stop(); } catch (Throwable ignored) {}
            }
            try { muxer.release(); } catch (Throwable ignored) {}
        }
        if (frames == 0 || out.length() < 10240
                || !hasVideoTrack(out)) {
            out.delete();
            throw new Exception("transcode produced no video frames="
                    + frames);
        }
        log.log("transcode done ver=1.7fix5 frames=" + frames
                + " size=" + out.length() + " inMs="
                + (System.currentTimeMillis() - t0)
                + " copyMs=" + (copyNs / 1000000L));
        note(progress, 93, "Zen：转码完成");
        return out;
    }

    // Returns {outTrack, muxStarted, encDone, wroteSample}.
    private static int[] drainEncoder(MediaCodec encoder,
            MediaMuxer muxer, int outTrack, boolean muxStarted) {
        int wrote = 0;
        boolean done = false;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            int oidx = encoder.dequeueOutputBuffer(info, 0);
            if (oidx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                outTrack = muxer.addTrack(encoder.getOutputFormat());
                muxer.start();
                muxStarted = true;
                continue;
            }
            if (oidx < 0) break;
            if (info.size > 0 && muxStarted
                    && (info.flags
                    & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                ByteBuffer ob = encoder.getOutputBuffer(oidx);
                ob.position(info.offset);
                ob.limit(info.offset + info.size);
                muxer.writeSampleData(outTrack, ob, info);
                wrote = 1;
            }
            encoder.releaseOutputBuffer(oidx, false);
            if ((info.flags
                    & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                done = true;
                break;
            }
        }
        return new int[]{outTrack, muxStarted ? 1 : 0,
                done ? 1 : 0, wrote};
    }

    // 1.6bug16: bulk row copies. The old per-pixel buf.put()
    // loop (1080x1920 Y + chroma, ~3M single-byte gets/frame)
    // cost ~115ms/frame: 18.5s for a 5.3s clip and main-app
    // lag. Fast paths when planes are packed/interleaved NV12
    // (the usual decoder output); per-pixel only as fallback.
    private static int fillEncoderInput(MediaCodec encoder, int idx,
            Image img, int width, int height, int colorFormat) {
        android.graphics.Rect crop = img.getCropRect();
        int cw = Math.min(width, crop.width());
        int ch = Math.min(height, crop.height());
        if (colorFormat == MediaCodecInfo.CodecCapabilities
                .COLOR_FormatYUV420Flexible) {
            Image dst = encoder.getInputImage(idx);
            if (dst == null) throw new IllegalStateException(
                    "encoder gave no input image");
            for (int p = 0; p < 3; p++) {
                int scale = p == 0 ? 1 : 2;
                copyPlane(img.getPlanes()[p], dst.getPlanes()[p],
                        crop.left / scale, crop.top / scale,
                        cw / scale, ch / scale);
            }
            return width * height * 3 / 2;
        }
        ByteBuffer buf = encoder.getInputBuffer(idx);
        buf.clear();
        Image.Plane[] planes = img.getPlanes();
        // Y plane, tightly packed width x height.
        Image.Plane yp = planes[0];
        if (yp.getPixelStride() == 1 && cw == width && ch == height) {
            ByteBuffer src = yp.getBuffer().duplicate();
            int rs = yp.getRowStride();
            if (rs == width && crop.left == 0 && crop.top == 0
                    && src.capacity() >= width * height) {
                src.position(0);
                src.limit(width * height);
                buf.put(src);
            } else for (int y = 0; y < height; y++) {
                src.position(rs * (crop.top + y) + crop.left);
                src.limit(src.position() + width);
                buf.put(src);
            }
        } else {
            byte[] yRow = new byte[width];
            ByteBuffer src = yp.getBuffer();
            for (int y = 0; y < height; y++) {
                int row = yp.getRowStride() * (crop.top + y)
                        + yp.getPixelStride() * crop.left;
                for (int x = 0; x < width; x++) {
                    int pos = row + x * yp.getPixelStride();
                    yRow[x] = (y < ch && x < cw
                            && pos < src.capacity())
                            ? src.get(pos) : (byte) 16;
                }
                buf.put(yRow);
            }
        }
        int uvW = width / 2, uvH = height / 2;
        if (colorFormat == MediaCodecInfo.CodecCapabilities
                .COLOR_FormatYUV420SemiPlanar) {
            Image.Plane up = planes[1], vp = planes[2];
            // Interleaved NV12: U/V share rows, pixelStride 2,
            // V buffer starts 1 byte after U. Copy whole rows.
            boolean nv12 = up.getPixelStride() == 2
                    && vp.getPixelStride() == 2
                    && up.getRowStride() == vp.getRowStride()
                    && cw == width && ch == height;
            if (nv12) {
                ByteBuffer src = up.getBuffer().duplicate();
                int rs = up.getRowStride();
                for (int y = 0; y < uvH; y++) {
                    int pos = rs * (crop.top / 2 + y)
                            + crop.left;
                    if (pos + width > src.capacity()) { nv12 = false; break; }
                    src.position(pos);
                    src.limit(pos + width);
                    buf.put(src);
                }
            }
            if (!nv12) {
                // 1.7fix4: rewind any partial NV12 copy, then
                // byte[] row interleave. Per-pixel
                // ByteBuffer.get chromaAt() was ~0.5M method
                // calls/frame at 1080p when decoder output
                // is planar (the SW AV1 case).
                buf.position(width * height);
                byte[] uRow = new byte[uvW];
                byte[] vRow = new byte[uvW];
                byte[] uvRow = new byte[width];
                for (int y = 0; y < uvH; y++) {
                    readChromaRow(planes[1], crop, y, uvW, cw, ch, uRow);
                    readChromaRow(planes[2], crop, y, uvW, cw, ch, vRow);
                    for (int x = 0; x < uvW; x++) {
                        uvRow[x * 2] = uRow[x];
                        uvRow[x * 2 + 1] = vRow[x];
                    }
                    buf.put(uvRow);
                }
            }
        } else { // Planar I420
            for (int p = 1; p <= 2; p++) {
                Image.Plane cp = planes[p];
                if (cp.getPixelStride() == 1 && cw == width
                        && ch == height) {
                    ByteBuffer src = cp.getBuffer().duplicate();
                    int rs = cp.getRowStride();
                    for (int y = 0; y < uvH; y++) {
                        src.position(rs * (crop.top / 2 + y)
                                + crop.left / 2);
                        src.limit(src.position() + uvW);
                        buf.put(src);
                    }
                } else {
                    byte[] cRow = new byte[uvW];
                    for (int y = 0; y < uvH; y++) {
                        readChromaRow(cp, crop, y, uvW, cw, ch, cRow);
                        buf.put(cRow);
                    }
                }
            }
        }
        return width * height * 3 / 2;
    }
    // Bulk-read one chroma row into out[0..uvW).
    private static void readChromaRow(Image.Plane plane,
            android.graphics.Rect crop, int y, int uvW,
            int cw, int ch, byte[] out) {
        if (y >= ch / 2) {
            java.util.Arrays.fill(out, (byte) 128);
            return;
        }
        ByteBuffer src = plane.getBuffer().duplicate();
        int ps = plane.getPixelStride();
        int base = plane.getRowStride() * (crop.top / 2 + y)
                + ps * (crop.left / 2);
        int n = Math.min(uvW, cw / 2);
        if (ps == 1 && base + n <= src.capacity()) {
            src.position(base);
            src.get(out, 0, n);
        } else {
            for (int x = 0; x < n; x++) {
                int pos = base + x * ps;
                out[x] = pos < src.capacity()
                        ? src.get(pos) : (byte) 128;
            }
        }
        for (int x = n; x < uvW; x++) out[x] = (byte) 128;
    }
    private static byte chromaAt(Image.Plane plane,
            android.graphics.Rect crop, int x, int y, int cw, int ch) {
        if (x >= cw / 2 || y >= ch / 2) return (byte) 128;
        ByteBuffer src = plane.getBuffer();
        int pos = plane.getRowStride() * (crop.top / 2 + y)
                + plane.getPixelStride() * (crop.left / 2 + x);
        return pos < src.capacity() ? src.get(pos) : (byte) 128;
    }
    private static void copyPlane(Image.Plane src, Image.Plane dst,
            int left, int top, int w, int h) {
        ByteBuffer sb = src.getBuffer();
        ByteBuffer db = dst.getBuffer();
        if (src.getPixelStride() == 1 && dst.getPixelStride() == 1) {
            ByteBuffer s2 = sb.duplicate();
            ByteBuffer d2 = db.duplicate();
            for (int y = 0; y < h; y++) {
                int sp = src.getRowStride() * (top + y) + left;
                int dp = dst.getRowStride() * y;
                if (sp + w > s2.capacity() || dp + w > d2.capacity()) {
                    break;
                }
                s2.position(sp); s2.limit(sp + w);
                d2.position(dp);
                d2.put(s2);
            }
            return;
        }
        for (int y = 0; y < h; y++) {
            int sRow = src.getRowStride() * (top + y)
                    + src.getPixelStride() * left;
            int dRow = dst.getRowStride() * y;
            for (int x = 0; x < w; x++) {
                int sp = sRow + x * src.getPixelStride();
                int dp = dRow + x * dst.getPixelStride();
                if (sp < sb.capacity() && dp < db.capacity()) {
                    db.put(dp, sb.get(sp));
                }
            }
        }
    }
}
