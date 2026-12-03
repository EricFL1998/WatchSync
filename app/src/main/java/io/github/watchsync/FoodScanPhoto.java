package io.github.watchsync;

import android.content.Context;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/** Copies a gallery photo into Samsung Health's own cache so its cropper can read it. */
final class FoodScanPhoto {
    static final String CACHE_DIR = "watchsync-food-scan";

    private FoodScanPhoto() { }

    static File copy(Context context, String path) throws java.io.IOException {
        if (path == null || !path.startsWith("/storage/")) {
            throw new java.io.IOException("not a gallery file");
        }
        return copy(context, android.net.Uri.parse(galleryAddress(path)));
    }

    static String galleryAddress(String path) {
        return "content://com.miui.gallery.open/raw/" + java.net.URLEncoder.encode(path, java.nio.charset.StandardCharsets.UTF_8);
    }

    static File copy(Context context, android.net.Uri source) throws java.io.IOException {
        File dir = new File(context.getCacheDir(), CACHE_DIR);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new java.io.IOException("food scan cache unavailable");
        }
        File copy = File.createTempFile("meal-", ".jpg", dir);
        try (InputStream in = context.getContentResolver().openInputStream(source);
             FileOutputStream out = new FileOutputStream(copy)) {
            if (in == null) throw new java.io.IOException("gallery photo unreadable");
            in.transferTo(out);
        } catch (RuntimeException | java.io.IOException failed) {
            copy.delete();
            throw failed;
        }
        return copy;
    }

    /** Removes one borrowed photo, and anything left behind by a process that died mid-crop. */
    static int cleanup(Context context, String borrowedPath) {
        int removed = 0;
        if (borrowedPath != null) {
            File one = new File(borrowedPath);
            if (owned(context, one) && one.delete()) removed++;
        }
        File dir = new File(context.getCacheDir(), CACHE_DIR);
        File[] left = dir.listFiles();
        if (left != null) {
            for (File file : left) {
                if (file.isFile() && file.delete()) removed++;
            }
        }
        return removed;
    }

    private static boolean owned(Context context, File file) {
        File dir = new File(context.getCacheDir(), CACHE_DIR);
        return file.getParentFile() != null && dir.equals(file.getParentFile());
    }
}
