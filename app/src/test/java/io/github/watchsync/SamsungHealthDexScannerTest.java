package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;
import org.junit.Test;

public class SamsungHealthDexScannerTest {
    @Test public void handlesMissingOrInvalidInputGracefully() {
        SamsungHealthDexScanner.Targets empty = SamsungHealthDexScanner.scanApk(null);
        assertTrue(empty.chinaApkChecks.isEmpty());
        assertTrue(empty.cscCountryGetters.isEmpty());

        SamsungHealthDexScanner.Targets missing = SamsungHealthDexScanner.scanApk("/nonexistent/shealth.apk");
        assertTrue(missing.chinaApkChecks.isEmpty());
        assertTrue(missing.cscCountryGetters.isEmpty());

        Set<SamsungHealthDexScanner.MethodRef> flavor = new LinkedHashSet<>();
        Set<SamsungHealthDexScanner.MethodRef> csc = new LinkedHashSet<>();
        SamsungHealthDexScanner.scanDex(new byte[] { 1, 2, 3 }, flavor, csc);
        assertTrue(flavor.isEmpty());
        assertTrue(csc.isEmpty());
    }

    @Test public void discoversFlavorAndCscMethodsFromDexBytecode() {
        byte[] dex = buildMinimalDex();
        Set<SamsungHealthDexScanner.MethodRef> flavor = new LinkedHashSet<>();
        Set<SamsungHealthDexScanner.MethodRef> csc = new LinkedHashSet<>();
        SamsungHealthDexScanner.scanDex(dex, flavor, csc);

        assertEquals(Set.of(new SamsungHealthDexScanner.MethodRef("a.b", "isCn")), flavor);
        assertEquals(Set.of(new SamsungHealthDexScanner.MethodRef("a.b", "getCsc")), csc);
    }

    private static byte[] buildMinimalDex() {
        // Lexicographically sorted string table matching DEX format rules.
        String[] strings = {
            "Common_csc",
            "LL",
            "La/b;",
            "Landroid/content/Context;",
            "Ljava/lang/String;",
            "SHEALTH#CSCUtils",
            "Z",
            "china",
            "chinaFinal",
            "getCsc",
            "isCn",
        };
        // Types sorted by string index: La/b;(2), Landroid/content/Context;(3), Ljava/lang/String;(4), Z(6)
        int[] typeStringIdx = { 2, 3, 4, 6 };

        int headerSize = 112;
        int stringIdsOff = headerSize;
        int typeIdsOff = stringIdsOff + strings.length * 4;
        int protoIdsOff = typeIdsOff + typeStringIdx.length * 4;
        int protoCount = 2; // 0: ()Z, 1: (Landroid/content/Context;)Ljava/lang/String;
        int methodIdsOff = protoIdsOff + protoCount * 12;
        int methodCount = 2; // 0: La/b;.getCsc, 1: La/b;.isCn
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

        // type_list for proto 1: 1 param = typeIdx 1 (Landroid/content/Context;)
        int typeListOff = dataOff + data.size();
        writeInt(data, 1);
        writeShort(data, 1);
        pad4(data, dataOff);

        // code_item for method 0 (getCsc): const-string v0, 5 ("SHEALTH#CSCUtils"); const-string v1, 0 ("Common_csc"); return-object v0
        int codeGetCscOff = dataOff + data.size();
        writeCodeItem(data, new int[] { 0x001a, 5, 0x011a, 0, 0x0011 });
        pad4(data, dataOff);

        // code_item for method 1 (isCn): const-string v0, 8 ("chinaFinal"); const-string v1, 7 ("china"); return v0
        int codeIsCnOff = dataOff + data.size();
        writeCodeItem(data, new int[] { 0x001a, 8, 0x011a, 7, 0x000f });
        pad4(data, dataOff);

        // class_data_item: 0 static fields, 0 instance fields, 2 direct methods, 0 virtual methods
        int classDataOff = dataOff + data.size();
        data.write(0); // static_fields_size
        data.write(0); // instance_fields_size
        data.write(2); // direct_methods_size
        data.write(0); // virtual_methods_size
        // method 0: diff=0, flags=ACC_PUBLIC|ACC_STATIC (0x09), codeOff=codeGetCscOff
        writeUleb128(data, 0);
        writeUleb128(data, 0x09);
        writeUleb128(data, codeGetCscOff);
        // method 1: diff=1, flags=ACC_PUBLIC|ACC_STATIC (0x09), codeOff=codeIsCnOff
        writeUleb128(data, 1);
        writeUleb128(data, 0x09);
        writeUleb128(data, codeIsCnOff);

        int totalSize = dataOff + data.size();
        byte[] dex = new byte[totalSize];
        ByteBuffer buf = ByteBuffer.wrap(dex).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(new byte[] { 'd', 'e', 'x', '\n', '0', '3', '5', 0 });
        buf.putInt(32, totalSize);
        buf.putInt(36, headerSize);
        buf.putInt(40, 0x12345678);
        buf.putInt(56, strings.length);
        buf.putInt(60, stringIdsOff);
        buf.putInt(64, typeStringIdx.length);
        buf.putInt(68, typeIdsOff);
        buf.putInt(72, protoCount);
        buf.putInt(76, protoIdsOff);
        buf.putInt(88, methodCount);
        buf.putInt(92, methodIdsOff);
        buf.putInt(96, 1);
        buf.putInt(100, classDefsOff);

        for (int i = 0; i < strings.length; i++) buf.putInt(stringIdsOff + i * 4, stringDataOffs[i]);
        for (int i = 0; i < typeStringIdx.length; i++) buf.putInt(typeIdsOff + i * 4, typeStringIdx[i]);

        // proto 0: shorty="Z"(6), ret=type 3(Z), paramsOff=0
        buf.putInt(protoIdsOff, 6);
        buf.putInt(protoIdsOff + 4, 3);
        buf.putInt(protoIdsOff + 8, 0);
        // proto 1: shorty="LL"(1), ret=type 2(String), paramsOff=typeListOff
        buf.putInt(protoIdsOff + 12, 1);
        buf.putInt(protoIdsOff + 16, 2);
        buf.putInt(protoIdsOff + 20, typeListOff);

        // method 0: class=0(La/b;), proto=1, name=9(getCsc)
        buf.putShort(methodIdsOff, (short) 0);
        buf.putShort(methodIdsOff + 2, (short) 1);
        buf.putInt(methodIdsOff + 4, 9);
        // method 1: class=0(La/b;), proto=0, name=10(isCn)
        buf.putShort(methodIdsOff + 8, (short) 0);
        buf.putShort(methodIdsOff + 10, (short) 0);
        buf.putInt(methodIdsOff + 12, 10);

        // class_def 0: class_idx=0, class_data_off=classDataOff
        buf.putInt(classDefsOff, 0);
        buf.putInt(classDefsOff + 24, classDataOff);

        byte[] dataBytes = data.toByteArray();
        System.arraycopy(dataBytes, 0, dex, dataOff, dataBytes.length);
        return dex;
    }

    private static void writeCodeItem(ByteArrayOutputStream out, int[] insns) {
        writeShort(out, 2); // registers
        writeShort(out, 1); // ins
        writeShort(out, 0); // outs
        writeShort(out, 0); // tries
        writeInt(out, 0);   // debug_info_off
        writeInt(out, insns.length);
        for (int unit : insns) writeShort(out, unit);
    }

    private static void pad4(ByteArrayOutputStream out, int baseOff) {
        while (((baseOff + out.size()) & 3) != 0) out.write(0);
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
}
