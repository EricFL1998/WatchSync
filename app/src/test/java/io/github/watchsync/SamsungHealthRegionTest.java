package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class SamsungHealthRegionTest {
    @Test public void overridesOnlyKnownLocalFeatureRegionKeys() {
        var region = SamsungHealthRegion.Country.from("JP");
        assertEquals("JP", region.valueFor("Common_csc"));
        assertEquals("440", region.valueFor("COMMON_MCC"));
        assertNull(region.valueFor("samsung_account_country_code"));
        assertNull(region.valueFor("samsung_account_three_digit_country_code"));
        assertNull(region.valueFor(null));
    }

    @Test public void unknownStoredCountryFallsBackToSouthKorea() {
        assertEquals(SamsungHealthRegion.Country.KR, SamsungHealthRegion.Country.from(null));
        assertEquals("450", SamsungHealthRegion.Country.from("ZZ").valueFor("Common_mcc"));
    }
}
