package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Set;
import org.junit.Test;

public class SamsungHealthRegionTest {
    @SuppressWarnings("unused")
    private static final class FakeFeatureManager {
        boolean isEnabled() { return false; }
        boolean isCscFeatureEnabled() { return false; }
        String getStringValue(String key) { return key; }
    }

    @Test public void overridesAllSixRegionAndSamsungAccountFeatureKeys() {
        var region = SamsungHealthRegion.Country.from("JP");
        assertEquals("JP", region.valueFor("Common_csc"));
        assertEquals("JP", region.valueFor("COMMON_CSC"));
        assertEquals("440", region.valueFor("Common_mcc"));
        assertEquals("440", region.valueFor("COMMON_MCC"));
        assertEquals("JP", region.valueFor("samsung_account_country_code"));
        assertEquals("JPN", region.valueFor("samsung_account_three_digit_country_code"));
        assertNull(region.valueFor("unrelated_key"));
        assertNull(region.valueFor(null));
    }

    @Test public void exposesIsoCodesAndChinaFlagForAllTwelveCountries() {
        assertEquals(12, SamsungHealthRegion.Country.values().length);
        for (var country : SamsungHealthRegion.Country.values()) {
            assertEquals(country.name(), country.csc());
            assertEquals(country.name(), country.iso2());
            assertEquals(3, country.iso3().length());
            assertEquals(3, country.mcc().length());
            assertEquals(country == SamsungHealthRegion.Country.CN, country.isChina());
        }
        assertEquals("KOR", SamsungHealthRegion.Country.KR.iso3());
        assertEquals("CHN", SamsungHealthRegion.Country.CN.iso3());
        assertEquals("USA", SamsungHealthRegion.Country.US.iso3());
        assertEquals("GBR", SamsungHealthRegion.Country.GB.iso3());
        assertEquals("DEU", SamsungHealthRegion.Country.DE.iso3());
        assertEquals("TWN", SamsungHealthRegion.Country.TW.iso3());
        assertEquals("HKG", SamsungHealthRegion.Country.HK.iso3());
    }

    @Test public void unknownStoredCountryFallsBackToSouthKorea() {
        assertEquals(SamsungHealthRegion.Country.KR, SamsungHealthRegion.Country.from(null));
        assertEquals("450", SamsungHealthRegion.Country.from("ZZ").valueFor("Common_mcc"));
        assertEquals("KOR", SamsungHealthRegion.Country.from("ZZ").valueFor("samsung_account_three_digit_country_code"));
        assertFalse(SamsungHealthRegion.Country.from("ZZ").isChina());
    }

    @Test public void devModeReflectionFindsBooleanAndTypedMethodsSafely() {
        assertNotNull(SamsungHealthDevMode.findBooleanMethod(FakeFeatureManager.class, "isEnabled"));
        assertNotNull(SamsungHealthDevMode.findBooleanMethod(FakeFeatureManager.class, "isCscFeatureEnabled"));
        assertNull(SamsungHealthDevMode.findBooleanMethod(FakeFeatureManager.class, "getStringValue"));
        assertNotNull(SamsungHealthDevMode.findMethod(FakeFeatureManager.class, "getStringValue", String.class));
        assertNull(SamsungHealthDevMode.findMethod(FakeFeatureManager.class, "missingMethod"));
        assertFalse(SamsungHealthDevMode.isEnabled(null));
        assertTrue(SamsungHealthRegion.Country.CN.isChina());
    }

    @Test public void rewritesOnlyDiscoverAndProgramFitnessHostsLeavingAccountHostsUntouched() {
        assertEquals("https://api.samsungknowledge.com/",
            SamsungHealthRegion.rewriteChinaFitnessHost("https://api.samsunghealthcn.com/"));
        assertEquals("api.samsungknowledge.com/",
            SamsungHealthRegion.rewriteChinaFitnessHost("api.samsunghealthcn.com/"));
        assertEquals("https://health-api.samsunghealthcn.com/",
            SamsungHealthRegion.rewriteChinaFitnessHost("https://health-api.samsunghealthcn.com/"));
        assertEquals("https://api.samsungconsent.cn/",
            SamsungHealthRegion.rewriteChinaFitnessHost("https://api.samsungconsent.cn/"));

        Set<String> owners = Set.of("d9x", "dju");
        StackTraceElement[] discoverStack = {
            new StackTraceElement("dvv", "c", "SourceFile", 1),
            new StackTraceElement("d9x", "<init>", "SourceFile", 1),
        };
        StackTraceElement[] accountStack = {
            new StackTraceElement("dvv", "c", "SourceFile", 1),
            new StackTraceElement("sev", "<clinit>", "SourceFile", 1),
        };
        assertTrue(SamsungHealthRegion.shouldRewriteFitnessBaseUrl(
            "https://api.samsunghealthcn.com/", discoverStack, owners));
        assertFalse(SamsungHealthRegion.shouldRewriteFitnessBaseUrl(
            "https://api.samsunghealthcn.com/", accountStack, owners));
        assertFalse(SamsungHealthRegion.shouldRewriteFitnessBaseUrl(
            "https://health-api.samsunghealthcn.com/", discoverStack, owners));
    }

    @Test public void opensTheOfficialGlobalWelcomePage() {
        assertEquals("https://static-web.samsungknowledge.com/service-card/index.html#/init",
            SamsungHealthRegion.resolveDiscoverServiceCardUrl(
                "https://static-web.samsunghealthcn.com/service-card/index.html#/init", true));
    }

    @Test public void keepsTheServiceAndProviderIdsOnTheOfficialGlobalIntroPage() {
        assertEquals("https://static-web.samsungknowledge.com/service-card/index.html#/intro?providerId=provider.sample&serviceId=service-1",
            SamsungHealthRegion.resolveDiscoverServiceCardUrl(
                "https://static-web.samsunghealthcn.com/service-card/index.html#/intro?providerId=provider.sample&serviceId=service-1", true));
    }

    @Test public void onlyRewritesTheKnownPublicRoutesDuringOverseasCompatibility() {
        String welcome = "https://static-web.samsunghealthcn.com/service-card/index.html#/init";
        assertEquals(welcome, SamsungHealthRegion.resolveDiscoverServiceCardUrl(welcome, false));
        assertNull(SamsungHealthRegion.resolveDiscoverServiceCardUrl(null, true));

        for (String url : new String[] {
            "https://static-web.samsunghealthcn.com/other/index.html#/init",
            "https://static-web.samsunghealthcn.com/service-card/index.html#/intro?providerId=p&serviceId=s&token=test",
            "https://static-web.samsunghealthcn.com/service-card/index.html?token=test#/init",
            "https://static-web.samsunghealthcn.com/service-card/index.html#/intro?providerId=test%26token%3Dx&serviceId=s",
            "https://static-web.samsunghealthcn.com.example.org/service-card/index.html#/init",
            "https://static-web.samsungknowledge.com/service-card/index.html#/init"
        }) {
            assertEquals(url, SamsungHealthRegion.resolveDiscoverServiceCardUrl(url, true));
        }
    }

    @Test public void preservesWeRunSettingsAndAmapWorkoutResultUiOnChinaApk() {
        assertTrue(SamsungHealthRegion.isChinaWeRunCondition("CHINA_LEGAL_OR_NONE"));
        assertTrue(SamsungHealthRegion.isChinaWeRunCondition("CHINA_APK"));
        assertFalse(SamsungHealthRegion.isChinaWeRunCondition("GLOBAL_LEGAL"));
        assertFalse(SamsungHealthRegion.isChinaWeRunCondition("LEGAL"));
        assertFalse(SamsungHealthRegion.isChinaWeRunCondition(null));

        StackTraceElement[] workoutResultStack = {
            new StackTraceElement("s080", "n0", "SourceFile", 1),
            new StackTraceElement(
                "com.samsung.android.app.shealth.tracker.sport.workout.result.main.ExerciseWorkoutResultMainActivity",
                "onCreate", "SourceFile", 1),
        };
        StackTraceElement[] dashboardStack = {
            new StackTraceElement("s080", "n0", "SourceFile", 1),
            new StackTraceElement("com.samsung.android.app.shealth.home.HomeDashboardActivity",
                "onCreate", "SourceFile", 1),
        };
        assertTrue(SamsungHealthRegion.shouldPreserveChinaApkFlag(workoutResultStack, true));
        assertFalse(SamsungHealthRegion.shouldPreserveChinaApkFlag(workoutResultStack, false));
        assertFalse(SamsungHealthRegion.shouldPreserveChinaApkFlag(dashboardStack, true));
    }

    @Test public void preservesWearableAvailabilityAndOnlyFallsBackWhenOriginalCheckFails() {
        assertFalse(SamsungHealthRegion.resolveWearableUnavailable(false, true, true, true, true));
        assertFalse(SamsungHealthRegion.resolveWearableUnavailable(false, true, true, true, false));
        assertFalse(SamsungHealthRegion.resolveWearableUnavailable(true, true, true, true, true));
        assertTrue(SamsungHealthRegion.resolveWearableUnavailable(true, true, true, true, false));
        assertTrue(SamsungHealthRegion.resolveWearableUnavailable(true, false, true, true, true));
        assertTrue(SamsungHealthRegion.resolveWearableUnavailable(true, true, false, true, true));
        assertTrue(SamsungHealthRegion.resolveWearableUnavailable(true, true, true, false, true));
    }
}
