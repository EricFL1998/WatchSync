package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.Test;

public class SamsungHealthChinaMapTest {
    @Test public void blocksGmsForSportMapAndAllowsExcludedServices() {
        StackTraceElement[] sportMapStack = {
            new StackTraceElement("com.google.android.gms.common.GoogleApiAvailability", "isGooglePlayServicesAvailable", "SourceFile", 1),
            new StackTraceElement("ptu", "l", "SourceFile", 1),
            new StackTraceElement("kj30", "<init>", "SourceFile", 1),
        };
        assertTrue(SamsungHealthChinaMap.shouldForceChinaMapAndLocation(sportMapStack));

        StackTraceElement[] fcmStack = {
            new StackTraceElement("com.google.android.gms.common.GoogleApiAvailability", "isGooglePlayServicesAvailable", "SourceFile", 1),
            new StackTraceElement("com.samsung.android.sdk.smp.push.FcmInterface", "register", "SourceFile", 1),
        };
        assertFalse(SamsungHealthChinaMap.shouldForceChinaMapAndLocation(fcmStack));

        StackTraceElement[] wearableStack = {
            new StackTraceElement("com.google.android.gms.common.GoogleApiAvailability", "isGooglePlayServicesAvailable", "SourceFile", 1),
            new StackTraceElement("com.google.android.gms.wearable.Wearable", "getDataClient", "SourceFile", 1),
        };
        assertFalse(SamsungHealthChinaMap.shouldForceChinaMapAndLocation(wearableStack));

        StackTraceElement[] firebaseStack = {
            new StackTraceElement("com.google.android.gms.common.GoogleApiAvailability", "isGooglePlayServicesAvailable", "SourceFile", 1),
            new StackTraceElement("com.google.firebase.messaging.FirebaseMessaging", "getToken", "SourceFile", 1),
        };
        assertFalse(SamsungHealthChinaMap.shouldForceChinaMapAndLocation(firebaseStack));

        StackTraceElement[] googleApiManagerStack = {
            new StackTraceElement("com.google.android.gms.common.GoogleApiAvailability", "isGooglePlayServicesAvailable", "SourceFile", 1),
            new StackTraceElement("com.google.android.gms.common.api.internal.zabk", "zak", "SourceFile", 1),
            new StackTraceElement("com.google.android.gms.common.api.internal.GoogleApiManager", "handleMessage", "SourceFile", 1),
        };
        assertFalse(SamsungHealthChinaMap.shouldForceChinaMapAndLocation(googleApiManagerStack));

        StackTraceElement[] gmsInternalClientStack = {
            new StackTraceElement("com.google.android.gms.common.GoogleApiAvailability", "isGooglePlayServicesAvailable", "SourceFile", 1),
            new StackTraceElement("com.google.android.gms.common.internal.zao", "zaa", "SourceFile", 1),
        };
        assertFalse(SamsungHealthChinaMap.shouldForceChinaMapAndLocation(gmsInternalClientStack));

        StackTraceElement[] samsungWearableStack = {
            new StackTraceElement("com.google.android.gms.common.GoogleApiAvailability", "isGooglePlayServicesAvailable", "SourceFile", 1),
            new StackTraceElement("com.samsung.android.app.shealth.wearable.service.WearOsListenerService", "a", "SourceFile", 1),
        };
        assertFalse(SamsungHealthChinaMap.shouldForceChinaMapAndLocation(samsungWearableStack));
    }

    @Test public void detectsAmapNativeLibraries() throws Exception {
        assertTrue(SamsungHealthChinaMap.isAmapNativeEntry("lib/arm64-v8a/libAMapSDK_MAP_v11_2_000.so"));
        assertTrue(SamsungHealthChinaMap.isAmapNativeEntry("libAMapSDK_MAP_v11_2_000.so"));
        assertFalse(SamsungHealthChinaMap.isAmapNativeEntry("lib/arm64-v8a/libmap.so"));
        assertFalse(SamsungHealthChinaMap.isAmapNativeEntry(null));

        File chinaApk = File.createTempFile("shealth-cn-", ".apk");
        File globalApk = File.createTempFile("shealth-global-", ".apk");
        File baseNoLibs = File.createTempFile("shealth-base-", ".apk");
        try {
            writeFakeApk(chinaApk, "lib/arm64-v8a/libmap.so", "lib/arm64-v8a/libAMapSDK_MAP_v11_2_000.so");
            writeFakeApk(globalApk, "lib/arm64-v8a/libmap.so", "lib/arm64-v8a/libPedometer.so");
            writeFakeApk(baseNoLibs, "classes.dex", "AndroidManifest.xml");

            assertEquals(1, SamsungHealthChinaMap.scanApkForAmap(chinaApk.getAbsolutePath()));
            assertEquals(0, SamsungHealthChinaMap.scanApkForAmap(globalApk.getAbsolutePath()));
            assertEquals(-1, SamsungHealthChinaMap.scanApkForAmap(baseNoLibs.getAbsolutePath()));
            assertEquals(-1, SamsungHealthChinaMap.scanApkForAmap("/nonexistent/shealth.apk"));
        } finally {
            chinaApk.delete();
            globalApk.delete();
            baseNoLibs.delete();
        }
    }

    @Test public void defaultsDisabledWhenPreferencesUnavailable() {
        assertFalse(SamsungHealthChinaMap.isEnabled(null));
    }

    private static void writeFakeApk(File file, String... entries) throws Exception {
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(file))) {
            for (String entry : entries) {
                out.putNextEntry(new ZipEntry(entry));
                out.write(new byte[] { 1, 2, 3 });
                out.closeEntry();
            }
        }
    }
}
