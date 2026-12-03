package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import java.io.File;
import java.nio.file.Files;
import org.junit.Test;

public class FoodScanPhotoTest {
    @Test public void aBorrowedPhotoIsDeletedAndNeverLeftBehind() throws Exception {
        File cache = Files.createTempDirectory("food-scan").toFile();
        File dir = new File(cache, FoodScanPhoto.CACHE_DIR);
        assert dir.mkdirs();
        File borrowed = new File(dir, "meal-1.jpg");
        File leftover = new File(dir, "meal-2.jpg");
        assert borrowed.createNewFile();
        assert leftover.createNewFile();
        File elsewhere = new File(cache, "keep.jpg");
        assert elsewhere.createNewFile();

        int removed = FoodScanPhoto.cleanup(contextWith(cache), borrowed.getPath());

        assertEquals(2, removed);
        assertFalse(borrowed.exists());
        assertFalse(leftover.exists());
        assert elsewhere.exists();
    }

    @Test public void aGalleryPathBecomesTheMiuiGrantedAddress() {
        assertEquals("content://com.miui.gallery.open/raw/%2Fstorage%2Femulated%2F0%2FDCIM%2FCamera%2Fmeal.jpg",
            FoodScanPhoto.galleryAddress("/storage/emulated/0/DCIM/Camera/meal.jpg"));
    }

    private static android.content.Context contextWith(File cache) {
        return new android.content.ContextWrapper(null) {
            @Override public File getCacheDir() { return cache; }
        };
    }
}
