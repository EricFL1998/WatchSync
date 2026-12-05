package io.github.watchsync;

import android.Manifest.permission;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

final class GalleryAlbums {
    private static final String MODEL = "com.samsung.android.companionapps.gallery.data.GalleryLocalAlbum";
    private static final String ALBUM_PICKER = "com.samsung.android.companionapps.gallery.view.GalleryAlbumListActivity";
    private static final int REQUEST_PHOTO_ACCESS = 0x51CA;

    static void install(WatchModule module, ClassLoader loader, Context context) throws ReflectiveOperationException {
        if ("samsung".equalsIgnoreCase(Build.MANUFACTURER)) return;
        WatchModule.safely("Gallery album picker photo permission", () -> installPhotoPermission(module, loader));
        var model = Reflect.type(loader, MODEL);
        var constructor = Reflect.type(loader, MODEL + "$AlbumData").getConstructor(
            String.class, String.class, String.class, long.class, long.class, int.class,
            boolean.class, boolean.class, boolean.class);
        module.hook(Reflect.method(model, "addNormalAlbums", Uri.class, LinkedHashMap.class)).intercept(chain -> {
            Uri uri = (Uri) chain.getArg(0);
            if (MediaStore.Images.Media.EXTERNAL_CONTENT_URI.equals(uri)) {
                Map<String, Object> replacement = new LinkedHashMap<>();
                Index index = query(context, uri);
                for (Album album : index.albums()) {
                    replacement.put(album.id(), constructor.newInstance(album.id(), album.title(), album.cover(),
                        album.imageId(), album.updated(), album.count(), false, false, false));
                }
                @SuppressWarnings("unchecked")
                var albums = (Map<String, Object>) chain.getArg(1);
                albums.putAll(replacement);
                return null;
            }
            return chain.proceed();
        });
    }

    private static void installPhotoPermission(WatchModule module, ClassLoader loader) throws ReflectiveOperationException {
        var picker = Reflect.type(loader, ALBUM_PICKER);
        module.hook(Reflect.method(picker, "onRequestPermissionsResult", int.class, String[].class, int[].class))
            .intercept(chain -> {
                Object result = chain.proceed();
                if (picker.isInstance(chain.getThisObject()) && (int) chain.getArg(0) == REQUEST_PHOTO_ACCESS) {
                    Activity activity = (Activity) chain.getThisObject();
                    if (!activity.isFinishing() && !activity.isDestroyed() && photoPermissionRequest(activity).length == 0) {
                        activity.recreate();
                    }
                }
                return result;
            });
        module.hook(Reflect.method(picker, "onCreate", Bundle.class)).intercept(chain -> {
            Object result = chain.proceed();
            if (chain.getArg(0) != null) return result;
            Activity activity = (Activity) chain.getThisObject();
            String[] requested = photoPermissionRequest(activity);
            if (requested.length != 0) {
                activity.getWindow().getDecorView().post(() -> {
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        activity.requestPermissions(requested, REQUEST_PHOTO_ACCESS);
                    }
                });
            }
            return result;
        });
    }

    private static String[] photoPermissionRequest(Context context) {
        return photoPermissionRequest(Build.VERSION.SDK_INT,
            name -> context.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED);
    }

    static String[] photoPermissionRequest(int sdk, Predicate<String> granted) {
        boolean supportsSelectedPhotos = sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE;
        if (granted.test(permission.READ_MEDIA_IMAGES)
                || (supportsSelectedPhotos && granted.test(permission.READ_MEDIA_VISUAL_USER_SELECTED))) {
            return new String[0];
        }
        return supportsSelectedPhotos ? new String[]{permission.READ_MEDIA_IMAGES, permission.READ_MEDIA_VISUAL_USER_SELECTED}
            : new String[]{permission.READ_MEDIA_IMAGES};
    }

    private static Index query(Context context, Uri uri) {
        String[] columns = {"bucket_id", "bucket_display_name", "_data", "_id", "datetaken", "date_modified", "date_added"};
        Index index = new Index();
        try (Cursor cursor = context.getContentResolver().query(uri, columns, null, null, null)) {
            if (cursor == null) return index;
            while (cursor.moveToNext()) {
                long dateTaken = cursor.getLong(4);
                long dateModified = cursor.getLong(5);
                long updated = dateTaken > 0 ? dateTaken : (dateModified > 0 ? dateModified : cursor.getLong(6)) * 1000L;
                index.add(cursor.getString(0), cursor.getString(1), cursor.getString(2), cursor.getLong(3), updated);
            }
        }
        return index;
    }

    record Album(String id, String title, String cover, long imageId, long updated, int count) { }

    static final class Index {
        private final Map<String, Album> albums = new HashMap<>();

        void add(String bucket, String title, String path, long imageId, long updated) {
            if (bucket == null || bucket.isEmpty() || imageId <= 0) return;
            String id = "SAGalleryLocalAlbum:" + bucket;
            Album previous = albums.get(id);
            if (previous != null && (previous.updated() > updated
                    || (previous.updated() == updated && previous.imageId() >= imageId))) {
                albums.put(id, new Album(id, previous.title(), previous.cover(), previous.imageId(),
                    previous.updated(), previous.count() + 1));
                return;
            }
            if (title == null || title.isBlank()) {
                int file = path == null ? -1 : path.lastIndexOf('/');
                title = file > 0 ? path.substring(path.lastIndexOf('/', file - 1) + 1, file) : bucket;
            }
            albums.put(id, new Album(id, title, path, imageId, updated, previous == null ? 1 : previous.count() + 1));
        }

        List<Album> albums() {
            List<Album> sorted = new ArrayList<>(albums.values());
            sorted.sort(Comparator.comparing(Album::title, String.CASE_INSENSITIVE_ORDER).thenComparing(Album::id));
            return sorted;
        }
    }
}
