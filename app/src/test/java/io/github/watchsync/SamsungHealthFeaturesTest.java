package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;
import org.junit.Test;

public class SamsungHealthFeaturesTest {
    @Test public void booleanFeatureOverridesRespectIndependentToggles() {
        assertNull(SamsungHealthFeatures.booleanFeatureOverride(
            SamsungHealthFeatures.KEY_WATCH8_TRACKERS, false, false));
        assertNull(SamsungHealthFeatures.booleanFeatureOverride(
            SamsungHealthFeatures.KEY_ANIMATED_REPORT_ENTRY, false, false));

        assertEquals(Boolean.TRUE, SamsungHealthFeatures.booleanFeatureOverride(
            SamsungHealthFeatures.KEY_WATCH8_TRACKERS, true, false));
        assertNull(SamsungHealthFeatures.booleanFeatureOverride(
            SamsungHealthFeatures.KEY_ANIMATED_REPORT_ENTRY, true, false));

        assertEquals(Boolean.TRUE, SamsungHealthFeatures.booleanFeatureOverride(
            SamsungHealthFeatures.KEY_ANIMATED_REPORT_ENTRY, false, true));
        assertNull(SamsungHealthFeatures.booleanFeatureOverride(
            SamsungHealthFeatures.KEY_WATCH8_TRACKERS, false, true));

        assertNull(SamsungHealthFeatures.booleanFeatureOverride("unrelated_feature", true, true));
    }

    @Test public void phoneUnlocksOverridesBooleanAndPhrStringFlagsCorrectly() {
        assertNull(SamsungHealthFeatures.booleanFeatureOverride(
            SamsungHealthFeatures.KEY_SENSOR_OCR, false, false, false));
        assertEquals(Boolean.TRUE, SamsungHealthFeatures.booleanFeatureOverride(
            SamsungHealthFeatures.KEY_SENSOR_OCR, false, false, true));
        assertEquals(Boolean.TRUE, SamsungHealthFeatures.booleanFeatureOverride(
            SamsungHealthFeatures.KEY_PHR_IMPORT_FHIR, false, false, true));
        assertEquals(Boolean.TRUE, SamsungHealthFeatures.booleanFeatureOverride(
            SamsungHealthFeatures.KEY_SLEEP_DELETE_MENU, false, false, true));
        assertEquals(Boolean.TRUE, SamsungHealthFeatures.booleanFeatureOverride(
            SamsungHealthFeatures.KEY_PARTIAL_EXPORT, false, false, true));
        assertEquals(Boolean.TRUE, SamsungHealthFeatures.booleanFeatureOverride(
            SamsungHealthFeatures.KEY_CUSTOM_RANGE_EXPORT, false, false, true));
        // Inverted flag: false disables country restriction so all countries are allowed.
        assertEquals(Boolean.FALSE, SamsungHealthFeatures.booleanFeatureOverride(
            SamsungHealthFeatures.KEY_WOMEN_HEALTH_LIMIT_SKIN_TEMP, false, false, true));

        // PHR string overrides: disabled -> null
        assertNull(SamsungHealthFeatures.stringFeatureOverride(
            SamsungHealthFeatures.KEY_PHR_ALL_COUNTRIES, false, false, null));
        // Enabled without region spoofing -> US
        assertEquals("US", SamsungHealthFeatures.stringFeatureOverride(
            SamsungHealthFeatures.KEY_PHR_ALL_COUNTRIES, true, false, null));
        assertEquals("US", SamsungHealthFeatures.stringFeatureOverride(
            SamsungHealthFeatures.KEY_PHR_ALL_COUNTRIES_CSC, true, false, null));
        // Enabled with region spoofing to JP or CN -> US
        assertEquals("US", SamsungHealthFeatures.stringFeatureOverride(
            SamsungHealthFeatures.KEY_PHR_ALL_COUNTRIES, true, true, "JP"));
        assertEquals("US", SamsungHealthFeatures.stringFeatureOverride(
            SamsungHealthFeatures.KEY_PHR_ALL_COUNTRIES_CSC, true, true, "CN"));
        // Preserves native PHR countries when region spoofing already targets KR/IN/US
        assertNull(SamsungHealthFeatures.stringFeatureOverride(
            SamsungHealthFeatures.KEY_PHR_ALL_COUNTRIES, true, true, "KR"));
        assertNull(SamsungHealthFeatures.stringFeatureOverride(
            SamsungHealthFeatures.KEY_PHR_ALL_COUNTRIES_CSC, true, true, "IN"));
        assertNull(SamsungHealthFeatures.stringFeatureOverride(
            SamsungHealthFeatures.KEY_PHR_ALL_COUNTRIES, true, true, "US"));
        assertNull(SamsungHealthFeatures.stringFeatureOverride(
            "unrelated_string_key", true, false, null));
    }

    @Test public void identifiesWatchDevicesAndExcludesRingsBandsAndBuds() throws Exception {
        JSONObject watch7Cap = new JSONObject()
            .put("category", 40001)
            .put("model_number", "SM-L300")
            .put("model_name", "Galaxy Watch7");
        assertTrue(SamsungHealthFeatures.isWatchDevice(-1, "Galaxy Watch7 (ZDBW)", watch7Cap));

        JSONObject watchNoCategory = new JSONObject()
            .put("model_number", "SM-L300");
        assertTrue(SamsungHealthFeatures.isWatchDevice(-1, "SM-L300", watchNoCategory));

        JSONObject legacyWatch = new JSONObject();
        assertTrue(SamsungHealthFeatures.isWatchDevice(10058, "Galaxy Watch4", legacyWatch));

        JSONObject galaxyRing = new JSONObject()
            .put("category", 40005)
            .put("model_number", "SM-Q500")
            .put("model_name", "Galaxy Ring");
        assertFalse(SamsungHealthFeatures.isWatchDevice(-1, "Galaxy Ring", galaxyRing));

        JSONObject ringNoCategory = new JSONObject()
            .put("model_number", "SM-Q503")
            .put("model_name", "Galaxy Ring");
        assertFalse(SamsungHealthFeatures.isWatchDevice(-1, "Galaxy Ring", ringNoCategory));

        JSONObject galaxyFit3 = new JSONObject()
            .put("category", 40002)
            .put("model_number", "SM-R390")
            .put("model_name", "Galaxy Fit3");
        assertFalse(SamsungHealthFeatures.isWatchDevice(-1, "Galaxy Fit3", galaxyFit3));

        JSONObject fit3NoCategory = new JSONObject()
            .put("model_number", "SM-R390");
        assertFalse(SamsungHealthFeatures.isWatchDevice(-1, "Galaxy Fit3", fit3NoCategory));

        assertFalse(SamsungHealthFeatures.isWatchDevice(10035, "Gear Fit2", new JSONObject()));
        assertFalse(SamsungHealthFeatures.isWatchDevice(-1, "Unknown Device", new JSONObject()));
    }

    @Test public void patchesWatchCapabilityJsonAndPreservesExistingFields() throws Exception {
        JSONObject original = new JSONObject()
            .put("category", 40001)
            .put("model_number", "SM-L300")
            .put("tracker_feature", new JSONObject()
                .put("pedometer_sync", new JSONObject().put("support_wearable_all_step", true)));

        JSONObject patched = SamsungHealthFeatures.patchedCopyIfNeeded(-1, "Galaxy Watch7", original);
        assertNotNull(patched);
        // Original object must not be mutated (keeps SharedPreferences persistence clean).
        assertFalse(original.getJSONObject("tracker_feature").has("vascular_load_feature"));
        assertFalse(original.getJSONObject("tracker_feature").has("antioxidant"));

        JSONObject tf = patched.getJSONObject("tracker_feature");
        assertTrue(tf.getJSONObject("pedometer_sync").getBoolean("support_wearable_all_step"));
        JSONObject vl = tf.getJSONObject("vascular_load_feature");
        assertEquals(1002, vl.getInt("version"));
        assertTrue(vl.getBoolean("vascular_load_support"));
        JSONObject ao = tf.getJSONObject("antioxidant");
        assertEquals(1, ao.getInt("version"));
        assertTrue(ao.getBoolean("is_supported"));

        // Second pass is a no-op (idempotent).
        assertNull(SamsungHealthFeatures.patchedCopyIfNeeded(-1, "Galaxy Watch7", patched));
    }

    @Test public void preservesRealWatch8CapabilitiesWithoutDowngrading() throws Exception {
        JSONObject watch8 = new JSONObject()
            .put("category", 40001)
            .put("model_number", "SM-L320")
            .put("tracker_feature", new JSONObject()
                .put("vascular_load_feature", new JSONObject()
                    .put("version", 1005)
                    .put("vascular_load_support", true))
                .put("antioxidant", new JSONObject()
                    .put("version", 2)
                    .put("is_supported", true)));

        assertNull(SamsungHealthFeatures.patchedCopyIfNeeded(-1, "Galaxy Watch8", watch8));
        assertEquals(1005, watch8.getJSONObject("tracker_feature")
            .getJSONObject("vascular_load_feature").getInt("version"));
        assertEquals(2, watch8.getJSONObject("tracker_feature")
            .getJSONObject("antioxidant").getInt("version"));
    }

    @Test public void upgradesStringifiedTrackerFeatureToJsonObject() throws Exception {
        JSONObject cap = new JSONObject()
            .put("device_category", 40001)
            .put("tracker_feature", "{\"goal_support\":{\"pedometer\":true}}");

        JSONObject patched = SamsungHealthFeatures.patchedCopyIfNeeded(-1, "Galaxy Watch7", cap);
        assertNotNull(patched);
        JSONObject tf = patched.getJSONObject("tracker_feature");
        assertTrue(tf.getJSONObject("goal_support").getBoolean("pedometer"));
        assertTrue(tf.getJSONObject("vascular_load_feature").getBoolean("vascular_load_support"));
        assertTrue(tf.getJSONObject("antioxidant").getBoolean("is_supported"));
        // Also serializable back to JSONObject as Node.getJsonCapability reads via Android JSONObject.getString.
        assertTrue(new JSONObject(patched.getJSONObject("tracker_feature").toString())
            .getJSONObject("antioxidant").getBoolean("is_supported"));
    }

    @Test public void refusesToPatchNonWatchCapabilities() throws Exception {
        JSONObject ring = new JSONObject()
            .put("category", 40005)
            .put("model_number", "SM-Q500");
        assertNull(SamsungHealthFeatures.patchedCopyIfNeeded(-1, "Galaxy Ring", ring));
    }

    @Test public void animatedReportLanguageListHonorsLiveToggle() {
        AtomicBoolean enabled = new AtomicBoolean(false);
        List<String> wrapped = SamsungHealthFeatures.wrapAnimatedReportLanguages(
            List.of("ko", "en"), enabled::get);

        assertEquals(2, wrapped.size());
        assertEquals("ko", wrapped.get(0));
        assertTrue(wrapped.contains("ko"));
        assertTrue(wrapped.contains("en"));
        assertFalse(wrapped.contains("zh"));
        assertFalse(wrapped.contains("ja"));

        enabled.set(true);
        assertTrue(wrapped.contains("zh"));
        assertTrue(wrapped.contains("ja"));
        assertTrue(wrapped.contains("ko"));
        assertFalse(wrapped.contains(null));

        enabled.set(false);
        assertFalse(wrapped.contains("zh"));
    }
}
