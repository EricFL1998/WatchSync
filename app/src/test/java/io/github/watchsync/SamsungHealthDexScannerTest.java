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

    @Test public void discoversFitnessApiAndDomesticWearableTargetsFromDexBytecode() {
        byte[] dex = buildExtendedDex();
        SamsungHealthDexScanner.Collector out = new SamsungHealthDexScanner.Collector();
        SamsungHealthDexScanner.scanDex(dex, out);
        SamsungHealthDexScanner.Targets targets = out.build();

        assertEquals(Set.of(new SamsungHealthDexScanner.MethodRef("a.c", "progHost")),
            new LinkedHashSet<>(targets.programBaseUrlGetters));
        assertEquals(Set.of("a.c"), targets.discoverRetrofitOwners);
        assertEquals(Set.of(new SamsungHealthDexScanner.MethodRef("a.c", "baseUrl")),
            new LinkedHashSet<>(targets.retrofitBaseUrlMethods));
        assertEquals(Set.of(new SamsungHealthDexScanner.MethodRef("a.c", "hasWear")),
            new LinkedHashSet<>(targets.gmsWearableHelperChecks));
    }

    @Test public void discoversAnimatedReportLanguageOwnerFromDexBytecode() {
        byte[] dex = buildAnimatedReportDex();
        SamsungHealthDexScanner.Collector out = new SamsungHealthDexScanner.Collector();
        SamsungHealthDexScanner.scanDex(dex, out);
        SamsungHealthDexScanner.Targets targets = out.build();

        assertEquals(Set.of("io0"), targets.animatedReportLanguageOwners);
    }

    @Test public void discoversSocialSupportCheckFromDexBytecode() {
        byte[] dex = buildSocialSupportDex();
        SamsungHealthDexScanner.Collector out = new SamsungHealthDexScanner.Collector();
        SamsungHealthDexScanner.scanDex(dex, out);
        SamsungHealthDexScanner.Targets targets = out.build();

        assertEquals(Set.of(new SamsungHealthDexScanner.MethodRef("xn80", "d")),
            new LinkedHashSet<>(targets.socialSupportChecks));
    }

    private static byte[] buildSocialSupportDex() {
        String[] strings = {
            "Landroid/content/Context;",
            "Lxn80;",
            "SHEALTH#VarUtils",
            "Z",
            "ZL",
            "d",
            "isSocialSupported: Together is not supported.(CN and NON samsung device.)",
        };
        // Types sorted by string index: Landroid/content/Context;(0), Lxn80;(1), Z(3)
        int[] typeStringIdx = { 0, 1, 3 };

        int headerSize = 112;
        int stringIdsOff = headerSize;
        int typeIdsOff = stringIdsOff + strings.length * 4;
        int protoIdsOff = typeIdsOff + typeStringIdx.length * 4;
        // 0: (Landroid/content/Context;)Z
        int protoCount = 1;
        int methodIdsOff = protoIdsOff + protoCount * 12;
        // 0: xn80.d(Context)Z
        int methodCount = 1;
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

        // type_list for proto 0: 1 param = typeIdx 0 (Context)
        int typeListOff = dataOff + data.size();
        writeInt(data, 1);
        writeShort(data, 0);
        pad4(data, dataOff);

        // d(Context)Z: const-string v0, 2 ("SHEALTH#VarUtils"); const-string v1, 6 (block msg); return v0
        int codeOff = dataOff + data.size();
        writeCodeItem(data, new int[] { 0x001a, 2, 0x011a, 6, 0x000f });
        pad4(data, dataOff);

        int classDataOff = dataOff + data.size();
        data.write(0); // static fields
        data.write(0); // instance fields
        data.write(1); // direct methods
        data.write(0); // virtual methods
        writeUleb128(data, 0); // method 0
        writeUleb128(data, 0x09); // ACC_PUBLIC | ACC_STATIC
        writeUleb128(data, codeOff);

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

        // proto 0: (Context)Z -> shorty="ZL"(4), ret=2(Z), params=typeListOff
        buf.putInt(protoIdsOff, 4);
        buf.putInt(protoIdsOff + 4, 2);
        buf.putInt(protoIdsOff + 8, typeListOff);

        // method 0: xn80.d(Context)Z -> class=1(Lxn80;), proto=0, name=5("d")
        buf.putShort(methodIdsOff, (short) 1);
        buf.putShort(methodIdsOff + 2, (short) 0);
        buf.putInt(methodIdsOff + 4, 5);

        // class_def 0: class_idx=1(Lxn80;), class_data_off=classDataOff
        buf.putInt(classDefsOff, 1);
        buf.putInt(classDefsOff + 24, classDataOff);

        byte[] payload = data.toByteArray();
        System.arraycopy(payload, 0, dex, dataOff, payload.length);
        return dex;
    }

    private static byte[] buildAnimatedReportDex() {
        String[] strings = {
            "L",
            "Lio0;",
            "Ljava/lang/String;",
            "animated_report_server",
            "c",
            "https://static-web.samsungknowledge.com/animated-report/index.html",
        };
        // Types sorted by string index: Lio0;(1), Ljava/lang/String;(2)
        int[] typeStringIdx = { 1, 2 };

        int headerSize = 112;
        int stringIdsOff = headerSize;
        int typeIdsOff = stringIdsOff + strings.length * 4;
        int protoIdsOff = typeIdsOff + typeStringIdx.length * 4;
        // 0: ()Ljava/lang/String;
        int protoCount = 1;
        int methodIdsOff = protoIdsOff + protoCount * 12;
        // 0: io0.c()Ljava/lang/String;
        int methodCount = 1;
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

        // c()String: const-string v0, 3 ("animated_report_server"); const-string/jumbo v1, 5 (prod url); return-object v1
        int codeOff = dataOff + data.size();
        writeCodeItem(data, new int[] { 0x001a, 3, 0x011b, 5, 0, 0x0111 });
        pad4(data, dataOff);

        int classDataOff = dataOff + data.size();
        data.write(0); // static fields
        data.write(0); // instance fields
        data.write(1); // direct methods
        data.write(0); // virtual methods
        writeUleb128(data, 0); // method 0
        writeUleb128(data, 0x09); // ACC_PUBLIC | ACC_STATIC
        writeUleb128(data, codeOff);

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

        // proto 0: ()String -> shorty="L"(0), ret=1(String), params=0
        buf.putInt(protoIdsOff, 0);
        buf.putInt(protoIdsOff + 4, 1);
        buf.putInt(protoIdsOff + 8, 0);

        // method 0: io0.c()String -> class=0(Lio0;), proto=0, name=4("c")
        buf.putShort(methodIdsOff, (short) 0);
        buf.putShort(methodIdsOff + 2, (short) 0);
        buf.putInt(methodIdsOff + 4, 4);

        // class_def 0: class_idx=0(Lio0;), class_data_off=classDataOff
        buf.putInt(classDefsOff, 0);
        buf.putInt(classDefsOff + 24, classDataOff);

        byte[] payload = data.toByteArray();
        System.arraycopy(payload, 0, dex, dataOff, payload.length);
        return dex;
    }

    private static byte[] buildExtendedDex() {
        // Lexicographically sorted string table matching DEX format rules.
        String[] strings = {
            "L",
            "La/c;",
            "Ljava/lang/String;",
            "SHEALTH#WI#GmsWearableHelper",
            "V",
            "VL",
            "Y29tLmdvb2dsZS5hbmRyb2lkLndlYXJhYmxlLmFwcC5jbg==",
            "Z",
            "api.samsunghealthcn.com/",
            "baseUrl == null",
            "baseUrl must end in /: ",
            "baseUrl",
            "discover_server_stage",
            "hasWear",
            "https://api.samsunghealthcn.com/",
            "initRetro",
            "progHost",
        };
        // Types sorted by string index: La/c;(1), Ljava/lang/String;(2), V(4), Z(7)
        int[] typeStringIdx = { 1, 2, 4, 7 };

        int headerSize = 112;
        int stringIdsOff = headerSize;
        int typeIdsOff = stringIdsOff + strings.length * 4;
        int protoIdsOff = typeIdsOff + typeStringIdx.length * 4;
        // 0: ()Ljava/lang/String;, 1: ()V, 2: (Ljava/lang/String;)V, 3: ()Z
        int protoCount = 4;
        int methodIdsOff = protoIdsOff + protoCount * 12;
        // 0: baseUrl(String)V, 1: hasWear()Z, 2: initRetro()V, 3: progHost()String
        int methodCount = 4;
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

        // type_list for proto 2: 1 param = typeIdx 1 (Ljava/lang/String;)
        int typeListOff = dataOff + data.size();
        writeInt(data, 1);
        writeShort(data, 1);
        pad4(data, dataOff);

        // baseUrl(String)V: const-string 9 ("baseUrl == null"), 10 ("baseUrl must end in /: "), return-void
        int codeBaseUrlOff = dataOff + data.size();
        writeCodeItem(data, new int[] { 0x001a, 9, 0x011a, 10, 0x000e });
        pad4(data, dataOff);

        // hasWear()Z: const-string 3 ("SHEALTH#WI#GmsWearableHelper"), 6 (china pkg b64), return v0
        int codeHasWearOff = dataOff + data.size();
        writeCodeItem(data, new int[] { 0x001a, 3, 0x011a, 6, 0x000f });
        pad4(data, dataOff);

        // initRetro()V: const-string 12 ("discover_server_stage"), 14 ("https://api.samsunghealthcn.com/"), return-void
        int codeInitRetroOff = dataOff + data.size();
        writeCodeItem(data, new int[] { 0x001a, 12, 0x011a, 14, 0x000e });
        pad4(data, dataOff);

        // progHost()String: const-string 12 ("discover_server_stage"), 8 ("api.samsunghealthcn.com/"), return-object v0
        int codeProgHostOff = dataOff + data.size();
        writeCodeItem(data, new int[] { 0x001a, 12, 0x011a, 8, 0x0011 });
        pad4(data, dataOff);

        // class_data_item: 0 static fields, 0 instance fields, 2 direct methods (2,3), 2 virtual methods (0,1)
        int classDataOff = dataOff + data.size();
        data.write(0);
        data.write(0);
        data.write(2);
        data.write(2);
        // direct method 2 (initRetro): diff=2, flags=ACC_PUBLIC|ACC_STATIC (0x09)
        writeUleb128(data, 2);
        writeUleb128(data, 0x09);
        writeUleb128(data, codeInitRetroOff);
        // direct method 3 (progHost): diff=1, flags=ACC_PUBLIC|ACC_STATIC (0x09)
        writeUleb128(data, 1);
        writeUleb128(data, 0x09);
        writeUleb128(data, codeProgHostOff);
        // virtual method 0 (baseUrl): diff=0, flags=ACC_PUBLIC (0x01)
        writeUleb128(data, 0);
        writeUleb128(data, 0x01);
        writeUleb128(data, codeBaseUrlOff);
        // virtual method 1 (hasWear): diff=1, flags=ACC_PUBLIC (0x01)
        writeUleb128(data, 1);
        writeUleb128(data, 0x01);
        writeUleb128(data, codeHasWearOff);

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

        // proto 0: ()String -> shorty="L"(0), ret=1(String), params=0
        buf.putInt(protoIdsOff, 0);
        buf.putInt(protoIdsOff + 4, 1);
        buf.putInt(protoIdsOff + 8, 0);
        // proto 1: ()V -> shorty="V"(4), ret=2(V), params=0
        buf.putInt(protoIdsOff + 12, 4);
        buf.putInt(protoIdsOff + 16, 2);
        buf.putInt(protoIdsOff + 20, 0);
        // proto 2: (String)V -> shorty="VL"(5), ret=2(V), params=typeListOff
        buf.putInt(protoIdsOff + 24, 5);
        buf.putInt(protoIdsOff + 28, 2);
        buf.putInt(protoIdsOff + 32, typeListOff);
        // proto 3: ()Z -> shorty="Z"(7), ret=3(Z), params=0
        buf.putInt(protoIdsOff + 36, 7);
        buf.putInt(protoIdsOff + 40, 3);
        buf.putInt(protoIdsOff + 44, 0);

        // method 0: baseUrl(String)V -> class=0, proto=2, name=11
        buf.putShort(methodIdsOff, (short) 0);
        buf.putShort(methodIdsOff + 2, (short) 2);
        buf.putInt(methodIdsOff + 4, 11);
        // method 1: hasWear()Z -> class=0, proto=3, name=13
        buf.putShort(methodIdsOff + 8, (short) 0);
        buf.putShort(methodIdsOff + 10, (short) 3);
        buf.putInt(methodIdsOff + 12, 13);
        // method 2: initRetro()V -> class=0, proto=1, name=15
        buf.putShort(methodIdsOff + 16, (short) 0);
        buf.putShort(methodIdsOff + 18, (short) 1);
        buf.putInt(methodIdsOff + 20, 15);
        // method 3: progHost()String -> class=0, proto=0, name=16
        buf.putShort(methodIdsOff + 24, (short) 0);
        buf.putShort(methodIdsOff + 26, (short) 0);
        buf.putInt(methodIdsOff + 28, 16);

        // class_def 0: class_idx=0, class_data_off=classDataOff
        buf.putInt(classDefsOff, 0);
        buf.putInt(classDefsOff + 24, classDataOff);

        byte[] dataBytes = data.toByteArray();
        System.arraycopy(dataBytes, 0, dex, dataOff, dataBytes.length);
        return dex;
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
