package com.zen.douyinaudio;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.Image;
import android.media.MediaCodecList;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

// Facebook save pipeline (1.5-test4), clean-room own code reusing
// this module's own verified Instagram pipeline patterns: DASH
// split-rendition mux (AVC first), progressive fallback, adaptive
// loudness (shared Loudness, 0.89 ceiling, never skip, original
// fallback on any failure), track/duration/size validation before
// MediaStore insert. Video samples are copied, never re-encoded,
// so the saved file is watermark-free at source quality.
final class FacebookSave {
    interface Diag { void log(String line); }
    interface Progress { void note(String text); }
    static Diag Diag;
    static Progress Progress;

    private static final String REL_DIR = "Movies/Facebook";
    private static final String REL_DIR_AUDIO = "Music/Facebook";

    // Audio binding (test6): the frozen cluster contains preloads
    // of other media, so smallest-audio-first串台 (diag 2026-12-10:
    // video combined dur=12399, audio picked dur=15487). Remember
    // the last saved video's identity/duration + its frozen URL set;
    // audio from an overlapping cluster must match it, preferring
    // extraction from a combined candidate. Ambiguous -> refuse.
    private static List<String> currentUrls;
    private static long[] currentAges;
    private static int[] currentHits;
    private static long[] currentSpans;
    private static float targetAspect = -1;
    private static float targetTapYFrac = -1;
    private static int[] targetFrame;
    private static int targetFrameW, targetFrameH;
    private static int[] targetFrame2;
    private static int boundCodecW, boundCodecH;
    private static String boundIdentity;
    private static volatile boolean efgKeysLogged;
    private static List<String> lastVideoUrls;
    private static long lastVideoDur = -1;
    private static String lastVideoIdentity;

    private static String identityOf(String url) {
        try {
            int q = url.indexOf('?');
            if (q > 0) {
                for (String pair : url.substring(q + 1).split("&")) {
                    int eq = pair.indexOf('=');
                    if (eq > 0 && "efg".equals(pair.substring(0, eq))) {
                        String json = decodeEfg(pair.substring(eq + 1));
                        if (json == null) continue;
                        if (!efgKeysLogged) {
                            efgKeysLogged = true;
                            java.util.regex.Matcher km =
                                    java.util.regex.Pattern
                                    .compile("\"([a-zA-Z0-9_]+)\"\\s*:")
                                    .matcher(json);
                            StringBuilder kb = new StringBuilder();
                            while (km.find()) {
                                if (kb.length() > 0) kb.append(',');
                                kb.append(km.group(1));
                            }
                            Diag.log("efg keys=" + kb);
                        }
                        // 1.5-test5: efg keys (diag 06:28) carry
                        // video_id + xpv_asset_id. Group strictly
                        // by video_id wherever it sits in the JSON
                        // (old leftmost alternation could bind a
                        // different id field first); xpv_asset_id
                        // is the fallback namespace, legacy last.
                        String vid = efgField(json, "video_id");
                        if (vid != null) return "vid:" + vid;
                        String asset = efgField(json, "xpv_asset_id");
                        if (asset != null) return "asset:" + asset;
                        java.util.regex.Matcher m = java.util.regex.Pattern
                                .compile("\"(?:media_id|asset_id|content_id|fbid|id)\"\\s*:\\s*\"?(\\d{5,})")
                                .matcher(json);
                        if (m.find()) return "id:" + m.group(1);
                    }
                }
            }
            String path = q > 0 ? url.substring(0, q) : url;
            int cut = path.lastIndexOf('/');
            String base = cut >= 0 ? path.substring(cut + 1) : path;
            int dot = base.lastIndexOf('.');
            if (dot > 0) base = base.substring(0, dot);
            return "file:" + base;
        } catch (Throwable t) {
            return "file:unknown";
        }
    }

    private static String efgField(String json, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"" + key + "\"\\s*:\\s*\"?(\\d{5,})")
                .matcher(json);
        return m.find() ? m.group(1) : null;
    }

    // efg may be url-safe base64 without padding; DEFAULT decode
    // silently failing made every identity file:<name>, so no
    // rendition ever grouped with its audio mate (test7 diag).
    private static String decodeEfg(String value) {
        try {
            String raw = URLDecoder.decode(value, "UTF-8").trim();
            int pad = (4 - raw.length() % 4) % 4;
            for (int i = 0; i < pad; i++) raw += "=";
            try {
                return new String(Base64.decode(raw,
                        Base64.URL_SAFE), "UTF-8");
            } catch (Throwable t) {
                return new String(Base64.decode(raw,
                        Base64.DEFAULT), "UTF-8");
            }
        } catch (Throwable t) {
            return null;
        }
    }
    private static String efgJson(String url) {
        try {
            int q = url.indexOf('?');
            if (q < 0) return null;
            for (String pair : url.substring(q + 1).split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0 && "efg".equals(pair.substring(0, eq))) {
                    return decodeEfg(pair.substring(eq + 1));
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }
    private static long efgDurationMs(String url) {
        String json = efgJson(url);
        if (json == null) return -1;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"duration(?:_s|_sec|_seconds)?\"\\s*:\\s*([0-9]+(?:\\.[0-9]+)?)")
                .matcher(json);
        if (!m.find()) return -1;
        try {
            double sec = Double.parseDouble(m.group(1));
            return sec > 0 ? Math.round(sec * 1000) : -1;
        } catch (Throwable t) { return -1; }
    }

    private static String identityTag(String identity) {
        return identity == null ? "none"
                : Integer.toHexString(identity.hashCode());
    }

    private static void recordVideo(String url, long dur, String via) {
        lastVideoUrls = currentUrls == null ? null
                : new ArrayList<String>(currentUrls);
        lastVideoDur = dur;
        lastVideoIdentity = url == null ? null : identityOf(url);
        Diag.log("video identity bound via=" + via + " dur=" + dur
                + " identity=" + identityTag(lastVideoIdentity));
    }

    private static boolean clusterOverlapsLastVideo(List<String> urls) {
        if (lastVideoUrls == null || lastVideoUrls.isEmpty()
                || urls == null || urls.isEmpty()) return false;
        java.util.Set<String> last =
                new java.util.HashSet<String>(lastVideoUrls);
        int common = 0;
        for (String u : urls) if (last.contains(u)) common++;
        int need = Math.max(1,
                Math.min(urls.size(), lastVideoUrls.size()) / 2);
        return common >= need;
    }

    private static boolean durationsTightMatch(long a, long b) {
        if (a <= 0 || b <= 0) return false;
        return Math.abs(a - b) <= Math.max(1000, Math.max(a, b) / 20);
    }


    // ---- overall monotonic progress (test7): one 0-99 scale for
    // probe/download/loudness/mux, never resets per candidate,
    // ETA omitted when it would be absurd.
    private static volatile int progFloor;
    private static volatile long progLastUi;
    private static void beginProgress() {
        progFloor = 0; progLastUi = 0;
        noteOverall(1, "Zen：准备保存", -1);
    }
    private static synchronized void noteOverall(int pct, String label,
            long etaSec) {
        if (pct < progFloor) pct = progFloor;
        if (pct > 99) pct = 99;
        long now = System.currentTimeMillis();
        if (pct == progFloor && now - progLastUi < 250) return;
        progFloor = pct; progLastUi = now;
        String text = label + " " + pct + "%";
        if (etaSec > 0 && etaSec <= 600) {
            text += " · 还剩约" + etaSec + "秒";
        }
        if (Progress != null) Progress.note(text);
    }

    static final class Cand {
        String url, identity, codecV, codecA;
        long size = -1, dur = -1, movieTimescale = -1;
        long ageMs = -1, spanMs = 0;
        int width, height, order, hits = 1;
        boolean hasV, hasA, probed, rangeOk;
        long area() { return (long) width * height; }
    }

    private static String https(String url) {
        return url.startsWith("http://")
                ? "https://" + url.substring(7) : url;
    }
    private static HttpURLConnection open(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection)
                new URL(https(url)).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(12000);
        c.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36");
        c.setRequestProperty("Accept-Encoding", "identity");
        return c;
    }

    private static final class RangeResult {
        byte[] data; long total = -1; boolean rangeOk;
    }
    // Fetch at most [start,end] bytes; never a full download even
    // if the CDN ignores Range (reads only the wanted prefix).
    private static RangeResult rangeGet(String url, long start, long end)
            throws Exception {
        HttpURLConnection c = open(url);
        c.setRequestProperty("Range", "bytes=" + start + "-" + end);
        int code = c.getResponseCode();
        if (code != 200 && code != 206) {
            c.disconnect();
            throw new Exception("http " + code);
        }
        RangeResult r = new RangeResult();
        r.rangeOk = code == 206;
        String cr = c.getHeaderField("Content-Range");
        if (cr != null) {
            int slash = cr.lastIndexOf('/');
            if (slash > 0) {
                try { r.total = Long.parseLong(cr.substring(slash + 1).trim()); }
                catch (Throwable ignored) {}
            }
        }
        if (r.total <= 0 && code == 200) r.total = c.getContentLengthLong();
        int want = (int) Math.min(end - start + 1, 8L * 1024 * 1024);
        ByteArrayOutputStream bos = new ByteArrayOutputStream(
                Math.min(want, 262144));
        InputStream in = c.getInputStream();
        byte[] buf = new byte[65536];
        int got = 0, n;
        while (got < want && (n = in.read(buf, 0,
                Math.min(buf.length, want - got))) > 0) {
            bos.write(buf, 0, n); got += n;
        }
        try { in.close(); } catch (Throwable ignored) {}
        c.disconnect();
        r.data = bos.toByteArray();
        return r;
    }

    private static long u32(byte[] b, int o) {
        if (o + 4 > b.length) return -1;
        return ((b[o] & 0xffL) << 24) | ((b[o + 1] & 0xffL) << 16)
                | ((b[o + 2] & 0xffL) << 8) | (b[o + 3] & 0xffL);
    }
    private static long u64(byte[] b, int o) {
        long hi = u32(b, o), lo = u32(b, o + 4);
        return hi < 0 || lo < 0 ? -1 : (hi << 32) | lo;
    }
    private static String boxType(byte[] b, int o) {
        if (o + 8 > b.length) return "";
        return new String(b, o + 4, 4, java.nio.charset.StandardCharsets.US_ASCII);
    }
    private static long boxSize(byte[] b, int o, int limit) {
        long sz = u32(b, o);
        if (sz == 1) sz = u64(b, o + 8);
        if (sz == 0) sz = limit - o;
        return sz;
    }
    private static long mvhdDurationMs(byte[] b, int content, int end) {
        if (content + 4 > end) return -1;
        int ver = b[content] & 0xff;
        long timescale, dur;
        if (ver == 1) {
            timescale = u32(b, content + 20);
            dur = u64(b, content + 24);
        } else {
            timescale = u32(b, content + 12);
            dur = u32(b, content + 16);
        }
        if (timescale <= 0 || dur <= 0) return -1;
        return dur * 1000 / timescale;
    }
    private static void parseMoov(byte[] b, int start, int end, Cand c,
            String[] trackKind) {
        int o = start;
        while (o + 8 <= end && o + 8 <= b.length) {
            long sz = boxSize(b, o, end);
            if (sz < 8) break;
            int boxEnd = (int) Math.min(end, o + sz);
            String type = boxType(b, o);
            int hdr = u32(b, o) == 1 ? 16 : 8;
            int content = o + hdr;
            if ("moov".equals(type) || "mdia".equals(type)
                    || "minf".equals(type) || "stbl".equals(type)
                    || "edts".equals(type) || "mvex".equals(type)) {
                parseMoov(b, content, boxEnd, c, trackKind);
            } else if ("trak".equals(type)) {
                String[] kind = new String[1];
                parseMoov(b, content, boxEnd, c, kind);
            } else if ("mvhd".equals(type) || "mdhd".equals(type)) {
                long d = mvhdDurationMs(b, content, boxEnd);
                if (d > c.dur) c.dur = d;
                if ("mvhd".equals(type)) {
                    int ver = content < boxEnd ? b[content] & 0xff : 0;
                    long ts = u32(b, content + (ver == 1 ? 20 : 12));
                    if (ts > 0) c.movieTimescale = ts;
                }
            } else if ("mehd".equals(type) && content + 4 <= boxEnd) {
                // Fragmented MP4: mvhd/mdhd duration is 0, the real
                // duration lives in mehd (movie timescale units).
                int ver = b[content] & 0xff;
                long fd = ver == 1 ? u64(b, content + 4)
                        : u32(b, content + 4);
                if (fd > 0 && c.movieTimescale > 0) {
                    long d = fd * 1000 / c.movieTimescale;
                    if (d > c.dur) c.dur = d;
                }
            } else if ("hdlr".equals(type) && content + 12 <= boxEnd) {
                String h = new String(b, content + 8, 4,
                        java.nio.charset.StandardCharsets.US_ASCII);
                if (trackKind != null) trackKind[0] = h;
                if ("vide".equals(h)) c.hasV = true;
                if ("soun".equals(h)) c.hasA = true;
            } else if ("tkhd".equals(type) && boxEnd - 8 >= content) {
                int w = (int) (u32(b, boxEnd - 8) >> 16);
                int h = (int) (u32(b, boxEnd - 4) >> 16);
                if (w > 0 && h > 0 && (long) w * h > c.area()) {
                    c.width = w; c.height = h;
                }
            } else if ("stsd".equals(type) && content + 16 <= boxEnd) {
                int entry = content + 8;
                String codec = boxType(b, entry);
                if (trackKind != null && "vide".equals(trackKind[0])) {
                    c.hasV = true; c.codecV = codec;
                } else if (trackKind != null
                        && "soun".equals(trackKind[0])) {
                    c.hasA = true; c.codecA = codec;
                } else if (codec.startsWith("avc") || codec.startsWith("hev")
                        || codec.startsWith("hvc") || codec.startsWith("av01")
                        || codec.startsWith("vp09") || codec.startsWith("vp08")
                        || codec.startsWith("mp4v")) {
                    c.hasV = true; c.codecV = codec;
                } else if (codec.startsWith("mp4a")) {
                    c.hasA = true; c.codecA = codec;
                }
            }
            if (sz > Integer.MAX_VALUE) break;
            o += (int) sz;
        }
    }
    private static void parseSidx(byte[] b, int start, int end, Cand c) {
        int content = start + (u32(b, start) == 1 ? 16 : 8);
        if (content + 12 > end) return;
        int ver = b[content] & 0xff;
        long timescale = u32(b, content + 8);
        int o = content + 12 + (ver == 1 ? 16 : 8);
        if (timescale <= 0 || o + 4 > end) return;
        int count = ((b[o + 2] & 0xff) << 8) | (b[o + 3] & 0xff);
        o += 4;
        long total = 0;
        for (int i = 0; i < count && o + 12 <= end; i++, o += 12) {
            total += u32(b, o + 4);
        }
        if (total > 0) {
            long d = total * 1000 / timescale;
            if (d > c.dur) c.dur = d;
        }
    }
    // Top-level scan: parse moov and the following sidx (fMP4
    // mvhd duration is 0; stopping at moov gave dur=-1 for every
    // candidate in test7, so grouping/mate matching all failed).
    private static boolean parseHeadForMoov(byte[] b, Cand c) {
        int o = 0;
        boolean sawMoov = false;
        while (o + 8 <= b.length) {
            long sz = boxSize(b, o, b.length);
            String type = boxType(b, o);
            if (sz < 8) break;
            int end = (int) Math.min(b.length, o + sz);
            if ("moov".equals(type)) {
                sawMoov = true;
                parseMoov(b, o, end, c, null);
            } else if ("sidx".equals(type)) {
                parseSidx(b, o, end, c);
            } else if ("mdat".equals(type) || "moof".equals(type)) {
                break;
            }
            if (o + sz > b.length) break;
            o += (int) sz;
        }
        return sawMoov && (c.hasV || c.hasA);
    }
    private static long moovOffsetInHead(byte[] b) {
        int o = 0;
        while (o + 8 <= b.length) {
            long sz = boxSize(b, o, Integer.MAX_VALUE);
            String type = boxType(b, o);
            if ("moov".equals(type)) return o;
            if (sz < 8) return -1;
            // mdat header seen: moov (if after) starts at o+sz.
            if ("mdat".equals(type)) return o + sz;
            if (o + sz > b.length) return -1;
            o += (int) sz;
        }
        return -1;
    }
    private static Cand probeOne(String url) {
        Cand c = new Cand();
        c.url = url;
        c.identity = identityOf(url);
        try {
            RangeResult head = rangeGet(url, 0, 131071);
            c.size = head.total;
            c.rangeOk = head.rangeOk;
            if (head.data.length < 12 || head.data[4] != 'f'
                    || head.data[5] != 't' || head.data[6] != 'y'
                    || head.data[7] != 'p') {
                return c;
            }
            if (parseHeadForMoov(head.data, c)) {
                if (c.dur <= 0) c.dur = efgDurationMs(url);
                c.probed = true; return c;
            }
            long off = moovOffsetInHead(head.data);
            if (off > 0 && (c.size <= 0 || off < c.size)) {
                long end = off + 4L * 1024 * 1024 - 1;
                if (c.size > 0) end = Math.min(end, c.size - 1);
                RangeResult moov = rangeGet(url, off, end);
                if (moov.total > 0) c.size = moov.total;
                if (parseHeadForMoov(moov.data, c)) {
                    if (c.dur <= 0) c.dur = efgDurationMs(url);
                    c.probed = true; return c;
                }
                // moov may start inside the fetched window.
                for (int i = 0; i + 8 < moov.data.length; i++) {
                    if (moov.data[i + 4] == 'm' && moov.data[i + 5] == 'o'
                            && moov.data[i + 6] == 'o'
                            && moov.data[i + 7] == 'v') {
                        parseMoov(moov.data, i, moov.data.length, c, null);
                        if (c.hasV || c.hasA) { c.probed = true; return c; }
                        break;
                    }
                }
            }
            if (c.size > 2L * 1024 * 1024) {
                RangeResult tail = rangeGet(url,
                        c.size - 2L * 1024 * 1024, c.size - 1);
                for (int i = 0; i + 8 < tail.data.length; i++) {
                    if (tail.data[i + 4] == 'm' && tail.data[i + 5] == 'o'
                            && tail.data[i + 6] == 'o'
                            && tail.data[i + 7] == 'v'
                            && u32(tail.data, i) >= 8) {
                        parseMoov(tail.data, i, tail.data.length, c, null);
                        if (c.hasV || c.hasA) { c.probed = true; return c; }
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            Diag.log("probe failed identity=" + identityTag(c.identity)
                    + " err=" + t);
        }
        return c;
    }
    // Parallel metadata probe: replaces sequential HEADs (20s for
    // 63 candidates in diag) + full candidate downloads.
    private static List<Cand> probeAll(List<String> urls) {
        final Cand[] slots = new Cand[urls.size()];
        final List<Cand> out = Collections.synchronizedList(
                new ArrayList<Cand>());
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(12);
        List<java.util.concurrent.Future<?>> futs =
                new ArrayList<java.util.concurrent.Future<?>>();
        final java.util.concurrent.atomic.AtomicInteger done =
                new java.util.concurrent.atomic.AtomicInteger();
        for (int idx = 0; idx < urls.size(); idx++) {
            final String u = urls.get(idx);
            final int slot = idx;
            futs.add(pool.submit(new Runnable() {
                public void run() {
                    Cand c = probeOne(u);
                    c.order = slot;
                    slots[slot] = c;
                    out.add(c);
                    int d = done.incrementAndGet();
                    noteOverall(2 + 3 * d / Math.max(1, urls.size()),
                            "Zen：识别视频", -1);
                }
            }));
        }
        pool.shutdown();
        try {
            if (!pool.awaitTermination(20,
                    java.util.concurrent.TimeUnit.SECONDS)) {
                pool.shutdownNow();
                Diag.log("probe deadline, using " + out.size()
                        + "/" + urls.size());
            }
        } catch (InterruptedException e) {
            pool.shutdownNow();
        }
        List<Cand> ordered = new ArrayList<Cand>();
        for (Cand c : slots) if (c != null) ordered.add(c);
        return ordered.isEmpty() ? new ArrayList<Cand>(out) : ordered;
    }


    // test9 deep probe: when the 128KB head probe finds no muxable
    // video (diag 05:40: 60/60 probed, all av01/unknown), scan a
    // larger head + tail window for stsd codec signatures before
    // giving up on avc/hevc. Bounded + parallel, only on demand.
    private static void scanSignatures(byte[] b, Cand c) {
        String[] vcodecs = {"avc1", "avc3", "hev1", "hvc1",
                "av01", "vp09", "vp08", "mp4v"};
        for (int i = 4; i + 4 <= b.length; i++) {
            long sz = u32(b, i - 4);
            if (sz < 8 || sz > 16L * 1024 * 1024) continue;
            String t = new String(b, i, 4,
                    java.nio.charset.StandardCharsets.US_ASCII);
            for (String vc : vcodecs) {
                if (vc.equals(t)) {
                    c.hasV = true;
                    // Prefer a muxable codec if several signatures
                    // appear (false positive in mdat data).
                    if (c.codecV == null
                            || (codecRankStr(c.codecV) >= 9
                            && codecRankStr(vc) < 9)) c.codecV = vc;
                }
            }
            if ("mp4a".equals(t)) { c.hasA = true; c.codecA = t; }
        }
    }
    private static String codecSummary(List<Cand> cands) {
        int avc = 0, hevc = 0, av01 = 0, vp = 0, unkV = 0, audio = 0;
        for (Cand c : cands) {
            if (c.hasA && !c.hasV) audio++;
            if (!c.hasV) continue;
            int r = codecRankStr(c.codecV);
            if (r == 0) avc++;
            else if (r == 1) hevc++;
            else if (c.codecV != null && c.codecV.startsWith("av01")) av01++;
            else if (r >= 9) vp++;
            else unkV++;
        }
        return "avc=" + avc + " hevc=" + hevc + " av01=" + av01
                + " vp=" + vp + " unkV=" + unkV + " audioOnly=" + audio;
    }
    private static void deepProbe(List<Cand> cands) {
        deepProbe(cands, null);
    }
    private static void deepProbe(List<Cand> cands,
            String onlyIdentity) {
        final List<Cand> todo = new ArrayList<Cand>();
        for (Cand c : cands) {
            if (onlyIdentity != null
                    && !onlyIdentity.equals(c.identity)) continue;
            if (!c.probed || c.codecV == null) todo.add(c);
        }
        if (todo.isEmpty()) return;
        Diag.log("deep probe " + todo.size() + " unknown candidates");
        noteOverall(6, "Zen：深度识别", -1);
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(8);
        final java.util.concurrent.atomic.AtomicInteger done =
                new java.util.concurrent.atomic.AtomicInteger();
        for (final Cand c : todo) {
            pool.submit(new Runnable() {
                public void run() {
                    try {
                        RangeResult head = rangeGet(c.url, 0,
                                1024 * 1024 - 1);
                        if (head.total > 0) c.size = head.total;
                        c.rangeOk = head.rangeOk;
                        parseHeadForMoov(head.data, c);
                        scanSignatures(head.data, c);
                        if (!c.hasV && c.size > 1024 * 1024) {
                            RangeResult tail = rangeGet(c.url,
                                    c.size - 1024 * 1024, c.size - 1);
                            scanSignatures(tail.data, c);
                        }
                        if (c.dur <= 0) c.dur = efgDurationMs(c.url);
                        if (c.hasV || c.hasA) c.probed = true;
                    } catch (Throwable t) {
                        Diag.log("deep probe failed identity="
                                + identityTag(c.identity) + " err=" + t);
                    }
                    int d = done.incrementAndGet();
                    noteOverall(6 + 4 * d / Math.max(1, todo.size()),
                            "Zen：深度识别", -1);
                }
            });
        }
        pool.shutdown();
        try {
            if (!pool.awaitTermination(25,
                    java.util.concurrent.TimeUnit.SECONDS)) {
                pool.shutdownNow();
                Diag.log("deep probe deadline");
            }
        } catch (InterruptedException e) { pool.shutdownNow(); }
        Diag.log("deep probe done " + codecSummary(cands));
    }

    static final class DlTracker {
        final long total; final long t0 = System.currentTimeMillis();
        final java.util.concurrent.atomic.AtomicLong done =
                new java.util.concurrent.atomic.AtomicLong();
        DlTracker(long total) { this.total = Math.max(1, total); }
        void add(long n) {
            long d = done.addAndGet(n);
            int pct = 5 + (int) Math.min(65, 65 * d / total);
            double sec = (System.currentTimeMillis() - t0) / 1000.0;
            long eta = -1;
            if (sec > 1.0 && d > 0 && d < total) {
                eta = Math.round((total - d) / (d / sec));
            }
            noteOverall(pct, "Zen：下载", eta);
        }
    }
    // Multi-range download for large files (4 connections), single
    // stream otherwise / when Range is not honoured.
    private static void downloadFast(Cand c, File out, DlTracker tr)
            throws Exception {
        if (c.size >= 8L * 1024 * 1024 && c.rangeOk) {
            try {
                downloadRanges(c, out, tr, 4);
                return;
            } catch (Exception e) {
                Diag.log("range download failed, single stream: " + e);
                if (tr != null) tr.done.addAndGet(-tr.done.get());
            }
        }
        downloadSingle(c.url, out, tr);
    }
    private static void downloadRanges(final Cand c, File out,
            final DlTracker tr, int parts) throws Exception {
        final RandomAccessFile raf = new RandomAccessFile(out, "rw");
        raf.setLength(c.size);
        final java.nio.channels.FileChannel ch = raf.getChannel();
        final Exception[] err = new Exception[1];
        Thread[] ts = new Thread[parts];
        long chunk = (c.size + parts - 1) / parts;
        for (int i = 0; i < parts; i++) {
            final long start = i * chunk;
            final long end = Math.min(c.size - 1, start + chunk - 1);
            ts[i] = new Thread(new Runnable() {
                public void run() {
                    try {
                        HttpURLConnection conn = open(c.url);
                        conn.setRequestProperty("Range",
                                "bytes=" + start + "-" + end);
                        int code = conn.getResponseCode();
                        if (code != 206) {
                            throw new Exception("range http " + code);
                        }
                        InputStream in = conn.getInputStream();
                        byte[] buf = new byte[262144];
                        long pos = start;
                        int n;
                        while (pos <= end && (n = in.read(buf, 0,
                                (int) Math.min(buf.length,
                                        end - pos + 1))) > 0) {
                            ByteBuffer bb = ByteBuffer.wrap(buf, 0, n);
                            while (bb.hasRemaining()) {
                                pos += ch.write(bb, pos);
                            }
                            if (tr != null) tr.add(n);
                        }
                        in.close(); conn.disconnect();
                        if (pos != end + 1) {
                            throw new Exception("range short " + pos
                                    + "/" + (end + 1));
                        }
                    } catch (Exception e) {
                        synchronized (err) { if (err[0] == null) err[0] = e; }
                    }
                }
            }, "zen-fb-range-" + i);
            ts[i].start();
        }
        for (Thread t : ts) t.join();
        ch.close(); raf.close();
        if (err[0] != null) throw err[0];
        if (out.length() != c.size) {
            throw new Exception("range size " + out.length()
                    + "/" + c.size);
        }
    }
    private static void downloadSingle(String url, File out, DlTracker tr)
            throws Exception {
        HttpURLConnection conn = open(url);
        int code = conn.getResponseCode();
        if (code != 200 && code != 206) {
            throw new Exception("http " + code);
        }
        long expected = conn.getContentLengthLong();
        InputStream in = conn.getInputStream();
        BufferedOutputStream fos = new BufferedOutputStream(
                new FileOutputStream(out), 262144);
        byte[] buf = new byte[262144];
        long total = 0; int n;
        while ((n = in.read(buf)) > 0) {
            fos.write(buf, 0, n); total += n;
            if (total > 500L * 1024 * 1024) {
                fos.close(); in.close();
                throw new Exception("file too large");
            }
            if (tr != null) tr.add(n);
        }
        fos.close(); in.close(); conn.disconnect();
        if (total == 0) throw new Exception("empty download");
        if (expected > 0 && total != expected) {
            throw new Exception("truncated " + total + "/" + expected);
        }
    }
    private static Cand candOf(String url, long size) {
        Cand c = new Cand();
        c.url = url; c.size = size; c.identity = identityOf(url);
        return c;
    }

    private FacebookSave() {}

    static final class DashRep {
        String url, mime, codecs;
        long bandwidth;
        int width, height;
    }
    static final class DashSelection {
        DashRep video, audio;
        List<DashRep> videos = new ArrayList<DashRep>();
        int total, videoCount, audioCount;
    }

    // Entry: frozen candidate URLs (one capture cluster only).
    static void save(Context ctx, List<String> urls, long[] ages,
            int[] hits, long[] spans, float aspect, float tapYFrac,
            int[] frame, int frameW, int frameH, String boundUrl,
            int[] frame2, int codecW, int codecH,
            boolean video) throws Exception {
        if (ctx == null) throw new Exception("no app context");
        if (urls == null || urls.isEmpty()) {
            throw new Exception("no captured media");
        }
        currentUrls = new ArrayList<String>(urls);
        currentAges = ages;
        currentHits = hits;
        currentSpans = spans;
        targetAspect = aspect;
        targetTapYFrac = tapYFrac;
        targetFrame = frame; targetFrameW = frameW;
        targetFrameH = frameH;
        targetFrame2 = frame2;
        boundCodecW = codecW; boundCodecH = codecH;
        if (codecW > 0) {
            Diag.log("codec-bound dims=" + codecW + "x" + codecH);
        }
        boundIdentity = boundUrl == null ? null : identityOf(boundUrl);
        if (boundIdentity != null) {
            Diag.log("player-bound identity="
                    + identityTag(boundIdentity));
        }
        beginProgress();
        DashSelection dashTranscodeSel = null;
        // DASH manifest URL first when present: split renditions
        // carry best quality; progressive may be video-only.
        // Newest manifest first: urls are oldest->newest capture
        // order; the first (oldest) manifest is a preload.
        for (int ui = urls.size() - 1; ui >= 0; ui--) {
            String u = urls.get(ui);
            String low = u.toLowerCase(Locale.US);
            if (low.contains(".mpd")) {
                try {
                    String xml = downloadText(u);
                    if (xml != null && xml.contains("<MPD")) {
                        DashSelection sel = parseDash(xml);
                        if (video && sel.video != null && sel.audio != null) {
                            boolean dashMuxable = false;
                            for (DashRep r : sel.videos) {
                                if (codecRank(r) <= 1) {
                                    dashMuxable = true; break;
                                }
                            }
                            if (!dashMuxable) {
                                // AV1-only manifest: progressive
                                // same-video AVC/HEVC may exist;
                                // transcode is last resort only.
                                if (dashTranscodeSel == null) {
                                    dashTranscodeSel = sel;
                                }
                                Diag.log("dash av1-only, "
                                        + "try progressive muxable first");
                                continue;
                            }
                            saveDashVideo(ctx, sel);
                            Diag.log("saved video=true via dash-manifest");
                            return;
                        }
                        if (!video && sel.audio != null) {
                            saveDashAudio(ctx, sel);
                            Diag.log("saved video=false via dash-manifest");
                            return;
                        }
                    }
                } catch (Throwable t) {
                    Diag.log("dash manifest failed, progressive fallback: " + t);
                }
            }
        }
        try {
            saveCandidates(ctx, urls, video);
        } catch (Exception e) {
            if (video && dashTranscodeSel != null) {
                Diag.log("progressive failed, dash transcode "
                        + "last resort: " + e);
                saveDashVideo(ctx, dashTranscodeSel);
                Diag.log("saved video=true via dash-transcode");
                return;
            }
            throw e;
        }
    }

    private static String downloadText(String url) throws Exception {
        String u = url.startsWith("http://")
                ? "https://" + url.substring(7) : url;
        HttpURLConnection conn =
                (HttpURLConnection) new URL(u).openConnection();
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(20000);
        conn.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36");
        if (conn.getResponseCode() != 200) {
            throw new Exception("http " + conn.getResponseCode());
        }
        BufferedReader br = new BufferedReader(new InputStreamReader(
                conn.getInputStream(), "UTF-8"));
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[16384];
        int n;
        while ((n = br.read(buf)) > 0) {
            sb.append(buf, 0, n);
            if (sb.length() > 4 * 1024 * 1024) break;
        }
        br.close();
        return sb.toString();
    }

    // test7: probe metadata (range/moov) for all candidates in
    // parallel, group by identity, download ONLY the chosen pair
    // (in parallel, multi-range for large video). No sequential
    // full downloads of preload candidates, no loop after mux
    // failure: at most 3 renditions of the SAME media, then fail.
    private static int codecRankStr(String codec) {
        if (codec == null) return 2;
        if (codec.startsWith("avc")) return 0;
        if (codec.startsWith("hev") || codec.startsWith("hvc")) return 1;
        if (codec.startsWith("av01") || codec.startsWith("vp09")
                || codec.startsWith("vp08")) return 9;
        return 2;
    }
    private static boolean sameGroup(Cand target, Cand c) {
        if (target == c || target.url.equals(c.url)) return true;
        boolean tId = isId(target.identity);
        boolean cId = isId(c.identity);
        if (tId && cId) return target.identity.equals(c.identity);
        return durationsTightMatch(target.dur, c.dur);
    }
    private static boolean isId(String identity) {
        return identity != null && (identity.startsWith("vid:")
                || identity.startsWith("asset:")
                || identity.startsWith("id:"));
    }
    // Audio mate must be the SAME media: identical efg id when
    // both sides carry one; a duration-only mate (diag test9:
    // video id d4802760, audio dur 14978 vs 15554 from another
    // identity) is accepted only when no other audio-only group
    // shares that duration, i.e. it cannot be a different video.
    private static boolean strictMate(Cand target, Cand c,
            List<Cand> all) {
        if (c == null || !c.hasA || c.hasV) return false;
        if (isId(target.identity) && isId(c.identity)) {
            return target.identity.equals(c.identity)
                    && durationsTightMatch(c.dur, target.dur);
        }
        if (!durationsTightMatch(c.dur, target.dur)) return false;
        for (Cand o : all) {
            if (o == c || !o.probed || !o.hasA || o.hasV) continue;
            if (o.identity != null && o.identity.equals(c.identity)) {
                continue;
            }
            if (durationsTightMatch(o.dur, target.dur)) return false;
        }
        return true;
    }
    private static final class Group {
        String key;
        Cand bestMuxable, bestAny, audioMate;
        boolean combined;
        long dur = -1, minAge = Long.MAX_VALUE;
        int maxOrder = -1, maxHits = 0;
        int candCount = 0, recentCount = 0, sumHits = 0;
        long maxSpan = 0; int sustainedHits = 0;
        java.util.Set<String> memberUrls =
                new java.util.HashSet<String>();
        double score, recencyScore, aspectScore, sustainedScore;
        boolean playerBound;
        boolean codecBound;
    }
    // Score identity groups by menu/post binding signals instead
    // of largest-file-wins (test9 nested share: upper video was
    // largest, lower shared-page video was wanted). Signals:
    // completeness, capture recency/order, repeat hits (playing
    // video re-parses its URL), capture age, surface aspect.
    private static List<Group> scoreGroups(List<Cand> cands) {
        java.util.Map<String, Group> map =
                new java.util.LinkedHashMap<String, Group>();
        int maxOrd = 1;
        for (Cand c : cands) if (c.order > maxOrd) maxOrd = c.order;
        // Merge non-id renditions of the same media: diag
        // 06:25 groups dur=30098 and 30099 were one video split
        // by file identity, diluting score + frame match.
        // Near-identical duration (<=60ms) + same aspect is a
        // same-media signal; id groups never merge this way.
        java.util.Map<Cand, String> mergedKey =
                new java.util.IdentityHashMap<Cand, String>();
        for (Cand c : cands) {
            if (!c.probed || !c.hasV || isId(c.identity)
                    || c.dur <= 0) continue;
            String found = null;
            for (Cand o : cands) {
                if (o == c || !o.probed || !o.hasV
                        || isId(o.identity) || o.dur <= 0) continue;
                if (Math.abs(o.dur - c.dur) <= 60
                        && mergedKey.containsKey(o)) {
                    found = mergedKey.get(o);
                    break;
                }
            }
            mergedKey.put(c, found != null ? found
                    : "durm:" + c.dur + ":" + c.identity);
        }
        for (Cand c : cands) {
            if (!c.probed || !c.hasV) continue;
            String key = isId(c.identity) ? c.identity
                    : (mergedKey.containsKey(c) ? mergedKey.get(c)
                    : "dur:" + (c.dur > 0 ? c.dur / 1000 : -1)
                            + ":" + c.identity);
            Group g = map.get(key);
            if (g == null) { g = new Group(); g.key = key; map.put(key, g); }
            g.candCount++;
            g.memberUrls.add(c.url);
            if (c.spanMs > g.maxSpan) g.maxSpan = c.spanMs;
            if (c.spanMs >= 1000) g.sustainedHits += c.hits;
            g.sumHits += Math.max(0, c.hits);
            if (c.ageMs >= 0 && c.ageMs < 600) g.recentCount++;
            if (c.dur > g.dur) g.dur = c.dur;
            if (c.order > g.maxOrder) g.maxOrder = c.order;
            if (c.hits > g.maxHits) g.maxHits = c.hits;
            if (c.ageMs >= 0 && c.ageMs < g.minAge) g.minAge = c.ageMs;
            if (c.hasA) g.combined = true;
            if (g.bestAny == null || c.area() > g.bestAny.area()
                    || (c.area() == g.bestAny.area()
                    && c.size > g.bestAny.size)) g.bestAny = c;
            if (codecRankStr(c.codecV) < 9
                    && (g.bestMuxable == null
                    || c.area() > g.bestMuxable.area()
                    || (c.area() == g.bestMuxable.area()
                    && c.size > g.bestMuxable.size))) {
                g.bestMuxable = c;
            }
        }
        List<Group> groups = new ArrayList<Group>(map.values());
        for (Group g : groups) {
            Cand rep = g.bestMuxable != null ? g.bestMuxable : g.bestAny;
            for (Cand c : cands) {
                if (c.probed && strictMate(rep, c, cands)
                        && (g.audioMate == null
                        || c.size > g.audioMate.size)) g.audioMate = c;
                if (c.probed && c.hasA && !c.hasV
                        && isId(rep.identity)
                        && rep.identity.equals(c.identity)) {
                    g.candCount++;
                    g.memberUrls.add(c.url);
                    if (c.spanMs > g.maxSpan) g.maxSpan = c.spanMs;
                    if (c.spanMs >= 1000) g.sustainedHits += c.hits;
                    g.sumHits += Math.max(0, c.hits);
                    if (c.ageMs >= 0 && c.ageMs < 600) g.recentCount++;
                    if (c.order > g.maxOrder) g.maxOrder = c.order;
                    if (c.hits > g.maxHits) g.maxHits = c.hits;
                    if (c.ageMs >= 0 && c.ageMs < g.minAge) {
                        g.minAge = c.ageMs;
                    }
                }
            }
            // 1.5-test1: recency/order must dominate stale hits.
            // Diag 06:13 nested share: fresh group age=138ms
            // order=89 hits=4 scored 209 vs older age=1234ms
            // order=85 hits=7 at 210 (both square, aspect tie),
            // then refused. Playing/current media is captured
            // at freeze time; hits accumulate for preloads too,
            // so log-cap hits and decay age exponentially.
            // 1.5-test4: freshest burst is usually preload of the
            // NEXT post (06:17 diag: freshest square group won,
            // wrong video). Actually-playing media re-parses over
            // time: firstAt->lastAt span + sustained hits, still
            // recent at freeze. Recency/order are weak tie-breaks.
            double sc = 0;
            if (g.combined || g.audioMate != null) sc += 100;
            if (g.bestMuxable != null) sc += 20;
            double ordFrac = (double) g.maxOrder / maxOrd;
            sc += 18.0 * ordFrac * ordFrac;
            sc += 10.0 * Math.log1p(Math.min(40, g.maxHits))
                    / Math.log1p(40);
            sc += Math.min(4, g.recentCount * 1.0);
            sc += Math.min(3, g.candCount * 0.5);
            g.sustainedScore = 0;
            if (g.maxSpan >= 1000 && g.minAge < 2500) {
                g.sustainedScore = 30.0 * Math.min(1.0,
                        g.maxSpan / 4000.0)
                        + 15.0 * Math.log1p(Math.min(40,
                        g.sustainedHits)) / Math.log1p(40);
            } else if (g.maxSpan < 300 && g.minAge < 600) {
                g.sustainedScore = -18.0; // preload burst only
            }
            sc += g.sustainedScore;
            g.recencyScore = 0;
            if (g.minAge != Long.MAX_VALUE) {
                g.recencyScore = 12.0 * Math.exp(-g.minAge / 1500.0);
                sc += g.recencyScore;
            }
            g.aspectScore = 0;
            if (targetAspect > 0 && rep.width > 0 && rep.height > 0) {
                double asp = (double) rep.width / rep.height;
                g.aspectScore = Math.max(0, 25 - 40 * Math.abs(
                        Math.log(asp / targetAspect)));
                sc += g.aspectScore;
            }
            if (rep.size > 0) sc += Math.min(6, Math.log10(rep.size));
            // Deterministic player-pipeline binding (1.5-test4):
            // MediaExtractor URL bound to the target Surface via
            // MediaCodec.configure / MediaPlayer.setSurface.
            if (boundIdentity != null
                    && boundIdentity.equals(rep.identity)) {
                sc += 1000;
                g.playerBound = true;
            }
            // Codec-bound rendition size (1.5-test4): group
            // containing the exact size configured on the target
            // surface is the playing media's rendition family.
            if (boundCodecW > 0 && boundCodecH > 0) {
                for (Cand c : cands) {
                    if (!g.memberUrls.contains(c.url)) continue;
                    if ((c.width == boundCodecW
                            && c.height == boundCodecH)
                            || (c.width == boundCodecH
                            && c.height == boundCodecW)) {
                        sc += 35;
                        g.codecBound = true;
                        break;
                    }
                }
            }
            g.score = sc;
        }
        Collections.sort(groups, new Comparator<Group>() {
            public int compare(Group a, Group b) {
                return a.score == b.score ? 0
                        : (a.score > b.score ? -1 : 1);
            }
        });
        return groups;
    }

    // Internal frame-match tie-break (1.5-test4): when scoring
    // cannot separate nested-share groups, compare a small frame
    // captured from the tapped post's surface at menu-tap time
    // against frames from each top group's smallest rendition.
    // Runs inside the save; the user never replays anything.
    // Frame features (1.5-test4): spatial colour grid (4x4
    // cells x 8 colour bins) + 8x8 luma grid + dHash. Plain
    // global histogram gave .405/.501/.519 in diag 06:25 --
    // same-palette different posts are inseparable globally;
    // spatial layout is the discriminating signal. Candidate
    // frames are tried at many timestamps and several crops
    // (feed surface centre-crops the rendition).
    private static final class FrameFeat {
        double[] grid; double[] luma; long dhash;
    }
    private static FrameFeat featOf(int[] px, int w, int h) {
        FrameFeat f = new FrameFeat();
        f.grid = new double[4 * 4 * 8];
        f.luma = new double[64];
        int[] lumaN = new int[64];
        if (px == null || w <= 0 || h <= 0) return f;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int c = px[y * w + x];
                int r = (c >> 16) & 0xff, g = (c >> 8) & 0xff;
                int b = c & 0xff;
                int cell = (Math.min(3, y * 4 / h) * 4
                        + Math.min(3, x * 4 / w)) * 8;
                f.grid[cell + ((r >> 7) << 2) + ((g >> 7) << 1)
                        + (b >> 7)]++;
                int lc = Math.min(7, y * 8 / h) * 8
                        + Math.min(7, x * 8 / w);
                f.luma[lc] += (r * 299 + g * 587 + b * 114) / 1000.0;
                lumaN[lc]++;
            }
        }
        double gs = 0;
        for (double v : f.grid) gs += v;
        if (gs > 0) {
            for (int i = 0; i < f.grid.length; i++) f.grid[i] /= gs;
        }
        for (int i = 0; i < 64; i++) {
            f.luma[i] = lumaN[i] > 0 ? f.luma[i] / lumaN[i] / 255.0 : 0;
        }
        // dHash on 9x8 luma samples.
        long dh = 0;
        for (int y = 0; y < 8; y++) {
            int prev = -1;
            for (int x = 0; x < 9; x++) {
                int sx = Math.min(w - 1, x * w / 9);
                int sy = Math.min(h - 1, y * h / 8);
                int c = px[sy * w + sx];
                int lum = (((c >> 16) & 0xff) * 299
                        + ((c >> 8) & 0xff) * 587
                        + (c & 0xff) * 114) / 1000;
                if (prev >= 0) {
                    dh = (dh << 1) | (lum > prev ? 1 : 0);
                }
                prev = lum;
            }
        }
        f.dhash = dh;
        return f;
    }
    private static double featSim(FrameFeat a, FrameFeat b) {
        double grid = 0;
        for (int i = 0; i < a.grid.length; i++) {
            grid += Math.min(a.grid[i], b.grid[i]);
        }
        double ma = 0, mb = 0;
        for (int i = 0; i < 64; i++) { ma += a.luma[i]; mb += b.luma[i]; }
        ma /= 64; mb /= 64;
        double num = 0, da = 0, db = 0;
        for (int i = 0; i < 64; i++) {
            num += (a.luma[i] - ma) * (b.luma[i] - mb);
            da += (a.luma[i] - ma) * (a.luma[i] - ma);
            db += (b.luma[i] - mb) * (b.luma[i] - mb);
        }
        double corr = (da > 0 && db > 0)
                ? num / Math.sqrt(da * db) : 0;
        double lumaSim = Math.max(0, (corr + 1) / 2);
        int hd = Long.bitCount(a.dhash ^ b.dhash);
        double dhSim = 1.0 - hd / 64.0;
        return 0.45 * grid + 0.35 * lumaSim + 0.20 * dhSim;
    }
    private static int[] bitmapPixels(android.graphics.Bitmap b) {
        android.graphics.Bitmap sc =
                android.graphics.Bitmap.createScaledBitmap(
                        b, 64, 64, true);
        int[] px = new int[64 * 64];
        sc.getPixels(px, 0, 64, 0, 0, 64, 64);
        return px;
    }
    private static double frameBitmapSim(
            java.util.List<FrameFeat> targets,
            android.graphics.Bitmap b) {
        int w = b.getWidth(), h = b.getHeight();
        if (w <= 0 || h <= 0) return -1;
        // Crop variants: full, centre square, centre 75%,
        // top square, bottom square (surface crop unknown).
        int side = Math.min(w, h);
        int[][] crops = {
            {0, 0, w, h},
            {(w - side) / 2, (h - side) / 2, side, side},
            {(w - side * 3 / 4) / 2, (h - side * 3 / 4) / 2,
                    side * 3 / 4, side * 3 / 4},
            {(w - side) / 2, 0, side, side},
            {(w - side) / 2, h - side, side, side},
        };
        double best = -1;
        for (int[] cr : crops) {
            if (cr[2] <= 0 || cr[3] <= 0) continue;
            try {
                android.graphics.Bitmap cb =
                        android.graphics.Bitmap.createBitmap(
                                b, cr[0], cr[1], cr[2], cr[3]);
                FrameFeat cf = featOf(bitmapPixels(cb), 64, 64);
                for (FrameFeat tf : targets) {
                    best = Math.max(best, featSim(tf, cf));
                }
            } catch (Throwable ignored) {}
        }
        return best;
    }
    // 1.5-test5 hard aspect gate: diag 06:28 target surface
    // aspect=1.0 but two vertical (1080x1920) groups outscored
    // the square group on sustained hits and frame match was
    // wasted on them (best vertical sim .561 vs .530, refused).
    // A group whose every rendition aspect is far from the
    // tapped surface cannot be that surface's media; exclude it
    // from frame candidates when any compatible group exists.
    private static boolean aspectCompatible(Group g,
            List<Cand> cands) {
        if (targetAspect <= 0) return true;
        boolean anyDims = false;
        for (Cand c : cands) {
            if (!c.probed || !c.hasV
                    || !g.memberUrls.contains(c.url)) continue;
            if (c.width <= 0 || c.height <= 0) continue;
            anyDims = true;
            double asp = (double) c.width / c.height;
            if (Math.abs(Math.log(asp / targetAspect)) <= 0.15) {
                return true;
            }
        }
        return !anyDims; // unknown dims: cannot gate out
    }

    private static Group frameMatchGroup(Context ctx,
            List<Group> groups, List<Cand> cands) {
        if (targetFrame == null || targetFrame.length == 0) {
            Diag.log("frame match skipped: no surface frame");
            return null;
        }
        noteOverall(progFloor, "Zen：正在确认当前视频", -1);
        final java.util.List<FrameFeat> targets =
                new ArrayList<FrameFeat>();
        targets.add(featOf(targetFrame, targetFrameW, targetFrameH));
        if (targetFrame2 != null
                && targetFrame2.length == targetFrame.length) {
            targets.add(featOf(targetFrame2,
                    targetFrameW, targetFrameH));
        }
        // Top 5 complete aspect-compatible groups, probed in
        // parallel (small renditions only); best frame over
        // many timestamps. Scan past incompatible groups
        // instead of stopping at the raw top 5.
        boolean anyCompat = false;
        for (Group g : groups) {
            if ((g.combined || g.audioMate != null)
                    && aspectCompatible(g, cands)) {
                anyCompat = true; break;
            }
        }
        final List<Group> todo = new ArrayList<Group>();
        final List<Cand> smalls = new ArrayList<Cand>();
        int gateSkipped = 0;
        for (Group g : groups) {
            if (todo.size() >= 5) break;
            if (!g.combined && g.audioMate == null) continue;
            if (anyCompat && !aspectCompatible(g, cands)) {
                gateSkipped++;
                continue;
            }
            Cand small = null;
            for (Cand c : cands) {
                if (!c.probed || !c.hasV
                        || !g.memberUrls.contains(c.url)) continue;
                if (c.size <= 0 || c.size > 6L * 1024 * 1024) continue;
                if (small == null || c.size < small.size) small = c;
            }
            if (small == null) continue;
            todo.add(g); smalls.add(small);
        }
        Diag.log("frame aspect gate target=" + targetAspect
                + " kept=" + todo.size()
                + " skipped=" + gateSkipped);
        final double[] sims = new double[todo.size()];
        final long[] bestAt = new long[todo.size()];
        java.util.Arrays.fill(sims, -1);
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(5);
        List<java.util.concurrent.Future<?>> futs =
                new ArrayList<java.util.concurrent.Future<?>>();
        for (int gi = 0; gi < todo.size(); gi++) {
            final int idx = gi;
            final Cand small = smalls.get(gi);
            futs.add(pool.submit(new Runnable() {
                public void run() {
                    File tmp = new File(ctx.getCacheDir(),
                            "zen_fb_frame_"
                            + System.currentTimeMillis()
                            + "_" + idx + ".mp4");
                    android.media.MediaMetadataRetriever mmr = null;
                    try {
                        downloadFast(small, tmp, null);
                        mmr = new android.media
                                .MediaMetadataRetriever();
                        mmr.setDataSource(tmp.getAbsolutePath());
                        long durMs = small.dur;
                        try {
                            String d = mmr.extractMetadata(
                                    android.media
                                    .MediaMetadataRetriever
                                    .METADATA_KEY_DURATION);
                            if (d != null) {
                                durMs = Long.parseLong(d);
                            }
                        } catch (Throwable ignored) {}
                        if (durMs <= 0) durMs = 30000;
                        double sim = -1; long at = -1;
                        // Dense timestamps: target moment is
                        // unknown within the playing video.
                        int steps = 24;
                        for (int i = 0; i <= steps; i++) {
                            long tUs = durMs * 1000L * i / steps;
                            android.graphics.Bitmap b =
                                    mmr.getFrameAtTime(tUs,
                                        android.media
                                        .MediaMetadataRetriever
                                        .OPTION_CLOSEST_SYNC);
                            if (b == null) continue;
                            double s2 = frameBitmapSim(targets, b);
                            if (s2 > sim) { sim = s2; at = tUs / 1000; }
                        }
                        sims[idx] = sim; bestAt[idx] = at;
                    } catch (Throwable t) {
                        Diag.log("frame match failed identity="
                                + identityTag(small.identity)
                                + " err=" + t);
                    } finally {
                        if (mmr != null) {
                            try { mmr.release(); }
                            catch (Throwable ignored) {}
                        }
                        tmp.delete();
                    }
                }
            }));
        }
        pool.shutdown();
        try {
            pool.awaitTermination(30,
                    java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) { pool.shutdownNow(); }
        Group best = null; double bestSim = -1, secondSim = -1;
        for (int i = 0; i < todo.size(); i++) {
            Diag.log("frame match identity="
                    + identityTag(smalls.get(i).identity)
                    + " sim=" + Math.round(sims[i] * 1000) / 1000.0
                    + " atMs=" + bestAt[i]);
            if (sims[i] > bestSim) {
                secondSim = bestSim; bestSim = sims[i];
                best = todo.get(i);
            } else if (sims[i] > secondSim) {
                secondSim = sims[i];
            }
        }
        double margin = bestSim - Math.max(0, secondSim);
        if (best != null && ((bestSim >= 0.52 && margin >= 0.035)
                || (bestSim >= 0.62 && margin >= 0.02))) {
            Diag.log("frame match selected sim=" + bestSim
                    + " margin=" + margin);
            return best;
        }
        Diag.log("frame match inconclusive best=" + bestSim
                + " second=" + secondSim);
        return null;
    }

    // 1.5-test1 (new series): diag 06:47 selected group was
    // AV1-only dur=47300 while rank1 was an AVC combined group
    // dur=47436, same aspect -- same media split across DASH
    // (vid:) and progressive identities. Attempts only took
    // top-group members, so it transcoded 1076x1912 AV1 and
    // stalled at 92%. Before accepting transcode, look for a
    // near-duration (<=300ms) same-aspect muxable donor group
    // and verify it is the SAME media by comparing frames at
    // identical timestamps (same-media sim ~0.95+, different
    // posts ~0.4-0.6). Unverified donors are never merged:
    // no串台. Verified donor members join the top group so
    // attempts prefer the AVC combined rendition; loudness
    // path unchanged.
    private static Cand smallestMember(Group g, List<Cand> cands) {
        Cand small = null;
        for (Cand c : cands) {
            if (!c.probed || !c.hasV
                    || !g.memberUrls.contains(c.url)) continue;
            if (c.size <= 0 || c.size > 6L * 1024 * 1024) continue;
            if (small == null || c.size < small.size) small = c;
        }
        return small;
    }
    private static double verifySameMedia(Context ctx, Group a,
            Group b, List<Cand> cands) {
        Cand sa = smallestMember(a, cands);
        Cand sb = smallestMember(b, cands);
        if (sa == null || sb == null) return -1;
        File fa = new File(ctx.getCacheDir(), "zen_fb_verify_a_"
                + System.currentTimeMillis() + ".mp4");
        File fb = new File(ctx.getCacheDir(), "zen_fb_verify_b_"
                + System.currentTimeMillis() + ".mp4");
        android.media.MediaMetadataRetriever ma = null, mb = null;
        try {
            downloadFast(sa, fa, null);
            downloadFast(sb, fb, null);
            ma = new android.media.MediaMetadataRetriever();
            mb = new android.media.MediaMetadataRetriever();
            ma.setDataSource(fa.getAbsolutePath());
            mb.setDataSource(fb.getAbsolutePath());
            long durMs = Math.min(a.dur, b.dur);
            if (durMs <= 0) return -1;
            double[] fracs = {0.15, 0.35, 0.55, 0.75, 0.9};
            double sum = 0, min = 1; int n = 0;
            for (double fr : fracs) {
                long tUs = (long) (durMs * 1000L * fr);
                android.graphics.Bitmap ba = ma.getFrameAtTime(tUs,
                        android.media.MediaMetadataRetriever
                                .OPTION_CLOSEST_SYNC);
                android.graphics.Bitmap bb = mb.getFrameAtTime(tUs,
                        android.media.MediaMetadataRetriever
                                .OPTION_CLOSEST_SYNC);
                if (ba == null || bb == null) continue;
                java.util.List<FrameFeat> t =
                        new ArrayList<FrameFeat>();
                t.add(featOf(bitmapPixels(ba), 64, 64));
                double sim = frameBitmapSim(t, bb);
                if (sim < 0) continue;
                sum += sim; min = Math.min(min, sim); n++;
            }
            if (n < 3) return -1;
            double mean = sum / n;
            Diag.log("donor verify identity="
                    + identityTag(sb.identity) + " meanSim="
                    + Math.round(mean * 1000) / 1000.0
                    + " minSim=" + Math.round(min * 1000) / 1000.0
                    + " frames=" + n);
            return (mean >= 0.80 && min >= 0.65) ? mean : -1;
        } catch (Throwable t) {
            Diag.log("donor verify failed err=" + t);
            return -1;
        } finally {
            if (ma != null) try { ma.release(); } catch (Throwable i) {}
            if (mb != null) try { mb.release(); } catch (Throwable i) {}
            fa.delete(); fb.delete();
        }
    }
    private static void mergeMuxableDonor(Context ctx, Group top,
            List<Group> groups, List<Cand> cands) {
        if (top.bestMuxable != null || top.bestAny == null) return;
        for (Group g : groups) {
            if (g == top || g.bestMuxable == null) continue;
            if (Math.abs(g.dur - top.dur) > 300) continue;
            Cand r = g.bestMuxable;
            if (r.width <= 0 || r.height <= 0
                    || top.bestAny.width <= 0
                    || top.bestAny.height <= 0) continue;
            double aspA = (double) top.bestAny.width
                    / top.bestAny.height;
            double aspB = (double) r.width / r.height;
            if (Math.abs(Math.log(aspB / aspA)) > 0.15) continue;
            if (!aspectCompatible(g, cands)) continue;
            double sim = verifySameMedia(ctx, top, g, cands);
            if (sim < 0) continue;
            top.memberUrls.addAll(g.memberUrls);
            top.bestMuxable = r;
            if (g.combined) top.combined = true;
            Diag.log("muxable donor merged identity="
                    + identityTag(r.identity) + " codec=" + r.codecV
                    + " " + r.width + "x" + r.height
                    + " durDiffMs=" + Math.abs(g.dur - top.dur)
                    + " sim=" + Math.round(sim * 1000) / 1000.0);
            return;
        }
    }
    private static boolean ambiguous(Group top, Group second) {
        if (top.playerBound) return false;
        if (top.codecBound && !second.codecBound
                && top.score - second.score >= 20) return false;
        boolean secondComplete = second.combined
                || second.audioMate != null;
        boolean aspectTie = Math.abs(top.aspectScore
                - second.aspectScore) < 5;
        boolean sustainedClear = top.sustainedScore
                - second.sustainedScore >= 20;
        return secondComplete && top.score - second.score < 18
                && aspectTie && !sustainedClear
                && !durationsTightMatch(top.dur, second.dur);
    }

    private static void saveCandidates(Context ctx, List<String> urls,
            boolean video) throws Exception {
        List<String> mp4 = new ArrayList<String>();
        for (String u : urls) {
            String low = u.toLowerCase(Locale.US);
            if ((low.contains(".mp4") || low.contains(".m4a"))
                    && !mp4.contains(u)) mp4.add(u);
        }
        // Capture meta is parallel to urls; probeAll orders by mp4
        // slot, so remap age/hits onto each candidate after probe
        // via its position in the original frozen list.
        if (mp4.isEmpty()) throw new Exception("no mp4 candidate");
        long t0 = System.currentTimeMillis();
        List<Cand> cands = probeAll(mp4);
        int probed = 0;
        for (Cand c : cands) if (c.probed) probed++;
        Diag.log("probe done " + probed + "/" + mp4.size()
                + " in " + (System.currentTimeMillis() - t0)
                + "ms video=" + video);
        for (Cand c : cands) {
            int idx = urls.indexOf(c.url);
            if (idx >= 0) {
                c.order = idx;
                if (currentAges != null && idx < currentAges.length) {
                    c.ageMs = currentAges[idx];
                }
                if (currentHits != null && idx < currentHits.length) {
                    c.hits = Math.max(1, currentHits[idx]);
                }
                if (currentSpans != null && idx < currentSpans.length) {
                    c.spanMs = Math.max(0, currentSpans[idx]);
                }
            }
        }
        if (!video) { saveAudioProbed(ctx, cands); return; }

        Diag.log("probe codecs " + codecSummary(cands));
        List<Group> groups = scoreGroups(cands);
        if (groups.isEmpty() || groups.get(0).bestAny == null) {
            deepProbe(cands);
            groups = scoreGroups(cands);
        }
        if (groups.isEmpty() || groups.get(0).bestAny == null) {
            Diag.log("probe found no video, bounded fallback");
            saveCandidatesLegacy(ctx, cands);
            return;
        }
        for (int gi = 0; gi < Math.min(4, groups.size()); gi++) {
            Group g = groups.get(gi);
            Cand r = g.bestMuxable != null ? g.bestMuxable : g.bestAny;
            Diag.log("group rank=" + gi + " identity="
                    + identityTag(r.identity) + " dur=" + g.dur
                    + " score=" + Math.round(g.score)
                    + " order=" + g.maxOrder + " hits=" + g.maxHits
                    + " ageMs=" + (g.minAge == Long.MAX_VALUE
                            ? -1 : g.minAge)
                    + " recent=" + g.recentCount
                    + " cands=" + g.candCount
                    + " recency=" + Math.round(g.recencyScore)
                    + " aspectScore=" + Math.round(g.aspectScore)
                    + " span=" + g.maxSpan
                    + " sustained=" + Math.round(g.sustainedScore)
                    + " combined=" + g.combined
                    + " mate=" + (g.audioMate != null)
                    + " best=" + r.codecV + " " + r.width + "x"
                    + r.height + " size=" + r.size);
        }
        Group top = groups.get(0);
        // Ambiguous nested-share cluster: resolve internally by
        // surface frame match; never ask the user to replay.
        // Refusal only when frame evidence is also inconclusive,
        // with a non-looping message.
        boolean topAspectBad = !top.playerBound
                && !aspectCompatible(top, cands);
        boolean compatExists = false;
        if (topAspectBad) {
            for (Group g : groups) {
                if (g != top && (g.combined || g.audioMate != null)
                        && aspectCompatible(g, cands)) {
                    compatExists = true; break;
                }
            }
        }
        if (groups.size() > 1 && (ambiguous(top, groups.get(1))
                || (topAspectBad && compatExists))) {
            Group matched = frameMatchGroup(ctx, groups, cands);
            if (matched == null) {
                throw new Exception(
                        "这次没确认到当前视频，已停止避免下错");
            }
            top = matched;
        }
        if (top.bestMuxable == null && top.bestAny != null
                && isId(top.bestAny.identity)) {
            // Unknown same-video_id renditions may be AVC/HEVC;
            // deep-probe only those before accepting transcode.
            deepProbe(cands, top.bestAny.identity);
            for (Cand c : cands) {
                if (!c.probed || !top.bestAny.identity.equals(
                        c.identity)) continue;
                top.memberUrls.add(c.url);
                if (c.hasA && !c.hasV && top.audioMate == null
                        && strictMate(top.bestAny, c, cands)) {
                    top.audioMate = c;
                }
                if (!c.hasV || codecRankStr(c.codecV) >= 9) continue;
                if (top.bestMuxable == null
                        || c.area() > top.bestMuxable.area()
                        || (c.area() == top.bestMuxable.area()
                        && c.size > top.bestMuxable.size)) {
                    top.bestMuxable = c;
                }
            }
            if (top.bestMuxable != null) {
                Diag.log("muxable found by targeted probe codec="
                        + top.bestMuxable.codecV + " "
                        + top.bestMuxable.width + "x"
                        + top.bestMuxable.height);
            }
        }
        if (top.bestMuxable == null) {
            mergeMuxableDonor(ctx, top, groups, cands);
        }
        Cand target = top.bestMuxable != null
                ? top.bestMuxable : top.bestAny;
        boolean transcodeTarget = top.bestMuxable == null;
        if (transcodeTarget) {
            Diag.log("no avc/hevc in selected group, transcode codec="
                    + target.codecV + " " + target.width + "x"
                    + target.height + " size=" + target.size);
        }
        List<Cand> attempts = new ArrayList<Cand>();
        Cand audioMate = top.audioMate;
        for (Cand c : cands) {
            if (!c.probed || !top.memberUrls.contains(c.url)) continue;
            if (c.hasV && (codecRankStr(c.codecV) < 9
                    || transcodeTarget)) attempts.add(c);
        }
        Collections.sort(attempts, new Comparator<Cand>() {
            public int compare(Cand a, Cand b) {
                int ra = codecRankStr(a.codecV) >= 9 ? 1 : 0;
                int rb = codecRankStr(b.codecV) >= 9 ? 1 : 0;
                if (ra != rb) return ra - rb;
                // Best muxable quality first (area, then size);
                // codec/combined only break near-ties.
                if (a.area() != b.area()) return a.area() > b.area() ? -1 : 1;
                if (a.size != b.size) return a.size > b.size ? -1 : 1;
                int ca = codecRankStr(a.codecV), cb = codecRankStr(b.codecV);
                if (ca != cb) return ca - cb;
                if (a.hasA != b.hasA) return a.hasA ? -1 : 1;
                return 0;
            }
        });
        Diag.log("selected group identity=" + identityTag(target.identity)
                + " dur=" + target.dur + " attempts=" + attempts.size()
                + " score=" + Math.round(top.score)
                + " aspect=" + targetAspect
                + " tapYFrac=" + targetTapYFrac
                + " best=" + (attempts.isEmpty() ? "none"
                        : attempts.get(0).codecV + " "
                        + attempts.get(0).width + "x"
                        + attempts.get(0).height + " size="
                        + attempts.get(0).size)
                + " audioMate=" + (audioMate == null ? "none"
                        : audioMate.size + " dur=" + audioMate.dur
                        + " identity=" + identityTag(audioMate.identity)));
        boolean anyCombined = false;
        for (Cand c : attempts) if (c.hasA) anyCombined = true;
        if (attempts.isEmpty() || (audioMate == null && !anyCombined)) {
            Diag.log("probe selection incomplete, legacy pairing fallback");
            saveCandidatesLegacy(ctx, cands);
            return;
        }
        Exception lastError = null;
        File audioFile = null, loudAudio = null;
        try {
            int maxAttempts = Math.min(3, attempts.size());
            for (int i = 0; i < maxAttempts; i++) {
                Cand v = attempts.get(i);
                File vFile = new File(ctx.getCacheDir(),
                        "zen_fb_v_" + System.currentTimeMillis()
                        + "_" + i + ".mp4");
                File avcFile = null;
                try {
                    noteOverall(progFloor,
                            "Zen：下载视频 " + (i + 1) + "/"
                            + maxAttempts, -1);
                    boolean downloaded = false;
                    if (v.hasA) {
                        DlTracker tr = new DlTracker(v.size);
                        downloadFast(v, vFile, tr);
                        downloaded = true;
                        if (!isMp4(vFile)) throw new Exception("not mp4");
                        if (!hasTrack(vFile, "audio/")) {
                            // Probe hasA can be wrong (test8 diag):
                            // fall through to split audio mate.
                            Diag.log("probe hasA but file video-only"
                                    + " codec=" + v.codecV);
                        } else {
                        if (codecRankStr(v.codecV) >= 9
                                || needsTranscode(videoMime(vFile))) {
                            File[] te = transcodeAndEnhance(ctx, vFile);
                            avcFile = te[0];
                            File loud = te[1];
                            File out = new File(ctx.getCacheDir(),
                                    "zen_fb_out_"
                                    + System.currentTimeMillis() + ".mp4");
                            try {
                                noteOverall(95, "Zen：合成视频", -1);
                                muxVideoWithAudio(avcFile, loud, out);
                                validateAv(out, true, true);
                                validateDur(out, durationMs(vFile));
                                recordVideo(v.url, durationMs(vFile),
                                        "transcode");
                                saveToGallery(ctx, out, "Facebook_"
                                        + stamp() + ".mp4");
                                Diag.log("saved video=true via "
                                        + "combined transcode codec="
                                        + v.codecV);
                                return;
                            } finally { out.delete(); loud.delete(); }
                        }
                        saveCombinedVideo(ctx, vFile, v.url);
                        return;
                        }
                    }
                    if (audioMate == null) continue;
                    if (audioFile == null) {
                        audioFile = new File(ctx.getCacheDir(),
                                "zen_fb_a_" + System.currentTimeMillis()
                                + ".mp4");
                        // Video + audio pair in parallel.
                        final Cand am = audioMate;
                        final File af = audioFile;
                        final File[] loudBox = new File[1];
                        final Exception[] aErr = new Exception[1];
                        DlTracker tr = new DlTracker(
                                Math.max(1, v.size) + Math.max(1, am.size));
                        Thread at = new Thread(new Runnable() {
                            public void run() {
                                try {
                                    downloadFast(am, af, tr);
                                    // Loudness overlaps the video
                                    // download on the main thread.
                                    loudBox[0] = enhanceToFile(ctx, af);
                                } catch (Exception e) { aErr[0] = e; }
                            }
                        }, "zen-fb-audio-dl");
                        at.start();
                        if (!downloaded) downloadFast(v, vFile, tr);
                        at.join();
                        if (aErr[0] != null) throw aErr[0];
                        loudAudio = loudBox[0];
                    } else if (!downloaded) {
                        DlTracker tr = new DlTracker(v.size);
                        downloadFast(v, vFile, tr);
                    }
                    if (!isMp4(vFile) || !hasTrack(vFile, "video/")) {
                        throw new Exception("video rendition invalid");
                    }
                    File muxFile = vFile;
                    if (codecRankStr(v.codecV) >= 9
                            || needsTranscode(videoMime(vFile))) {
                        avcFile = transcodeToAvc(ctx, vFile);
                        muxFile = avcFile;
                    }
                    noteOverall(95, "Zen：合成视频", -1);
                    File out = new File(ctx.getCacheDir(),
                            "zen_fb_out_" + System.currentTimeMillis()
                            + ".mp4");
                    try {
                        muxVideoWithAudio(muxFile, loudAudio, out);
                        validateAv(out, true, true);
                        validateDur(out, v.dur > 0 ? v.dur
                                : durationMs(vFile));
                        recordVideo(v.url, v.dur > 0 ? v.dur
                                : durationMs(vFile), "split");
                        saveToGallery(ctx, out,
                                "Facebook_" + stamp() + ".mp4");
                        Diag.log("saved video=true via split mux attempt="
                                + (i + 1) + " codec=" + v.codecV);
                        return;
                    } finally { out.delete(); }
                } catch (Exception e) {
                    lastError = e;
                    Diag.log("video attempt " + (i + 1) + "/" + maxAttempts
                            + " codec=" + v.codecV + " failed: " + e);
                    String em = String.valueOf(e.getMessage());
                    if (em.contains("transcode stalled")
                            || em.contains("transcode deadline")
                            || em.contains("transcode eos stalled")
                            || em.contains("transcode encoder stalled")) {
                        Diag.log("transcode stall: no further "
                                + "rendition retries");
                        break;
                    }
                } finally {
                    vFile.delete();
                    if (avcFile != null) avcFile.delete();
                }
            }
            throw lastError != null ? lastError
                    : new Exception("保存失败");
        } finally {
            if (audioFile != null) audioFile.delete();
            if (loudAudio != null) loudAudio.delete();
        }
    }

    // Transcode (only when unavoidable) and loudness in
    // parallel instead of sequentially. Returns {avc, loud}.
    private static File[] transcodeAndEnhance(final Context ctx,
            final File in) throws Exception {
        final File[] out = new File[2];
        final Exception[] err = new Exception[2];
        Thread t = new Thread(new Runnable() {
            public void run() {
                try { out[1] = enhanceToFile(ctx, in); }
                catch (Exception e) { err[1] = e; }
            }
        }, "zen-fb-loudness");
        t.start();
        try { out[0] = transcodeToAvc(ctx, in); }
        catch (Exception e) { err[0] = e; }
        t.join();
        if (err[0] != null) {
            if (out[1] != null) out[1].delete();
            throw err[0];
        }
        if (err[1] != null) {
            if (out[0] != null) out[0].delete();
            throw err[1];
        }
        return out;
    }

    // Enhance audio once into a temp file (original-track extract
    // on failure); caller deletes.
    private static File enhanceToFile(Context ctx, File audio)
            throws Exception {
        File loud = new File(ctx.getCacheDir(),
                "zen_fb_loud_" + System.currentTimeMillis() + ".m4a");
        double gain = -1;
        try {
            gain = enhanceAudio(ctx, audio, loud);
            if (gain > 0 && hasTrack(loud, "audio/")) {
                Diag.log("split video loudness gain=" + gain);
                return loud;
            }
        } catch (Throwable t) {
            Diag.log("split loudness failed, original audio: " + t);
        }
        extractAudioTrack(audio, loud);
        Diag.log("split video loudness gain=" + gain);
        return loud;
    }

    // Proven pairing fallback (test5/test6 behaviour, bounded):
    // download a muxable/unknown video candidate, read its real
    // duration with the extractor, then pair an audio-only mate
    // by identity or tight duration. Known vp09/av01 video-only
    // candidates are skipped; at most 3 video candidates and 8
    // small audio probes, then fail -- never scan the cluster.
    private static void saveCandidatesLegacy(Context ctx,
            List<Cand> cands) throws Exception {
        List<Cand> videos = new ArrayList<Cand>();
        for (Cand c : cands) {
            if (c.probed && !c.hasV) continue;
            videos.add(c);
        }
        // Recency/hits first (menu-bound media), not largest file.
        Collections.sort(videos, new Comparator<Cand>() {
            public int compare(Cand a, Cand b) {
                int sa = a.order + Math.min(20, a.hits) * 4
                        + (a.hasA ? 30 : 0)
                        + (codecRankStr(a.codecV) < 9 ? 10 : 0);
                int sb = b.order + Math.min(20, b.hits) * 4
                        + (b.hasA ? 30 : 0)
                        + (codecRankStr(b.codecV) < 9 ? 10 : 0);
                if (sa != sb) return sb - sa;
                return a.size == b.size ? 0 : (a.size > b.size ? -1 : 1);
            }
        });
        if (videos.isEmpty()) videos.addAll(cands);
        Exception lastError = null;
        int maxV = Math.min(3, videos.size());
        for (int vi = 0; vi < maxV; vi++) {
            Cand big = videos.get(vi);
            File vFile = new File(ctx.getCacheDir(),
                    "zen_fb_v_" + System.currentTimeMillis()
                    + "_" + vi + ".mp4");
            File avcFile = null;
            try {
                noteOverall(progFloor, "Zen：下载候选视频 "
                        + (vi + 1) + "/" + maxV, -1);
                downloadFast(big, vFile, new DlTracker(
                        Math.max(1, big.size)));
                if (!isMp4(vFile)) throw new Exception("not mp4");
                boolean hasV = hasTrack(vFile, "video/");
                boolean hasA = hasTrack(vFile, "audio/");
                if (!hasV) throw new Exception("no video track");
                String vMime = videoMime(vFile);
                File muxFile = vFile;
                if (needsTranscode(vMime)) {
                    // Transcode ONCE before any audio work; test8
                    // enhanced audio 8x then mux-rejected av01.
                    avcFile = transcodeToAvc(ctx, vFile);
                    muxFile = avcFile;
                }
                if (hasA) {
                    if (avcFile == null) {
                        saveCombinedVideo(ctx, vFile, big.url);
                    } else {
                        File loud;
                        if (avcFile != null) {
                            // avcFile already done above; loudness
                            // alone (legacy path transcodes first
                            // to validate codec before audio work).
                            loud = enhanceToFile(ctx, vFile);
                        } else {
                            loud = enhanceToFile(ctx, vFile);
                        }
                        File out = new File(ctx.getCacheDir(),
                                "zen_fb_out_"
                                + System.currentTimeMillis() + ".mp4");
                        try {
                            noteOverall(95, "Zen：合成视频", -1);
                            muxVideoWithAudio(muxFile, loud, out);
                            validateAv(out, true, true);
                            validateDur(out, durationMs(vFile));
                            recordVideo(big.url, durationMs(vFile),
                                    "transcode");
                            saveToGallery(ctx, out, "Facebook_"
                                    + stamp() + ".mp4");
                            Diag.log("saved video=true via legacy "
                                    + "combined transcode mime=" + vMime);
                        } finally { out.delete(); loud.delete(); }
                    }
                    return;
                }
                long vDur = durationMs(vFile);
                // Audio mates: probed identity/duration matches
                // first (download one), then smallest-first scan.
                List<Cand> mates = new ArrayList<Cand>();
                Cand bigRep = big;
                if (bigRep.dur <= 0) bigRep.dur = vDur;
                for (Cand c : cands) {
                    if (c == big) continue;
                    if (c.probed && strictMate(bigRep, c, cands)) {
                        mates.add(c);
                    }
                }
                Collections.sort(mates, new Comparator<Cand>() {
                    public int compare(Cand a, Cand b) {
                        return a.size == b.size ? 0
                                : (a.size > b.size ? -1 : 1);
                    }
                });
                int tried = 0;
                // Enhance once per mate duration: bitrate variants
                // of the same audio must not re-run loudness.
                java.util.Map<Long, File> loudByDur =
                        new java.util.HashMap<Long, File>();
                try {
                for (Cand c : mates) {
                    if (tried >= 4) break;
                    tried++;
                    noteOverall(progFloor, "Zen：配对音频 " + tried
                            + "/" + Math.min(4, mates.size()), -1);
                    File aFile = new File(ctx.getCacheDir(),
                            "zen_fb_a_" + System.currentTimeMillis()
                            + "_" + tried + ".mp4");
                    try {
                        downloadFast(c, aFile, null);
                        if (!hasTrack(aFile, "audio/")
                                || hasTrack(aFile, "video/")
                                || !durationsTightMatch(
                                        durationMs(aFile), vDur)) {
                            continue;
                        }
                        long aDur = durationMs(aFile);
                        File loud = loudByDur.get(aDur);
                        if (loud == null) {
                            loud = enhanceToFile(ctx, aFile);
                            loudByDur.put(aDur, loud);
                        }
                        File out = new File(ctx.getCacheDir(),
                                "zen_fb_out_"
                                + System.currentTimeMillis() + ".mp4");
                        try {
                            noteOverall(95, "Zen：合成视频", -1);
                            muxVideoWithAudio(muxFile, loud, out);
                            validateAv(out, true, true);
                            validateDur(out, vDur);
                            recordVideo(big.url, vDur, "split");
                            saveToGallery(ctx, out,
                                    "Facebook_" + stamp() + ".mp4");
                            Diag.log("saved video=true via legacy pairing"
                                    + " codec=" + big.codecV);
                            return;
                        } finally { out.delete(); }
                    } catch (Exception e) {
                        lastError = e;
                        Diag.log("legacy audio mate failed: " + e);
                        // Mux codec rejection is a video problem,
                        // not a mate problem: stop, do not loop.
                        if (String.valueOf(e).contains("muxer")
                                || String.valueOf(e).contains(
                                        "add the track")) break;
                    } finally { aFile.delete(); }
                }
                } finally {
                    for (File f : loudByDur.values()) f.delete();
                }
                throw new Exception("只有视频轨，没有音频轨");
            } catch (Exception e) {
                lastError = e;
                Diag.log("legacy video candidate " + (vi + 1)
                        + "/" + maxV + " codec=" + big.codecV
                        + " failed: " + e);
            } finally {
                vFile.delete();
                if (avcFile != null) avcFile.delete();
            }
        }
        throw lastError != null ? lastError
                : new Exception("只有视频轨，没有音频轨");
    }

    // Audio save from probed metadata: download exactly one file
    // bound to the last saved video, or refuse ambiguous clusters
    // immediately (no串台, no scanning downloads).
    private static void saveAudioProbed(Context ctx, List<Cand> cands)
            throws Exception {
        boolean bound = clusterOverlapsLastVideo(currentUrls)
                && lastVideoDur > 0;
        Diag.log("audio binding bound=" + bound
                + " boundDur=" + (bound ? lastVideoDur : -1)
                + " boundIdentity=" + identityTag(
                        bound ? lastVideoIdentity : null));
        Cand chosen = null;
        if (bound) {
            for (Cand c : cands) {
                if (!c.probed || !c.hasA) continue;
                boolean idMatch = isId(lastVideoIdentity)
                        && lastVideoIdentity.equals(c.identity);
                if (isId(lastVideoIdentity)) {
                    // Strict: duration-only audio串台 in test9 diag
                    // (14978ms mate for a 15554ms video, other id).
                    if (!idMatch
                            || !durationsTightMatch(c.dur, lastVideoDur)) {
                        continue;
                    }
                } else if (!durationsTightMatch(c.dur, lastVideoDur)) {
                    continue;
                }
                // Prefer audio-only (small, best bitrate = largest);
                // combined only as fallback (smallest = fastest).
                if (chosen == null
                        || (!c.hasV && chosen.hasV)
                        || (!c.hasV && !chosen.hasV && c.size > chosen.size)
                        || (c.hasV && chosen.hasV && c.size < chosen.size)) {
                    chosen = c;
                }
            }
            if (chosen == null) {
                throw new Exception("没找到与当前视频匹配的音频");
            }
        } else {
            // Same deterministic binding as video: player-bound
            // identity, else group scoring, else internal frame
            // match. No save-video-first loop.
            List<Group> groups = scoreGroups(cands);
            Group top = groups.isEmpty() ? null : groups.get(0);
            boolean audioTopBad = top != null && !top.playerBound
                    && !aspectCompatible(top, cands);
            boolean audioCompat = false;
            if (audioTopBad) {
                for (Group g : groups) {
                    if (g != top && (g.combined
                            || g.audioMate != null)
                            && aspectCompatible(g, cands)) {
                        audioCompat = true; break;
                    }
                }
            }
            if (top != null && groups.size() > 1
                    && (ambiguous(top, groups.get(1))
                    || (audioTopBad && audioCompat))) {
                top = frameMatchGroup(ctx, groups, cands);
            }
            if (top == null) {
                throw new Exception(
                        "这次没确认到当前音频，已停止避免下错");
            }
            Diag.log("audio group identity="
                    + identityTag(top.bestAny == null ? null
                            : top.bestAny.identity)
                    + " playerBound=" + top.playerBound);
            for (Cand c : cands) {
                if (!c.probed || !c.hasA
                        || !top.memberUrls.contains(c.url)) continue;
                if (chosen == null || (!c.hasV && chosen.hasV)
                        || (!c.hasV && !chosen.hasV
                                && c.size > chosen.size)
                        || (c.hasV && chosen.hasV
                                && c.size < chosen.size)) {
                    chosen = c;
                }
            }
            if (chosen == null) chosen = top.audioMate;
            if (chosen == null) {
                throw new Exception(
                        "这次没确认到当前音频，已停止避免下错");
            }
        }
        Diag.log("audio chosen size=" + chosen.size + " dur=" + chosen.dur
                + " combined=" + chosen.hasV
                + " identity=" + identityTag(chosen.identity));
        File tmp = new File(ctx.getCacheDir(),
                "zen_fb_acand_" + System.currentTimeMillis() + ".mp4");
        try {
            downloadFast(chosen, tmp, new DlTracker(chosen.size));
            if (!isMp4(tmp) || !hasTrack(tmp, "audio/")) {
                throw new Exception("audio rendition invalid");
            }
            if (bound && !durationsTightMatch(durationMs(tmp),
                    lastVideoDur)) {
                throw new Exception("没找到与当前视频匹配的音频");
            }
            saveAudioFrom(ctx, tmp);
        } finally { tmp.delete(); }
    }

    private static long probeSize(String url) {
        try {
            String u = url.startsWith("http://")
                    ? "https://" + url.substring(7) : url;
            HttpURLConnection conn =
                    (HttpURLConnection) new URL(u).openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(8000);
            conn.setRequestMethod("HEAD");
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36");
            long len = conn.getContentLengthLong();
            conn.disconnect();
            return len;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static long durationMs(File file) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(file.getAbsolutePath());
            long durUs = 0;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                if (f.containsKey(MediaFormat.KEY_DURATION)) {
                    durUs = Math.max(durUs,
                            f.getLong(MediaFormat.KEY_DURATION));
                }
            }
            return durUs > 0 ? durUs / 1000 : -1;
        } catch (Throwable t) {
            return -1;
        } finally {
            ex.release();
        }
    }

    private static void validateDur(File out, long expectedMs)
            throws Exception {
        long got = durationMs(out);
        if (expectedMs > 0 && got > 0
                && !durationsMatch(got, expectedMs)) {
            throw new Exception("output duration mismatch got=" + got
                    + " expected=" + expectedMs);
        }
    }
    private static boolean durationsMatch(long a, long b) {
        if (a <= 0 || b <= 0) return true;
        long diff = Math.abs(a - b);
        return diff <= Math.max(2000, Math.max(a, b) / 10);
    }

    private static String stamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date());
    }

    private static void saveCombinedVideo(Context ctx, File tmp,
            String url) throws Exception {
        validateAv(tmp, true, true);
        recordVideo(url, durationMs(tmp), "combined");
        File loudAudio = new File(ctx.getCacheDir(),
                "zen_fb_loud_" + System.currentTimeMillis() + ".m4a");
        File loudVideo = new File(ctx.getCacheDir(),
                "zen_fb_loud_" + System.currentTimeMillis() + ".mp4");
        try {
            File toSave = tmp;
            double gain = -1;
            try {
                gain = enhanceAudio(ctx, tmp, loudAudio);
                if (gain > 0 && hasTrack(loudAudio, "audio/")) {
                    muxVideoWithAudio(tmp, loudAudio, loudVideo);
                    validateAv(loudVideo, true, true);
                    // Doubled-duration output (test9: 15554 ->
                    // 30928) must never be saved; keep original.
                    validateDur(loudVideo, durationMs(tmp));
                    toSave = loudVideo;
                }
            } catch (Throwable t) {
                Diag.log("loudness failed, keep original: " + t);
                toSave = tmp;
            }
            Diag.log("video loudness gain=" + gain);
            saveToGallery(ctx, toSave, "Facebook_" + stamp() + ".mp4");
            Diag.log("saved video=true via combined");
        } finally {
            loudAudio.delete();
            loudVideo.delete();
        }
    }

    private static void saveSplitVideo(Context ctx, File vFile,
            File aFile, String url, long dur) throws Exception {
        validateAv(vFile, true, false);
        recordVideo(url, dur > 0 ? dur : durationMs(vFile), "split");
        if (!hasTrack(aFile, "audio/")) {
            throw new Exception("split audio invalid");
        }
        File loudAudio = new File(ctx.getCacheDir(),
                "zen_fb_loud_" + System.currentTimeMillis() + ".m4a");
        File out = new File(ctx.getCacheDir(),
                "zen_fb_out_" + System.currentTimeMillis() + ".mp4");
        try {
            File audioForMux = null;
            double gain = -1;
            try {
                gain = enhanceAudio(ctx, aFile, loudAudio);
                if (gain > 0 && hasTrack(loudAudio, "audio/")) {
                    audioForMux = loudAudio;
                }
            } catch (Throwable t) {
                Diag.log("split loudness failed, original audio: " + t);
            }
            if (audioForMux == null) {
                extractAudioTrack(aFile, loudAudio);
                audioForMux = loudAudio;
            }
            Diag.log("split video loudness gain=" + gain);
            muxVideoWithAudio(vFile, audioForMux, out);
            validateAv(out, true, true);
            validateDur(out, dur > 0 ? dur : durationMs(vFile));
            saveToGallery(ctx, out, "Facebook_" + stamp() + ".mp4");
            Diag.log("saved video=true via split mux");
        } finally {
            loudAudio.delete();
            out.delete();
        }
    }

    private static void saveAudioFrom(Context ctx, File tmp)
            throws Exception {
        File m4a = new File(ctx.getCacheDir(),
                "zen_fb_audio_" + System.currentTimeMillis() + ".m4a");
        try {
            boolean enhanced = false;
            double gain = -1;
            try {
                gain = enhanceAudio(ctx, tmp, m4a);
                enhanced = gain > 0 && hasTrack(m4a, "audio/");
            } catch (Throwable t) {
                Diag.log("audio enhance failed, remux: " + t);
            }
            if (!enhanced) extractAudioTrack(tmp, m4a);
            Diag.log("audio loudness gain=" + gain);
            validateAv(m4a, false, true);
            saveAudioToMusic(ctx, m4a, "Facebook_" + stamp() + ".m4a");
            Diag.log("saved video=false");
        } finally {
            m4a.delete();
        }
    }

private static DashSelection parseDash(String xml) throws Exception {
        DashSelection sel = new DashSelection();
        XmlPullParser p = XmlPullParserFactory.newInstance().newPullParser();
        p.setInput(new StringReader(xml));
        String setMime = null, setCodecs = null;
        int setWidth = 0, setHeight = 0;
        DashRep cur = null;
        int event = p.getEventType();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                String tag = p.getName();
                if ("AdaptationSet".equals(tag)) {
                    setMime = p.getAttributeValue(null, "mimeType");
                    setCodecs = p.getAttributeValue(null, "codecs");
                    setWidth = (int) parseLong(p.getAttributeValue(null, "width"));
                    setHeight = (int) parseLong(p.getAttributeValue(null, "height"));
                } else if ("Representation".equals(tag)) {
                    cur = new DashRep();
                    cur.mime = firstNonNull(
                            p.getAttributeValue(null, "mimeType"), setMime);
                    cur.codecs = firstNonNull(
                            p.getAttributeValue(null, "codecs"), setCodecs);
                    cur.bandwidth = parseLong(p.getAttributeValue(null, "bandwidth"));
                    cur.width = (int) parseLong(p.getAttributeValue(null, "width"));
                    if (cur.width == 0) cur.width = setWidth;
                    cur.height = (int) parseLong(p.getAttributeValue(null, "height"));
                    if (cur.height == 0) cur.height = setHeight;
                } else if ("BaseURL".equals(tag) && cur != null) {
                    String u = p.nextText();
                    if (u != null) cur.url = u.trim();
                }
            } else if (event == XmlPullParser.END_TAG) {
                String tag = p.getName();
                if ("Representation".equals(tag) && cur != null) {
                    if (cur.url != null && cur.url.startsWith("http")) {
                        sel.total++;
                        String mime = cur.mime == null ? "" : cur.mime;
                        String codecs = cur.codecs == null ? "" : cur.codecs;
                        if (mime.startsWith("video/")
                                || codecs.startsWith("avc")
                                || codecs.startsWith("hev")
                                || codecs.startsWith("vp09")
                                || codecs.startsWith("av01")) {
                            sel.videoCount++;
                            sel.videos.add(cur);
                        } else if (mime.startsWith("audio/")
                                || codecs.startsWith("mp4a")) {
                            sel.audioCount++;
                            if (betterAudio(cur, sel.audio)) sel.audio = cur;
                        }
                    }
                    cur = null;
                } else if ("AdaptationSet".equals(tag)) {
                    setMime = null;
                    setCodecs = null;
                    setWidth = 0;
                    setHeight = 0;
                }
            }
            event = p.next();
        }
        Collections.sort(sel.videos, new Comparator<DashRep>() {
            public int compare(DashRep a, DashRep b) {
                int ra = codecRank(a), rb = codecRank(b);
                if (ra != rb) return ra - rb;
                long pa = (long) a.width * a.height;
                long pb = (long) b.width * b.height;
                if (pa != pb) return pa > pb ? -1 : 1;
                if (a.bandwidth != b.bandwidth)
                    return a.bandwidth > b.bandwidth ? -1 : 1;
                return 0;
            }
        });
        sel.video = sel.videos.isEmpty() ? null : sel.videos.get(0);
        StringBuilder reps = new StringBuilder();
        for (DashRep r : sel.videos) {
            if (reps.length() > 0) reps.append(" | ");
            reps.append(r.codecs).append(" ").append(r.width)
                    .append("x").append(r.height)
                    .append(" bw=").append(r.bandwidth);
        }
        Diag.log("dash video reps ranked: " + reps);
        Diag.log("dash representations total=" + sel.total
                + " video=" + sel.videoCount + " audio=" + sel.audioCount
                + " selVideo=" + repSummary(sel.video)
                + " selAudio=" + repSummary(sel.audio));
        return sel;
    }

private static String firstNonNull(String a, String b) {
        return a != null ? a : b;
    }

private static long parseLong(String s) {
        try {
            return s == null ? 0 : Long.parseLong(s.trim());
        } catch (Throwable t) {
            return 0;
        }
    }

private static int codecRank(DashRep r) {
        String c = r.codecs == null ? "" : r.codecs;
        if (c.startsWith("avc1") || c.startsWith("avc")) return 0;
        if (c.startsWith("hev1") || c.startsWith("hvc1")
                || c.startsWith("hev") || c.startsWith("hvc")) return 1;
        if (c.startsWith("av01") || c.startsWith("vp09")
                || c.startsWith("vp08")) return 9;
        return 3;
    }

private static boolean betterAudio(DashRep c, DashRep best) {
        if (best == null) return true;
        boolean cMp4a = c.codecs != null && c.codecs.startsWith("mp4a");
        boolean bMp4a = best.codecs != null && best.codecs.startsWith("mp4a");
        if (cMp4a != bMp4a) return cMp4a;
        return c.bandwidth > best.bandwidth;
    }

private static String repSummary(DashRep r) {
        if (r == null) return "none";
        String where = "?";
        try {
            URL u = new URL(r.url);
            String path = u.getPath();
            int cut = path.lastIndexOf('/');
            where = u.getHost() + (cut > 0 ? path.substring(0, cut + 1) : "/");
        } catch (Throwable ignored) {
        }
        return r.mime + "/" + r.codecs + " bw=" + r.bandwidth
                + " " + r.width + "x" + r.height + " " + where;
    }

private static void saveDashVideo(Context ctx, DashSelection sel)
            throws Exception {
        long stamp = System.currentTimeMillis();
        File vTmp = new File(ctx.getCacheDir(), "zen_fb_dash_v_" + stamp + ".mp4");
        File aTmp = new File(ctx.getCacheDir(), "zen_fb_dash_a_" + stamp + ".mp4");
        File loudAudio = new File(ctx.getCacheDir(), "zen_fb_dash_loud_" + stamp + ".m4a");
        File out = new File(ctx.getCacheDir(), "zen_fb_dash_out_" + stamp + ".mp4");
        // test22: never download AV1 renditions the muxer will
        // reject (diag: 8 AV1 attempts, bw up to 11Mbps, all fail).
        // No AVC/HEVC in manifest -> fail fast to progressive URL.
        java.util.List<DashRep> muxable = new ArrayList<DashRep>();
        for (DashRep r : sel.videos) if (codecRank(r) <= 1) muxable.add(r);
        boolean dashTranscode = muxable.isEmpty();
        if (dashTranscode) {
            // Only av01/vp9 in manifest: download best + transcode
            // to AVC (test9) instead of failing to progressive.
            Diag.log("dash no avc/hevc, transcode best rendition");
            muxable.add(sel.videos.get(0));
        }
        sel.videos = muxable;
        sel.video = muxable.get(0);
        final File[] dashLoudBox = new File[1];
        Diag.log("dash selected codec=" + sel.video.codecs + " "
                + sel.video.width + "x" + sel.video.height
                + " bw=" + sel.video.bandwidth);
        try {
            // Parallel: audio + best video rendition together.
            final Exception[] dlErr = new Exception[1];
            final DlTracker dashTr = new DlTracker(
                    Math.max(1, sel.video.bandwidth) / 8 * 60
                    + Math.max(1, sel.audio.bandwidth) / 8 * 60);
            Thread audioThread = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        downloadFast(candOf(sel.audio.url, -1), aTmp, dashTr);
                    } catch (Exception e) { dlErr[0] = e; }
                }
            }, "zen-fb-audio-dl");
            audioThread.start();
            downloadFast(candOf(sel.video.url, -1), vTmp, dashTr);
            audioThread.join();
            if (dlErr[0] != null) throw dlErr[0];
            if (!isMp4(aTmp) || !hasTrack(aTmp, "audio/")) {
                throw new Exception("dash audio rendition invalid");
            }
            double gain = -1;
            File audioForMux = null;
            // When transcode is unavoidable, loudness runs in
            // parallel with it (started here, joined in attempt).
            Thread dashLoudThread = null;
            if (dashTranscode) {
                dashLoudThread = new Thread(new Runnable() {
                    public void run() {
                        try {
                            dashLoudBox[0] = enhanceToFile(ctx, aTmp);
                        } catch (Throwable ignored) {}
                    }
                }, "zen-fb-loudness");
                dashLoudThread.start();
            }
            try {
                if (dashTranscode) throw new Exception("parallel");
                gain = enhanceAudio(ctx, aTmp, loudAudio);
                if (gain > 0 && hasTrack(loudAudio, "audio/")) {
                    audioForMux = loudAudio;
                }
            } catch (Throwable t) {
                Diag.log("dash loudness failed, original audio mux: " + t);
            }
            if (audioForMux == null && !dashTranscode) {
                extractAudioTrack(aTmp, loudAudio);
                audioForMux = loudAudio;
            }
            Diag.log("dash video loudness gain=" + gain);
            // Try ranked renditions best-first; a codec the muxer
            // rejects (e.g. AV1 on Android 10) falls through to the
            // next representation instead of failing the whole save.
            // Video samples are copied as-is: MP4 is only the
            // container, picture quality is untouched.
            Exception lastError = null;
            List<DashRep> attempts = sel.videos.isEmpty()
                    ? Collections.singletonList(sel.video) : sel.videos;
            for (int i = 0; i < Math.min(3, attempts.size()); i++) {
                DashRep rep = attempts.get(i);
                try {
                    Diag.log("dash video attempt " + (i + 1) + "/"
                            + attempts.size() + " " + repSummary(rep));
                    if (i > 0) downloadFast(candOf(rep.url, -1), vTmp, null);
                    if (!isMp4(vTmp) || !hasTrack(vTmp, "video/")) {
                        throw new Exception("dash video rendition invalid");
                    }
                    File muxSrc = vTmp;
                    File dashAvc = null;
                    try {
                    if (dashTranscode
                            || needsTranscode(videoMime(vTmp))) {
                        dashAvc = transcodeToAvc(ctx, vTmp);
                        muxSrc = dashAvc;
                        if (dashLoudThread != null) {
                            dashLoudThread.join();
                            if (dashLoudBox[0] != null) {
                                audioForMux = dashLoudBox[0];
                            }
                        }
                        if (audioForMux == null) {
                            extractAudioTrack(aTmp, loudAudio);
                            audioForMux = loudAudio;
                        }
                    }
                    if (out.exists()) out.delete();
                    noteOverall(95, "Zen：合成视频", -1);
                    muxVideoWithAudio(muxSrc, audioForMux, out);
                    validateAv(out, true, true);
                    validateDur(out, durationMs(vTmp));
                    String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                            .format(new Date());
                    recordVideo(rep.url, durationMs(vTmp), "dash");
                    saveToGallery(ctx, out, "Facebook_" + ts + ".mp4");
                    Diag.log("dash video saved attempt=" + (i + 1)
                            + " codec=" + rep.codecs + " " + rep.width
                            + "x" + rep.height + " bw=" + rep.bandwidth);
                    return;
                    } finally {
                        if (dashAvc != null) dashAvc.delete();
                    }
                } catch (Throwable t) {
                    lastError = t instanceof Exception
                            ? (Exception) t : new Exception(String.valueOf(t));
                    Diag.log("dash video attempt " + (i + 1) + " failed codec="
                            + rep.codecs + " err=" + t);
                }
            }
            throw lastError != null ? lastError
                    : new Exception("no dash video rendition worked");
        } finally {
            vTmp.delete();
            aTmp.delete();
            loudAudio.delete();
            if (dashLoudBox[0] != null) dashLoudBox[0].delete();
            out.delete();
        }
    }

private static void saveDashAudio(Context ctx, DashSelection sel)
            throws Exception {
        long stamp = System.currentTimeMillis();
        File aTmp = new File(ctx.getCacheDir(), "zen_fb_dash_a_" + stamp + ".mp4");
        File m4a = new File(ctx.getCacheDir(), "zen_fb_dash_audio_" + stamp + ".m4a");
        try {
            downloadFast(candOf(sel.audio.url, -1), aTmp, new DlTracker(1048576));
            if (!isMp4(aTmp) || !hasTrack(aTmp, "audio/")) {
                throw new Exception("dash audio rendition invalid");
            }
            if (clusterOverlapsLastVideo(currentUrls)
                    && isId(lastVideoIdentity)
                    && isId(identityOf(sel.audio.url))
                    && !lastVideoIdentity.equals(
                            identityOf(sel.audio.url))) {
                throw new Exception("dash audio identity mismatch");
            }
            if (clusterOverlapsLastVideo(currentUrls)
                    && lastVideoDur > 0
                    && !durationsTightMatch(durationMs(aTmp),
                            lastVideoDur)) {
                throw new Exception("dash audio dur mismatch bound="
                        + lastVideoDur + " got=" + durationMs(aTmp));
            }
            double gain = -1;
            boolean enhanced = false;
            try {
                gain = enhanceAudio(ctx, aTmp, m4a);
                enhanced = gain > 0 && hasTrack(m4a, "audio/");
            } catch (Throwable t) {
                Diag.log("dash audio enhance failed, remux: " + t);
            }
            if (!enhanced) extractAudioTrack(aTmp, m4a);
            Diag.log("dash audio loudness gain=" + gain);
            validateAv(m4a, false, true);
            String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                    .format(new Date());
            saveAudioToMusic(ctx, m4a, "Facebook_" + ts + ".m4a");
        } finally {
            aTmp.delete();
            m4a.delete();
        }
    }

private static void validateAv(File file, boolean needVideo,
                                   boolean needAudio) throws Exception {
        if (!isMp4(file) || file.length() < 10240) {
            throw new Exception("output too small/not mp4 size=" + file.length());
        }
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(file.getAbsolutePath());
            boolean hasVideo = false, hasAudio = false;
            long durationUs = 0;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) hasVideo = true;
                if (mime != null && mime.startsWith("audio/")) hasAudio = true;
                if (f.containsKey(MediaFormat.KEY_DURATION)) {
                    durationUs = Math.max(durationUs,
                            f.getLong(MediaFormat.KEY_DURATION));
                }
            }
            Diag.log("validate " + file.getName() + " size=" + file.length()
                    + " video=" + hasVideo + " audio=" + hasAudio
                    + " durationMs=" + (durationUs / 1000));
            if (needVideo && !hasVideo) throw new Exception("no video track");
            if (needAudio && !hasAudio) throw new Exception("no audio track");
            if (durationUs <= 0) throw new Exception("no duration");
        } finally {
            ex.release();
        }
    }

private static boolean hasTrack(File file, String mimePrefix) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith(mimePrefix)) return true;
            }
            return false;
        } catch (Throwable t) {
            return false;
        } finally {
            ex.release();
        }
    }

private static String videoMime(File file) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String mime = ex.getTrackFormat(i)
                        .getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) return mime;
            }
        } catch (Throwable ignored) {
        } finally { ex.release(); }
        return null;
    }
    private static boolean needsTranscode(String mime) {
        return mime != null && (mime.contains("av01")
                || mime.contains("vp9") || mime.contains("vp8"));
    }

    // test9: av01/vp9 -> AVC transcode (Android 10 MediaMuxer
    // rejects av01/vp09 tracks; FB may serve only those).
    // ByteBuffer decode -> AVC encode, progress by PTS, stall
    // timeout instead of hanging. Caller deletes returned file.
    private static File transcodeToAvc(Context ctx, File in)
            throws Exception {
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
        long bitrate = 0;
        if (srcFmt.containsKey(MediaFormat.KEY_BIT_RATE)) {
            bitrate = srcFmt.getInteger(MediaFormat.KEY_BIT_RATE);
        }
        if (bitrate <= 0 && durUs > 0) {
            bitrate = in.length() * 8L * 1000000L / durUs;
        }
        // AV1/VP9 are more efficient than AVC: give headroom.
        bitrate = Math.max(500000,
                Math.min(20000000, bitrate * 18 / 10));
        int rotation = rotationDegrees(srcFmt);
        Diag.log("transcode start mime=" + mime + " " + width + "x"
                + height + " fps=" + fps + " bitrate=" + bitrate
                + " durMs=" + (durUs / 1000));
        noteOverall(72, "Zen：转码视频", -1);

        MediaCodec decoder = MediaCodec.createDecoderByType(mime);
        try {
            srcFmt.setInteger(MediaFormat.KEY_PRIORITY, 1);
            srcFmt.setInteger("operating-rate", Integer.MAX_VALUE);
        } catch (Throwable ignored) {}
        decoder.configure(srcFmt, null, null, 0);

        MediaCodec encoder = MediaCodec.createEncoderByType("video/avc");
        int colorFormat = MediaCodecInfo.CodecCapabilities
                .COLOR_FormatYUV420SemiPlanar;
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
            Diag.log("transcode encoder colorFormat=" + colorFormat
                    + " flex=" + flex);
        } catch (Throwable ignored) {}
        MediaFormat encFmt = MediaFormat.createVideoFormat(
                "video/avc", width, height);
        encFmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat);
        encFmt.setInteger(MediaFormat.KEY_BIT_RATE, (int) bitrate);
        encFmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        encFmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        if (colorFormat != MediaCodecInfo.CodecCapabilities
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

        File out = new File(ctx.getCacheDir(),
                "zen_fb_avc_" + System.currentTimeMillis() + ".mp4");
        MediaMuxer muxer = new MediaMuxer(out.getAbsolutePath(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        if (rotation != 0) {
            try { muxer.setOrientationHint(rotation); }
            catch (Throwable ignored) {}
        }
        decoder.start();
        encoder.start();
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inDone = false, decDone = false, encDone = false;
        boolean muxStarted = false;
        int outTrack = -1;
        long frames = 0, lastPts = -1, firstPts = -1;
        long lastProgress = System.currentTimeMillis();
        long t0 = lastProgress;
        try {
            long deadlineMs = Math.max(60000L,
                    (durUs / 1000L) * 16 / 10);
            while (!encDone) {
                if (System.currentTimeMillis() - t0 > deadlineMs) {
                    throw new Exception("transcode deadline frames="
                            + frames + " deadlineMs=" + deadlineMs);
                }
                if (System.currentTimeMillis() - lastProgress > 20000) {
                    throw new Exception("transcode stalled frames="
                            + frames);
                }
                // Feed decoder.
                if (!inDone) {
                    int idx = decoder.dequeueInputBuffer(0);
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
                        lastProgress = System.currentTimeMillis();
                    }
                }
                // Drain one decoder frame -> encoder.
                if (!decDone) {
                    int oidx = decoder.dequeueOutputBuffer(info, 5000);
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
                                            - lastProgress > 20000) {
                                        throw new Exception(
                                                "transcode encoder stalled");
                                    }
                                }
                            }
                            int qsize = fillEncoderInput(encoder, eidx,
                                    img, width, height, colorFormat);
                            encoder.queueInputBuffer(eidx, 0, qsize,
                                    pts, 0);
                            frames++;
                            lastProgress = System.currentTimeMillis();
                            if (durUs > 0) {
                                int pct = 72 + (int) Math.min(20,
                                        20 * pts / durUs);
                                noteOverall(pct, "Zen：转码视频", -1);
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
                                            - lastProgress > 20000) {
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
                || !hasTrack(out, "video/")) {
            out.delete();
            throw new Exception("transcode produced no video frames="
                    + frames);
        }
        Diag.log("transcode done frames=" + frames + " size="
                + out.length() + " inMs="
                + (System.currentTimeMillis() - t0));
        noteOverall(93, "Zen：转码完成", -1);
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
        for (int y = 0; y < height; y++) {
            ByteBuffer src = planes[0].getBuffer();
            int row = planes[0].getRowStride() * (crop.top + y)
                    + planes[0].getPixelStride() * crop.left;
            for (int x = 0; x < width; x++) {
                buf.put(y < ch && x < cw
                        ? src.get(row + x * planes[0].getPixelStride())
                        : (byte) 16);
            }
        }
        int uvW = width / 2, uvH = height / 2;
        if (colorFormat == MediaCodecInfo.CodecCapabilities
                .COLOR_FormatYUV420SemiPlanar) {
            for (int y = 0; y < uvH; y++) {
                for (int x = 0; x < uvW; x++) {
                    buf.put(chromaAt(planes[1], crop, x, y, cw, ch));
                    buf.put(chromaAt(planes[2], crop, x, y, cw, ch));
                }
            }
        } else { // Planar I420
            for (int p = 1; p <= 2; p++) {
                for (int y = 0; y < uvH; y++) {
                    for (int x = 0; x < uvW; x++) {
                        buf.put(chromaAt(planes[p], crop, x, y, cw, ch));
                    }
                }
            }
        }
        return width * height * 3 / 2;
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

private static void muxVideoWithAudio(File original, File enhancedAudio,
                                          File out) throws Exception {
        long vFirstUs = firstSampleTimeUs(original, "video/");
        long aOrigFirstUs = firstSampleTimeUs(original, "audio/");
        long aFirstUs = firstSampleTimeUs(enhancedAudio, "audio/");
        if (vFirstUs < 0) vFirstUs = 0;
        if (aFirstUs < 0) aFirstUs = 0;
        long audioOffsetUs = aOrigFirstUs - vFirstUs;
        if (audioOffsetUs < 0 || audioOffsetUs > 2000000) {
            audioOffsetUs = 0;
        }
        Diag.log("mux pts vFirst=" + vFirstUs + " aOrigFirst="
                + aOrigFirstUs + " aFirst=" + aFirstUs
                + " offset=" + audioOffsetUs);
        MediaExtractor vEx = new MediaExtractor();
        MediaExtractor aEx = new MediaExtractor();
        MediaMuxer muxer = null;
        boolean muxerStarted = false;
        try {
            vEx.setDataSource(original.getAbsolutePath());
            aEx.setDataSource(enhancedAudio.getAbsolutePath());
            int vTrack = -1;
            int aTrack = -1;
            MediaFormat vFmt = null;
            MediaFormat aFmt = null;
            for (int i = 0; i < vEx.getTrackCount(); i++) {
                MediaFormat f = vEx.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    vTrack = i;
                    vFmt = f;
                    break;
                }
            }
            for (int i = 0; i < aEx.getTrackCount(); i++) {
                MediaFormat f = aEx.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    aTrack = i;
                    aFmt = f;
                    break;
                }
            }
            if (vTrack < 0) throw new Exception("no video track");
            if (aTrack < 0) throw new Exception("no enhanced audio track");
            vEx.selectTrack(vTrack);
            aEx.selectTrack(aTrack);
            muxer = new MediaMuxer(out.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int rotation = rotationDegrees(vFmt);
            if (rotation != 0) {
                try {
                    muxer.setOrientationHint(rotation);
                } catch (Throwable ignored) {
                }
            }
            int outV = muxer.addTrack(vFmt);
            int outA = muxer.addTrack(aFmt);
            muxer.start();
            muxerStarted = true;
            int bufSize = Math.max(maxInputSize(vFmt), maxInputSize(aFmt));
            ByteBuffer buffer = ByteBuffer.allocate(bufSize);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long written = 0;
            long lastVPts = -1, lastAPts = -1;
            while (true) {
                long vTime = vEx.getSampleTime();
                long aTime = aEx.getSampleTime();
                if (vTime < 0 && aTime < 0) break;
                long vNorm = vTime < 0 ? -1 : vTime - vFirstUs;
                long aNorm = aTime < 0 ? -1
                        : aTime - aFirstUs + audioOffsetUs;
                boolean takeVideo = aTime < 0
                        || (vTime >= 0 && vNorm <= aNorm);
                if (takeVideo) {
                    int size = vEx.readSampleData(buffer, 0);
                    if (size < 0) {
                        // Extractor reported a time but no data;
                        // advance defensively to avoid spinning.
                        if (!vEx.advance()) break;
                        continue;
                    }
                    info.offset = 0;
                    info.size = size;
                    if ((vEx.getSampleFlags()
                            & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        info.presentationTimeUs = Math.max(
                                Math.max(0, vNorm), lastVPts + 1);
                        lastVPts = info.presentationTimeUs;
                        info.flags = vEx.getSampleFlags();
                        muxer.writeSampleData(outV, buffer, info);
                        written++;
                    }
                    vEx.advance();
                } else {
                    int size = aEx.readSampleData(buffer, 0);
                    if (size < 0) {
                        if (!aEx.advance()) break;
                        continue;
                    }
                    info.offset = 0;
                    info.size = size;
                    if ((aEx.getSampleFlags()
                            & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        info.presentationTimeUs = Math.max(
                                Math.max(0, aNorm), lastAPts + 1);
                        lastAPts = info.presentationTimeUs;
                        info.flags = aEx.getSampleFlags();
                        muxer.writeSampleData(outA, buffer, info);
                        written++;
                    }
                    aEx.advance();
                }
            }
            if (written == 0) throw new Exception("mux wrote no samples");
            muxer.stop();
            muxerStarted = false;
        } finally {
            if (muxer != null) {
                if (muxerStarted) {
                    try {
                        muxer.stop();
                    } catch (Throwable ignored) {
                    }
                }
                try {
                    muxer.release();
                } catch (Throwable ignored) {
                }
            }
            vEx.release();
            aEx.release();
        }
        if (out.length() == 0) throw new Exception("mux output empty");
    }

private static int maxInputSize(MediaFormat fmt) {
        int size = 1024 * 1024;
        try {
            if (fmt != null && fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                size = Math.max(size, fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
            }
        } catch (Throwable ignored) {
        }
        return Math.min(size, 16 * 1024 * 1024);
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

private static long firstSampleTimeUs(File file, String mimePrefix) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith(mimePrefix)) {
                    ex.selectTrack(i);
                    return ex.getSampleTime();
                }
            }
            return -1;
        } catch (Throwable t) {
            return -1;
        } finally {
            ex.release();
        }
    }

private static void extractAudioTrack(File video, File out) throws Exception {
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
        if (audioTrack < 0) {
            ex.release();
            throw new Exception("no audio track");
        }
        ex.selectTrack(audioTrack);
        MediaMuxer muxer = new MediaMuxer(out.getAbsolutePath(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        boolean started = false;
        long written = 0;
        try {
            int outTrack = muxer.addTrack(fmt);
            muxer.start();
            started = true;
            ByteBuffer buffer = ByteBuffer.allocate(1024 * 1024);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long lastPts = -1;
            long firstPts = -1;
            while (true) {
                int size = ex.readSampleData(buffer, 0);
                if (size < 0) break;
                if ((ex.getSampleFlags()
                        & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    info.offset = 0;
                    info.size = size;
                    long st = ex.getSampleTime();
                    if (firstPts < 0) firstPts = Math.max(0, st);
                    info.presentationTimeUs = Math.max(
                            Math.max(0, st - firstPts), lastPts + 1);
                    lastPts = info.presentationTimeUs;
                    info.flags = ex.getSampleFlags();
                    muxer.writeSampleData(outTrack, buffer, info);
                    written++;
                }
                ex.advance();
            }
            if (written == 0) throw new Exception("extract wrote no samples");
            muxer.stop();
            started = false;
        } finally {
            if (started) {
                try { muxer.stop(); } catch (Throwable ignored) { }
            }
            try { muxer.release(); } catch (Throwable ignored) { }
            ex.release();
        }
    }

private static double enhanceAudio(Context ctx, File video, File out)
            throws Exception {
        long enhanceT0 = System.currentTimeMillis();
        MediaExtractor ex = new MediaExtractor();
        ex.setDataSource(video.getAbsolutePath());
        int track = -1;
        MediaFormat srcFmt = null;
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) {
                track = i; srcFmt = f; break;
            }
        }
        if (track < 0) { ex.release(); return 0; }
        ex.selectTrack(track);
        String mime = srcFmt.getString(MediaFormat.KEY_MIME);
        int sampleRate = srcFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                ? srcFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
        int channels = srcFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                ? srcFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
        long durUs = srcFmt.containsKey(MediaFormat.KEY_DURATION)
                ? srcFmt.getLong(MediaFormat.KEY_DURATION) : 0;
        // PCM in memory when it fits (~64MB), file only for long audio.
        long estPcm = durUs > 0
                ? durUs / 1000000L * sampleRate * channels * 2 : 0;
        boolean memPcm = estPcm > 0 && estPcm <= 64L * 1024 * 1024;
        ByteArrayOutputStream memOut = memPcm
                ? new ByteArrayOutputStream((int) Math.min(estPcm, 33554432))
                : null;
        File pcmFile = memPcm ? null : new File(ctx.getCacheDir(),
                "zen_fb_pcm_" + System.currentTimeMillis() + ".pcm");
        OutputStream pcmOut = memPcm ? memOut
                : new BufferedOutputStream(new FileOutputStream(pcmFile),
                        262144);
        MediaCodec decoder = MediaCodec.createDecoderByType(mime);
        try {
            srcFmt.setInteger(MediaFormat.KEY_PRIORITY, 1);
            srcFmt.setInteger("operating-rate", Integer.MAX_VALUE);
        } catch (Throwable ignored) {}
        decoder.configure(srcFmt, null, null, 0);
        decoder.start();
        Loudness.Analyzer analyzer = new Loudness.Analyzer();
        long totalSamples = 0;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inDone = false, outDone = false;
        byte[] chunk = new byte[262144];
        // Fast pump (test7): queue/drain every ready buffer with
        // zero timeout; only block briefly when nothing moved.
        // The old alternating 10ms waits cost ~83s on 201s audio.
        while (!outDone) {
            boolean moved = false;
            while (!inDone) {
                int idx = decoder.dequeueInputBuffer(0);
                if (idx < 0) break;
                moved = true;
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
            while (true) {
                int oidx = decoder.dequeueOutputBuffer(info, 0);
                if (oidx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = decoder.getOutputFormat();
                    if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = of.getInteger(
                                MediaFormat.KEY_SAMPLE_RATE);
                    }
                    if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = of.getInteger(
                                MediaFormat.KEY_CHANNEL_COUNT);
                    }
                    moved = true;
                    continue;
                }
                if (oidx < 0) break;
                moved = true;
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
                if ((info.flags
                        & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    outDone = true;
                    break;
                }
            }
            if (!moved && !outDone) {
                // Nothing ready: one short blocking wait for output.
                int oidx = decoder.dequeueOutputBuffer(info, 5000);
                if (oidx >= 0) {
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
                    if ((info.flags
                            & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outDone = true;
                    }
                }
            }
            if (durUs > 0 && totalSamples > 0) {
                long frames = totalSamples / Math.max(1, channels);
                int pct = (int) Math.min(78,
                        70 + 8 * frames * 1000000L
                        / Math.max(1, durUs) / sampleRate);
                noteOverall(pct, "Zen：处理音频", -1);
            }
        }
        decoder.stop(); decoder.release(); ex.release();
        pcmOut.close();
        long decodeMs = System.currentTimeMillis() - enhanceT0;
        // HE-AAC / channel-report mismatch (test10): decoded PCM
        // frames were 2x the track duration (57167 -> 114149ms),
        // so the enhanced file was rejected and the original
        // (unenhanced) volume saved. Calibrate rate/channels
        // against the known duration before encoding.
        if (durUs > 0 && totalSamples > 0 && sampleRate > 0) {
            long frames = totalSamples / Math.max(1, channels);
            double expected = durUs / 1000000.0 * sampleRate;
            double ratio = expected > 0 ? frames / expected : 1;
            if (ratio > 1.7 && ratio < 2.3) {
                if (channels == 1) channels = 2;
                else sampleRate *= 2;
                Diag.log("enhance calibrate ratio=" + ratio
                        + " rate=" + sampleRate + " ch=" + channels);
            } else if (ratio > 0.42 && ratio < 0.58) {
                if (channels == 2) channels = 1;
                else sampleRate /= 2;
                Diag.log("enhance calibrate ratio=" + ratio
                        + " rate=" + sampleRate + " ch=" + channels);
            }
        }
        Loudness.Plan plan = analyzer.finish();
        double gain = plan.gain;
        Diag.log(plan.diag() + " decodeMs=" + decodeMs
                + " memPcm=" + memPcm);
        if (totalSamples == 0 || plan.gain == 0) {
            if (pcmFile != null) pcmFile.delete();
            return 0;
        }
        if (plan.skip) {
            if (pcmFile != null) pcmFile.delete();
            return -gain;
        }
        MediaFormat outFmt = MediaFormat.createAudioFormat(
                "audio/mp4a-latm", sampleRate, channels);
        outFmt.setInteger(MediaFormat.KEY_BIT_RATE,
                channels >= 2 ? 192000 : 128000);
        outFmt.setInteger(MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        outFmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 262144);
        try {
            outFmt.setInteger(MediaFormat.KEY_PRIORITY, 1);
            outFmt.setInteger("operating-rate", Integer.MAX_VALUE);
        } catch (Throwable ignored) {}
        MediaCodec encoder = MediaCodec.createEncoderByType(
                "audio/mp4a-latm");
        encoder.configure(outFmt, null, null,
                MediaCodec.CONFIGURE_FLAG_ENCODE);
        MediaMuxer muxer = new MediaMuxer(out.getAbsolutePath(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        encoder.start();
        byte[] memPcmBytes = memPcm ? memOut.toByteArray() : null;
        InputStream fis = memPcm
                ? new java.io.ByteArrayInputStream(memPcmBytes)
                : new java.io.BufferedInputStream(
                        new FileInputStream(pcmFile), 262144);
        boolean inDone2 = false, outDone2 = false, muxerStarted = false;
        long muxSamplesWritten = 0;
        int outTrack = -1;
        long framesQueued = 0;
        long totalFrames = Math.max(1,
                totalSamples / Math.max(1, channels));
        long encodeT0 = System.currentTimeMillis();
        byte[] inChunk = new byte[262144];
        while (!outDone2) {
            boolean moved = false;
            while (!inDone2) {
                int idx = encoder.dequeueInputBuffer(0);
                if (idx < 0) break;
                moved = true;
                ByteBuffer ib = encoder.getInputBuffer(idx);
                int want = Math.min(inChunk.length, ib.remaining());
                int rd = fis.read(inChunk, 0, want);
                if (rd < 0) {
                    encoder.queueInputBuffer(idx, 0, 0,
                            framesQueued * 1000000L / sampleRate,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    inDone2 = true;
                } else {
                    Loudness.apply(inChunk, rd, plan);
                    ib.clear(); ib.put(inChunk, 0, rd);
                    long pts = framesQueued * 1000000L / sampleRate;
                    encoder.queueInputBuffer(idx, 0, rd, pts, 0);
                    framesQueued += (rd / 2) / Math.max(1, channels);
                    int pct = (int) (framesQueued * 100 / totalFrames);
                    double sec = Math.max(0.2,
                            (System.currentTimeMillis() - encodeT0)
                            / 1000.0);
                    long eta = pct > 5
                            ? Math.round(sec * (100 - pct) / pct) : -1;
                    noteOverall(78 + pct * 14 / 100,
                            "Zen：处理音频", eta);
                }
            }
            while (true) {
                int oidx = encoder.dequeueOutputBuffer(info, 0);
                if (oidx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outTrack = muxer.addTrack(encoder.getOutputFormat());
                    muxer.start(); muxerStarted = true; moved = true;
                    continue;
                }
                if (oidx < 0) break;
                moved = true;
                ByteBuffer ob = encoder.getOutputBuffer(oidx);
                if (info.size > 0 && muxerStarted && ob != null
                        && (info.flags
                            & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    ob.position(info.offset);
                    ob.limit(info.offset + info.size);
                    muxer.writeSampleData(outTrack, ob, info);
                    muxSamplesWritten++;
                }
                encoder.releaseOutputBuffer(oidx, false);
                if ((info.flags
                        & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    outDone2 = true; break;
                }
            }
            if (!moved && !outDone2) {
                int oidx = encoder.dequeueOutputBuffer(info, 5000);
                if (oidx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outTrack = muxer.addTrack(encoder.getOutputFormat());
                    muxer.start(); muxerStarted = true;
                } else if (oidx >= 0) {
                    ByteBuffer ob = encoder.getOutputBuffer(oidx);
                    if (info.size > 0 && muxerStarted && ob != null
                            && (info.flags & MediaCodec
                                    .BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        muxer.writeSampleData(outTrack, ob, info);
                        muxSamplesWritten++;
                    }
                    encoder.releaseOutputBuffer(oidx, false);
                    if ((info.flags
                            & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outDone2 = true;
                    }
                }
            }
        }
        fis.close(); encoder.stop(); encoder.release();
        boolean muxOk = muxerStarted && muxSamplesWritten > 0;
        if (muxOk) {
            try { muxer.stop(); } catch (Throwable t) {
                Diag.log("enhance muxer stop failed samples="
                        + muxSamplesWritten + " err=" + t);
                muxOk = out.length() > 0 && hasTrack(out, "audio/");
            }
        }
        try { muxer.release(); } catch (Throwable ignored) {}
        if (pcmFile != null) pcmFile.delete();
        Diag.log("enhance done decodeMs=" + decodeMs + " encodeMs="
                + (System.currentTimeMillis() - encodeT0)
                + " verifyDurMs=" + durationMs(out)
                + " expectedMs=" + (durUs / 1000)
                + " rmsBefore=" + plan.rms + " gain=" + gain
                + " rmsTarget=" + plan.target);
        if (!muxOk || out.length() == 0) {
            throw new Exception("audio encode produced no output");
        }
        return gain;
    }

private static void saveAudioToMusic(Context ctx, File file, String name)
            throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, "audio/mp4");
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, REL_DIR_AUDIO);
            ContentResolver cr = ctx.getContentResolver();
            Uri item = cr.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cv);
            if (item == null) {
                String name2 = name.replaceFirst("(\\.[^.]+)$", "_2$1");
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name2);
                item = cr.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cv);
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
                    Environment.DIRECTORY_MUSIC), "Facebook");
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

private static void download(String url, File out, String label) throws Exception {
        String u = url.startsWith("http://") ? "https://" + url.substring(7) : url;
        HttpURLConnection conn = (HttpURLConnection) new URL(u).openConnection();
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(20000);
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
                        noteOverall(5 + pct * 65 / 100, label, eta);
                    } else {
                        noteOverall(30, label, -1);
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
                    Environment.DIRECTORY_MOVIES), "Facebook");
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
    }}
