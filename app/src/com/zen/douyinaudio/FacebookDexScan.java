package com.zen.douyinaudio;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

// 1.5-test1 structural discovery (clean-room, diag only): DexKit-style
// feature search over the Facebook APK dex string/type tables for
// feed-unit / sponsored / multi-ad / ad-channel / CSR markers.
// No obfuscated class or method name is hard-coded; candidates are
// reported to diag and nothing is hooked from them yet. The view
// sweep remains the ad-block fallback. Pure java.* only.
public final class FacebookDexScan {

    public static final class Result {
        public int dexFiles;
        public int strings;
        public int types;
        public int sponsoredStrings;
        public int multiAdStrings;
        public int adChannelStrings;
        public int csrStrings;
        public int feedUnitStrings;
        public final List<String> typeCandidates = new ArrayList<String>();
        public final List<String> stringCandidates = new ArrayList<String>();
        public String error;
    }

    private FacebookDexScan() {}

    public static Result scanApk(List<String> apkPaths) {
        Result r = new Result();
        try {
            for (String path : apkPaths) {
                if (path == null) continue;
                ZipFile zip = null;
                try {
                    zip = new ZipFile(path);
                    java.util.Enumeration<? extends ZipEntry> en = zip.entries();
                    while (en.hasMoreElements()) {
                        ZipEntry e = en.nextElement();
                        String name = e.getName();
                        if (!name.endsWith(".dex")) continue;
                        InputStream in = null;
                        try {
                            in = zip.getInputStream(e);
                            byte[] data = readAll(in);
                            scanDex(data, r);
                            r.dexFiles++;
                        } catch (Throwable t) {
                            if (r.error == null) r.error = name + ": " + t;
                        } finally {
                            if (in != null) try { in.close(); } catch (Throwable ignored) {}
                        }
                    }
                } catch (Throwable t) {
                    if (r.error == null) r.error = path + ": " + t;
                } finally {
                    if (zip != null) try { zip.close(); } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable t) {
            if (r.error == null) r.error = String.valueOf(t);
        }
        return r;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    private static int u32(byte[] d, int off) {
        return (d[off] & 0xff) | ((d[off + 1] & 0xff) << 8)
                | ((d[off + 2] & 0xff) << 16) | ((d[off + 3] & 0xff) << 24);
    }

    private static void scanDex(byte[] d, Result r) {
        if (d == null || d.length < 112) return;
        if (d[0] != 'd' || d[1] != 'e' || d[2] != 'x') return;
        int stringCount = u32(d, 56);
        int stringOff = u32(d, 60);
        int typeCount = u32(d, 64);
        int typeOff = u32(d, 68);
        if (stringCount < 0 || stringCount > 2000000
                || stringOff < 0 || stringOff + stringCount * 4 > d.length) {
            return;
        }
        List<String> strings = new ArrayList<String>(stringCount);
        for (int i = 0; i < stringCount; i++) {
            int off = u32(d, stringOff + i * 4);
            strings.add(readString(d, off));
        }
        r.strings += stringCount;
        for (String s : strings) {
            if (s == null || s.length() > 120) continue;
            String low = s.toLowerCase(Locale.US);
            boolean hit = false;
            if (low.contains("sponsored")) { r.sponsoredStrings++; hit = true; }
            if (low.contains("multi_ad") || low.contains("multiad")) {
                r.multiAdStrings++; hit = true;
            }
            if (low.contains("ad_channel") || low.contains("adchannel")) {
                r.adChannelStrings++; hit = true;
            }
            if (low.contains("csr") && (low.contains("ad")
                    || low.contains("feed") || low.contains("cache")
                    || low.contains("render"))) {
                r.csrStrings++; hit = true;
            }
            if (low.contains("feed_unit") || low.contains("feedunit")) {
                r.feedUnitStrings++; hit = true;
            }
            if (hit && r.stringCandidates.size() < 40
                    && !r.stringCandidates.contains(s)) {
                r.stringCandidates.add(s);
            }
        }
        if (typeCount < 0 || typeCount > 1000000
                || typeOff < 0 || typeOff + typeCount * 4 > d.length) {
            return;
        }
        r.types += typeCount;
        for (int i = 0; i < typeCount; i++) {
            int descIdx = u32(d, typeOff + i * 4);
            if (descIdx < 0 || descIdx >= strings.size()) continue;
            String desc = strings.get(descIdx);
            if (desc == null || desc.length() > 160) continue;
            String low = desc.toLowerCase(Locale.US);
            if (low.contains("sponsored") || low.contains("feedunit")
                    || low.contains("adchannel") || low.contains("multiad")
                    || low.contains("/ads/") || low.contains("csr")) {
                if (r.typeCandidates.size() < 40
                        && !r.typeCandidates.contains(desc)) {
                    r.typeCandidates.add(desc);
                }
            }
        }
    }

    private static String readString(byte[] d, int off) {
        try {
            if (off < 0 || off >= d.length) return null;
            int p = off;
            // uleb128 utf16 length (value unused, just skip it)
            while (p < d.length && (d[p++] & 0x80) != 0) { }
            int start = p;
            while (p < d.length && d[p] != 0) p++;
            if (p - start > 512) return null;
            return new String(d, start, p - start, "UTF-8");
        } catch (Throwable t) {
            return null;
        }
    }
}
