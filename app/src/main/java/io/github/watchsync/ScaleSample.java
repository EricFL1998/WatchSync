package io.github.watchsync;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

record ScaleSample(String id, long time, int offset, double weight, Double bodyFat, Double fatMass, Double skeletalMuscle) {
    static final String PREFIX = "ws-scale-";
    private static final int HEX_BYTES = 12;

    static ScaleSample create(String source, long time, int offset, double weight, double bodyFat, double fatMass, double muscle) {
        if (source == null || source.isBlank() || source.length() > 512 || source.equals(HealthSamples.XIAOMI_SOURCE)) return null;
        return validate(receiptId(source, time), time, offset, weight, bodyFat, fatMass, muscle);
    }

    static ScaleSample validate(String id, long time, int offset, double weight, double bodyFat, double fatMass, double muscle) {
        if (id == null || id.length() != PREFIX.length() + 2 * HEX_BYTES || !id.startsWith(PREFIX)
                || !id.substring(PREFIX.length()).matches("[0-9a-f]{24}") || time <= 0
                || offset < -43_200 || offset > 50_400 || !Double.isFinite(weight) || weight < 2 || weight > 500) return null;
        return new ScaleSample(id, time, offset, weight, optional(bodyFat, Double.MIN_VALUE, 60),
            optional(fatMass, 2, weight), optional(muscle, 2, weight));
    }

    private static Double optional(double number, double minimum, double maximum) {
        return Double.isFinite(number) && number >= minimum && number <= maximum ? number : null;
    }

    ScaleSample weightOnly() { return new ScaleSample(id, time, offset, weight, null, null, null); }

    boolean hasComposition() { return bodyFat != null || fatMass != null || skeletalMuscle != null; }

    static String receiptId(String source, long time) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest((source + "\n" + time).getBytes(StandardCharsets.UTF_8));
            StringBuilder key = new StringBuilder(PREFIX);
            for (int i = 0; i < HEX_BYTES; i++) {
                key.append(Character.forDigit((digest[i] >>> 4) & 15, 16));
                key.append(Character.forDigit(digest[i] & 15, 16));
            }
            return key.toString();
        } catch (NoSuchAlgorithmException unavailable) {
            throw new AssertionError(unavailable);
        }
    }
}
