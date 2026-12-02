package io.github.watchsync;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

final class RecordingTransfer {
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Set<String> EXTENSIONS = Set.of("m4a", "3ga", "3gpp", "amr");

    record Entry(String name, long size, long modified, String sha256) {}

    record Signature(long size, String sha256, String sha1) {
        boolean matches(Entry entry) {
            return entry.size == size && entry.sha256.equals(sha256);
        }
    }

    private RecordingTransfer() {}

    static Entry entry(String name, long size, long modified, String sha256) {
        if (!validName(name) || size <= 0 || modified <= 0 || sha256 == null || !SHA256.matcher(sha256).matches()) {
            return null;
        }
        return new Entry(name, size, modified, sha256);
    }

    static File sourceFile(File watchDirectory, File candidate) throws IOException {
        if (!validName(candidate.getName()) || candidate.getParentFile() == null
                || !watchDirectory.getCanonicalFile().equals(candidate.getParentFile().getCanonicalFile())
                || !Files.isRegularFile(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        return candidate.getCanonicalFile();
    }

    private static boolean validName(String name) {
        if (name == null || name.isEmpty() || name.startsWith(".") || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                || name.getBytes(StandardCharsets.UTF_8).length > 255 || name.codePoints().anyMatch(Character::isISOControl)) {
            return false;
        }
        int dot = name.lastIndexOf('.');
        return dot > 0 && EXTENSIONS.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    static String destinationName(Entry entry) {
        int dot = entry.name.lastIndexOf('.');
        String stem = entry.name.substring(0, dot).replaceAll("[:*?\"<>|]", "_");
        int end = stem.offsetByCodePoints(0, Math.min(48, stem.codePointCount(0, stem.length())));
        String extension = entry.name.substring(dot + 1).toLowerCase(Locale.ROOT);
        if (extension.equals("3ga")) extension = "3gpp";
        return "Galaxy Watch - " + stem.substring(0, end) + " - " + entry.sha256.substring(0, 12) + "." + extension;
    }

    interface Source { InputStream open() throws IOException; }

    static Signature stage(Entry entry, File staged, Source media, Source stock) throws IOException {
        try {
            Signature candidate = stageFrom(entry, staged, media);
            if (candidate != null) return candidate;
        } catch (IOException | SecurityException unavailable) {
            // An inaccessible MediaStore URI can still have a matching Samsung source file.
        }
        return stageFrom(entry, staged, stock);
    }

    private static Signature stageFrom(Entry entry, File staged, Source source) throws IOException {
        try (InputStream input = source.open()) {
            if (input == null) return null;
            try (var output = new FileOutputStream(staged)) {
                Signature signature = read(input, output, entry.size());
                if (signature == null || !signature.matches(entry)) return null;
                output.getFD().sync();
                return signature;
            }
        }
    }

    static Signature read(InputStream input, OutputStream output, long maxSize) throws IOException {
        MessageDigest sha256 = digest("SHA-256");
        MessageDigest sha1 = digest("SHA-1");
        byte[] buffer = new byte[64 * 1024];
        long size = 0;
        for (int count; (count = input.read(buffer)) != -1;) {
            if (count > maxSize - size) return null;
            size += count;
            sha256.update(buffer, 0, count);
            sha1.update(buffer, 0, count);
            if (output != null) output.write(buffer, 0, count);
        }
        return new Signature(size, hex(sha256.digest()), hex(sha1.digest()));
    }

    private static MessageDigest digest(String algorithm) {
        try {
            return MessageDigest.getInstance(algorithm);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(Character.forDigit((value >>> 4) & 15, 16));
            result.append(Character.forDigit(value & 15, 16));
        }
        return result.toString();
    }
}
