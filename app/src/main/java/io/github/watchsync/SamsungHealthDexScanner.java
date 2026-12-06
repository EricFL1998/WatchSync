package io.github.watchsync;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Locates obfuscated Samsung Health region, fitness API, and domestic-feature methods directly from APK DEX entries. */
final class SamsungHealthDexScanner {
    private static final int ACC_STATIC = 0x0008;
    private static final int MAX_FLAVOR_INSNS = 64;
    private static final int[] OPCODE_WIDTH = buildOpcodeWidths();

    static final String CN_FITNESS_HOST = "api.samsunghealthcn.com";
    static final String GLOBAL_FITNESS_HOST = "api.samsungknowledge.com";
    private static final String CN_FITNESS_URL = "https://api.samsunghealthcn.com/";
    private static final String CN_FITNESS_HOST_SLASH = "api.samsunghealthcn.com/";
    private static final String DISCOVER_SERVER_STAGE = "discover_server_stage";
    private static final String RETROFIT_BASE_URL_NULL = "baseUrl == null";
    private static final String RETROFIT_BASE_URL_SLASH = "baseUrl must end in /: ";
    private static final String GMS_WEARABLE_TAG = "SHEALTH#WI#GmsWearableHelper";
    private static final String CHINA_WEARABLE_PKG_B64 = "Y29tLmdvb2dsZS5hbmRyb2lkLndlYXJhYmxlLmFwcC5jbg==";
    private static final String ANIMATED_REPORT_SERVER = "animated_report_server";
    private static final String ANIMATED_REPORT_PROD_URL =
        "https://static-web.samsungknowledge.com/animated-report/index.html";
    private static final String SOCIAL_SUPPORT_TAG = "SHEALTH#VarUtils";
    private static final String SOCIAL_SUPPORT_CN_NON_SAMSUNG =
        "isSocialSupported: Together is not supported.(CN and NON samsung device.)";

    private static volatile String cachedApkPath;
    private static volatile long cachedApkModified;
    private static volatile long cachedApkLength;
    private static volatile Targets cachedApkTargets;

    static final class MethodRef {
        final String className;
        final String methodName;

        MethodRef(String className, String methodName) {
            this.className = className;
            this.methodName = methodName;
        }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof MethodRef other)) return false;
            return className.equals(other.className) && methodName.equals(other.methodName);
        }

        @Override public int hashCode() {
            return 31 * className.hashCode() + methodName.hashCode();
        }

        @Override public String toString() {
            return className + "." + methodName;
        }
    }

    static final class Targets {
        final List<MethodRef> chinaApkChecks;
        final List<MethodRef> cscCountryGetters;
        final List<MethodRef> programBaseUrlGetters;
        final Set<String> discoverRetrofitOwners;
        final List<MethodRef> retrofitBaseUrlMethods;
        final List<MethodRef> gmsWearableHelperChecks;
        final Set<String> animatedReportLanguageOwners;
        final List<MethodRef> socialSupportChecks;

        Targets(List<MethodRef> chinaApkChecks, List<MethodRef> cscCountryGetters) {
            this(chinaApkChecks, cscCountryGetters, List.of(), Set.of(), List.of(), List.of(), Set.of(), List.of());
        }

        Targets(List<MethodRef> chinaApkChecks,
                List<MethodRef> cscCountryGetters,
                List<MethodRef> programBaseUrlGetters,
                Set<String> discoverRetrofitOwners,
                List<MethodRef> retrofitBaseUrlMethods,
                List<MethodRef> gmsWearableHelperChecks) {
            this(chinaApkChecks, cscCountryGetters, programBaseUrlGetters, discoverRetrofitOwners,
                retrofitBaseUrlMethods, gmsWearableHelperChecks, Set.of(), List.of());
        }

        Targets(List<MethodRef> chinaApkChecks,
                List<MethodRef> cscCountryGetters,
                List<MethodRef> programBaseUrlGetters,
                Set<String> discoverRetrofitOwners,
                List<MethodRef> retrofitBaseUrlMethods,
                List<MethodRef> gmsWearableHelperChecks,
                Set<String> animatedReportLanguageOwners) {
            this(chinaApkChecks, cscCountryGetters, programBaseUrlGetters, discoverRetrofitOwners,
                retrofitBaseUrlMethods, gmsWearableHelperChecks, animatedReportLanguageOwners, List.of());
        }

        Targets(List<MethodRef> chinaApkChecks,
                List<MethodRef> cscCountryGetters,
                List<MethodRef> programBaseUrlGetters,
                Set<String> discoverRetrofitOwners,
                List<MethodRef> retrofitBaseUrlMethods,
                List<MethodRef> gmsWearableHelperChecks,
                Set<String> animatedReportLanguageOwners,
                List<MethodRef> socialSupportChecks) {
            this.chinaApkChecks = chinaApkChecks;
            this.cscCountryGetters = cscCountryGetters;
            this.programBaseUrlGetters = programBaseUrlGetters;
            this.discoverRetrofitOwners = discoverRetrofitOwners;
            this.retrofitBaseUrlMethods = retrofitBaseUrlMethods;
            this.gmsWearableHelperChecks = gmsWearableHelperChecks;
            this.animatedReportLanguageOwners = animatedReportLanguageOwners;
            this.socialSupportChecks = socialSupportChecks;
        }
    }

    static final class Collector {
        final Set<MethodRef> chinaApk = new LinkedHashSet<>();
        final Set<MethodRef> cscGetters = new LinkedHashSet<>();
        final Set<MethodRef> programBaseUrls = new LinkedHashSet<>();
        final Set<String> discoverOwners = new LinkedHashSet<>();
        final Set<MethodRef> retrofitBaseUrls = new LinkedHashSet<>();
        final Set<MethodRef> gmsWearableChecks = new LinkedHashSet<>();
        final Set<String> animatedReportOwners = new LinkedHashSet<>();
        final Set<MethodRef> socialSupportChecks = new LinkedHashSet<>();

        Targets build() {
            return new Targets(
                new ArrayList<>(chinaApk),
                new ArrayList<>(cscGetters),
                new ArrayList<>(programBaseUrls),
                new LinkedHashSet<>(discoverOwners),
                new ArrayList<>(retrofitBaseUrls),
                new ArrayList<>(gmsWearableChecks),
                new LinkedHashSet<>(animatedReportOwners),
                new ArrayList<>(socialSupportChecks)
            );
        }
    }

    private SamsungHealthDexScanner() { }

    static Targets scanApk(String apkPath) {
        Collector collector = new Collector();
        if (apkPath == null || apkPath.isEmpty()) {
            return collector.build();
        }
        File file = new File(apkPath);
        long modified = file.lastModified();
        long length = file.length();
        Targets cached = cachedApkTargets;
        if (cached != null && apkPath.equals(cachedApkPath)
                && modified == cachedApkModified && length == cachedApkLength && length > 0) {
            return cached;
        }
        try (ZipFile zip = new ZipFile(apkPath)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!name.startsWith("classes") || !name.endsWith(".dex") || name.indexOf('/') >= 0) continue;
                byte[] bytes = readAll(zip.getInputStream(entry), (int) Math.max(0L, entry.getSize()));
                scanDex(bytes, collector);
            }
        } catch (Throwable ignored) {
            return collector.build();
        }
        Targets result = collector.build();
        if (length > 0) {
            cachedApkPath = apkPath;
            cachedApkModified = modified;
            cachedApkLength = length;
            cachedApkTargets = result;
        }
        return result;
    }

    static void scanDex(byte[] dexBytes, Set<MethodRef> chinaApkOut, Set<MethodRef> cscGettersOut) {
        Collector collector = new Collector();
        scanDex(dexBytes, collector);
        chinaApkOut.addAll(collector.chinaApk);
        cscGettersOut.addAll(collector.cscGetters);
    }

    static void scanDex(byte[] dexBytes, Collector out) {
        if (dexBytes == null || dexBytes.length < 112) return;
        if (dexBytes[0] != 'd' || dexBytes[1] != 'e' || dexBytes[2] != 'x' || dexBytes[3] != '\n') return;

        ByteBuffer buf = ByteBuffer.wrap(dexBytes).order(ByteOrder.LITTLE_ENDIAN);
        int stringIdsSize = buf.getInt(56);
        int stringIdsOff = buf.getInt(60);
        int typeIdsSize = buf.getInt(64);
        int typeIdsOff = buf.getInt(68);
        int protoIdsSize = buf.getInt(72);
        int protoIdsOff = buf.getInt(76);
        int methodIdsSize = buf.getInt(88);
        int methodIdsOff = buf.getInt(92);
        int classDefsSize = buf.getInt(96);
        int classDefsOff = buf.getInt(100);

        int idxChina = findStringIndex(buf, dexBytes, stringIdsSize, stringIdsOff, "china");
        int idxChinaFinal = findStringIndex(buf, dexBytes, stringIdsSize, stringIdsOff, "chinaFinal");
        int idxProdFinal = findStringIndex(buf, dexBytes, stringIdsSize, stringIdsOff, "prodFinal");
        int idxCscTag = findStringIndex(buf, dexBytes, stringIdsSize, stringIdsOff, "SHEALTH#CSCUtils");
        int idxCommonCsc = findStringIndex(buf, dexBytes, stringIdsSize, stringIdsOff, "Common_csc");
        int idxDiscoverStage = findStringIndex(buf, dexBytes, stringIdsSize, stringIdsOff, DISCOVER_SERVER_STAGE);
        int idxCnFitnessUrl = findStringIndex(buf, dexBytes, stringIdsSize, stringIdsOff, CN_FITNESS_URL);
        int idxCnFitnessHost = findStringIndex(buf, dexBytes, stringIdsSize, stringIdsOff, CN_FITNESS_HOST_SLASH);
        int idxBaseUrlNull = findStringIndex(buf, dexBytes, stringIdsSize, stringIdsOff, RETROFIT_BASE_URL_NULL);
        int idxBaseUrlSlash = findStringIndex(buf, dexBytes, stringIdsSize, stringIdsOff, RETROFIT_BASE_URL_SLASH);
        int idxWearableTag = findStringIndex(buf, dexBytes, stringIdsSize, stringIdsOff, GMS_WEARABLE_TAG);
        int idxChinaWearPkg = findStringIndex(buf, dexBytes, stringIdsSize, stringIdsOff, CHINA_WEARABLE_PKG_B64);
        int idxAnimatedReportServer = findStringIndex(buf, dexBytes, stringIdsSize, stringIdsOff, ANIMATED_REPORT_SERVER);
        int idxAnimatedReportUrl = findStringIndex(buf, dexBytes, stringIdsSize, stringIdsOff, ANIMATED_REPORT_PROD_URL);
        int idxSocialTag = findStringIndex(buf, dexBytes, stringIdsSize, stringIdsOff, SOCIAL_SUPPORT_TAG);
        int idxSocialCnBlock = findStringIndex(buf, dexBytes, stringIdsSize, stringIdsOff, SOCIAL_SUPPORT_CN_NON_SAMSUNG);

        boolean checkFlavor = idxChina >= 0 && (idxChinaFinal >= 0 || idxProdFinal >= 0);
        boolean checkCsc = idxCscTag >= 0 && idxCommonCsc >= 0;
        boolean checkProgramUrl = idxDiscoverStage >= 0 && idxCnFitnessHost >= 0;
        boolean checkDiscoverOwner = idxDiscoverStage >= 0 && idxCnFitnessUrl >= 0;
        boolean checkRetrofitBaseUrl = idxBaseUrlNull >= 0 && idxBaseUrlSlash >= 0;
        boolean checkGmsWearable = idxWearableTag >= 0 && idxChinaWearPkg >= 0;
        boolean checkAnimatedReport = idxAnimatedReportServer >= 0 && idxAnimatedReportUrl >= 0;
        boolean checkSocialSupport = idxSocialTag >= 0 && idxSocialCnBlock >= 0;
        if (!checkFlavor && !checkCsc && !checkProgramUrl && !checkDiscoverOwner
                && !checkRetrofitBaseUrl && !checkGmsWearable && !checkAnimatedReport && !checkSocialSupport) {
            return;
        }

        int protoBoolNoArg = (checkFlavor || checkGmsWearable)
            ? findProtoNoArg(buf, dexBytes, stringIdsSize, stringIdsOff, typeIdsSize, typeIdsOff,
                protoIdsSize, protoIdsOff, "Z")
            : -1;
        int protoStringNoArg = (checkProgramUrl || checkAnimatedReport)
            ? findProtoNoArg(buf, dexBytes, stringIdsSize, stringIdsOff, typeIdsSize, typeIdsOff,
                protoIdsSize, protoIdsOff, "Ljava/lang/String;")
            : -1;
        int protoContextToString = checkCsc
            ? findProtoOneArg(buf, dexBytes, stringIdsSize, stringIdsOff, typeIdsSize, typeIdsOff,
                protoIdsSize, protoIdsOff, "Ljava/lang/String;", "Landroid/content/Context;")
            : -1;
        int protoContextToBool = checkSocialSupport
            ? findProtoOneArg(buf, dexBytes, stringIdsSize, stringIdsOff, typeIdsSize, typeIdsOff,
                protoIdsSize, protoIdsOff, "Z", "Landroid/content/Context;")
            : -1;
        int stringTypeIdx = checkRetrofitBaseUrl
            ? findTypeIndex(buf, dexBytes, stringIdsSize, stringIdsOff, typeIdsSize, typeIdsOff, "Ljava/lang/String;")
            : -1;

        boolean needVirtual = checkDiscoverOwner || checkRetrofitBaseUrl || checkGmsWearable;
        int[] pos = new int[1];
        for (int i = 0; i < classDefsSize; i++) {
            int classDataOff = buf.getInt(classDefsOff + i * 32 + 24);
            if (classDataOff <= 0 || classDataOff >= dexBytes.length) continue;

            pos[0] = classDataOff;
            int staticFields = readUleb128(dexBytes, pos);
            int instanceFields = readUleb128(dexBytes, pos);
            int directMethods = readUleb128(dexBytes, pos);
            int virtualMethods = readUleb128(dexBytes, pos);

            for (int f = 0; f < staticFields + instanceFields; f++) {
                readUleb128(dexBytes, pos);
                readUleb128(dexBytes, pos);
            }

            int methodIdx = 0;
            for (int m = 0; m < directMethods; m++) {
                methodIdx += readUleb128(dexBytes, pos);
                int accessFlags = readUleb128(dexBytes, pos);
                int codeOff = readUleb128(dexBytes, pos);
                inspectMethod(buf, dexBytes, stringIdsOff, typeIdsOff, protoIdsOff, methodIdsSize, methodIdsOff,
                    methodIdx, accessFlags, codeOff,
                    checkFlavor, checkCsc, checkProgramUrl, checkDiscoverOwner, checkRetrofitBaseUrl,
                    checkGmsWearable, checkAnimatedReport, checkSocialSupport,
                    idxChina, idxChinaFinal, idxProdFinal, idxCscTag, idxCommonCsc,
                    idxDiscoverStage, idxCnFitnessHost, idxCnFitnessUrl,
                    idxBaseUrlNull, idxBaseUrlSlash, idxWearableTag, idxChinaWearPkg,
                    idxAnimatedReportServer, idxAnimatedReportUrl, idxSocialTag, idxSocialCnBlock,
                    protoBoolNoArg, protoStringNoArg, protoContextToString, protoContextToBool, stringTypeIdx, out);
            }

            if (!needVirtual) continue;
            methodIdx = 0;
            for (int m = 0; m < virtualMethods; m++) {
                methodIdx += readUleb128(dexBytes, pos);
                int accessFlags = readUleb128(dexBytes, pos);
                int codeOff = readUleb128(dexBytes, pos);
                inspectMethod(buf, dexBytes, stringIdsOff, typeIdsOff, protoIdsOff, methodIdsSize, methodIdsOff,
                    methodIdx, accessFlags, codeOff,
                    false, false, false, checkDiscoverOwner, checkRetrofitBaseUrl, checkGmsWearable, false, false,
                    idxChina, idxChinaFinal, idxProdFinal, idxCscTag, idxCommonCsc,
                    idxDiscoverStage, idxCnFitnessHost, idxCnFitnessUrl,
                    idxBaseUrlNull, idxBaseUrlSlash, idxWearableTag, idxChinaWearPkg,
                    idxAnimatedReportServer, idxAnimatedReportUrl, idxSocialTag, idxSocialCnBlock,
                    protoBoolNoArg, protoStringNoArg, protoContextToString, protoContextToBool, stringTypeIdx, out);
            }
        }
    }

    private static void inspectMethod(ByteBuffer buf, byte[] dexBytes, int stringIdsOff, int typeIdsOff,
                                      int protoIdsOff, int methodIdsSize, int methodIdsOff,
                                      int methodIdx, int accessFlags, int codeOff,
                                      boolean checkFlavor, boolean checkCsc, boolean checkProgramUrl,
                                      boolean checkDiscoverOwner, boolean checkRetrofitBaseUrl,
                                      boolean checkGmsWearable, boolean checkAnimatedReport,
                                      boolean checkSocialSupport,
                                      int idxChina, int idxChinaFinal, int idxProdFinal,
                                      int idxCscTag, int idxCommonCsc,
                                      int idxDiscoverStage, int idxCnFitnessHost, int idxCnFitnessUrl,
                                      int idxBaseUrlNull, int idxBaseUrlSlash,
                                      int idxWearableTag, int idxChinaWearPkg,
                                      int idxAnimatedReportServer, int idxAnimatedReportUrl,
                                      int idxSocialTag, int idxSocialCnBlock,
                                      int protoBoolNoArg, int protoStringNoArg, int protoContextToString,
                                      int protoContextToBool, int stringTypeIdx, Collector out) {
        if (codeOff <= 0 || codeOff + 16 > dexBytes.length) return;
        if (methodIdx < 0 || methodIdx >= methodIdsSize) return;

        int methodOff = methodIdsOff + methodIdx * 8;
        int protoIdx = buf.getShort(methodOff + 2) & 0xFFFF;
        boolean isStatic = (accessFlags & ACC_STATIC) != 0;

        boolean wantFlavor = checkFlavor && isStatic && protoIdx == protoBoolNoArg;
        boolean wantCsc = checkCsc && isStatic && protoIdx == protoContextToString;
        boolean wantProgramUrl = checkProgramUrl && isStatic && protoIdx == protoStringNoArg;
        boolean wantDiscoverOwner = checkDiscoverOwner;
        boolean wantRetrofitBaseUrl = checkRetrofitBaseUrl && !isStatic && stringTypeIdx >= 0
            && isSingleParamProto(buf, dexBytes, protoIdsOff, protoIdx, stringTypeIdx);
        boolean wantGmsWearable = checkGmsWearable && !isStatic && protoIdx == protoBoolNoArg;
        boolean wantAnimatedReport = checkAnimatedReport && isStatic && protoIdx == protoStringNoArg;
        boolean wantSocialSupport = checkSocialSupport && isStatic && protoIdx == protoContextToBool;

        if (!wantFlavor && !wantCsc && !wantProgramUrl && !wantDiscoverOwner
                && !wantRetrofitBaseUrl && !wantGmsWearable && !wantAnimatedReport && !wantSocialSupport) {
            return;
        }

        int insnsSize = buf.getInt(codeOff + 12);
        int insnsOff = codeOff + 16;
        if (insnsSize <= 0 || insnsOff + insnsSize * 2 > dexBytes.length) return;

        if (wantFlavor && insnsSize <= MAX_FLAVOR_INSNS
                && containsFlavorStrings(buf, insnsOff, insnsSize, idxChina, idxChinaFinal, idxProdFinal)) {
            MethodRef ref = readMethodRef(buf, dexBytes, stringIdsOff, typeIdsOff, methodOff);
            if (ref != null) out.chinaApk.add(ref);
        }
        if (wantCsc && containsBothStrings(buf, insnsOff, insnsSize, idxCscTag, idxCommonCsc)) {
            MethodRef ref = readMethodRef(buf, dexBytes, stringIdsOff, typeIdsOff, methodOff);
            if (ref != null) out.cscGetters.add(ref);
        }
        if (wantProgramUrl && containsBothStrings(buf, insnsOff, insnsSize, idxDiscoverStage, idxCnFitnessHost)) {
            MethodRef ref = readMethodRef(buf, dexBytes, stringIdsOff, typeIdsOff, methodOff);
            if (ref != null) out.programBaseUrls.add(ref);
        }
        if (wantDiscoverOwner && containsBothStrings(buf, insnsOff, insnsSize, idxDiscoverStage, idxCnFitnessUrl)) {
            MethodRef ref = readMethodRef(buf, dexBytes, stringIdsOff, typeIdsOff, methodOff);
            if (ref != null) out.discoverOwners.add(ref.className);
        }
        if (wantRetrofitBaseUrl && containsBothStrings(buf, insnsOff, insnsSize, idxBaseUrlNull, idxBaseUrlSlash)) {
            MethodRef ref = readMethodRef(buf, dexBytes, stringIdsOff, typeIdsOff, methodOff);
            if (ref != null) out.retrofitBaseUrls.add(ref);
        }
        if (wantGmsWearable && containsBothStrings(buf, insnsOff, insnsSize, idxWearableTag, idxChinaWearPkg)) {
            MethodRef ref = readMethodRef(buf, dexBytes, stringIdsOff, typeIdsOff, methodOff);
            if (ref != null) out.gmsWearableChecks.add(ref);
        }
        if (wantAnimatedReport && containsBothStrings(buf, insnsOff, insnsSize,
                idxAnimatedReportServer, idxAnimatedReportUrl)) {
            MethodRef ref = readMethodRef(buf, dexBytes, stringIdsOff, typeIdsOff, methodOff);
            if (ref != null) out.animatedReportOwners.add(ref.className);
        }
        if (wantSocialSupport && containsBothStrings(buf, insnsOff, insnsSize, idxSocialTag, idxSocialCnBlock)) {
            MethodRef ref = readMethodRef(buf, dexBytes, stringIdsOff, typeIdsOff, methodOff);
            if (ref != null) out.socialSupportChecks.add(ref);
        }
    }

    private static boolean isSingleParamProto(ByteBuffer buf, byte[] bytes, int protoIdsOff,
                                              int protoIdx, int expectedParamTypeIdx) {
        int paramsOff = buf.getInt(protoIdsOff + protoIdx * 12 + 8);
        if (paramsOff <= 0 || paramsOff + 6 > bytes.length) return false;
        return buf.getInt(paramsOff) == 1 && (buf.getShort(paramsOff + 4) & 0xFFFF) == expectedParamTypeIdx;
    }

    private static boolean containsFlavorStrings(ByteBuffer buf, int insnsOff, int insnsSize,
                                                 int idxChina, int idxChinaFinal, int idxProdFinal) {
        boolean sawChina = false;
        boolean sawFlavor = false;
        int pc = 0;
        while (pc < insnsSize) {
            int unit = buf.getShort(insnsOff + pc * 2) & 0xFFFF;
            int op = unit & 0xFF;
            if (op == 0x1a && pc + 1 < insnsSize) {
                int strIdx = buf.getShort(insnsOff + (pc + 1) * 2) & 0xFFFF;
                if (strIdx == idxChina) sawChina = true;
                if (strIdx == idxChinaFinal || strIdx == idxProdFinal) sawFlavor = true;
            } else if (op == 0x1b && pc + 2 < insnsSize) {
                int strIdx = buf.getInt(insnsOff + (pc + 1) * 2);
                if (strIdx == idxChina) sawChina = true;
                if (strIdx == idxChinaFinal || strIdx == idxProdFinal) sawFlavor = true;
            }
            if (sawChina && sawFlavor) return true;
            int step = instructionWidth(buf, insnsOff, pc, insnsSize, unit);
            if (step <= 0) break;
            pc += step;
        }
        return false;
    }

    private static boolean containsBothStrings(ByteBuffer buf, int insnsOff, int insnsSize, int s1, int s2) {
        boolean saw1 = false;
        boolean saw2 = false;
        int pc = 0;
        while (pc < insnsSize) {
            int unit = buf.getShort(insnsOff + pc * 2) & 0xFFFF;
            int op = unit & 0xFF;
            if (op == 0x1a && pc + 1 < insnsSize) {
                int strIdx = buf.getShort(insnsOff + (pc + 1) * 2) & 0xFFFF;
                if (strIdx == s1) saw1 = true;
                if (strIdx == s2) saw2 = true;
            } else if (op == 0x1b && pc + 2 < insnsSize) {
                int strIdx = buf.getInt(insnsOff + (pc + 1) * 2);
                if (strIdx == s1) saw1 = true;
                if (strIdx == s2) saw2 = true;
            }
            if (saw1 && saw2) return true;
            int step = instructionWidth(buf, insnsOff, pc, insnsSize, unit);
            if (step <= 0) break;
            pc += step;
        }
        return false;
    }

    private static int instructionWidth(ByteBuffer buf, int insnsOff, int pc, int insnsSize, int unit) {
        int op = unit & 0xFF;
        if (op == 0x00) {
            if (unit == 0x0100 && pc + 1 < insnsSize) {
                int size = buf.getShort(insnsOff + (pc + 1) * 2) & 0xFFFF;
                return 4 + size * 2;
            }
            if (unit == 0x0200 && pc + 1 < insnsSize) {
                int size = buf.getShort(insnsOff + (pc + 1) * 2) & 0xFFFF;
                return 2 + size * 4;
            }
            if (unit == 0x0300 && pc + 3 < insnsSize) {
                int elemWidth = buf.getShort(insnsOff + (pc + 1) * 2) & 0xFFFF;
                int elemCount = buf.getInt(insnsOff + (pc + 2) * 2);
                if (elemCount < 0) return -1;
                return 4 + (int) (((long) elemCount * elemWidth + 1L) / 2L);
            }
            return 1;
        }
        return OPCODE_WIDTH[op];
    }

    private static MethodRef readMethodRef(ByteBuffer buf, byte[] bytes, int stringIdsOff, int typeIdsOff,
                                           int methodOff) {
        int classIdx = buf.getShort(methodOff) & 0xFFFF;
        int nameIdx = buf.getInt(methodOff + 4);
        String descriptor = readTypeDescriptor(buf, bytes, stringIdsOff, typeIdsOff, classIdx);
        String methodName = readString(buf, bytes, stringIdsOff, nameIdx);
        if (descriptor == null || methodName == null || descriptor.length() < 3
                || descriptor.charAt(0) != 'L' || descriptor.charAt(descriptor.length() - 1) != ';') {
            return null;
        }
        String className = descriptor.substring(1, descriptor.length() - 1).replace('/', '.');
        return new MethodRef(className, methodName);
    }

    private static int findProtoNoArg(ByteBuffer buf, byte[] bytes, int stringIdsSize, int stringIdsOff,
                                      int typeIdsSize, int typeIdsOff, int protoIdsSize, int protoIdsOff,
                                      String retDescriptor) {
        int retTypeIdx = findTypeIndex(buf, bytes, stringIdsSize, stringIdsOff, typeIdsSize, typeIdsOff, retDescriptor);
        if (retTypeIdx < 0) return -1;
        for (int i = 0; i < protoIdsSize; i++) {
            int off = protoIdsOff + i * 12;
            if (buf.getInt(off + 4) == retTypeIdx && buf.getInt(off + 8) == 0) {
                return i;
            }
        }
        return -1;
    }

    private static int findProtoOneArg(ByteBuffer buf, byte[] bytes, int stringIdsSize, int stringIdsOff,
                                       int typeIdsSize, int typeIdsOff, int protoIdsSize, int protoIdsOff,
                                       String retDescriptor, String paramDescriptor) {
        int retTypeIdx = findTypeIndex(buf, bytes, stringIdsSize, stringIdsOff, typeIdsSize, typeIdsOff, retDescriptor);
        int paramTypeIdx = findTypeIndex(buf, bytes, stringIdsSize, stringIdsOff, typeIdsSize, typeIdsOff, paramDescriptor);
        if (retTypeIdx < 0 || paramTypeIdx < 0) return -1;
        for (int i = 0; i < protoIdsSize; i++) {
            int off = protoIdsOff + i * 12;
            if (buf.getInt(off + 4) != retTypeIdx) continue;
            int paramsOff = buf.getInt(off + 8);
            if (paramsOff <= 0 || paramsOff + 6 > bytes.length) continue;
            if (buf.getInt(paramsOff) == 1 && (buf.getShort(paramsOff + 4) & 0xFFFF) == paramTypeIdx) {
                return i;
            }
        }
        return -1;
    }

    private static int findTypeIndex(ByteBuffer buf, byte[] bytes, int stringIdsSize, int stringIdsOff,
                                     int typeIdsSize, int typeIdsOff, String descriptor) {
        int strIdx = findStringIndex(buf, bytes, stringIdsSize, stringIdsOff, descriptor);
        if (strIdx < 0) return -1;
        int lo = 0;
        int hi = typeIdsSize - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int midStr = buf.getInt(typeIdsOff + mid * 4);
            if (midStr == strIdx) return mid;
            if (midStr < strIdx) lo = mid + 1;
            else hi = mid - 1;
        }
        return -1;
    }

    private static int findStringIndex(ByteBuffer buf, byte[] bytes, int stringIdsSize, int stringIdsOff,
                                       String target) {
        int lo = 0;
        int hi = stringIdsSize - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            String value = readString(buf, bytes, stringIdsOff, mid);
            if (value == null) return -1;
            int cmp = value.compareTo(target);
            if (cmp == 0) return mid;
            if (cmp < 0) lo = mid + 1;
            else hi = mid - 1;
        }
        return -1;
    }

    private static String readTypeDescriptor(ByteBuffer buf, byte[] bytes, int stringIdsOff, int typeIdsOff,
                                             int typeIdx) {
        int strIdx = buf.getInt(typeIdsOff + typeIdx * 4);
        return readString(buf, bytes, stringIdsOff, strIdx);
    }

    private static String readString(ByteBuffer buf, byte[] bytes, int stringIdsOff, int stringIdx) {
        int dataOff = buf.getInt(stringIdsOff + stringIdx * 4);
        if (dataOff <= 0 || dataOff >= bytes.length) return null;
        int[] pos = { dataOff };
        readUleb128(bytes, pos); // utf16_size
        int start = pos[0];
        int end = start;
        while (end < bytes.length && bytes[end] != 0) end++;
        return new String(bytes, start, end - start, StandardCharsets.UTF_8);
    }

    private static int readUleb128(byte[] bytes, int[] pos) {
        int result = 0;
        int shift = 0;
        while (pos[0] < bytes.length) {
            int b = bytes[pos[0]++] & 0xFF;
            result |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) break;
            shift += 7;
        }
        return result;
    }

    private static byte[] readAll(InputStream in, int hint) throws Exception {
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(hint > 0 ? hint : 65536);
            byte[] chunk = new byte[16384];
            int n;
            while ((n = stream.read(chunk)) >= 0) {
                out.write(chunk, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static int[] buildOpcodeWidths() {
        int[] w = new int[256];
        for (int i = 0; i < 256; i++) w[i] = 1;
        w[0x02] = 2; w[0x03] = 3;
        w[0x05] = 2; w[0x06] = 3;
        w[0x08] = 2; w[0x09] = 3;
        w[0x13] = 2; w[0x14] = 3; w[0x15] = 2;
        w[0x16] = 2; w[0x17] = 3; w[0x18] = 5; w[0x19] = 2;
        w[0x1a] = 2; w[0x1b] = 3; w[0x1c] = 2;
        w[0x1f] = 2; w[0x20] = 2;
        w[0x22] = 2; w[0x23] = 2;
        w[0x24] = 3; w[0x25] = 3; w[0x26] = 3;
        w[0x29] = 2; w[0x2a] = 3; w[0x2b] = 3; w[0x2c] = 3;
        for (int i = 0x2d; i <= 0x3d; i++) w[i] = 2;
        for (int i = 0x44; i <= 0x6d; i++) w[i] = 2;
        for (int i = 0x6e; i <= 0x72; i++) w[i] = 3;
        for (int i = 0x74; i <= 0x78; i++) w[i] = 3;
        for (int i = 0x90; i <= 0xaf; i++) w[i] = 2;
        for (int i = 0xd0; i <= 0xe2; i++) w[i] = 2;
        w[0xfa] = 4; w[0xfb] = 4;
        w[0xfc] = 3; w[0xfd] = 3;
        w[0xfe] = 2; w[0xff] = 2;
        return w;
    }
}
