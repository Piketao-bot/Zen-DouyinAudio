package com.zen.douyinaudio;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

// Bilibili save pipeline (module process), 1.5bug67, added 2026-12-12.
// Trigger: copy a Bilibili link inside PiliBro (see BiliHook).
// Copy once = save video, copy same video again within 120s = save
// audio; both loudness-enhanced via the shared Saver pipeline.
//
// Resolution uses Bilibili's public web API without login:
//   view    -> title + cid (page-aware)
//   playurl -> DASH streams (fnval=16); highest avc1 video + highest
//              audio; durl single-file mp4 as fallback.
// Unauthenticated quality is capped by Bilibili (often 720P/480P) —
// the diag logs accept_quality and the chosen stream so the cap is
// visible from evidence. CDN downloads need a bilibili.com Referer.
// The VM that builds this module is blocked by api.bilibili.com, so
// the first on-phone run is the real test; every step is diag-logged
// to Download/ZenBiliDiag.txt.
final class BiliSave {
    private static final String TAG = "ZenBili: ";
    private static final Pattern BV_PAT = Pattern.compile("BV[0-9A-Za-z]{10}");
    private static final long AUDIO_WINDOW_MS = 120000;
    private static final long DEDUPE_MS = 2000;

    private static volatile String lastResolvedKey = null;
    private static volatile long lastResolvedTime = 0;
    // Zen's own Bilibili login cookie, captured by BiliHook inside
    // PiliBro (1.5bug68). Sent only to *.bilibili.com API hosts,
    // never to CDN nodes, never logged.
    private static volatile String sessionCookie = null;
    // buvid3/buvid4 browser fingerprint from finger/spi. Without it
    // api.bilibili.com intermittently answers HTTP 412 (risk
    // control) — hit on-phone 2026-12-12 21:14 in PiliPlus.
    private static volatile String buvidCookie = null;

    private BiliSave() {
    }

    static String run(Context ctx, String bvid, String aid, String b23,
                      int page, String hookMode, long hookDt,
                      String cookie) throws Exception {
        sessionCookie = cookie;
        ensureBuvid(ctx, false);
        long t0 = System.currentTimeMillis();
        if (bvid == null && b23 != null) {
            bvid = resolveB23(ctx, b23);
        }
        String key = bvid != null ? "bv:" + bvid : "av:" + aid;
        // Authoritative mode decision (covers b23 tokens changing per
        // copy, where the hook-side key differs but the BV is the same).
        long now = System.currentTimeMillis();
        long dt = lastResolvedTime > 0 ? now - lastResolvedTime : -1;
        String mode = hookMode;
        if (key.equals(lastResolvedKey) && dt >= DEDUPE_MS && dt < AUDIO_WINDOW_MS
                && "bili_video".equals(hookMode)) {
            mode = "bili_audio";
        }
        BiliDiag.writeFromModule(ctx, "modeDecision hookMode=" + hookMode
                + " finalMode=" + mode + " key=" + key + " page=" + page
                + " dt=" + dt + " hookDt=" + hookDt);
        lastResolvedKey = key;
        lastResolvedTime = now;

        boolean audio = "bili_audio".equals(mode);
        Saver.toast(ctx, audio ? "正在保存音频…" : "正在保存视频…");

        // ---- view: title + cid ----
        String viewUrl = "https://api.bilibili.com/x/web-interface/view?"
                + (bvid != null ? "bvid=" + bvid : "aid=" + aid);
        JSONObject view = getJson(ctx, viewUrl);
        int vcode = view.optInt("code", -1);
        if (vcode != 0) {
            throw new Exception("B站接口错误 code=" + vcode
                    + " " + view.optString("message"));
        }
        JSONObject vdata = view.getJSONObject("data");
        String title = vdata.optString("title", "");
        if (bvid == null) bvid = vdata.optString("bvid", null);
        long cid = vdata.optLong("cid", 0);
        JSONArray pages = vdata.optJSONArray("pages");
        int pageCount = pages != null ? pages.length() : 1;
        if (pages != null && page >= 1 && page <= pages.length()) {
            cid = pages.getJSONObject(page - 1).optLong("cid", cid);
        }
        BiliDiag.writeFromModule(ctx, "view bvid=" + bvid + " cid=" + cid
                + " page=" + page + "/" + pageCount
                + " duration=" + vdata.optInt("duration")
                + " title=" + title);
        if (cid == 0) throw new Exception("没拿到视频 cid");

        // ---- playurl: DASH streams ----
        String playUrl = "https://api.bilibili.com/x/player/playurl?bvid=" + bvid
                + "&cid=" + cid + "&qn=80&fnval=16&fnver=0&fourk=1";
        JSONObject play = getJson(ctx, playUrl);
        int pcode = play.optInt("code", -1);
        if (pcode != 0) {
            throw new Exception("B站播放接口错误 code=" + pcode
                    + " " + play.optString("message"));
        }
        JSONObject pdata = play.getJSONObject("data");
        StringBuilder aq = new StringBuilder();
        JSONArray accept = pdata.optJSONArray("accept_quality");
        if (accept != null) {
            for (int i = 0; i < accept.length(); i++) {
                if (aq.length() > 0) aq.append(',');
                aq.append(accept.optInt(i));
            }
        }
        BiliDiag.writeFromModule(ctx, "playurl quality=" + pdata.optInt("quality")
                + " accept=" + aq + " format=" + pdata.optString("format"));

        String audioStream = null;
        java.util.List<String> audioUrls = null;
        int audioQ = -1;
        // Video candidates, best first: highest quality id wins;
        // codec preference (avc1 > hev1 > av01) only breaks ties at
        // the same id. 1.5bug67 preferred avc1 across all ids, so a
        // 480P avc1 beat the 720P hev1 — fixed in 1.5bug68. saveVideo
        // retries down this list if a codec fails to mux.
        java.util.List<Object[]> videoCands = new java.util.ArrayList<Object[]>();
        JSONObject dash = pdata.optJSONObject("dash");
        if (dash != null) {
            JSONArray vs = dash.optJSONArray("video");
            if (vs != null) {
                for (int i = 0; i < vs.length(); i++) {
                    JSONObject s = vs.getJSONObject(i);
                    String codecs = s.optString("codecs", "");
                    int pref = codecs.startsWith("avc1") ? 0
                            : codecs.startsWith("hev1")
                            || codecs.startsWith("hvc1") ? 1
                            : codecs.startsWith("av01") ? 2 : 3;
                    String url = s.optString("baseUrl",
                            s.optString("base_url", null));
                    if (url == null) continue;
                    java.util.List<String> urls =
                            new java.util.ArrayList<String>();
                    urls.add(url);
                    JSONArray bk = s.optJSONArray("backupUrl");
                    if (bk == null) bk = s.optJSONArray("backup_url");
                    if (bk != null) {
                        for (int j = 0; j < bk.length(); j++) {
                            String u = bk.optString(j, null);
                            if (u != null && !urls.contains(u)) urls.add(u);
                        }
                    }
                    sortUrls(urls);
                    videoCands.add(new Object[]{s.optInt("id"), pref,
                            urls, codecs});
                }
                java.util.Collections.sort(videoCands,
                        new java.util.Comparator<Object[]>() {
                            @Override public int compare(Object[] a, Object[] b) {
                                int byId = (Integer) b[0] - (Integer) a[0];
                                return byId != 0 ? byId
                                        : (Integer) a[1] - (Integer) b[1];
                            }
                        });
                while (videoCands.size() > 3)
                    videoCands.remove(videoCands.size() - 1);
            }
            JSONArray as = dash.optJSONArray("audio");
            if (as != null) {
                long bestBw = -1;
                for (int i = 0; i < as.length(); i++) {
                    JSONObject s = as.getJSONObject(i);
                    long bw = s.optLong("bandwidth", 0);
                    if (bw > bestBw) {
                        bestBw = bw;
                        audioStream = s.optString("baseUrl",
                                s.optString("base_url", null));
                        audioQ = s.optInt("id");
                        audioUrls = new java.util.ArrayList<String>();
                        if (audioStream != null) audioUrls.add(audioStream);
                        JSONArray bk = s.optJSONArray("backupUrl");
                        if (bk == null) bk = s.optJSONArray("backup_url");
                        if (bk != null) {
                            for (int j = 0; j < bk.length(); j++) {
                                String u = bk.optString(j, null);
                                if (u != null && !audioUrls.contains(u))
                                    audioUrls.add(u);
                            }
                        }
                        sortUrls(audioUrls);
                    }
                }
            }
        }
        String durl = null;
        JSONArray durls = pdata.optJSONArray("durl");
        if (durls != null && durls.length() > 0) {
            durl = durls.getJSONObject(0).optString("url", null);
        }
        StringBuilder candLog = new StringBuilder();
        for (Object[] cand : videoCands) {
            if (candLog.length() > 0) candLog.append(' ');
            candLog.append(cand[0]).append('/').append(cand[3]);
        }
        BiliDiag.writeFromModule(ctx, "streams cands=[" + candLog
                + "] audioQ=" + audioQ + " dash=" + (dash != null)
                + " durl=" + (durl != null)
                + " cookie=" + (sessionCookie != null));

        // Unauthenticated DASH often caps at 480P while the durl
        // (single-file) format offers 720P. Prefer durl when it is
        // strictly better than every DASH candidate.
        if (!audio) {
            int dashMax = videoCands.isEmpty() ? -1
                    : (Integer) videoCands.get(0)[0];
            if (dashMax < 64) {
                try {
                    String durlUrl = "https://api.bilibili.com/x/player/playurl?bvid="
                            + bvid + "&cid=" + cid + "&qn=80&fnval=1&fnver=0&fourk=1";
                    JSONObject dp = getJson(ctx, durlUrl);
                    if (dp.optInt("code", -1) == 0) {
                        JSONObject dd = dp.getJSONObject("data");
                        JSONArray ddurls = dd.optJSONArray("durl");
                        int dq = dd.optInt("quality", -1);
                        if (ddurls != null && ddurls.length() > 0
                                && dq > dashMax) {
                            durl = ddurls.getJSONObject(0)
                                    .optString("url", durl);
                            videoCands.clear();
                            BiliDiag.writeFromModule(ctx,
                                    "durl preferred quality=" + dq
                                            + " dashMax=" + dashMax);
                        }
                    }
                } catch (Throwable t) {
                    BiliDiag.writeFromModule(ctx,
                            "durl fetch FAIL err=" + shortErr(t));
                }
            }
        }

        String baseName = safeName(title, bvid, page, pageCount);
        String result = audio
                ? saveAudio(ctx, bvid, audioUrls, durl, baseName)
                : saveVideo(ctx, bvid, videoCands, audioUrls, durl, baseName);
        BiliDiag.writeFromModule(ctx, "done mode=" + mode + " name=" + result
                + " totalMs=" + (System.currentTimeMillis() - t0));
        return result;
    }

    private static String saveVideo(Context ctx, String bvid,
                                    java.util.List<Object[]> videoCands,
                                    java.util.List<String> audioUrls, String durl,
                                    String baseName) throws Exception {
        long t0 = System.currentTimeMillis();
        cleanupOldBiliFiles(ctx, "bili_" + bvid + "_audio.m4s");
        File out = null;
        boolean loudnessApplied = false;
        double[] gainOut = new double[]{-1};
        long tDlMs = -1, tEnhMs = -1, tMuxMs = -1;

        if (!videoCands.isEmpty() && audioUrls != null && !audioUrls.isEmpty()) {
            File aFile = new File(ctx.getCacheDir(), "bili_" + bvid + "_audio.m4s");
            download(ctx, audioUrls, aFile);
            if (aFile.length() < 1024)
                throw new Exception("下载内容无效");
            // Enhance audio once; every candidate mux reuses it.
            File loudAudio = new File(ctx.getCacheDir(),
                    "bili_" + bvid + "_loud.m4a");
            boolean enhanced = false;
            try {
                long tEnh0 = System.currentTimeMillis();
                enhanced = Saver.enhanceAudio(ctx, aFile, loudAudio,
                        gainOut, true);
                tEnhMs = System.currentTimeMillis() - tEnh0;
            } catch (Throwable t) {
                BiliDiag.writeFromModule(ctx, "video bvid=" + bvid
                        + " loudnessErr=" + t);
                XLog.log(TAG + "enhance failed: " + t);
            }
            File muxAudio = enhanced ? loudAudio : aFile;
            out = null;
            for (Object[] cand : videoCands) {
                int candQ = (Integer) cand[0];
                java.util.List<String> candUrls = (java.util.List<String>) cand[2];
                String candCodec = (String) cand[3];
                File vFile = new File(ctx.getCacheDir(),
                        "bili_" + bvid + "_video.m4s");
                try {
                    long tDl0 = System.currentTimeMillis();
                    download(ctx, candUrls, vFile);
                    tDlMs = System.currentTimeMillis() - tDl0;
                    BiliDiag.writeFromModule(ctx, "video dl q=" + candQ
                            + " codec=" + candCodec
                            + " bytes v=" + vFile.length()
                            + " a=" + aFile.length() + " dlMs=" + tDlMs);
                    if (vFile.length() < 1024) continue;
                    File muxed = new File(ctx.getCacheDir(),
                            "bili_" + bvid + "_mux.mp4");
                    long tMux0 = System.currentTimeMillis();
                    Saver.muxVideoWithAudio(vFile, muxAudio, muxed);
                    tMuxMs = System.currentTimeMillis() - tMux0;
                    boolean ok = muxed.length() > 0
                            && Saver.hasVideoTrack(muxed)
                            && Saver.hasAudioTrack(muxed)
                            && Saver.lastMuxAudioSamples > 0
                            && Saver.lastMuxVideoSamples > 0;
                    BiliDiag.writeFromModule(ctx, "verify video bvid=" + bvid
                            + " q=" + candQ + " codec=" + candCodec
                            + " ok=" + ok + " enhanced=" + enhanced
                            + " muxAudioSamples=" + Saver.lastMuxAudioSamples
                            + " muxVideoSamples=" + Saver.lastMuxVideoSamples
                            + " muxPts=" + Saver.lastMuxPtsMode
                            + " gain=" + gainOut[0] + " " + Saver.lastLoudnessDiag);
                    if (ok) {
                        out = muxed;
                        loudnessApplied = enhanced;
                        if (enhanced) Saver.lastVideoGain = gainOut[0];
                        vFile.delete();
                        break;
                    }
                    muxed.delete();
                } catch (Throwable t) {
                    BiliDiag.writeFromModule(ctx, "video bvid=" + bvid
                            + " q=" + candQ + " codec=" + candCodec
                            + " candErr=" + t);
                    XLog.log(TAG + "candidate q=" + candQ + " failed: " + t);
                }
                vFile.delete();
            }
            loudAudio.delete();
            // Keep aFile: the audio copy reuses this exact stream.
            // out == null here falls through to the durl branch below.
        }
        if (out == null && durl != null) {
            File tmp = new File(ctx.getCacheDir(), "bili_" + bvid + "_durl.mp4");
            download(ctx, durl, tmp);
            tDlMs = System.currentTimeMillis() - t0;
            if (tmp.length() < 1024) throw new Exception("下载内容无效");
            out = tmp;
            try {
                File loudAudio = new File(ctx.getCacheDir(),
                        "bili_" + bvid + "_loud.m4a");
                long tEnh0 = System.currentTimeMillis();
                boolean enhanced = Saver.enhanceAudio(ctx, tmp, loudAudio,
                        gainOut, true);
                tEnhMs = System.currentTimeMillis() - tEnh0;
                if (enhanced) {
                    File muxed = new File(ctx.getCacheDir(),
                            "bili_" + bvid + "_mux.mp4");
                    long tMux0 = System.currentTimeMillis();
                    Saver.muxVideoWithAudio(tmp, loudAudio, muxed);
                    tMuxMs = System.currentTimeMillis() - tMux0;
                    boolean ok = muxed.length() > 0
                            && Saver.hasVideoTrack(muxed)
                            && Saver.hasAudioTrack(muxed)
                            && Saver.lastMuxAudioSamples > 0;
                    if (ok) {
                        out = muxed;
                        loudnessApplied = true;
                        Saver.lastVideoGain = gainOut[0];
                    } else {
                        muxed.delete();
                    }
                }
                loudAudio.delete();
            } catch (Throwable t) {
                BiliDiag.writeFromModule(ctx, "video bvid=" + bvid
                        + " durl loudnessErr=" + t);
                out = tmp;
            }
            if (out != tmp) tmp.delete();
        }
        if (out == null) throw new Exception("没拿到视频流地址");

        BiliDiag.writeFromModule(ctx, "video bvid=" + bvid
                + " gain=" + gainOut[0] + " applied=" + loudnessApplied
                + " dlMs=" + tDlMs + " enhMs=" + tEnhMs + " muxMs=" + tMuxMs);
        String name = baseName + ".mp4";
        publishVideo(ctx, out, name);
        out.delete();
        Saver.toast(ctx, loudnessApplied
                ? "视频已保存到 Movies/Bilibili（音量已增强）"
                : "视频已保存到 Movies/Bilibili");
        XLog.log(TAG + "saved Movies/Bilibili/" + name);
        return name;
    }

    private static String saveAudio(Context ctx, String bvid,
                                    java.util.List<String> audioUrls,
                                    String durl, String baseName) throws Exception {
        double[] gainOut = new double[]{-1};
        File loud = new File(ctx.getCacheDir(), "bili_" + bvid + "_audio_out.m4a");
        boolean ok = false;

        // Reuse the audio stream the video save downloaded (same BV =
        // same video, no 串台, no re-download).
        File cached = new File(ctx.getCacheDir(), "bili_" + bvid + "_audio.m4s");
        File src = null;
        boolean srcIsCached = cached.exists() && cached.length() > 1024
                && System.currentTimeMillis() - cached.lastModified() < 600000;
        if (srcIsCached) {
            src = cached;
            BiliDiag.writeFromModule(ctx, "audio bvid=" + bvid
                    + " reuseAudioStream bytes=" + cached.length());
        } else if (audioUrls != null && !audioUrls.isEmpty()) {
            src = new File(ctx.getCacheDir(), "bili_" + bvid + "_asrc.m4s");
            download(ctx, audioUrls, src);
            BiliDiag.writeFromModule(ctx, "audio bvid=" + bvid
                    + " dl bytes=" + src.length());
        }
        if (src != null && src.length() > 1024) {
            try {
                ok = Saver.enhanceAudio(ctx, src, loud, gainOut, true);
            } catch (Throwable t) {
                ok = false;
            }
            if (!ok) {
                try {
                    Saver.extractAudio(src, loud);
                    ok = loud.length() > 0;
                    gainOut[0] = 1.0;
                } catch (Throwable t) {
                    ok = false;
                }
            }
            if (!srcIsCached) src.delete();
        }
        if (!ok && durl != null) {
            File tmp = new File(ctx.getCacheDir(), "bili_" + bvid + "_a.mp4");
            try {
                download(ctx, durl, tmp);
                if (tmp.length() > 1024) {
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
                }
            } finally {
                tmp.delete();
            }
        }
        if (!ok || loud.length() == 0) {
            loud.delete();
            throw new Exception("没有音频轨");
        }
        BiliDiag.writeFromModule(ctx, "audio bvid=" + bvid
                + " gain=" + gainOut[0] + " ok=" + ok + " bytes=" + loud.length()
                + " " + Saver.lastLoudnessDiag);
        String name = baseName + ".m4a";
        publishAudio(ctx, loud, name);
        loud.delete();
        Saver.toast(ctx, "音频已保存到 Music/Bilibili（音量已增强）");
        XLog.log(TAG + "saved Music/Bilibili/" + name);
        return name;
    }

    // ---- b23.tv short link -> BV id --------------------------------------
    private static String resolveB23(Context ctx, String b23) throws Exception {
        String cur = b23;
        for (int hop = 0; hop < 6; hop++) {
            Matcher m = BV_PAT.matcher(cur);
            if (m.find()) return m.group();
            HttpURLConnection c = connectSmart(ctx, cur, true);
            try {
                int code = c.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = c.getHeaderField("Location");
                    if (loc == null || loc.length() == 0) break;
                    cur = loc.startsWith("http") ? loc
                            : new URL(new URL(cur), loc).toString();
                    continue;
                }
                break;
            } finally {
                c.disconnect();
            }
        }
        Matcher m = BV_PAT.matcher(cur);
        if (m.find()) return m.group();
        throw new Exception("短链解析失败");
    }

    // ---- HTTP -------------------------------------------------------------
    private static void ensureBuvid(Context ctx, boolean force) {
        if (buvidCookie != null && !force) return;
        try {
            HttpURLConnection c = connectSmart(ctx,
                    "https://api.bilibili.com/x/frontend/finger/spi", true);
            try {
                int code = c.getResponseCode();
                if (code < 200 || code >= 300) {
                    BiliDiag.writeFromModule(ctx, "buvid FAIL http=" + code);
                    return;
                }
                InputStream in = c.getInputStream();
                if ("gzip".equalsIgnoreCase(c.getContentEncoding()))
                    in = new GZIPInputStream(in);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                in.close();
                JSONObject data = new JSONObject(bos.toString("UTF-8"))
                        .optJSONObject("data");
                if (data != null) {
                    String b3 = data.optString("b_3", "");
                    String b4 = data.optString("b_4", "");
                    if (b3.length() > 0) {
                        buvidCookie = "buvid3=" + b3
                                + (b4.length() > 0 ? "; buvid4=" + b4 : "");
                        BiliDiag.writeFromModule(ctx, "buvid ok");
                        return;
                    }
                }
                BiliDiag.writeFromModule(ctx, "buvid FAIL empty");
            } finally {
                c.disconnect();
            }
        } catch (Throwable t) {
            BiliDiag.writeFromModule(ctx, "buvid FAIL err=" + shortErr(t));
        }
    }

    private static JSONObject getJson(Context ctx, String url) throws Exception {
        try {
            return getJsonOnce(ctx, url);
        } catch (Exception e) {
            if (String.valueOf(e.getMessage()).contains("412")) {
                BiliDiag.writeFromModule(ctx,
                        "412 retry with fresh buvid url=" + hostOf(url));
                buvidCookie = null;
                ensureBuvid(ctx, true);
                return getJsonOnce(ctx, url);
            }
            throw e;
        }
    }

    private static JSONObject getJsonOnce(Context ctx, String url) throws Exception {
        String cur = url;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection c = connectSmart(ctx, cur, true);
            try {
                int code = c.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = c.getHeaderField("Location");
                    if (loc == null || loc.length() == 0)
                        throw new Exception("接口跳转失败");
                    cur = loc.startsWith("http") ? loc
                            : new URL(new URL(cur), loc).toString();
                    continue;
                }
                if (code < 200 || code >= 300)
                    throw new Exception("B站接口 HTTP " + code);
                InputStream in = c.getInputStream();
                if ("gzip".equalsIgnoreCase(c.getContentEncoding()))
                    in = new GZIPInputStream(in);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                in.close();
                String body = bos.toString("UTF-8");
                try {
                    return new JSONObject(body);
                } catch (Throwable t) {
                    BiliDiag.writeFromModule(ctx, "json parse FAIL url=" + cur
                            + " bodyHead=" + body.substring(0,
                            Math.min(200, body.length())));
                    throw new Exception("B站接口返回异常");
                }
            } finally {
                c.disconnect();
            }
        }
        throw new Exception("接口跳转太多");
    }

    // PCDN backup nodes (third-party edge hosts) are often dead —
    // one stalled a save for ~90s on 2026-12-12. Prefer Bilibili's
    // own bilivideo hosts; try the rest only as fallback.
    private static void sortUrls(java.util.List<String> urls) {
        java.util.Collections.sort(urls, new java.util.Comparator<String>() {
            @Override public int compare(String a, String b) {
                return urlRank(a) - urlRank(b);
            }
        });
    }

    private static int urlRank(String u) {
        String h = hostOf(u);
        if (h.endsWith(".bilivideo.com")) return 0;
        if (h.endsWith(".bilivideo.cn")) return 1;
        return 2;
    }

    private static final ThreadLocal<int[]> TIMEOUTS =
            new ThreadLocal<int[]>();

    private static void download(Context ctx, java.util.List<String> urls,
                                 File out) throws Exception {
        Exception last = null;
        for (String u : urls) {
            try {
                download(ctx, u, out);
                return;
            } catch (Exception e) {
                last = e;
                BiliDiag.writeFromModule(ctx, "dl url FAIL host="
                        + hostOf(u) + " err=" + shortErr(e));
            }
        }
        throw last != null ? last : new Exception("下载失败");
    }

    private static void download(Context ctx, String url, File out) throws Exception {
        // Fast-fail dead PCDN nodes: short connect/read timeouts so
        // a stalled node costs seconds, not a minute.
        TIMEOUTS.set(new int[]{6000, 20000});
        try {
            downloadOnce(ctx, url, out);
        } finally {
            TIMEOUTS.remove();
        }
    }

    private static void downloadOnce(Context ctx, String url, File out) throws Exception {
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
                InputStream in = c.getInputStream();
                FileOutputStream fos = new FileOutputStream(out);
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
                fos.close();
                in.close();
                return;
            } finally {
                c.disconnect();
            }
        }
        throw new Exception("下载跳转太多");
    }

    // Same non-VPN-first strategy as KuaishouSave: Bilibili is domestic,
    // the module process should stay off Zen's proxy.
    private static HttpURLConnection connectSmart(Context ctx, String urlStr,
                                                  boolean html) throws Exception {
        if (urlStr != null && urlStr.startsWith("http://"))
            urlStr = "https://" + urlStr.substring(7);
        StringBuilder errs = new StringBuilder();
        Network net = getNonVpnNetwork(ctx);
        if (net != null) {
            try {
                HttpURLConnection c = (HttpURLConnection)
                        net.openConnection(new URL(urlStr));
                prepConn(c, html);
                int code = c.getResponseCode();
                BiliDiag.writeFromModule(ctx, "net nonvpn ok code=" + code
                        + " host=" + hostOf(urlStr));
                return c;
            } catch (Throwable t) {
                errs.append("nonvpn:").append(shortErr(t)).append("; ");
                BiliDiag.writeFromModule(ctx, "net nonvpn FAIL host="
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
            BiliDiag.writeFromModule(ctx, "net noproxy ok code=" + code
                    + " host=" + hostOf(urlStr));
            return c;
        } catch (Throwable t) {
            errs.append("noproxy:").append(shortErr(t)).append("; ");
            BiliDiag.writeFromModule(ctx, "net noproxy FAIL host="
                    + hostOf(urlStr) + " err=" + shortErr(t));
        }
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
            prepConn(c, html);
            int code = c.getResponseCode();
            BiliDiag.writeFromModule(ctx, "net default ok code=" + code
                    + " host=" + hostOf(urlStr));
            return c;
        } catch (Throwable t) {
            errs.append("default:").append(shortErr(t));
            BiliDiag.writeFromModule(ctx, "net default FAIL host="
                    + hostOf(urlStr) + " err=" + shortErr(t));
        }
        throw new Exception("联网失败(" + errs + ")");
    }

    private static void prepConn(HttpURLConnection c, boolean html) {
        int[] to = TIMEOUTS.get();
        c.setConnectTimeout(to != null ? to[0] : 10000);
        c.setReadTimeout(to != null ? to[1] : 60000);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                        + "Chrome/120.0 Safari/537.36");
        // Bilibili API + CDN both check Referer.
        c.setRequestProperty("Referer", "https://www.bilibili.com/");
        String ck = sessionCookie;
        String bv = buvidCookie;
        String cookieHeader = bv == null ? ck
                : (ck == null ? bv : bv + "; " + ck);
        if (cookieHeader != null) {
            try {
                String host = c.getURL().getHost();
                if (host != null && (host.equals("bilibili.com")
                        || host.endsWith(".bilibili.com"))) {
                    c.setRequestProperty("Cookie", cookieHeader);
                }
            } catch (Throwable ignored) {
            }
        }
        c.setRequestProperty("Accept", html
                ? "application/json, text/plain, */*"
                : "*/*");
        c.setRequestProperty("Accept-Encoding", html ? "gzip" : "identity");
    }

    private static volatile long nonVpnFailUntil = 0;

    private static Network getNonVpnNetwork(Context ctx) {
        try {
            if (System.currentTimeMillis() < nonVpnFailUntil) return null;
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
            boolean ok = latch.await(2, TimeUnit.SECONDS);
            try { cm.unregisterNetworkCallback(cb); } catch (Throwable ignored) {}
            Network net = ok ? ref.get() : null;
            if (net == null)
                nonVpnFailUntil = System.currentTimeMillis() + 300000;
            return net;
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

    // ---- Files ------------------------------------------------------------
    private static String safeName(String title, String bvid, int page,
                                   int pageCount) {
        String t = title == null ? "" : title
                .replaceAll("[\\\\/:*?\"<>|\\u0000-\\u001f]", " ")
                .replaceAll("\\s+", " ").trim();
        if (t.length() > 60) t = t.substring(0, 60).trim();
        if (t.length() == 0) t = "BILI";
        String name = t + "_" + bvid;
        if (pageCount > 1) name += "_P" + page;
        return name;
    }

    private static void cleanupOldBiliFiles(Context ctx, String keep) {
        try {
            File dir = ctx.getCacheDir();
            File[] fs = dir.listFiles();
            if (fs == null) return;
            long now = System.currentTimeMillis();
            for (File f : fs) {
                String n = f.getName();
                if (!n.startsWith("bili_")) continue;
                if (n.equals(keep)) continue;
                if (now - f.lastModified() > 3600000) f.delete();
            }
        } catch (Throwable ignored) {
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

    private static void publishVideo(Context ctx, File video, String name)
            throws Exception {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            ContentResolver r = ctx.getContentResolver();
            for (int attempt = 0; attempt < 2; attempt++) {
                String tryName = attempt == 0 ? name
                        : name.replace(".mp4", "_" + System.currentTimeMillis() + ".mp4");
                ContentValues v = new ContentValues();
                v.put(MediaStore.Video.Media.DISPLAY_NAME, tryName);
                v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                v.put(MediaStore.Video.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_MOVIES + "/Bilibili");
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
        File dir = new File(ctx.getExternalFilesDir(null), "Bilibili");
        if (!dir.exists()) dir.mkdirs();
        copyFile(video, new File(dir, name));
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
                    Environment.DIRECTORY_MUSIC + "/Bilibili");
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
        throw new Exception("保存到 Music/Bilibili 失败");
    }
}
