package com.zen.douyinaudio;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

// Minimal dex reader for runtime feature discovery (no DexKit available in
// this toolchain). Pure java.* only — no Android classes — so it is
// unit-testable on a plain JVM.
//
// v3.29: rewritten after offline analysis of the real Threads 457 dex.
// Findings that shaped this version:
//  - The dex class_data method/field index is PER-LIST (direct methods
//    restart at 0 for virtual methods; static fields restart for
//    instance fields). v3.28 accumulated across both lists, so most
//    virtual methods got wrong (too-large) indices and were skipped or
//    misattributed — that alone broke boundary discovery.
//  - The 16-dex cap truncated the scan (the APK has 20 dex; zip order is
//    lexicographic, so classes6-9.dex were never scanned on-device).
//  - No exact "Sponsored" string exists in 457 (the label comes from
//    resources), and no (int, int, List) -> non-void method exists at
//    all — the v3.28 boundary rule cannot match 457. The real feed
//    item class is a union (found via its Ad4adDictImpl field anchor);
//    its unit-type enum accessor is invoked by the feed-cache batch
//    methods, which is the new discovery signal.
//  - The permalink ads use case is an unobfuscated class
//    (PermalinkAdsUseCase); its A06-style step takes
//    (UseCase, List) -> void and validates/places ad candidates.
//
// What it reports:
//  - feedItemClass: the feed item union class (field of type
//    Ad4adDictImpl), plus its no-arg enum-returning accessor candidates.
//  - boundary: methods taking a List parameter whose code invokes the
//    feed item's unit-type accessor (ranked: FeedCache classes first).
//  - permalinkA06: the (UseCase, List) -> void step of
//    PermalinkAdsUseCase referencing "threads_permalink_" strings.
//  - legacyBoundary / legacyPermalink: the v3.28 rules, kept as a
//    fallback for older versions (fixed parser).
// The caller applies the confidence gates; this class only reports raw
// matches. Any parse problem in one dex is recorded and the scan
// continues with the next dex (fail-open).
public final class ThreadsDexScan {

    public static final class MethodRef {
        public final String className;
        public final String methodName;
        // Full prototype (descriptors), so the caller can hook with the
        // exact parameter types. Empty for legacy rules that do not need it.
        public final String[] paramDescs;
        public final String returnDesc;
        // Indices of List-typed parameters (boundary candidates).
        public final List<Integer> listArgIndices;
        // Which feed-item accessor this method invokes (boundary only).
        public final String accessorName;

        public MethodRef(String c, String m) {
            this(c, m, new String[0], "", new ArrayList<Integer>(), null);
        }

        public MethodRef(String c, String m, String[] params, String ret,
                         List<Integer> listArgs, String acc) {
            className = c;
            methodName = m;
            paramDescs = params;
            returnDesc = ret;
            listArgIndices = listArgs;
            accessorName = acc;
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            sb.append(className).append('.').append(methodName).append('(');
            for (int i = 0; i < paramDescs.length; i++) {
                if (i > 0) sb.append(',');
                sb.append(paramDescs[i]);
            }
            sb.append(")->").append(returnDesc);
            return sb.toString();
        }
    }

    public static final class Result {
        // Feed item union class (e.g. X.5eZ in 457) or null.
        public String feedItemClass;
        // No-arg enum-returning accessor candidates on the feed item class
        // (method name + enum return descriptor), e.g. A05 ()->LX/3AH;.
        public final List<MethodRef> unitTypeAccessors = new ArrayList<MethodRef>();
        // Boundary candidates: List-taking methods invoking an accessor.
        public final List<MethodRef> boundary = new ArrayList<MethodRef>();
        // Permalink A06-style step, or null.
        public MethodRef permalinkA06;
        // Media video accessors (e.g. AA8/A8G in 457), discovered by
        // shape: no-arg methods on com.instagram.feed.media.Media
        // returning List whose code references the marker string.
        // videoVersions: "video_versions" (rendition list); carousel:
        // "carousel_media" (child media list). Or null when not found.
        public String mediaVideoVersionsMethod;
        public String mediaCarouselMethod;
        // Save hook discovery (v3.33): the post ... menu's Save item
        // funnels into SaveRepository; the toggle entry (void, 8
        // params, Media at index 1, boolean last) and the save
        // operation (Object, 10 params, Media at index 3, 4 Strings)
        // are found by shape so a rename across versions is
        // tolerated. mediaIdMethod is the no-arg String accessor on
        // Media whose code references "logging_info_token" (457: A7P)
        // — a stable per-post id for the 60s save dedup. The caller
        // gates on exactly one candidate per target.
        public final List<MethodRef> saveToggleCandidates = new ArrayList<MethodRef>();
        public final List<MethodRef> saveOpCandidates = new ArrayList<MethodRef>();
        public String mediaIdMethod;
        // Legacy v3.28 rules (fallback for older versions).
        public final List<MethodRef> legacyBoundary = new ArrayList<MethodRef>();
        public final List<MethodRef> legacyPermalink = new ArrayList<MethodRef>();
        public int dexFiles;
        public int classes;
        public int methods;
        public String error;
    }

    private static final String MARKER = "Sponsored";
    private static final String LIST_TYPE = "Ljava/util/List;";
    private static final String OBJECT_TYPE = "Ljava/lang/Object;";
    private static final String AD4AD_DICT =
            "Lcom/instagram/model/reels/netego/Ad4adDictImpl;";
    private static final String PERMALINK_CLASS =
            "com.instagram.barcelona.permalink.adsusecase.PermalinkAdsUseCase";
    private static final String PERMALINK_MARKER = "threads_permalink_";
    private static final String MEDIA_CLASS = "com.instagram.feed.media.Media";
    private static final String MEDIA_DESC = "Lcom/instagram/feed/media/Media;";
    private static final String VIDEO_VERSIONS_MARKER = "video_versions";
    private static final String CAROUSEL_MARKER = "carousel_media";
    private static final String LOGGING_TOKEN_MARKER = "logging_info_token";
    private static final int MAX_DEX_FILES = 64;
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
        // Pass 1: enum descriptors (global, cross-dex) + feed item class
        // + its enum-accessor candidates. Pass 2: boundary candidates,
        // permalink A06, legacy rules.
        try {
            pass1(apkPaths, r);
        } catch (Throwable t) {
            if (r.error == null) r.error = "pass1: " + t;
        }
        try {
            pass2(apkPaths, r);
        } catch (Throwable t) {
            if (r.error == null) r.error = "pass2: " + t;
        }
        return r;
    }

    // ---- pass 1 ----

    private static void pass1(List<String> apkPaths, Result r) {
        Set<String> enumDescs = new HashSet<String>();
        for (String path : apkPaths) {
            if (path == null) continue;
            ZipFile zf = null;
            try {
                zf = new ZipFile(new File(path));
                Enumeration<? extends ZipEntry> e = zf.entries();
                while (e.hasMoreElements()) {
                    ZipEntry ze = e.nextElement();
                    if (ze.getName() == null || !ze.getName().endsWith(".dex")) continue;
                    byte[] dex = readAll(zf.getInputStream(ze));
                    collectEnums(dex, enumDescs);
                }
            } catch (Throwable t) {
                if (r.error == null) r.error = "pass1 zip: " + t;
            } finally {
                closeQuietly(zf);
            }
        }
        // Second loop over the same zips: find the feed item class and
        // its no-arg enum-returning accessors (needs the global enum set).
        for (String path : apkPaths) {
            if (path == null) continue;
            ZipFile zf = null;
            try {
                zf = new ZipFile(new File(path));
                Enumeration<? extends ZipEntry> e = zf.entries();
                while (e.hasMoreElements()) {
                    ZipEntry ze = e.nextElement();
                    if (ze.getName() == null || !ze.getName().endsWith(".dex")) continue;
                    byte[] dex = readAll(zf.getInputStream(ze));
                    findFeedItem(dex, enumDescs, r);
                }
            } catch (Throwable t) {
                if (r.error == null) r.error = "pass1 zip: " + t;
            } finally {
                closeQuietly(zf);
            }
        }
    }

    // Collect descriptors of all enum classes in this dex.
    private static void collectEnums(byte[] b, Set<String> out) throws Exception {
        DexTables t = new DexTables(b);
        int classDefsSize = t.classDefsSize;
        for (int ci = 0; ci < classDefsSize; ci++) {
            int cOff = t.classDefsOff + ci * 32;
            int superIdx = u16(b, cOff + 8);
            if (superIdx < 0 || superIdx >= t.types.length) continue;
            if (!"Ljava/lang/Enum;".equals(t.types[superIdx])) continue;
            int classIdx = u16(b, cOff);
            out.add(t.types[classIdx]);
        }
    }

    // Find the feed item union class (field of type Ad4adDictImpl) and its
    // no-arg methods returning an enum type.
    private static void findFeedItem(byte[] b, Set<String> enumDescs, Result r)
            throws Exception {
        DexTables t = new DexTables(b);
        for (int ci = 0; ci < t.classDefsSize; ci++) {
            int cOff = t.classDefsOff + ci * 32;
            int accessFlags = u32(b, cOff + 4);
            if ((accessFlags & ACC_INTERFACE) != 0) continue;
            int classDataOff = u32(b, cOff + 24);
            if (classDataOff == 0) continue;
            int classIdx = u16(b, cOff);
            String classDesc = t.types[classIdx];
            ClassData cd = parseClassData(b, classDataOff, t);
            boolean anchor = false;
            for (FieldRec f : cd.fields) {
                if (f.fieldIdx < t.fieldTypes.length
                        && AD4AD_DICT.equals(t.fieldTypes[f.fieldIdx])) {
                    anchor = true;
                    break;
                }
            }
            if (!anchor) continue;
            if (r.feedItemClass == null) {
                r.feedItemClass = descriptorToClass(classDesc);
            }
            for (MethodRec m : cd.methods) {
                if (m.methodIdx < 0 || m.methodIdx >= t.methodNames.length) continue;
                int protoIdx = t.methodProtos[m.methodIdx];
                if (protoIdx < 0 || protoIdx >= t.protoParams.length) continue;
                if (t.protoParams[protoIdx].length != 0) continue;
                String ret = t.protoReturn[protoIdx];
                if (!enumDescs.contains(ret)) continue;
                String name = t.methodNames[m.methodIdx];
                boolean dup = false;
                for (MethodRef e : r.unitTypeAccessors) {
                    if (e.methodName.equals(name) && e.returnDesc.equals(ret)) {
                        dup = true;
                        break;
                    }
                }
                if (!dup) {
                    r.unitTypeAccessors.add(new MethodRef(
                            descriptorToClass(classDesc), name,
                            new String[0], ret, new ArrayList<Integer>(), null));
                }
            }
        }
    }

    // ---- pass 2 ----

    private static void pass2(List<String> apkPaths, Result r) {
        for (String path : apkPaths) {
            if (path == null) continue;
            ZipFile zf = null;
            try {
                zf = new ZipFile(new File(path));
                Enumeration<? extends ZipEntry> e = zf.entries();
                while (e.hasMoreElements()) {
                    ZipEntry ze = e.nextElement();
                    if (ze.getName() == null || !ze.getName().endsWith(".dex")) continue;
                    if (r.dexFiles >= MAX_DEX_FILES) break;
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
                closeQuietly(zf);
            }
        }
    }

    private static void parseDex(byte[] b, Result r) throws Exception {
        DexTables t = new DexTables(b);
        // Accessor method indices in THIS dex (method ids are per-dex).
        Set<Integer> accessorIdxs = new HashSet<Integer>();
        // Map accessor name -> method idx (for per-candidate attribution).
        java.util.Map<String, Integer> accessorByName =
                new java.util.HashMap<String, Integer>();
        if (r.feedItemClass != null) {
            String feedDesc = "L" + r.feedItemClass.replace('.', '/') + ";";
            for (MethodRef acc : r.unitTypeAccessors) {
                for (int i = 0; i < t.methodNames.length; i++) {
                    if (!t.methodClasses[i].equals(feedDesc)) continue;
                    if (!t.methodNames[i].equals(acc.methodName)) continue;
                    int pi = t.methodProtos[i];
                    if (pi < 0 || pi >= t.protoParams.length) continue;
                    if (t.protoParams[pi].length != 0) continue;
                    if (!t.protoReturn[pi].equals(acc.returnDesc)) continue;
                    accessorIdxs.add(i);
                    accessorByName.put(acc.methodName, i);
                }
            }
        }
        int sponsoredIdx = -1;
        int videoVersionsIdx = -1;
        int carouselIdx = -1;
        int loggingTokenIdx = -1;
        for (int i = 0; i < t.strings.length; i++) {
            if (MARKER.equals(t.strings[i])) {
                sponsoredIdx = i;
            }
            if (VIDEO_VERSIONS_MARKER.equals(t.strings[i])) {
                videoVersionsIdx = i;
            }
            if (CAROUSEL_MARKER.equals(t.strings[i])) {
                carouselIdx = i;
            }
            if (LOGGING_TOKEN_MARKER.equals(t.strings[i])) {
                loggingTokenIdx = i;
            }
        }
        for (int ci = 0; ci < t.classDefsSize; ci++) {
            int cOff = t.classDefsOff + ci * 32;
            int classIdx = u16(b, cOff);
            int accessFlags = u32(b, cOff + 4);
            if ((accessFlags & ACC_INTERFACE) != 0) continue;
            int classDataOff = u32(b, cOff + 24);
            if (classDataOff == 0) continue;
            r.classes++;
            String classDesc = t.types[classIdx];
            String className = descriptorToClass(classDesc);
            ClassData cd = parseClassData(b, classDataOff, t);
            for (MethodRec m : cd.methods) {
                if (m.methodIdx < 0 || m.methodIdx >= t.methodNames.length) continue;
                r.methods++;
                int protoIdx = t.methodProtos[m.methodIdx];
                if (protoIdx < 0 || protoIdx >= t.protoParams.length) continue;
                String[] params = t.protoParams[protoIdx];
                String ret = t.protoReturn[protoIdx];
                boolean isStatic = (m.access & ACC_STATIC) != 0;
                boolean isAbstract = (m.access & ACC_ABSTRACT) != 0;
                String name = t.methodNames[m.methodIdx];
                if (isAbstract || m.codeOff == 0) continue;
                // Media video accessors: no-arg methods on Media
                // returning List whose code references the marker string.
                // (457: AA8 references "video_versions", A8G
                // "carousel_media".)
                if (MEDIA_CLASS.equals(className) && params.length == 0
                        && LIST_TYPE.equals(ret)) {
                    if (r.mediaVideoVersionsMethod == null && videoVersionsIdx >= 0
                            && codeReferencesString(b, m.codeOff, videoVersionsIdx)) {
                        r.mediaVideoVersionsMethod = name;
                    }
                    if (r.mediaCarouselMethod == null && carouselIdx >= 0
                            && codeReferencesString(b, m.codeOff, carouselIdx)) {
                        r.mediaCarouselMethod = name;
                    }
                }
                // Save hook shapes (v3.33). Toggle entry: instance,
                // void, 8 params, Media at 1, boolean last, 3 Strings
                // at 4-6. Save operation: instance, Object, 10 params,
                // Media at 3, 4 Strings at 5-8. The 9-param static
                // unsave op must NOT match either (wrong count/static).
                // Media id accessor: no-arg String method on Media
                // whose code references "logging_info_token" (457:
                // A7P; the only such method on Media).
                if (MEDIA_CLASS.equals(className) && params.length == 0
                        && "Ljava/lang/String;".equals(ret) && loggingTokenIdx >= 0
                        && codeReferencesString(b, m.codeOff, loggingTokenIdx)) {
                    if (r.mediaIdMethod == null) r.mediaIdMethod = name;
                }
                if (!isStatic && "V".equals(ret) && params.length == 8
                        && MEDIA_DESC.equals(params[1]) && "Z".equals(params[7])
                        && "Ljava/lang/String;".equals(params[4])
                        && "Ljava/lang/String;".equals(params[5])
                        && "Ljava/lang/String;".equals(params[6])
                        && params[0].startsWith("L") && params[2].startsWith("L")
                        && params[3].startsWith("L")) {
                    r.saveToggleCandidates.add(new MethodRef(className, name,
                            params, ret, new ArrayList<Integer>(), null));
                }
                if (!isStatic && OBJECT_TYPE.equals(ret) && params.length == 10
                        && MEDIA_DESC.equals(params[3])
                        && "Ljava/lang/String;".equals(params[5])
                        && "Ljava/lang/String;".equals(params[6])
                        && "Ljava/lang/String;".equals(params[7])
                        && "Ljava/lang/String;".equals(params[8])
                        && params[4].startsWith("L") && params[9].startsWith("L")) {
                    r.saveOpCandidates.add(new MethodRef(className, name,
                            params, ret, new ArrayList<Integer>(), null));
                }
                // Permalink A06: static (PermalinkAdsUseCase, List) ->
                // void whose code references a "threads_permalink_" string.
                if (r.permalinkA06 == null
                        && PERMALINK_CLASS.equals(className)
                        && isStatic && "V".equals(ret) && params.length == 2
                        && params[0].equals(classDesc)
                        && LIST_TYPE.equals(params[1])
                        && codeReferencesPrefix(b, m.codeOff, t, PERMALINK_MARKER)) {
                    List<Integer> la = new ArrayList<Integer>();
                    la.add(1);
                    r.permalinkA06 = new MethodRef(className, name, params, ret, la, null);
                }
                // Legacy permalink shape: static (OwnClass) -> Object.
                if (isStatic && OBJECT_TYPE.equals(ret) && params.length == 1
                        && params[0].equals(classDesc)) {
                    r.legacyPermalink.add(new MethodRef(className, name));
                    continue;
                }
                // Legacy boundary shape: (int, int, List) -> non-void,
                // code references the "Sponsored" string.
                if (sponsoredIdx >= 0 && params.length == 3
                        && "I".equals(params[0]) && "I".equals(params[1])
                        && LIST_TYPE.equals(params[2]) && !"V".equals(ret)
                        && codeReferencesString(b, m.codeOff, sponsoredIdx)) {
                    r.legacyBoundary.add(new MethodRef(className, name));
                }
                // Boundary candidates: takes a List parameter and invokes
                // the feed item's unit-type accessor.
                if (!accessorIdxs.isEmpty()) {
                    List<Integer> listArgs = new ArrayList<Integer>();
                    for (int j = 0; j < params.length; j++) {
                        if (LIST_TYPE.equals(params[j])) listArgs.add(j);
                    }
                    if (!listArgs.isEmpty()) {
                        String hit = codeInvokes(b, m.codeOff, accessorIdxs,
                                accessorByName);
                        if (hit != null) {
                            r.boundary.add(new MethodRef(className, name,
                                    params, ret, listArgs, hit));
                        }
                    }
                }
            }
        }
    }

    // ---- dex tables + class data parsing ----

    private static final class DexTables {
        final String[] strings;
        final String[] types;
        final String[][] protoParams;
        final String[] protoReturn;
        final String[] fieldTypes;
        final String[] methodClasses;
        final int[] methodProtos;
        final String[] methodNames;
        final int classDefsSize;
        final int classDefsOff;

        DexTables(byte[] b) throws Exception {
            if (b.length < 112 || b[0] != 'd' || b[1] != 'e' || b[2] != 'x') {
                throw new Exception("not a dex file");
            }
            int stringIdsSize = u32(b, 56);
            int stringIdsOff = u32(b, 60);
            int typeIdsSize = u32(b, 64);
            int typeIdsOff = u32(b, 68);
            int protoIdsSize = u32(b, 72);
            int protoIdsOff = u32(b, 76);
            int fieldIdsSize = u32(b, 80);
            int fieldIdsOff = u32(b, 84);
            int methodIdsSize = u32(b, 88);
            int methodIdsOff = u32(b, 92);
            classDefsSize = u32(b, 96);
            classDefsOff = u32(b, 100);

            int[] stringOffs = new int[stringIdsSize];
            for (int i = 0; i < stringIdsSize; i++) {
                stringOffs[i] = u32(b, stringIdsOff + i * 4);
            }
            strings = new String[stringIdsSize];
            for (int i = 0; i < stringIdsSize; i++) {
                strings[i] = readMutf8(b, stringOffs[i]);
            }
            types = new String[typeIdsSize];
            for (int i = 0; i < typeIdsSize; i++) {
                int sIdx = u32(b, typeIdsOff + i * 4);
                types[i] = strings[sIdx];
            }
            protoParams = new String[protoIdsSize][];
            protoReturn = new String[protoIdsSize];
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
            fieldTypes = new String[fieldIdsSize];
            for (int i = 0; i < fieldIdsSize; i++) {
                int o = fieldIdsOff + i * 8;
                fieldTypes[i] = types[u16(b, o + 2)];
            }
            methodClasses = new String[methodIdsSize];
            methodProtos = new int[methodIdsSize];
            methodNames = new String[methodIdsSize];
            for (int i = 0; i < methodIdsSize; i++) {
                int o = methodIdsOff + i * 8;
                methodClasses[i] = types[u16(b, o)];
                methodProtos[i] = u16(b, o + 2);
                methodNames[i] = strings[u32(b, o + 4)];
            }
        }
    }

    private static final class FieldRec {
        int fieldIdx;
        int access;
    }

    private static final class MethodRec {
        int methodIdx;
        int access;
        int codeOff;
    }

    private static final class ClassData {
        final List<FieldRec> fields = new ArrayList<FieldRec>();
        final List<MethodRec> methods = new ArrayList<MethodRec>();
    }

    // Parse a class_data_item. Method/field indices are PER-LIST: the
    // direct-methods list and the virtual-methods list each restart at 0,
    // as do static-fields vs instance-fields (dex format). Accumulating
    // across the lists (v3.28 bug) misattributes most virtual methods.
    private static ClassData parseClassData(byte[] b, int off, DexTables t)
            throws Exception {
        ClassData cd = new ClassData();
        Reader rd = new Reader(b, off);
        int staticFields = rd.uleb128();
        int instanceFields = rd.uleb128();
        int directMethods = rd.uleb128();
        int virtualMethods = rd.uleb128();
        int fIdx = 0;
        for (int f = 0; f < staticFields; f++) {
            fIdx += rd.uleb128();
            int acc = rd.uleb128();
            FieldRec fr = new FieldRec();
            fr.fieldIdx = fIdx;
            fr.access = acc;
            cd.fields.add(fr);
        }
        fIdx = 0;
        for (int f = 0; f < instanceFields; f++) {
            fIdx += rd.uleb128();
            int acc = rd.uleb128();
            FieldRec fr = new FieldRec();
            fr.fieldIdx = fIdx;
            fr.access = acc;
            cd.fields.add(fr);
        }
        int mIdx = 0;
        for (int m = 0; m < directMethods; m++) {
            mIdx += rd.uleb128();
            int acc = rd.uleb128();
            int code = rd.uleb128();
            MethodRec mr = new MethodRec();
            mr.methodIdx = mIdx;
            mr.access = acc;
            mr.codeOff = code;
            cd.methods.add(mr);
        }
        mIdx = 0;
        for (int m = 0; m < virtualMethods; m++) {
            mIdx += rd.uleb128();
            int acc = rd.uleb128();
            int code = rd.uleb128();
            MethodRec mr = new MethodRec();
            mr.methodIdx = mIdx;
            mr.access = acc;
            mr.codeOff = code;
            cd.methods.add(mr);
        }
        return cd;
    }

    // Scan a code item's instructions for const-string (0x1a, 21c) or
    // const-string/jumbo (0x1b, 31c) referencing the marker string index.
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

    // True if the code references any const-string starting with prefix.
    private static boolean codeReferencesPrefix(byte[] b, int codeOff,
                                                DexTables t, String prefix) {
        try {
            int insnsSize = u32(b, codeOff + 12);
            int insnsOff = codeOff + 16;
            if (insnsSize <= 0 || insnsSize > 1000000) return false;
            if (insnsOff + insnsSize * 2 > b.length) return false;
            for (int i = 0; i < insnsSize; i++) {
                int op = u16(b, insnsOff + i * 2) & 0xff;
                int idx = -1;
                if (op == 0x1a) {
                    if (i + 1 < insnsSize) idx = u16(b, insnsOff + (i + 1) * 2);
                } else if (op == 0x1b) {
                    if (i + 2 < insnsSize) {
                        idx = u16(b, insnsOff + (i + 1) * 2)
                                | (u16(b, insnsOff + (i + 2) * 2) << 16);
                    }
                }
                if (idx >= 0 && idx < t.strings.length
                        && t.strings[idx] != null
                        && t.strings[idx].startsWith(prefix)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // Returns the accessor name invoked by this code, or null. Invoke
    // opcodes: 0x6e-0x72 (35c), 0x74-0x78 (3rc), 0xfa (45cc); the method
    // reference is the unit right after the opcode unit.
    private static String codeInvokes(byte[] b, int codeOff,
                                      Set<Integer> targets,
                                      java.util.Map<String, Integer> byName) {
        try {
            int insnsSize = u32(b, codeOff + 12);
            int insnsOff = codeOff + 16;
            if (insnsSize <= 0 || insnsSize > 1000000) return null;
            if (insnsOff + insnsSize * 2 > b.length) return null;
            for (int i = 0; i < insnsSize; i++) {
                int op = u16(b, insnsOff + i * 2) & 0xff;
                if ((op >= 0x6e && op <= 0x72) || (op >= 0x74 && op <= 0x78)
                        || op == 0xfa) {
                    if (i + 1 < insnsSize) {
                        int midx = u16(b, insnsOff + (i + 1) * 2);
                        if (targets.contains(midx)) {
                            for (java.util.Map.Entry<String, Integer> e
                                    : byName.entrySet()) {
                                if (e.getValue() == midx) return e.getKey();
                            }
                            return "?";
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void closeQuietly(ZipFile zf) {
        try {
            if (zf != null) zf.close();
        } catch (Throwable ignored) {
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toByteArray();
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
    // terminated by 0x00).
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
