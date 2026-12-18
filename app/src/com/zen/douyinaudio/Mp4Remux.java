package com.zen.douyinaudio;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

// Shared hand-written MP4 remux for AV1/VP9 video + AAC audio
// (Android 10 MediaMuxer rejects AV1/VP9 tracks). Extracted
// from FacebookSave in 1.6bug5 so Instagram/Bilibili reuse the
// exact same quality-first path. Video samples copied untouched.
public final class Mp4Remux {
    private Mp4Remux() {}

    public static boolean needsRemux(String mime) {
        return mime != null && (mime.contains("av01")
                || mime.contains("vp9") || mime.contains("vp8"));
    }

    // 1.6bug3 quality-first: Android 10 MediaMuxer rejects
    // AV1/VP9 tracks, so write a minimal MP4 by hand: video
    // samples copied untouched (av01/vp09 sample entry with
    // csd-0 as av1C/vpcC), enhanced AAC audio alongside.
    // ftyp + mdat + moov; one chunk per track.
    private static class RemuxSample {
        long offset; int size; long ptsUs; boolean sync;
    }
    private static void put32(ByteArrayOutputStream o, long v) {
        o.write((int) (v >>> 24) & 0xff); o.write((int) (v >>> 16) & 0xff);
        o.write((int) (v >>> 8) & 0xff); o.write((int) v & 0xff);
    }
    private static void put16(ByteArrayOutputStream o, int v) {
        o.write((v >>> 8) & 0xff); o.write(v & 0xff);
    }
    private static void putTag(ByteArrayOutputStream o, String t) {
        for (int i = 0; i < 4; i++) o.write(t.charAt(i));
    }
    private static byte[] box(String type, byte[] body) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        put32(o, body.length + 8); putTag(o, type);
        o.write(body, 0, body.length);
        return o.toByteArray();
    }
    private static byte[] fullBox(String type, int version, int flags,
            byte[] body) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(version); o.write((flags >>> 16) & 0xff);
        o.write((flags >>> 8) & 0xff); o.write(flags & 0xff);
        o.write(body, 0, body.length);
        return box(type, o.toByteArray());
    }
    private static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) o.write(p, 0, p.length);
        return o.toByteArray();
    }
    public static void remuxVideoWithAudio(File videoFile,
            File audioFile, File out) throws Exception {
        MediaExtractor vEx = new MediaExtractor();
        MediaExtractor aEx = new MediaExtractor();
        try {
            vEx.setDataSource(videoFile.getAbsolutePath());
            aEx.setDataSource(audioFile.getAbsolutePath());
            int vTrack = -1, aTrack = -1;
            MediaFormat vFmt = null, aFmt = null;
            for (int i = 0; i < vEx.getTrackCount(); i++) {
                MediaFormat f = vEx.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("video/")) {
                    vTrack = i; vFmt = f; break;
                }
            }
            for (int i = 0; i < aEx.getTrackCount(); i++) {
                MediaFormat f = aEx.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/")) {
                    aTrack = i; aFmt = f; break;
                }
            }
            if (vTrack < 0 || aTrack < 0) {
                throw new Exception("remux track missing");
            }
            String vMime = vFmt.getString(MediaFormat.KEY_MIME);
            ByteBuffer vCsd = vFmt.getByteBuffer("csd-0");
            ByteBuffer aCsd = aFmt.getByteBuffer("csd-0");
            if (vCsd == null || aCsd == null) {
                throw new Exception("remux csd missing mime=" + vMime);
            }
            byte[] vCsdBytes = new byte[vCsd.remaining()];
            vCsd.duplicate().get(vCsdBytes);
            byte[] aCsdBytes = new byte[aCsd.remaining()];
            aCsd.duplicate().get(aCsdBytes);
            int width = vFmt.getInteger(MediaFormat.KEY_WIDTH);
            int height = vFmt.getInteger(MediaFormat.KEY_HEIGHT);
            int sampleRate = aFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            int channels = aFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);

            // ftyp
            ByteArrayOutputStream ftypBody = new ByteArrayOutputStream();
            putTag(ftypBody, "isom"); put32(ftypBody, 0x200);
            putTag(ftypBody, "isom"); putTag(ftypBody, "iso2");
            putTag(ftypBody, "av01"); putTag(ftypBody, "mp41");
            byte[] ftyp = box("ftyp", ftypBody.toByteArray());

            // Collect samples into temp mdat payload files.
            File vTmp = new File(out.getParentFile(),
                    "zen_fb_remux_v_" + System.currentTimeMillis());
            File aTmp = new File(out.getParentFile(),
                    "zen_fb_remux_a_" + System.currentTimeMillis());
            try {
                List<RemuxSample> vSamples = dumpTrack(vEx, vTrack, vTmp);
                List<RemuxSample> aSamples = dumpTrack(aEx, aTrack, aTmp);
                if (vSamples.isEmpty() || aSamples.isEmpty()) {
                    throw new Exception("remux no samples");
                }
                long mdatHeader = 16; // largesize form
                long vChunkOffset = ftyp.length + mdatHeader;
                long aChunkOffset = vChunkOffset + vTmp.length();
                long mdatSize = mdatHeader + vTmp.length() + aTmp.length();

                byte[] moov = buildMoov(vMime, vCsdBytes, width, height,
                        vSamples, vChunkOffset, sampleRate, channels,
                        aCsdBytes, aSamples, aChunkOffset);
                OutputStream os = new BufferedOutputStream(
                        new FileOutputStream(out));
                try {
                    os.write(ftyp);
                    ByteArrayOutputStream mh = new ByteArrayOutputStream();
                    put32(mh, 1); putTag(mh, "mdat"); put32(mh, mdatSize >>> 32);
                    put32(mh, mdatSize & 0xffffffffL);
                    os.write(mh.toByteArray());
                    copyFile(vTmp, os);
                    copyFile(aTmp, os);
                    os.write(moov);
                } finally { os.close(); }
                System.out.println("remux done mime=" + vMime + " " + width + "x"
                        + height + " vSamples=" + vSamples.size()
                        + " aSamples=" + aSamples.size()
                        + " size=" + out.length());
            } finally { vTmp.delete(); aTmp.delete(); }
        } finally { vEx.release(); aEx.release(); }
    }
    private static void copyFile(File f, OutputStream os)
            throws Exception {
        InputStream is = new FileInputStream(f);
        try {
            byte[] buf = new byte[65536];
            int n;
            while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
        } finally { is.close(); }
    }
    private static List<RemuxSample> dumpTrack(MediaExtractor ex,
            int track, File tmp) throws Exception {
        ex.selectTrack(track);
        List<RemuxSample> list = new ArrayList<RemuxSample>();
        OutputStream os = new BufferedOutputStream(
                new FileOutputStream(tmp));
        long offset = 0;
        ByteBuffer buf = ByteBuffer.allocate(2 * 1024 * 1024);
        try {
            while (true) {
                long pts = ex.getSampleTime();
                if (pts < 0) break;
                buf.clear();
                int size = ex.readSampleData(buf, 0);
                if (size < 0) break;
                if ((ex.getSampleFlags()
                        & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        && size > 0) {
                    RemuxSample s = new RemuxSample();
                    s.offset = offset; s.size = size; s.ptsUs = pts;
                    s.sync = (ex.getSampleFlags()
                            & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    list.add(s);
                    os.write(buf.array(), 0, size);
                    offset += size;
                }
                if (!ex.advance()) break;
            }
        } finally { os.close(); }
        return list;
    }
    private static byte[] buildMoov(String vMime, byte[] vCsd,
            int width, int height, List<RemuxSample> vSamples,
            long vChunkOffset, int sampleRate, int channels,
            byte[] aCsd, List<RemuxSample> aSamples,
            long aChunkOffset) {
        int vScale = 90000;
        long vDur = trackDurUnits(vSamples, vScale);
        long aDur = trackDurUnits(aSamples, sampleRate);
        long movieDur = Math.max(vDur * 1000 / vScale,
                aDur * 1000 / Math.max(1, sampleRate));
        ByteArrayOutputStream mv = new ByteArrayOutputStream();
        put32(mv, 0); put32(mv, 0); put32(mv, 1000);
        put32(mv, movieDur);
        put32(mv, 0x00010000); put16(mv, 0x0100); put16(mv, 0);
        put32(mv, 0); put32(mv, 0);
        int[] matrix = {0x00010000,0,0, 0,0x00010000,0, 0,0,0x40000000};
        for (int m : matrix) put32(mv, m);
        for (int i = 0; i < 6; i++) put32(mv, 0);
        put32(mv, 3);
        byte[] mvhd = fullBox("mvhd", 0, 0, mv.toByteArray());

        byte[] vTrak = buildTrak(1, true, vScale, vDur, width, height,
                videoSampleEntry(vMime, vCsd, width, height),
                vSamples, vChunkOffset);
        byte[] aTrak = buildTrak(2, false, sampleRate, aDur, 0, 0,
                audioSampleEntry(sampleRate, channels, aCsd),
                aSamples, aChunkOffset);
        return box("moov", cat(mvhd, vTrak, aTrak));
    }
    private static long trackDurUnits(List<RemuxSample> samples,
            int scale) {
        long first = Long.MAX_VALUE, last = Long.MIN_VALUE;
        for (RemuxSample s : samples) {
            first = Math.min(first, s.ptsUs);
            last = Math.max(last, s.ptsUs);
        }
        if (samples.size() < 2) return scale;
        long avg = (last - first) / (samples.size() - 1);
        return (last - first + avg) * scale / 1000000L;
    }
    private static byte[] videoSampleEntry(String mime, byte[] csd,
            int width, int height) {
        String codec = mime.contains("av01") ? "av01"
                : mime.contains("vp9") ? "vp09" : "vp08";
        String cfgType = codec.equals("av01") ? "av1C" : "vpcC";
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (int i = 0; i < 6; i++) o.write(0);
        put16(o, 1); // data ref idx
        put16(o, 0); put16(o, 0);
        for (int i = 0; i < 3; i++) put32(o, 0);
        put16(o, width); put16(o, height);
        put32(o, 0x00480000); put32(o, 0x00480000);
        put32(o, 0); put16(o, 1);
        for (int i = 0; i < 32; i++) o.write(0); // compressor name
        put16(o, 0x0018); put16(o, 0xffff);
        byte[] cfg = codec.equals("av01") ? box(cfgType, csd)
                : fullBox(cfgType, 1, 0, csd);
        return box(codec, cat(o.toByteArray(), cfg));
    }
    private static byte[] audioSampleEntry(int sampleRate,
            int channels, byte[] csd) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (int i = 0; i < 6; i++) o.write(0);
        put16(o, 1);
        put32(o, 0); put32(o, 0);
        put16(o, channels); put16(o, 16);
        put16(o, 0); put16(o, 0);
        put32(o, (long) sampleRate << 16);
        // esds: ES_Descriptor -> DecoderConfig (AAC) ->
        // DecoderSpecificInfo (AudioSpecificConfig) + SLConfig
        ByteArrayOutputStream dsi = new ByteArrayOutputStream();
        dsi.write(0x05); writeDescLen(dsi, csd.length);
        dsi.write(csd, 0, csd.length);
        ByteArrayOutputStream dc = new ByteArrayOutputStream();
        dc.write(0x40); dc.write(0x15);
        dc.write(0); dc.write(0); dc.write(0); // bufferSizeDB
        put32(dc, 0); put32(dc, 0); // max/avg bitrate
        dc.write(dsi.toByteArray(), 0, dsi.size());
        ByteArrayOutputStream es = new ByteArrayOutputStream();
        put16(es, 2); es.write(0);
        es.write(0x04); writeDescLen(es, dc.size());
        es.write(dc.toByteArray(), 0, dc.size());
        es.write(0x06); es.write(1); es.write(2);
        ByteArrayOutputStream esd = new ByteArrayOutputStream();
        esd.write(0x03); writeDescLen(esd, es.size());
        esd.write(es.toByteArray(), 0, es.size());
        return box("mp4a", cat(o.toByteArray(),
                fullBox("esds", 0, 0, esd.toByteArray())));
    }
    private static void writeDescLen(ByteArrayOutputStream o, int len) {
        if (len < 128) { o.write(len); return; }
        o.write(0x80 | (len >>> 7)); o.write(len & 0x7f);
    }
    private static byte[] buildTrak(int trackId, boolean video,
            int scale, long durUnits, int width, int height,
            byte[] sampleEntry, List<RemuxSample> samples,
            long chunkOffset) {
        long firstPts = Long.MAX_VALUE;
        for (RemuxSample s : samples) firstPts = Math.min(firstPts, s.ptsUs);
        // DTS: sorted PTS assigned in decode order.
        List<Long> sorted = new ArrayList<Long>();
        for (RemuxSample s : samples) sorted.add(s.ptsUs - firstPts);
        Collections.sort(sorted);
        long[] dts = new long[samples.size()];
        long[] ctts = new long[samples.size()];
        boolean hasCtts = false;
        for (int i = 0; i < samples.size(); i++) {
            dts[i] = sorted.get(i) * scale / 1000000L;
            long ptsU = (samples.get(i).ptsUs - firstPts)
                    * scale / 1000000L;
            ctts[i] = Math.max(0, ptsU - dts[i]);
            if (ctts[i] > 0) hasCtts = true;
        }
        // tkhd
        ByteArrayOutputStream tk = new ByteArrayOutputStream();
        put32(tk, 0); put32(tk, 0); put32(tk, trackId); put32(tk, 0);
        put32(tk, durUnits * 1000 / scale);
        put32(tk, 0); put32(tk, 0);
        put16(tk, 0); put16(tk, 0);
        put16(tk, video ? 0 : 0x0100); put16(tk, 0);
        int[] matrix = {0x00010000,0,0, 0,0x00010000,0, 0,0,0x40000000};
        for (int m : matrix) put32(tk, m);
        put32(tk, (long) width << 16); put32(tk, (long) height << 16);
        byte[] tkhd = fullBox("tkhd", 0, 3, tk.toByteArray());
        // mdhd
        ByteArrayOutputStream md = new ByteArrayOutputStream();
        put32(md, 0); put32(md, 0); put32(md, scale);
        put32(md, durUnits);
        put16(md, 0x55c4); put16(md, 0); // und
        byte[] mdhd = fullBox("mdhd", 0, 0, md.toByteArray());
        // hdlr
        ByteArrayOutputStream hd = new ByteArrayOutputStream();
        put32(hd, 0); putTag(hd, video ? "vide" : "soun");
        put32(hd, 0); put32(hd, 0); put32(hd, 0);
        byte[] name = (video ? "VideoHandle" : "SoundHandle")
                .getBytes();
        hd.write(name, 0, name.length); hd.write(0);
        byte[] hdlr = fullBox("hdlr", 0, 0, hd.toByteArray());
        // minf header
        byte[] mediaHeader;
        if (video) {
            ByteArrayOutputStream vm = new ByteArrayOutputStream();
            put16(vm, 0); put16(vm, 0); put16(vm, 0); put16(vm, 0);
            mediaHeader = fullBox("vmhd", 0, 1, vm.toByteArray());
        } else {
            ByteArrayOutputStream sm = new ByteArrayOutputStream();
            put16(sm, 0); put16(sm, 0);
            mediaHeader = fullBox("smhd", 0, 0, sm.toByteArray());
        }
        ByteArrayOutputStream url = new ByteArrayOutputStream();
        byte[] dref = fullBox("dref", 0, 0, cat(
                new byte[]{0,0,0,1}, fullBox("url ", 0, 1, new byte[0])));
        byte[] dinf = box("dinf", dref);
        // stsd
        ByteArrayOutputStream sd = new ByteArrayOutputStream();
        put32(sd, 1);
        byte[] stsd = fullBox("stsd", 0, 0,
                cat(sd.toByteArray(), sampleEntry));
        // stts (run-length of dts deltas)
        ByteArrayOutputStream tt = new ByteArrayOutputStream();
        List<long[]> runs = new ArrayList<long[]>();
        for (int i = 0; i < samples.size(); i++) {
            long delta = i + 1 < samples.size()
                    ? Math.max(1, dts[i + 1] - dts[i])
                    : Math.max(1, durUnits - dts[i]);
            if (!runs.isEmpty()
                    && runs.get(runs.size() - 1)[1] == delta) {
                runs.get(runs.size() - 1)[0]++;
            } else runs.add(new long[]{1, delta});
        }
        put32(tt, runs.size());
        for (long[] r : runs) { put32(tt, r[0]); put32(tt, r[1]); }
        byte[] stts = fullBox("stts", 0, 0, tt.toByteArray());
        byte[] cttsBox = new byte[0];
        if (hasCtts) {
            ByteArrayOutputStream ct = new ByteArrayOutputStream();
            List<long[]> cruns = new ArrayList<long[]>();
            for (long c : ctts) {
                if (!cruns.isEmpty()
                        && cruns.get(cruns.size() - 1)[1] == c) {
                    cruns.get(cruns.size() - 1)[0]++;
                } else cruns.add(new long[]{1, c});
            }
            put32(ct, cruns.size());
            for (long[] r : cruns) { put32(ct, r[0]); put32(ct, r[1]); }
            cttsBox = fullBox("ctts", 0, 0, ct.toByteArray());
        }
        // stss
        byte[] stss = new byte[0];
        List<Integer> syncs = new ArrayList<Integer>();
        for (int i = 0; i < samples.size(); i++) {
            if (samples.get(i).sync) syncs.add(i + 1);
        }
        if (video && !syncs.isEmpty()
                && syncs.size() < samples.size()) {
            ByteArrayOutputStream ss = new ByteArrayOutputStream();
            put32(ss, syncs.size());
            for (int sIdx : syncs) put32(ss, sIdx);
            stss = fullBox("stss", 0, 0, ss.toByteArray());
        }
        // stsc / stsz / stco64
        ByteArrayOutputStream sc = new ByteArrayOutputStream();
        put32(sc, 1); put32(sc, 1); put32(sc, samples.size());
        put32(sc, 1);
        byte[] stsc = fullBox("stsc", 0, 0, sc.toByteArray());
        ByteArrayOutputStream sz = new ByteArrayOutputStream();
        put32(sz, 0); put32(sz, samples.size());
        for (RemuxSample s : samples) put32(sz, s.size);
        byte[] stsz = fullBox("stsz", 0, 0, sz.toByteArray());
        ByteArrayOutputStream co = new ByteArrayOutputStream();
        put32(co, 1); put32(co, chunkOffset >>> 32);
        put32(co, chunkOffset & 0xffffffffL);
        byte[] stco = fullBox("co64", 0, 0, co.toByteArray());
        byte[] stbl = box("stbl",
                cat(stsd, stts, cttsBox, stss, stsc, stsz, stco));
        byte[] minf = box("minf", cat(mediaHeader, dinf, stbl));
        byte[] mdia = box("mdia", cat(mdhd, hdlr, minf));
        return box("trak", cat(tkhd, mdia));
    }
}
