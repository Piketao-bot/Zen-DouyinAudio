package com.zen.douyinaudio;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

// Minimal dex reader for runtime feature discovery (no DexKit available in
// this toolchain). Scans the app's own APK dex files for methods matching a
// structural signature AND referencing the "Sponsored" string marker, plus
// the permalink use-case shape. Pure java.* only — no Android classes — so
// it is unit-testable on a plain JVM.
//
// What it reports (per threads-design.md):
//  - boundary: methods (int, int, java.util.List) -> non-void whose code
//    contains a const-string "Sponsored" (opcodes 0x1a / 0x1b).
//  - permalink: static methods (OwnClass) -> java.lang.Object, where the
//    single parameter type is the declaring class itself.
// The caller applies the confidence gates (boundary 1-8, permalink
// exactly 1); this class only reports raw matches. Any parse problem in
// one dex is recorded and the scan continues with the next dex (fail-open).
public final class ThreadsDexScan {

    public static final class MethodRef {
        public final String className;
        public final String methodName;

        public MethodRef(String c, String m) {
            className = c;
            methodName = m;
        }

        @Override
        public String toString() {
            return className + "." + methodName;
        }
    }

    public static final class Result {
        public final List<MethodRef> boundary = new ArrayList<MethodRef>();
        public final List<MethodRef> permalink = new ArrayList<MethodRef>();
        public int dexFiles;
        public int classes;
        public int methods;
        public String error;
    }

    private static final String MARKER = "Sponsored";
    private static final String LIST_TYPE = "Ljava/util/List;";
    private static final String OBJECT_TYPE = "Ljava/lang/Object;";
    private static final int ACC_STATIC = 0x0008;
    private static final int ACC_INTERFACE = 0x0200;
    private static final int ACC_ABSTRACT = 0x0400;

    private ThreadsDexScan() {
    }

    public static Result scanApk(List<String> apkPaths) {
        Result r = new Result();
        if (apkPaths == null || apkPaths.isEmpty()) {
            r.error = "no apk paths";
            return r;
        }
        for (String path : apkPaths) {
            if (path == null) continue;
            ZipFile zf = null;
            try {
                zf = new ZipFile(new File(path));
                Enumeration<? extends ZipEntry> e = zf.entries();
                while (e.hasMoreElements()) {
                    ZipEntry ze = e.nextElement();
                    String name = ze.getName();
                    if (name == null || !name.endsWith(".dex")) continue;
                    if (r.dexFiles >= 16) break; // sanity cap
                    byte[] dex = readAll(zf.getInputStream(ze));
                    r.dexFiles++;
                    try {
                        parseDex(dex, r);
                    } catch (Throwable t) {
                        if (r.error == null) r.error = "dex parse: " + t;
                    }
                }
            } catch (Throwable t) {
                if (r.error == null) r.error = String.valueOf(t);
            } finally {
                try {
                    if (zf != null) zf.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return r;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toByteArray();
    }

    // ---- dex format parsing (little-endian) ----

    private static void parseDex(byte[] b, Result r) throws Exception {
        if (b.length < 112 || b[0] != 'd' || b[1] != 'e' || b[2] != 'x') {
            throw new Exception("not a dex file");
        }
        int stringIdsSize = u32(b, 56);
        int stringIdsOff = u32(b, 60);
        int typeIdsSize = u32(b, 64);
        int typeIdsOff = u32(b, 68);
        int protoIdsSize = u32(b, 72);
        int protoIdsOff = u32(b, 76);
        int methodIdsSize = u32(b, 88);
        int methodIdsOff = u32(b, 92);
        int classDefsSize = u32(b, 96);
        int classDefsOff = u32(b, 100);

        int[] stringOffs = new int[stringIdsSize];
        for (int i = 0; i < stringIdsSize; i++) {
            stringOffs[i] = u32(b, stringIdsOff + i * 4);
        }
        // The marker string's index in this dex (-1 if absent: no boundary
        // candidate can exist here, skip code scanning entirely).
        int sponsoredIdx = -1;
        for (int i = 0; i < stringIdsSize; i++) {
            if (MARKER.equals(readMutf8(b, stringOffs[i]))) {
                sponsoredIdx = i;
                break;
            }
        }
        // Type descriptors (decoded eagerly; typically tens of thousands
        // of short strings — cheap).
        String[] types = new String[typeIdsSize];
        for (int i = 0; i < typeIdsSize; i++) {
            int sIdx = u32(b, typeIdsOff + i * 4);
            types[i] = readMutf8(b, stringOffs[sIdx]);
        }
        // Prototypes: parameter lists + return types.
        String[][] protoParams = new String[protoIdsSize][];
        String[] protoReturn = new String[protoIdsSize];
        for (int i = 0; i < protoIdsSize; i++) {
            int pOff = protoIdsOff + i * 12;
            int returnIdx = u32(b, pOff + 4);
            int paramsOff = u32(b, pOff + 8);
            protoReturn[i] = types[returnIdx];
            if (paramsOff == 0) {
                protoParams[i] = new String[0];
            } else {
                int size = u32(b, paramsOff);
                String[] ps = new String[size];
                for (int j = 0; j < size; j++) {
                    ps[j] = types[u16(b, paramsOff + 4 + j * 2)];
                }
                protoParams[i] = ps;
            }
        }

        for (int ci = 0; ci < classDefsSize; ci++) {
            int cOff = classDefsOff + ci * 32;
            int classIdx = u16(b, cOff);
            int accessFlags = u32(b, cOff + 4);
            if ((accessFlags & ACC_INTERFACE) != 0) continue;
            int classDataOff = u32(b, cOff + 24);
            if (classDataOff == 0) continue;
            r.classes++;
            String classDesc = types[classIdx];
            Reader rd = new Reader(b, classDataOff);
            int staticFields = rd.uleb128();
            int instanceFields = rd.uleb128();
            int directMethods = rd.uleb128();
            int virtualMethods = rd.uleb128();
            for (int f = 0; f < staticFields + instanceFields; f++) {
                rd.uleb128();
                rd.uleb128();
            }
            int methodIdx = 0;
            for (int m = 0; m < directMethods + virtualMethods; m++) {
                int methodDiff = rd.uleb128();
                int mAccess = rd.uleb128();
                int codeOff = rd.uleb128();
                methodIdx += methodDiff;
                r.methods++;
                if (methodIdx < 0 || methodIdx >= methodIdsSize) continue;
                int mOff = methodIdsOff + methodIdx * 8;
                int protoIdx = u16(b, mOff + 2);
                int nameIdx = u32(b, mOff + 4);
                if (protoIdx < 0 || protoIdx >= protoIdsSize) continue;
                String[] params = protoParams[protoIdx];
                String ret = protoReturn[protoIdx];
                boolean isStatic = (mAccess & ACC_STATIC) != 0;
                boolean isAbstract = (mAccess & ACC_ABSTRACT) != 0;
                if (isAbstract || codeOff == 0) continue;
                // Permalink shape: static (OwnClass) -> Object.
                if (isStatic && OBJECT_TYPE.equals(ret) && params.length == 1
                        && params[0].equals(classDesc)) {
                    r.permalink.add(new MethodRef(descriptorToClass(classDesc),
                            readMutf8(b, stringOffs[nameIdx])));
                    continue;
                }
                // Boundary shape: (int, int, List) -> non-void, code
                // references the "Sponsored" string. Proto is checked
                // first so code items are only read for matching methods.
                if (sponsoredIdx < 0) continue;
                if (params.length != 3 || !"I".equals(params[0])
                        || !"I".equals(params[1]) || !LIST_TYPE.equals(params[2])
                        || "V".equals(ret)) {
                    continue;
                }
                if (codeReferencesString(b, codeOff, sponsoredIdx)) {
                    r.boundary.add(new MethodRef(descriptorToClass(classDesc),
                            readMutf8(b, stringOffs[nameIdx])));
                }
            }
        }
    }

    // Scan a code item's instructions for const-string (0x1a, 21c) or
    // const-string/jumbo (0x1b, 31c) referencing the marker string index.
    // Note: units are scanned positionally, not by full instruction walk;
    // a payload word could theoretically alias an opcode, but the caller
    // only trusts matches on methods with the exact boundary signature
    // plus the 1-8 confidence gate, so a stray hit cannot install a hook
    // on its own.
    private static boolean codeReferencesString(byte[] b, int codeOff, int stringIdx) {
        try {
            int insnsSize = u32(b, codeOff + 12);
            int insnsOff = codeOff + 16;
            if (insnsSize <= 0 || insnsSize > 1000000) return false;
            if (insnsOff + insnsSize * 2 > b.length) return false;
            for (int i = 0; i < insnsSize; i++) {
                int op = u16(b, insnsOff + i * 2) & 0xff;
                if (op == 0x1a) {
                    if (i + 1 < insnsSize
                            && u16(b, insnsOff + (i + 1) * 2) == stringIdx) {
                        return true;
                    }
                } else if (op == 0x1b) {
                    if (i + 2 < insnsSize) {
                        int idx = u16(b, insnsOff + (i + 1) * 2)
                                | (u16(b, insnsOff + (i + 2) * 2) << 16);
                        if (idx == stringIdx) return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static String descriptorToClass(String desc) {
        if (desc == null) return "?";
        if (desc.startsWith("L") && desc.endsWith(";")) {
            return desc.substring(1, desc.length() - 1).replace('/', '.');
        }
        return desc;
    }

    private static int u16(byte[] b, int off) throws Exception {
        if (off < 0 || off + 1 >= b.length) throw new Exception("u16 OOB @" + off);
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }

    private static int u32(byte[] b, int off) throws Exception {
        if (off < 0 || off + 3 >= b.length) throw new Exception("u32 OOB @" + off);
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16) | ((b[off + 3] & 0xff) << 24);
    }

    // MUTF-8 string at a string_data_off (uleb128 utf16 length, then bytes
    // terminated by 0x00). Surrogate halves decode as separate 3-byte
    // sequences, which String handles natively.
    private static String readMutf8(byte[] b, int off) throws Exception {
        if (off < 0 || off >= b.length) throw new Exception("string OOB @" + off);
        Reader rd = new Reader(b, off);
        int utf16Len = rd.uleb128();
        int i = rd.pos;
        StringBuilder sb = new StringBuilder(utf16Len);
        while (i < b.length && b[i] != 0) {
            int c = b[i] & 0xff;
            if (c < 0x80) {
                sb.append((char) c);
                i++;
            } else if ((c & 0xe0) == 0xc0) {
                if (i + 1 >= b.length) break;
                sb.append((char) (((c & 0x1f) << 6) | (b[i + 1] & 0x3f)));
                i += 2;
            } else {
                if (i + 2 >= b.length) break;
                sb.append((char) (((c & 0x0f) << 12) | ((b[i + 1] & 0x3f) << 6)
                        | (b[i + 2] & 0x3f)));
                i += 3;
            }
        }
        return sb.toString();
    }

    private static final class Reader {
        private final byte[] b;
        private int pos;

        Reader(byte[] b, int pos) {
            this.b = b;
            this.pos = pos;
        }

        int uleb128() throws Exception {
            int result = 0;
            int shift = 0;
            while (true) {
                if (pos >= b.length) throw new Exception("uleb128 overflow");
                int x = b[pos++] & 0xff;
                result |= (x & 0x7f) << shift;
                if ((x & 0x80) == 0) break;
                shift += 7;
                if (shift > 28) throw new Exception("uleb128 too long");
            }
            return result;
        }
    }
}
