package io.github.watchsync;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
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

/** Non-Samsung compatibility hooks for China Health Service 3.0.01+ (com.samsung.android.swsportplugin). */
final class HealthServiceCompat {
    private static final String TAG = "WatchSync";
    private static final int ACC_STATIC = 0x0008;
    static final int AI_VERSION_MIN = 20263;
    static final String FALLBACK_ACCOUNT_ID = "watchsync_local";

    private static final String AI_VERSION_FEATURE = "SEC_FLOATING_FEATURE_COMMON_CONFIG_AI_VERSION";
    private static final String FEATURE_LOG_TAG = "HES.FEATURE";
    private static final String ACCOUNT_STATE =
        "com.samsung.android.swsportplugin.account.SamsungAccountState";
    private static final String ACCOUNT_HELPER =
        "com.samsung.android.swsportplugin.account.SamsungAccountHelper";
    private static final String ACCOUNT_INFO =
        "com.samsung.android.swsportplugin.account.SamsungAccountInfo";

    private static final int[] OPCODE_WIDTH = buildOpcodeWidths();

    private HealthServiceCompat() { }

    static boolean isEnabled(SharedPreferences prefs) {
        try {
            return prefs != null && prefs.getBoolean(Config.HEALTH_SERVICE_COMPAT, false);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    static void install(WatchModule module, Context context, ClassLoader loader, SharedPreferences prefs) {
        String sourceDir = context != null && context.getApplicationInfo() != null
            ? context.getApplicationInfo().sourceDir : null;
        List<SamsungHealthDexScanner.MethodRef> aiInitMethods = scanApk(sourceDir);
        int aiHooked = 0;
        for (SamsungHealthDexScanner.MethodRef ref : aiInitMethods) {
            Class<?> cls = SamsungHealthDevMode.loadOrNull(loader, ref.className);
            if (cls == null) continue;
            for (Method method : cls.getDeclaredMethods()) {
                if (!Modifier.isStatic(method.getModifiers())) continue;
                if (!method.getName().equals(ref.methodName)) continue;
                if (method.getReturnType() != void.class || method.getParameterCount() != 1) continue;
                method.setAccessible(true);
                module.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (!isEnabled(prefs)) return chain.proceed();
                        applyAiFeatureFlags(cls);
                        logInfo("bypassed SemFloatingFeature AI check in " + ref);
                        return null;
                    });
                aiHooked++;
            }
        }

        int accountHooked = hookSamsungAccountFallback(module, loader, prefs);
        int photoHooked = hookFoodPhoto(module, context, loader);
        logInfo("installed compat hooks: aiInit=" + aiHooked + "/" + aiInitMethods.size()
            + " account=" + accountHooked + " photo=" + photoHooked);
    }

    /** Health Service decodes the gallery path directly, which Xiaomi does not let it read. */
    private static int hookFoodPhoto(WatchModule module, Context context, ClassLoader loader) {
        Class<?> helper = SamsungHealthDevMode.loadOrNull(loader,
            "com.samsung.android.swsportplugin.utils.b");
        if (helper == null || context == null) return 0;
        java.lang.reflect.Method decode;
        try {
            decode = helper.getDeclaredMethod("f", String.class);
        } catch (NoSuchMethodException missing) {
            return 0;
        }
        if (decode.getReturnType() != android.graphics.Bitmap.class) return 0;
        module.hook(decode).intercept(chain -> {
            Object decoded = chain.proceed();
            if (decoded != null) return decoded;
            String path = (String) chain.getArg(0);
            if (path == null || !path.startsWith("/storage/")) return null;
            try {
                java.io.File copy = FoodScanPhoto.copy(context, path);
                android.graphics.Bitmap borrowed =
                    android.graphics.BitmapFactory.decodeFile(copy.getPath());
                FoodScanPhoto.cleanup(context, copy.getPath());
                return borrowed;
            } catch (RuntimeException | java.io.IOException failed) {
                logInfo("food photo copy failed: " + failed.getClass().getSimpleName());
                return null;
            }
        });
        return 1;
    }

    static void applyAiFeatureFlags(Class<?> featureClass) {
        if (featureClass == null) return;
        for (Field field : featureClass.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers())) continue;
            try {
                field.setAccessible(true);
                Class<?> type = field.getType();
                if (type == int.class) {
                    field.setInt(null, AI_VERSION_MIN);
                } else if (type == boolean.class) {
                    field.setBoolean(null, true);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static int hookSamsungAccountFallback(WatchModule module, ClassLoader loader, SharedPreferences prefs) {
        int hooked = 0;
        Class<?> stateCls = SamsungHealthDevMode.loadOrNull(loader, ACCOUNT_STATE);
        if (stateCls != null) {
            hooked += hookBooleanFallback(module, stateCls, "isSignedIn", prefs, true);
            hooked += hookBooleanOverride(module, stateCls, "isChildAccount", prefs, false);
            hooked += hookAccountIdFallback(module, stateCls, "getAccountId", prefs);
        }
        Class<?> helperCls = SamsungHealthDevMode.loadOrNull(loader, ACCOUNT_HELPER);
        if (helperCls != null) {
            hooked += hookBooleanFallback(module, helperCls, "isSignedIn", prefs, true);
            hooked += hookBooleanOverride(module, helperCls, "isChildAccount", prefs, false);
            hooked += hookAccountIdFallback(module, helperCls, "getSamsungAccountId", prefs);
        }
        Class<?> infoCls = SamsungHealthDevMode.loadOrNull(loader, ACCOUNT_INFO);
        if (infoCls != null) {
            hooked += hookBooleanFallback(module, infoCls, "isSignedIn", prefs, true);
            hooked += hookBooleanOverride(module, infoCls, "isChildAccount", prefs, false);
            hooked += hookAccountIdFallback(module, infoCls, "getAccountId", prefs);
        }
        return hooked;
    }

    private static int hookBooleanFallback(WatchModule module, Class<?> cls, String name,
                                           SharedPreferences prefs, boolean fallbackWhenFalse) {
        int count = 0;
        for (Method method : SamsungHealthBridge.findOverloads(cls, name, true)) {
            module.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object res = null;
                    try {
                        res = chain.proceed();
                    } catch (Throwable t) {
                        if (!isEnabled(prefs)) throw t;
                    }
                    if (Boolean.TRUE.equals(res)) return Boolean.TRUE;
                    return isEnabled(prefs) ? fallbackWhenFalse : (res != null ? res : Boolean.FALSE);
                });
            count++;
        }
        return count;
    }

    private static int hookBooleanOverride(WatchModule module, Class<?> cls, String name,
                                           SharedPreferences prefs, boolean value) {
        int count = 0;
        for (Method method : SamsungHealthBridge.findOverloads(cls, name, true)) {
            module.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> isEnabled(prefs) ? value : chain.proceed());
            count++;
        }
        return count;
    }

    private static int hookAccountIdFallback(WatchModule module, Class<?> cls, String name, SharedPreferences prefs) {
        int count = 0;
        for (Method method : SamsungHealthBridge.findOverloads(cls, name, false)) {
            if (method.getReturnType() != String.class) continue;
            module.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object res = null;
                    try {
                        res = chain.proceed();
                    } catch (Throwable t) {
                        if (!isEnabled(prefs)) throw t;
                    }
                    if (res instanceof String id && !id.isEmpty()) return id;
                    return isEnabled(prefs) ? FALLBACK_ACCOUNT_ID : res;
                });
            count++;
        }
        return count;
    }

    static List<SamsungHealthDexScanner.MethodRef> scanApk(String apkPath) {
        Set<SamsungHealthDexScanner.MethodRef> found = new LinkedHashSet<>();
        if (apkPath == null || apkPath.isEmpty()) return List.of();
        try (ZipFile zip = new ZipFile(apkPath)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!name.startsWith("classes") || !name.endsWith(".dex") || name.indexOf('/') >= 0) continue;
                byte[] bytes = readAll(zip.getInputStream(entry), (int) Math.max(0L, entry.getSize()));
                scanDex(bytes, found);
            }
        } catch (Throwable ignored) {
        }
        return new ArrayList<>(found);
    }

    static void scanDex(byte[] dexBytes, Set<SamsungHealthDexScanner.MethodRef> out) {
        if (dexBytes == null || dexBytes.length < 112) return;
        if (dexBytes[0] != 'd' || dexBytes[1] != 'e' || dexBytes[2] != 'x' || dexBytes[3] != '\n') return;

        ByteBuffer buf = ByteBuffer.wrap(dexBytes).order(ByteOrder.LITTLE_ENDIAN);
        int stringIdsSize = buf.getInt(56);
        int stringIdsOff = buf.getInt(60);
        int typeIdsSize = buf.getInt(64);
        int typeIdsOff = buf.getInt(68);
        int protoIdsOff = buf.getInt(76);
        int methodIdsSize = buf.getInt(88);
        int methodIdsOff = buf.getInt(92);
        int classDefsSize = buf.getInt(96);
        int classDefsOff = buf.getInt(100);

        int idxAiVersion = findStringIndex(buf, dexBytes, stringIdsSize, stringIdsOff, AI_VERSION_FEATURE);
        int idxFeatureTag = findStringIndex(buf, dexBytes, stringIdsSize, stringIdsOff, FEATURE_LOG_TAG);
        if (idxAiVersion < 0 || idxFeatureTag < 0) return;

        int voidTypeIdx = findTypeIndex(buf, dexBytes, stringIdsSize, stringIdsOff, typeIdsSize, typeIdsOff, "V");
        if (voidTypeIdx < 0) return;

        int[] pos = new int[1];
        for (int i = 0; i < classDefsSize; i++) {
            int classDataOff = buf.getInt(classDefsOff + i * 32 + 24);
            if (classDataOff <= 0 || classDataOff >= dexBytes.length) continue;

            pos[0] = classDataOff;
            int staticFields = readUleb128(dexBytes, pos);
            int instanceFields = readUleb128(dexBytes, pos);
            int directMethods = readUleb128(dexBytes, pos);
            readUleb128(dexBytes, pos); // virtualMethods

            for (int f = 0; f < staticFields + instanceFields; f++) {
                readUleb128(dexBytes, pos);
                readUleb128(dexBytes, pos);
            }

            int methodIdx = 0;
            for (int m = 0; m < directMethods; m++) {
                methodIdx += readUleb128(dexBytes, pos);
                int accessFlags = readUleb128(dexBytes, pos);
                int codeOff = readUleb128(dexBytes, pos);
                if ((accessFlags & ACC_STATIC) == 0 || codeOff <= 0 || codeOff + 16 > dexBytes.length) continue;
                if (methodIdx < 0 || methodIdx >= methodIdsSize) continue;

                int methodOff = methodIdsOff + methodIdx * 8;
                int protoIdx = buf.getShort(methodOff + 2) & 0xFFFF;
                int protoOff = protoIdsOff + protoIdx * 12;
                if (buf.getInt(protoOff + 4) != voidTypeIdx) continue;
                int paramsOff = buf.getInt(protoOff + 8);
                if (paramsOff <= 0 || paramsOff + 6 > dexBytes.length || buf.getInt(paramsOff) != 1) continue;

                int insnsSize = buf.getInt(codeOff + 12);
                int insnsOff = codeOff + 16;
                if (insnsSize <= 0 || insnsOff + insnsSize * 2 > dexBytes.length) continue;

                if (containsBothStrings(buf, insnsOff, insnsSize, idxAiVersion, idxFeatureTag)) {
                    SamsungHealthDexScanner.MethodRef ref =
                        readMethodRef(buf, dexBytes, stringIdsOff, typeIdsOff, methodOff);
                    if (ref != null) out.add(ref);
                }
            }
        }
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

    private static SamsungHealthDexScanner.MethodRef readMethodRef(ByteBuffer buf, byte[] bytes, int stringIdsOff,
                                                                   int typeIdsOff, int methodOff) {
        int classIdx = buf.getShort(methodOff) & 0xFFFF;
        int nameIdx = buf.getInt(methodOff + 4);
        String descriptor = readString(buf, bytes, stringIdsOff, buf.getInt(typeIdsOff + classIdx * 4));
        String methodName = readString(buf, bytes, stringIdsOff, nameIdx);
        if (descriptor == null || methodName == null || descriptor.length() < 3
                || descriptor.charAt(0) != 'L' || descriptor.charAt(descriptor.length() - 1) != ';') {
            return null;
        }
        return new SamsungHealthDexScanner.MethodRef(
            descriptor.substring(1, descriptor.length() - 1).replace('/', '.'), methodName);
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

    private static String readString(ByteBuffer buf, byte[] bytes, int stringIdsOff, int stringIdx) {
        int dataOff = buf.getInt(stringIdsOff + stringIdx * 4);
        if (dataOff <= 0 || dataOff >= bytes.length) return null;
        int[] pos = { dataOff };
        readUleb128(bytes, pos);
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

    private static void logInfo(String msg) {
        try {
            Log.i(TAG, "[HealthServiceCompat] " + msg);
        } catch (Throwable ignored) {
        }
    }
}
