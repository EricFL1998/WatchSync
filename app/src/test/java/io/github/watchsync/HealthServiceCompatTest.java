package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;
import org.junit.Test;

public class HealthServiceCompatTest {
    @SuppressWarnings("unused")
    private static final class FakeAiFeatureHolder {
        static boolean enabled = false;
        static int aiVersion = 0;
        static String untouchedTag = "keep";
        int instanceField = 7;
    }

    @Test public void handlesMissingOrInvalidInputGracefully() {
        assertFalse(HealthServiceCompat.isEnabled(null));
        assertTrue(HealthServiceCompat.scanApk(null).isEmpty());
        assertTrue(HealthServiceCompat.scanApk("/nonexistent/health-service.apk").isEmpty());

        Set<SamsungHealthDexScanner.MethodRef> out = new LinkedHashSet<>();
        HealthServiceCompat.scanDex(null, out);
        HealthServiceCompat.scanDex(new byte[] { 1, 2, 3 }, out);
        assertTrue(out.isEmpty());
    }

    @Test public void appliesAiVersionAndBooleanFeatureFlags() {
        FakeAiFeatureHolder.enabled = false;
        FakeAiFeatureHolder.aiVersion = 0;
        FakeAiFeatureHolder.untouchedTag = "keep";
        FakeAiFeatureHolder instance = new FakeAiFeatureHolder();

        HealthServiceCompat.applyAiFeatureFlags(FakeAiFeatureHolder.class);

        assertTrue(FakeAiFeatureHolder.enabled);
        assertEquals(HealthServiceCompat.AI_VERSION_MIN, FakeAiFeatureHolder.aiVersion);
        assertEquals("keep", FakeAiFeatureHolder.untouchedTag);
        assertEquals(7, instance.instanceField);
    }

    @Test public void trustsOnlyOriginalSignedHealthService() {
        assertTrue(Config.trustedForSync(
            Config.HEALTH_SERVICE, Config.HEALTH_SERVICE, Config.HEALTH_SERVICE_SIGNER));
        assertFalse(Config.trustedForSync(
            Config.HEALTH_SERVICE, Config.HEALTH_SERVICE, "0000"));
        assertFalse(Config.trustedForSync(
            "com.example.other", Config.HEALTH_SERVICE, Config.HEALTH_SERVICE_SIGNER));
    }

    @Test public void discoversAiFeatureInitMethodFromDexBytecode() {
        byte[] dex = buildMinimalAiFeatureDex();
        Set<SamsungHealthDexScanner.MethodRef> found = new LinkedHashSet<>();
        HealthServiceCompat.scanDex(dex, found);

        assertEquals(Set.of(new SamsungHealthDexScanner.MethodRef("a9.c", "a")), found);
    }

    private static byte[] buildMinimalAiFeatureDex() {
        // Lexicographically sorted string table matching DEX format rules.
        String[] strings = {
            "HES.FEATURE",
            "La9/c;",
            "Landroid/content/Context;",
            "SEC_FLOATING_FEATURE_COMMON_CONFIG_AI_VERSION",
            "V",
            "VL",
            "a",
            "other",
        };
        // Types sorted by string index: La9/c;(1), Landroid/content/Context;(2), V(4)
        int[] typeStringIdx = { 1, 2, 4 };

        int headerSize = 112;
        int stringIdsOff = headerSize;
        int typeIdsOff = stringIdsOff + strings.length * 4;
        int protoIdsOff = typeIdsOff + typeStringIdx.length * 4;
        // 0: (Landroid/content/Context;)V, 1: ()V
        int protoCount = 2;
        int methodIdsOff = protoIdsOff + protoCount * 12;
        // 0: a(Context)V, 1: other()V
        int methodCount = 2;
        int classDefsOff = methodIdsOff + methodCount * 8;
        int dataOff = classDefsOff + 32;

        ByteArrayOutputStream data = new ByteArrayOutputStream();
        int[] stringDataOffs = new int[strings.length];
        for (int i = 0; i < strings.length; i++) {
            stringDataOffs[i] = dataOff + data.size();
            byte[] utf8 = strings[i].getBytes(StandardCharsets.UTF_8);
            data.write(utf8.length);
            data.write(utf8, 0, utf8.length);
            data.write(0);
        }
        pad4(data, dataOff);

        // type_list for proto 0: 1 param = typeIdx 1 (Landroid/content/Context;)
        int typeListOff = dataOff + data.size();
        writeInt(data, 1);
        writeShort(data, 1);
        pad4(data, dataOff);

        // a(Context)V: const-string v0, 3 (AI_VERSION), const-string v1, 0 (HES.FEATURE), return-void
        int codeAOff = dataOff + data.size();
        writeCodeItem(data, new int[] { 0x001a, 3, 0x011a, 0, 0x000e });
        pad4(data, dataOff);

        // other()V: const-string v0, 3 (AI_VERSION), const-string v1, 0 (HES.FEATURE), return-void (0-arg, should not match)
        int codeOtherOff = dataOff + data.size();
        writeCodeItem(data, new int[] { 0x001a, 3, 0x011a, 0, 0x000e });
        pad4(data, dataOff);

        // class_data_item: 0 static fields, 0 instance fields, 2 direct methods (both static), 0 virtual methods
        int classDataOff = dataOff + data.size();
        writeUleb128(data, 0);
        writeUleb128(data, 0);
        writeUleb128(data, 2);
        writeUleb128(data, 0);
        // direct method 0: methodIdx=0 (a), ACC_PUBLIC|ACC_STATIC=0x09, codeAOff
        writeUleb128(data, 0);
        writeUleb128(data, 0x09);
        writeUleb128(data, codeAOff);
        // direct method 1: diff=1 (other), ACC_PUBLIC|ACC_STATIC=0x09, codeOtherOff
        writeUleb128(data, 1);
        writeUleb128(data, 0x09);
        writeUleb128(data, codeOtherOff);
        pad4(data, dataOff);

        byte[] dataBytes = data.toByteArray();
        int totalSize = dataOff + dataBytes.length;
        ByteBuffer buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN);

        buf.put("dex\n035\0".getBytes(StandardCharsets.US_ASCII));
        buf.position(32);
        buf.putInt(totalSize);
        buf.putInt(headerSize);
        buf.putInt(0x12345678);
        buf.position(56);
        buf.putInt(strings.length);
        buf.putInt(stringIdsOff);
        buf.putInt(typeStringIdx.length);
        buf.putInt(typeIdsOff);
        buf.putInt(protoCount);
        buf.putInt(protoIdsOff);
        buf.putInt(0);
        buf.putInt(0);
        buf.putInt(methodCount);
        buf.putInt(methodIdsOff);
        buf.putInt(1);
        buf.putInt(classDefsOff);
        buf.putInt(dataBytes.length);
        buf.putInt(dataOff);

        buf.position(stringIdsOff);
        for (int off : stringDataOffs) buf.putInt(off);

        buf.position(typeIdsOff);
        for (int strIdx : typeStringIdx) buf.putInt(strIdx);

        buf.position(protoIdsOff);
        // proto 0: (Context)V -> shorty="VL"(5), return=V(type 2), params=typeListOff
        buf.putInt(5);
        buf.putInt(2);
        buf.putInt(typeListOff);
        // proto 1: ()V -> shorty="V"(4), return=V(type 2), params=0
        buf.putInt(4);
        buf.putInt(2);
        buf.putInt(0);

        buf.position(methodIdsOff);
        // method 0: class=La9/c;(0), proto=0, name="a"(6)
        buf.putShort((short) 0);
        buf.putShort((short) 0);
        buf.putInt(6);
        // method 1: class=La9/c;(0), proto=1, name="other"(7)
        buf.putShort((short) 0);
        buf.putShort((short) 1);
        buf.putInt(7);

        buf.position(classDefsOff);
        buf.putInt(0); // La9/c;
        buf.putInt(0x01);
        buf.putInt(-1);
        buf.putInt(0);
        buf.putInt(-1);
        buf.putInt(0);
        buf.putInt(classDataOff);
        buf.putInt(0);

        buf.position(dataOff);
        buf.put(dataBytes);
        return buf.array();
    }

    private static void writeCodeItem(ByteArrayOutputStream out, int[] insns) {
        writeShort(out, 2); // registers_size
        writeShort(out, 1); // ins_size
        writeShort(out, 0); // outs_size
        writeShort(out, 0); // tries_size
        writeInt(out, 0);   // debug_info_off
        writeInt(out, insns.length);
        for (int unit : insns) writeShort(out, unit);
    }

    private static void writeShort(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
    }

    private static void writeInt(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static void writeUleb128(ByteArrayOutputStream out, int value) {
        int v = value;
        do {
            int b = v & 0x7F;
            v >>>= 7;
            if (v != 0) b |= 0x80;
            out.write(b);
        } while (v != 0);
    }

    private static void pad4(ByteArrayOutputStream out, int baseOff) {
        while (((baseOff + out.size()) & 3) != 0) out.write(0);
    }
}
