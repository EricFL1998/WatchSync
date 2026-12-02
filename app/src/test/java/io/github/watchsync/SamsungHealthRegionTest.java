package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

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
}
