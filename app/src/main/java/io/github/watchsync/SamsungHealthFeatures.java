package io.github.watchsync;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Parcel;
import android.os.Parcelable;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.json.JSONException;
import org.json.JSONObject;

/** Phone-side unlocks for Watch8 trackers (Vascular Load, Antioxidant Index) and the 3-month recap. */
final class SamsungHealthFeatures {
    private static final String TAG = "WatchSync";
    private static final String FEATURE_MANAGER = "com.samsung.android.app.shealth.config.FeatureManager";
    private static final String NODE_CLASS = "com.samsung.android.sdk.healthconnectivity.object.Node";
    private static final String WEARABLE_DEVICE = "com.samsung.android.app.shealth.wearable.device.WearableDevice";
    private static final String WEARABLE_CAPABILITY =
        "com.samsung.android.app.shealth.wearable.capability.WearableDeviceCapability";

    static final String KEY_WATCH8_TRACKERS = "Common_watch8_trackers";
    static final String KEY_ANIMATED_REPORT_ENTRY = "animated_report_show_entry_point";
    static final String KEY_SENSOR_OCR = "sensor_trackers_enable_ocr";
    static final String KEY_PHR_IMPORT_FHIR = "phr_import_fhir";
    static final String KEY_SLEEP_DELETE_MENU = "sleep_enable_delete_menu";
    static final String KEY_PARTIAL_EXPORT = "partial_export_data";
    static final String KEY_CUSTOM_RANGE_EXPORT = "custom_range_partial_export_data";
    static final String KEY_WOMEN_HEALTH_LIMIT_SKIN_TEMP = "women_health_country_list_for_skin_temperature";
    static final String KEY_PHR_ALL_COUNTRIES = "phr_allow_all_countries";
    static final String KEY_PHR_ALL_COUNTRIES_CSC = "phr_allow_all_countries_csc";
    private static final Set<String> NATIVE_PHR_COUNTRIES = Set.of("US", "KR", "IN");

    static final String PROP_TRACKER_FEATURE = "tracker_feature";
    static final String KEY_VASCULAR_LOAD = "vascular_load_feature";
    static final String KEY_VASCULAR_LOAD_SUPPORT = "vascular_load_support";
    static final String KEY_ANTIOXIDANT = "antioxidant";
    static final String KEY_ANTIOXIDANT_SUPPORT = "is_supported";
    static final String KEY_VERSION = "version";
    static final int VASCULAR_LOAD_MIN_VERSION = 1000;
    static final int VASCULAR_LOAD_VERSION = 1002;
    static final int ANTIOXIDANT_VERSION = 1;
    static final int CATEGORY_WATCH = 40001;

    private static final Set<Integer> LEGACY_WATCH_TYPES = Set.of(
        10019, 10022, 10024, 10030, 10032, 10038, 10041, 10045, 10046,
        10049, 10050, 10053, 10054, 10055, 10056, 10058, 10059, 10063
    );
    private static final Set<Integer> LEGACY_NON_WATCH_TYPES = Set.of(
        10020, 10023, 10033, 10034, 10035, 10037, 10040, 10042, 10043, 10047, 10048, 10051
    );

    private SamsungHealthFeatures() { }

    static void install(WatchModule module, ClassLoader loader, Context context, SharedPreferences prefs) {
        DiagnosticLog.health("feature_install", "watch trackers=" + watchTrackersEnabled(prefs)
            + ", quarterly recap=" + quarterlyRecapEnabled(prefs)
            + ", phone unlocks=" + phoneUnlocksEnabled(prefs));
        hookFeatureManager(module, loader, prefs);
        hookWatchCapabilities(module, loader, prefs);
        String sourceDir = context != null && context.getApplicationInfo() != null
            ? context.getApplicationInfo().sourceDir : null;
        SamsungHealthDexScanner.Targets targets = SamsungHealthDexScanner.scanApk(sourceDir);
        patchAnimatedReportLanguages(loader, targets, prefs);
        hookSocialSupportChecks(module, loader, targets, prefs);
    }

    static boolean watchTrackersEnabled(SharedPreferences prefs) {
        try {
            return prefs != null && prefs.getBoolean(Config.SHEALTH_WATCH_TRACKERS, false);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    static boolean quarterlyRecapEnabled(SharedPreferences prefs) {
        try {
            return prefs != null && prefs.getBoolean(Config.SHEALTH_QUARTERLY_RECAP, false);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    static boolean phoneUnlocksEnabled(SharedPreferences prefs) {
        try {
            return prefs != null && prefs.getBoolean(Config.SHEALTH_PHONE_UNLOCKS, false);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    static Boolean booleanFeatureOverride(String key, boolean watchTrackers, boolean quarterlyRecap) {
        return booleanFeatureOverride(key, watchTrackers, quarterlyRecap, false);
    }

    static Boolean booleanFeatureOverride(String key, boolean watchTrackers, boolean quarterlyRecap,
                                          boolean phoneUnlocks) {
        if (watchTrackers && KEY_WATCH8_TRACKERS.equals(key)) return Boolean.TRUE;
        if (quarterlyRecap && KEY_ANIMATED_REPORT_ENTRY.equals(key)) return Boolean.TRUE;
        if (phoneUnlocks) {
            if (KEY_SENSOR_OCR.equals(key) || KEY_PHR_IMPORT_FHIR.equals(key)
                    || KEY_SLEEP_DELETE_MENU.equals(key) || KEY_PARTIAL_EXPORT.equals(key)
                    || KEY_CUSTOM_RANGE_EXPORT.equals(key)) {
                return Boolean.TRUE;
            }
            if (KEY_WOMEN_HEALTH_LIMIT_SKIN_TEMP.equals(key)) {
                return Boolean.FALSE;
            }
        }
        return null;
    }

    static String stringFeatureOverride(String key, boolean phoneUnlocks,
                                        boolean regionSpoofEnabled, String selectedCountry) {
        if (!phoneUnlocks) return null;
        if (!KEY_PHR_ALL_COUNTRIES.equals(key) && !KEY_PHR_ALL_COUNTRIES_CSC.equals(key)) return null;
        if (regionSpoofEnabled && selectedCountry != null && NATIVE_PHR_COUNTRIES.contains(selectedCountry)) {
            return null;
        }
        return "US";
    }

    static boolean isWatchDevice(int nodeType, String nodeName, JSONObject capability) {
        if (capability != null) {
            int category = capability.optInt("category", -1);
            if (category == CATEGORY_WATCH) return true;
            if (category > 0) return false;

            int deviceCategory = capability.optInt("device_category", -1);
            if (deviceCategory == CATEGORY_WATCH) return true;
            if (deviceCategory > 0) return false;
        }

        if (LEGACY_WATCH_TYPES.contains(nodeType)) return true;
        if (LEGACY_NON_WATCH_TYPES.contains(nodeType)) return false;

        int capType = capability == null ? -1 : capability.optInt("device_type", -1);
        if (LEGACY_WATCH_TYPES.contains(capType)) return true;
        if (LEGACY_NON_WATCH_TYPES.contains(capType)) return false;

        String[] candidates = {
            capability == null ? null : capability.optString("model_number", ""),
            capability == null ? null : capability.optString("model_name", ""),
            capability == null ? null : capability.optString("bluetooth_name", ""),
            nodeName
        };
        for (String raw : candidates) {
            if (raw == null || raw.isEmpty()) continue;
            String lower = raw.toLowerCase(Locale.ROOT);
            if (isNonWatchLabel(lower)) return false;
        }
        for (String raw : candidates) {
            if (raw == null || raw.isEmpty()) continue;
            String lower = raw.toLowerCase(Locale.ROOT);
            if (isWatchLabel(lower)) return true;
        }
        return false;
    }

    private static boolean isNonWatchLabel(String lower) {
        return lower.contains("ring") || lower.contains("buds")
            || lower.contains("galaxy fit") || lower.contains("gear fit")
            || lower.startsWith("sm-q") || lower.startsWith("sm-r39") || lower.startsWith("sm-r38")
            || lower.startsWith("sm-r22") || lower.startsWith("sm-r1") || lower.startsWith("sm-r4")
            || lower.startsWith("sm-r5");
    }

    private static boolean isWatchLabel(String lower) {
        return lower.contains("watch")
            || lower.startsWith("sm-l3") || lower.startsWith("sm-l5") || lower.startsWith("sm-l7")
            || lower.startsWith("sm-r8") || lower.startsWith("sm-r9");
    }

    static JSONObject patchedCopyIfNeeded(int nodeType, String nodeName, JSONObject capability) {
        if (capability == null || !isWatchDevice(nodeType, nodeName, capability)) return null;
        try {
            JSONObject copy = new JSONObject(capability.toString());
            return patchWatchCapabilityJson(copy) ? copy : null;
        } catch (JSONException ignored) {
            return null;
        }
    }

    static boolean patchWatchCapabilityJson(JSONObject capability) {
        if (capability == null) return false;
        try {
            boolean modified = false;
            JSONObject trackerFeature = extractJsonObject(capability.opt(PROP_TRACKER_FEATURE));
            if (trackerFeature == null) {
                trackerFeature = new JSONObject();
                modified = true;
            } else if (!(capability.opt(PROP_TRACKER_FEATURE) instanceof JSONObject)) {
                modified = true;
            }

            JSONObject vl = extractJsonObject(trackerFeature.opt(KEY_VASCULAR_LOAD));
            boolean vlSupported = vl != null
                && vl.optInt(KEY_VERSION, -1) >= VASCULAR_LOAD_MIN_VERSION
                && vl.optBoolean(KEY_VASCULAR_LOAD_SUPPORT, false);
            if (!vlSupported) {
                JSONObject merged = vl == null ? new JSONObject() : new JSONObject(vl.toString());
                if (merged.optInt(KEY_VERSION, -1) < VASCULAR_LOAD_MIN_VERSION) {
                    merged.put(KEY_VERSION, VASCULAR_LOAD_VERSION);
                }
                merged.put(KEY_VASCULAR_LOAD_SUPPORT, true);
                trackerFeature.put(KEY_VASCULAR_LOAD, merged);
                modified = true;
            } else if (!(trackerFeature.opt(KEY_VASCULAR_LOAD) instanceof JSONObject)) {
                trackerFeature.put(KEY_VASCULAR_LOAD, vl);
                modified = true;
            }

            JSONObject ao = extractJsonObject(trackerFeature.opt(KEY_ANTIOXIDANT));
            boolean aoSupported = ao != null && ao.optBoolean(KEY_ANTIOXIDANT_SUPPORT, false);
            if (!aoSupported) {
                JSONObject merged = ao == null ? new JSONObject() : new JSONObject(ao.toString());
                if (merged.optInt(KEY_VERSION, -1) < ANTIOXIDANT_VERSION) {
                    merged.put(KEY_VERSION, ANTIOXIDANT_VERSION);
                }
                merged.put(KEY_ANTIOXIDANT_SUPPORT, true);
                trackerFeature.put(KEY_ANTIOXIDANT, merged);
                modified = true;
            } else if (!(trackerFeature.opt(KEY_ANTIOXIDANT) instanceof JSONObject)) {
                trackerFeature.put(KEY_ANTIOXIDANT, ao);
                modified = true;
            }

            if (modified) {
                capability.put(PROP_TRACKER_FEATURE, trackerFeature);
            }
            return modified;
        } catch (JSONException ignored) {
            return false;
        }
    }

    private static JSONObject extractJsonObject(Object raw) {
        if (raw instanceof JSONObject obj) return obj;
        if (raw instanceof String text && !text.isEmpty()) {
            try {
                return new JSONObject(text);
            } catch (JSONException ignored) {
                return null;
            }
        }
        return null;
    }

    static List<String> wrapAnimatedReportLanguages(List<String> original, BooleanSupplier enabled) {
        return new AnimatedReportLanguageList(original, enabled);
    }

    private static final class AnimatedReportLanguageList extends AbstractList<String> {
        private final List<String> backing;
        private final BooleanSupplier enabled;

        AnimatedReportLanguageList(List<String> original, BooleanSupplier enabled) {
            this.backing = original == null ? List.of() : new ArrayList<>(original);
            this.enabled = enabled;
        }

        @Override public String get(int index) {
            return backing.get(index);
        }

        @Override public int size() {
            return backing.size();
        }

        @Override public boolean contains(Object o) {
            if (o != null && enabled.getAsBoolean()) return true;
            return backing.contains(o);
        }
    }

    private static void hookFeatureManager(WatchModule module, ClassLoader loader, SharedPreferences prefs) {
        Class<?> featureManager = SamsungHealthDevMode.loadOrNull(loader, FEATURE_MANAGER);
        if (featureManager == null) return;
        Method getBoolean = SamsungHealthDevMode.findMethod(featureManager, "getBooleanValue", String.class);
        if (getBoolean != null) {
            module.hook(getBoolean)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object arg = chain.getArg(0);
                    if (arg instanceof String key) {
                        Boolean override = booleanFeatureOverride(
                            key, watchTrackersEnabled(prefs), quarterlyRecapEnabled(prefs),
                            phoneUnlocksEnabled(prefs));
                        if (override != null) return override;
                    }
                    return chain.proceed();
                });
        }
        Method getString = SamsungHealthDevMode.findMethod(featureManager, "getStringValue", String.class);
        if (getString != null) {
            module.hook(getString)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object arg = chain.getArg(0);
                    if (arg instanceof String key) {
                        boolean regionOn = false;
                        String country = null;
                        try {
                            regionOn = prefs != null && prefs.getBoolean(Config.SHEALTH_REGION, false);
                            country = regionOn
                                ? SamsungHealthRegion.Country.from(prefs.getString(Config.SHEALTH_COUNTRY, null)).name()
                                : null;
                        } catch (RuntimeException ignored) {
                        }
                        String override = stringFeatureOverride(key, phoneUnlocksEnabled(prefs), regionOn, country);
                        if (override != null) {
                            DiagnosticLog.health("region_override", key + "=" + override);
                            return override;
                        }
                    }
                    return chain.proceed();
                });
        }
    }

    private static void hookWatchCapabilities(WatchModule module, ClassLoader loader, SharedPreferences prefs) {
        Class<?> nodeClass = SamsungHealthDevMode.loadOrNull(loader, NODE_CLASS);
        Class<?> wearableDeviceClass = SamsungHealthDevMode.loadOrNull(loader, WEARABLE_DEVICE);
        Class<?> capClass = SamsungHealthDevMode.loadOrNull(loader, WEARABLE_CAPABILITY);
        if (nodeClass == null) return;

        Field nodeCapabilityField = findDeclaredField(nodeClass, "mCapability");
        Field nodeTypeField = findDeclaredField(nodeClass, "mType");
        Field nodeNameField = findDeclaredField(nodeClass, "mName");
        Field nodeCategoryField = findDeclaredField(nodeClass, "mNodeCategory");
        Field nodeJsonField = findDeclaredField(nodeClass, "mNodeJsonObject");
        if (nodeCapabilityField == null) return;

        Field deviceCapField = wearableDeviceClass == null || capClass == null ? null
            : findFieldByType(wearableDeviceClass, capClass);
        Field capJsonField = capClass == null ? null : findFieldByType(capClass, JSONObject.class);
        Method capStringSetter = capClass == null ? null : findCapStringSetter(capClass);

        if (wearableDeviceClass != null) {
            for (Constructor<?> ctor : wearableDeviceClass.getDeclaredConstructors()) {
                ctor.setAccessible(true);
                module.hook(ctor)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        if (watchTrackersEnabled(prefs)) {
                            patchNodeInstance(chain.getThisObject(), nodeCapabilityField, nodeTypeField,
                                nodeNameField, nodeCategoryField, nodeJsonField,
                                wearableDeviceClass, deviceCapField, capJsonField, capStringSetter);
                        }
                        return result;
                    });
            }
        }

        Method getCapability = SamsungHealthDevMode.findMethod(nodeClass, "getCapability");
        if (getCapability != null) {
            module.hook(getCapability)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (watchTrackersEnabled(prefs)) {
                        patchNodeInstance(chain.getThisObject(), nodeCapabilityField, nodeTypeField,
                            nodeNameField, nodeCategoryField, nodeJsonField,
                            wearableDeviceClass, deviceCapField, capJsonField, capStringSetter);
                    }
                    return chain.proceed();
                });
        }

        Method getJsonCapability = SamsungHealthDevMode.findMethod(nodeClass, "getJsonCapability", String.class);
        if (getJsonCapability != null) {
            module.hook(getJsonCapability)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (watchTrackersEnabled(prefs) && PROP_TRACKER_FEATURE.equals(chain.getArg(0))) {
                        patchNodeInstance(chain.getThisObject(), nodeCapabilityField, nodeTypeField,
                            nodeNameField, nodeCategoryField, nodeJsonField,
                            wearableDeviceClass, deviceCapField, capJsonField, capStringSetter);
                    }
                    return chain.proceed();
                });
        }

        if (capClass != null && capJsonField != null) {
            WatchModule.safely("hook WearableDeviceCapability CREATOR", () -> {
                Field creatorField = findDeclaredField(capClass, "CREATOR");
                Object creator = creatorField == null ? null : creatorField.get(null);
                if (!(creator instanceof Parcelable.Creator<?>)) return;
                Method createFromParcel = SamsungHealthDevMode.findMethod(
                    creator.getClass(), "createFromParcel", Parcel.class);
                if (createFromParcel == null) return;
                module.hook(createFromParcel)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object cap = chain.proceed();
                        if (cap != null && watchTrackersEnabled(prefs)) {
                            patchCapabilityInstance(cap, -1, null, capJsonField, capStringSetter);
                        }
                        return cap;
                    });
            });
        }
    }

    private static void patchNodeInstance(Object node, Field nodeCapabilityField, Field nodeTypeField,
                                          Field nodeNameField, Field nodeCategoryField, Field nodeJsonField,
                                          Class<?> wearableDeviceClass, Field deviceCapField,
                                          Field capJsonField, Method capStringSetter) {
        if (node == null) return;
        try {
            if (nodeCategoryField != null) {
                Object category = nodeCategoryField.get(node);
                if (category != null && !"SAMSUNG_DEVICE".equals(category.toString())) return;
            }
            Object rawCap = nodeCapabilityField.get(node);
            if (!(rawCap instanceof JSONObject capJson)) return;
            int nodeType = nodeTypeField == null ? -1 : nodeTypeField.getInt(node);
            String nodeName = nodeNameField == null ? null : (String) nodeNameField.get(node);
            JSONObject patched = patchedCopyIfNeeded(nodeType, nodeName, capJson);
            if (patched == null) return;

            nodeCapabilityField.set(node, patched);
            DiagnosticLog.health("watch_capability", "tracker capability patched");
            if (nodeJsonField != null) {
                Object nodeJson = nodeJsonField.get(node);
                if (nodeJson instanceof JSONObject nodeJsonObj) {
                    nodeJsonObj.put("CAPABILITY", patched.toString());
                }
            }
            if (wearableDeviceClass != null && wearableDeviceClass.isInstance(node)
                    && deviceCapField != null && capJsonField != null) {
                Object capObj = deviceCapField.get(node);
                if (capObj != null) {
                    capJsonField.set(capObj, patched);
                    if (capStringSetter != null) {
                        capStringSetter.invoke(capObj, PROP_TRACKER_FEATURE, patched);
                    }
                }
            }
        } catch (Throwable error) {
            DiagnosticLog.healthError("watch_capability_patch", error);
        }
    }

    private static void patchCapabilityInstance(Object capObj, int nodeType, String nodeName,
                                                Field capJsonField, Method capStringSetter) {
        try {
            Object raw = capJsonField.get(capObj);
            if (!(raw instanceof JSONObject capJson)) return;
            JSONObject patched = patchedCopyIfNeeded(nodeType, nodeName, capJson);
            if (patched == null) return;
            capJsonField.set(capObj, patched);
            if (capStringSetter != null) {
                capStringSetter.invoke(capObj, PROP_TRACKER_FEATURE, patched);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void patchAnimatedReportLanguages(ClassLoader loader, SamsungHealthDexScanner.Targets targets,
                                                     SharedPreferences prefs) {
        for (String owner : targets.animatedReportLanguageOwners) {
            WatchModule.safely("patch AnimatedReport language whitelist on " + owner, () -> {
                Class<?> cls = SamsungHealthDevMode.loadOrNull(loader, owner);
                if (cls == null) return;
                for (Field field : cls.getDeclaredFields()) {
                    if (!Modifier.isStatic(field.getModifiers())) continue;
                    if (!List.class.isAssignableFrom(field.getType())) continue;
                    field.setAccessible(true);
                    Object current = field.get(null);
                    if (current instanceof AnimatedReportLanguageList) continue;
                    if (!(current instanceof List<?> list)) continue;
                    if (!list.contains("ko") && !list.contains("en")) continue;
                    List<String> copy = new ArrayList<>();
                    for (Object item : list) {
                        if (item instanceof String s) copy.add(s);
                    }
                    field.set(null, wrapAnimatedReportLanguages(copy, () -> quarterlyRecapEnabled(prefs)));
                    DiagnosticLog.health("quarterly_recap", "language allowlist wrapped");
                    Log.i(TAG, "SamsungHealthFeatures: wrapped AnimatedReport language list on "
                        + owner + "." + field.getName());
                }
            });
        }
    }

    private static void hookSocialSupportChecks(WatchModule module, ClassLoader loader,
                                                SamsungHealthDexScanner.Targets targets, SharedPreferences prefs) {
        for (SamsungHealthDexScanner.MethodRef ref : targets.socialSupportChecks) {
            WatchModule.safely("hook Together non-Samsung CN gate " + ref, () -> {
                Class<?> cls = SamsungHealthDevMode.loadOrNull(loader, ref.className);
                Method method = cls == null ? null
                    : SamsungHealthDevMode.findMethod(cls, ref.methodName, Context.class);
                if (method == null || method.getReturnType() != boolean.class) return;
                module.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> phoneUnlocksEnabled(prefs) ? Boolean.TRUE : chain.proceed());
                DiagnosticLog.health("together_support", "support check hooked");
                Log.i(TAG, "SamsungHealthFeatures: hooked Together support check " + ref);
            });
        }
    }

    private static Field findDeclaredField(Class<?> type, String name) {
        try {
            Field field = type.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field findFieldByType(Class<?> owner, Class<?> fieldType) {
        for (Field field : owner.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) continue;
            if (field.getType() == fieldType) {
                field.setAccessible(true);
                return field;
            }
        }
        return null;
    }

    private static Method findCapStringSetter(Class<?> capClass) {
        for (Method method : capClass.getDeclaredMethods()) {
            if (Modifier.isStatic(method.getModifiers())) continue;
            if (method.getReturnType() != void.class) continue;
            Class<?>[] params = method.getParameterTypes();
            if (params.length == 2 && params[0] == String.class && params[1] == JSONObject.class) {
                method.setAccessible(true);
                return method;
            }
        }
        return null;
    }
}
