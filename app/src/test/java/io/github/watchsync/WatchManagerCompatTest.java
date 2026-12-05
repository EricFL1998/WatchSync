package io.github.watchsync;

import static org.junit.Assert.*;
import org.junit.Test;

public class WatchManagerCompatTest {
    private static StackTraceElement[] updateStack() {
        return new StackTraceElement[] {
            new StackTraceElement("com.samsung.android.app.twatchmanager.util.PlatformNetworkUtils", "getMCC", "PlatformNetworkUtils.java", 12),
            new StackTraceElement("a7.k", "<init>", "StubUpdateDataSource.kt", 34),
            new StackTraceElement("com.samsung.android.app.twatchmanager.update.BaseUpdateTask", "<init>", "BaseUpdateTask.kt", 19),
            new StackTraceElement("com.samsung.android.app.twatchmanager.update.UpdateDownLoadURLTask", "<init>", "UpdateDownLoadURLTask.kt", 28)
        };
    }

    private static StackTraceElement[] webViewSignInStack() {
        return new StackTraceElement[] {
            new StackTraceElement("com.samsung.android.app.twatchmanager.util.PlatformNetworkUtils", "getMCC", "PlatformNetworkUtils.java", 12),
            new StackTraceElement("com.samsung.android.app.watchmanager.setupwizard.contactus.connection.SAWebViewActivity", "initWebViewInfo", "SAWebViewActivity.java", 60)
        };
    }

    @Test public void replacesChinaMccAndMncDuringPluginDownloadAndUpdateCheck() {
        assertEquals("310", WatchManagerCompat.resolvePluginDownloadMcc("460", true, updateStack()));
        assertEquals("260", WatchManagerCompat.resolvePluginDownloadMnc("00", "460", true, updateStack()));
        assertEquals("260", WatchManagerCompat.resolvePluginDownloadMnc("11", "460", true, updateStack()));
    }

    @Test public void leavesNonChinaSimAndOtherCallersAndDisabledStateUntouched() {
        assertEquals("460", WatchManagerCompat.resolvePluginDownloadMcc("460", false, updateStack()));
        assertEquals("00", WatchManagerCompat.resolvePluginDownloadMnc("00", "460", false, updateStack()));
        assertEquals("460", WatchManagerCompat.resolvePluginDownloadMcc("460", true, webViewSignInStack()));
        assertEquals("00", WatchManagerCompat.resolvePluginDownloadMnc("00", "460", true, webViewSignInStack()));
        assertEquals("450", WatchManagerCompat.resolvePluginDownloadMcc("450", true, updateStack()));
        assertEquals("05", WatchManagerCompat.resolvePluginDownloadMnc("05", "450", true, updateStack()));
        assertEquals("", WatchManagerCompat.resolvePluginDownloadMcc("", true, updateStack()));
        assertNull(WatchManagerCompat.resolvePluginDownloadMcc(null, true, updateStack()));
    }

    @Test public void forcesGlobalStubUrlForChinaSimDuringPluginUpdateOnly() {
        String global = "https://vas.samsungapps.com/stub/";
        assertEquals(global, WatchManagerCompat.resolveStubUrl("stub_url", "https://cn-ms.galaxyappstore.com/stub/", "460", true, updateStack()));
        assertEquals(global, WatchManagerCompat.resolveStubUrl("stub_url", "", "460", true, updateStack()));
        assertEquals("https://cn-ms.galaxyappstore.com/stub/", WatchManagerCompat.resolveStubUrl("stub_url", "https://cn-ms.galaxyappstore.com/stub/", "460", false, updateStack()));
        assertEquals("https://cn-ms.galaxyappstore.com/stub/", WatchManagerCompat.resolveStubUrl("stub_url", "https://cn-ms.galaxyappstore.com/stub/", "310", true, updateStack()));
        assertEquals("other_value", WatchManagerCompat.resolveStubUrl("other_key", "other_value", "460", true, updateStack()));
        assertEquals("https://cn-ms.galaxyappstore.com/stub/", WatchManagerCompat.resolveStubUrl("stub_url", "https://cn-ms.galaxyappstore.com/stub/", "460", true, webViewSignInStack()));
    }

    @Test public void parsesMccFromSimOperatorSafely() {
        assertEquals("460", WatchManagerCompat.parseMcc("46000"));
        assertEquals("310", WatchManagerCompat.parseMcc("310260"));
        assertEquals("", WatchManagerCompat.parseMcc("46"));
        assertEquals("", WatchManagerCompat.parseMcc(""));
        assertEquals("", WatchManagerCompat.parseMcc(null));
    }
}
