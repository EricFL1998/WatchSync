package io.github.watchsync;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Copies a completed Samsung transfer into Xiaomi Recorder through its native save path. */
final class RecordingBridge {
    private static final String TAG = "WatchSync";
    private static final Uri XIAOMI_RECORDS = Uri.parse("content://records/records");
    private final Context app;
    private final SharedPreferences options;
    private final Method registerRecording;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean drainQueued = new AtomicBoolean();
    private boolean observing;

    static void installPlugin(WatchModule module, Context app, ClassLoader loader, SharedPreferences options)
            throws Exception {
        Class<?> scanner = Reflect.type(loader, "com.samsung.android.companionapps.voicerecorder.helper.VoiceRecorderScanner");
        Method complete = Reflect.method(scanner, "onScanCompleted", String.class, Uri.class);
        var worker = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(128));
        worker.allowCoreThreadTimeOut(true);
        module.hook(complete).intercept(chain -> {
            Object result = chain.proceed();
            try {
                String path = (String) chain.getArg(0);
                Uri media = (Uri) chain.getArg(1);
                if (path != null && enabled(options)) worker.execute(() -> publish(app, options, path, media));
            } catch (RuntimeException e) {
                warn("Cannot queue completed Watch recording", e);
            }
            return result;
        });
    }

    static void startRecorder(WatchModule module, Context app, ClassLoader loader, SharedPreferences options)
            throws Exception {
        Class<?> helper = Reflect.type(loader, "com.android.soundrecorder.ai.airecorder.util.AiRecordsDBHelper");
        Method importer = Reflect.method(helper, "addRecordInSandBox", Context.class, String.class, long.class, String.class);
        RecordingBridge bridge = new RecordingBridge(app, options, importer);
        module.keepPreferenceListener(options, (prefs, key) -> {
            if (Config.RECORDINGS.equals(key) || Config.categoryOf(Config.RECORDINGS).key.equals(key)) {
                bridge.scheduleImport();
            }
        });
        if (app instanceof Application application) {
            application.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override public void onActivityResumed(Activity activity) { bridge.scheduleImport(); }
                @Override public void onActivityCreated(Activity activity, Bundle state) {}
                @Override public void onActivityStarted(Activity activity) {}
                @Override public void onActivityPaused(Activity activity) {}
                @Override public void onActivityStopped(Activity activity) {}
                @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
                @Override public void onActivityDestroyed(Activity activity) {}
            });
        }
        bridge.scheduleImport();
    }

    private RecordingBridge(Context app, SharedPreferences options, Method registerRecording) {
        this.app = app;
        this.options = options;
        this.registerRecording = registerRecording;
    }

    private static boolean enabled(SharedPreferences options) {
        return Config.enabled(options, Config.RECORDINGS, false);
    }

    private static File stockWatchDirectory() {
        return new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_RECORDINGS), "Sounds/Watch");
    }

    private static void publish(Context app, SharedPreferences options, String path, Uri scannedUri) {
        try {
            if (!enabled(options)) return;
            File source = RecordingTransfer.sourceFile(stockWatchDirectory(), new File(path));
            if (source == null) return;
            long size = source.length();
            long modified = source.lastModified();
            if (size <= 0 || modified <= 0) return;
            RecordingTransfer.Signature signature;
            try (InputStream input = Files.newInputStream(source.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                signature = RecordingTransfer.read(input, null, size);
            }
            if (signature == null || signature.size() != size || source.lastModified() != modified || !enabled(options)) return;
            var entry = RecordingTransfer.entry(source.getName(), size, modified, signature.sha256());
            if (entry == null) return;
            Uri media = scannedUri == null ? null : RecordingQueue.validMediaUri(scannedUri.toString());
            if (media != null && Config.trustedForSync(Config.info(app, Config.RECORDER_APP), Config.RECORDER_APP)) {
                try {
                    app.grantUriPermission(Config.RECORDER_APP, media, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (SecurityException e) {
                    warn("Cannot grant Xiaomi Recorder the scanned audio item", e);
                }
            }
            var pending = new RecordingQueue.Pending(entry, media);
            app.getContentResolver().call(SyncProvider.URI, "recording_enqueue", entry.name(), pending.toBundle());
        } catch (Exception | LinkageError e) {
            warn("Cannot publish completed Watch recording", e);
        }
    }

    private void scheduleImport() {
        if (!enabled(options) || !drainQueued.compareAndSet(false, true)) return;
        worker.execute(() -> {
            drainQueued.set(false);
            try {
                importPending();
            } catch (Exception | LinkageError e) {
                warn("Cannot read Watch recording imports", e);
            }
        });
    }

    private void importPending() {
        if (!enabled(options)) return;
        if (!observing) {
            try {
                app.getContentResolver().registerContentObserver(SyncProvider.RECORDING_EVENT, false,
                    ClockBridge.observe(this::scheduleImport));
                observing = true;
            } catch (SecurityException e) {
                warn("Cannot observe pending Watch recordings", e);
            }
        }
        Bundle result = app.getContentResolver().call(SyncProvider.URI, "recording_pending", null, null);
        if (result == null) return;
        var entries = result.getParcelableArrayList("entries", Bundle.class);
        if (entries == null) return;
        File library = app.getExternalFilesDir(null);
        if (library == null) return;
        for (Bundle bundle : entries) {
            if (!enabled(options)) return;
            var pending = RecordingQueue.fromBundle(bundle.getString("name"), bundle);
            if (pending == null) continue;
            try {
                if (importRecording(library, pending) != ImportResult.RETRY) {
                    app.getContentResolver().call(SyncProvider.URI, "recording_ack", pending.entry().name(), bundle);
                }
            } catch (Exception | LinkageError e) {
                warn("Cannot import Watch recording into Xiaomi Recorder", e);
            }
        }
    }

    private enum ImportResult { IMPORTED, RETRY, UNUSABLE }

    private ImportResult importRecording(File library, RecordingQueue.Pending pending) throws Exception {
        var entry = pending.entry();
        File destination = new File(library, RecordingTransfer.destinationName(entry));
        File staged = new File(library, ".watchsync-" + entry.sha256() + ".part");
        Files.deleteIfExists(staged.toPath());
        try {
            boolean published = Files.exists(destination.toPath(), LinkOption.NOFOLLOW_LINKS);
            RecordingTransfer.Signature signature;
            if (published) {
                try (InputStream input = Files.newInputStream(destination.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    signature = RecordingTransfer.read(input, null, entry.size());
                }
            } else {
                signature = RecordingTransfer.stage(entry, staged, () -> pending.media() == null ? null
                    : app.getContentResolver().openInputStream(pending.media()), () -> openStockSource(entry));
            }
            if (signature == null || !signature.matches(entry)) {
                Log.w(TAG, "Watch recording source not ready");
                return ImportResult.RETRY;
            }
            if (alreadyImported(signature.sha1())) return ImportResult.IMPORTED;
            long duration = durationMillis(published ? destination : staged);
            if (duration <= 0) {
                Log.w(TAG, "Watch recording has no playable audio");
                return ImportResult.UNUSABLE;
            }
            if (!enabled(options)) return ImportResult.RETRY;
            if (!published) {
                Files.setLastModifiedTime(staged.toPath(), FileTime.fromMillis(entry.modified()));
                // Xiaomi's normal reconciliation scans this directory and the provider deduplicates by path.
                Files.move(staged.toPath(), destination.toPath());
            }
            boolean imported = registerRecording.invoke(null, app, destination.getAbsolutePath(), duration, signature.sha1()) != null
                || alreadyImported(signature.sha1());
            return imported ? ImportResult.IMPORTED : ImportResult.RETRY;
        } finally {
            Files.deleteIfExists(staged.toPath());
        }
    }

    private InputStream openStockSource(RecordingTransfer.Entry entry) throws IOException {
        File stock = stockWatchDirectory();
        File source = RecordingTransfer.sourceFile(stock, new File(stock, entry.name()));
        if (source == null) throw new IOException("Samsung recording unavailable");
        return Files.newInputStream(source.toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    private boolean alreadyImported(String sha1) throws IOException {
        try (Cursor cursor = app.getContentResolver().query(XIAOMI_RECORDS, new String[]{"_id"},
                "sha1=? AND in_local=?", new String[]{sha1, "1"}, null)) {
            if (cursor == null) throw new IOException("Xiaomi Recorder library unavailable");
            return cursor.moveToFirst();
        }
    }

    private static long durationMillis(File file) throws IOException {
        try (var media = new MediaMetadataRetriever()) {
            media.setDataSource(file.getAbsolutePath());
            if (!"yes".equals(media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO))) return 0;
            return Long.parseLong(media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
        } catch (IllegalArgumentException e) {
            return 0;
        }
    }

    private static void warn(String message, Throwable cause) {
        Log.w(TAG, message + " (" + cause.getClass().getSimpleName() + ")");
    }
}
