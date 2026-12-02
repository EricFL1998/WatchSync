package io.github.watchsync;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.PowerManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.view.KeyEvent;
import android.view.SurfaceView;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

final class CameraShutterBridge {
    private static final int PHOTO_MODE = 163;
    private static final long MIN_SHUTTER_INTERVAL_NS = 750_000_000L;
    private final Context app;
    private final SharedPreferences prefs;
    private final Method currentModule;
    private final Class<?> photoModule;
    private final Method moduleIndex;
    private final Method keyDown;
    private final Field previewParent;
    private final Field gpuPreview;
    private final Field directPreview;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable retryPreview = () -> WatchModule.safely("wait for Xiaomi Camera preview", this::updatePreview);
    private WeakReference<Activity> focusedCamera = new WeakReference<>(null);
    private long focusedSince;
    private long lastShutterAttempt;
    private boolean observerRegistered;
    private BluetoothCameraPreview preview;
    private long previewToken;
    private boolean streaming;
    private Object pendingPhotoModule;
    private long pendingPhotoDeadline;

    static void install(WatchModule owner, ClassLoader loader, Context app, SharedPreferences prefs)
            throws Exception {
        Class<?> camera = Reflect.type(loader, "com.android.camera.Camera");
        var bridge = new CameraShutterBridge(loader, camera, app, prefs);
        owner.hook(Reflect.method(camera, "onWindowFocusChanged", boolean.class)).intercept(chain -> {
            Object result = chain.proceed();
            WatchModule.safely("track Xiaomi Camera focus", () ->
                bridge.onFocus((Activity) chain.getThisObject(), (Boolean) chain.getArg(0)));
            return result;
        });
        WatchModule.safely("Xiaomi Camera photo result", () ->
            owner.hook(Reflect.method(bridge.photoModule, "onPictureTakenFinished",
                boolean.class, long.class, int.class)).intercept(chain -> {
                Object result = chain.proceed();
                Object module = chain.getThisObject();
                boolean success = (Boolean) chain.getArg(0);
                bridge.main.post(() -> WatchModule.safely("report Xiaomi Camera photo", () ->
                    bridge.photoFinished(module, success)));
                return result;
            }));
    }

    private CameraShutterBridge(ClassLoader loader, Class<?> camera, Context app, SharedPreferences prefs)
            throws Exception {
        this.app = app;
        this.prefs = prefs;
        currentModule = Reflect.method(camera, "g2");
        photoModule = Reflect.type(loader, "com.android.camera.module.Camera2Module");
        moduleIndex = Reflect.method(photoModule, "getModuleIndex");
        keyDown = Reflect.method(photoModule, "onKeyDown", int.class, KeyEvent.class);
        previewParent = Reflect.field(camera, "w0");
        gpuPreview = Reflect.field(camera, "x0");
        directPreview = Reflect.field(camera, "y0");
    }

    private void onFocus(Activity camera, boolean hasFocus) {
        if (!hasFocus) {
            if (focusedCamera.get() == camera) {
                focusedCamera.clear();
                closePreview();
            }
            return;
        }
        focusedCamera = new WeakReference<>(camera);
        focusedSince = SystemClock.elapsedRealtimeNanos();
        if (!observerRegistered && (Config.enabled(prefs, Config.CAMERA_SHUTTER, false)
                || Config.enabled(prefs, Config.CAMERA_PREVIEW, false))) {
            var observer = ClockBridge.observe(() ->
                WatchModule.safely("process Xiaomi Camera command", () -> {
                    updatePreview();
                    takeShutter();
                }));
            app.getContentResolver().registerContentObserver(SyncProvider.CAMERA_EVENT, false, observer);
            observerRegistered = true;
        }
        if (observerRegistered && Config.enabled(prefs, Config.CAMERA_PREVIEW, false)) retryPreview.run();
        if (observerRegistered) WatchModule.safely("check pending Xiaomi Camera shutter", this::takeShutter);
    }

    private void takeShutter() throws Exception {
        var command = SyncProvider.call(app, "camera_take_shutter", null, null);
        if (command == null || command.getLong("issued") <= 0) return;
        long session = command.getLong("session");
        boolean previewStreaming = session > 0 && previewToken == session && streaming
            && Config.enabled(prefs, Config.CAMERA_PREVIEW, false);
        if (session > 0 && !previewStreaming) {
            reportCapture(session, false);
            return;
        }
        if (session == 0 && !Config.enabled(prefs, Config.CAMERA_SHUTTER, false)) return;
        Activity camera = focusedCamera.get();
        long now = SystemClock.elapsedRealtimeNanos();
        if (camera == null || !canUseCameraNow(app) || !camera.hasWindowFocus() || camera.isFinishing() || camera.isDestroyed()
                || !CameraProbe.freshShutter(command.getLong("issued"), focusedSince, now)
                || now - lastShutterAttempt < MIN_SHUTTER_INTERVAL_NS) {
            reportCapture(session, false);
            return;
        }

        Object module;
        try {
            module = activePhotoModule();
            if (module == null || (previewStreaming && (preview == null || !preview.canCapture()
                    || pendingPhotoModule != null
                    || Boolean.TRUE.equals(Reflect.invoke(module, "isDoingAction", new Class<?>[0]))))) {
                reportCapture(session, false);
                return;
            }
        } catch (Exception e) {
            reportCapture(session, false);
            throw e;
        }
        lastShutterAttempt = now;
        if (previewStreaming) {
            pendingPhotoModule = module;
            pendingPhotoDeadline = now + 8_000_000_000L;
            long request = pendingPhotoDeadline;
            main.postDelayed(() -> {
                if (pendingPhotoDeadline == request) {
                    WatchModule.safely("time out Watch7 camera capture", () -> photoFinished(module, false));
                }
            }, 8000);
        }
        // This build handles ENTER as a single still-photo shutter and applies its normal capture guards.
        try {
            if (!Boolean.TRUE.equals(keyDown.invoke(module, KeyEvent.KEYCODE_ENTER,
                    new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))) && previewStreaming) {
                photoFinished(module, false);
            }
        } catch (Exception e) {
            if (previewStreaming) photoFinished(module, false);
            throw e;
        }
    }

    private Object activePhotoModule() throws Exception {
        Activity camera = focusedCamera.get();
        if (camera == null || !camera.hasWindowFocus() || !canUseCameraNow(camera)
                || camera.isFinishing() || camera.isDestroyed()) return null;
        Intent launch = camera.getIntent();
        String action = launch == null ? null : launch.getAction();
        if (!Intent.ACTION_MAIN.equals(action) && !MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA.equals(action)) return null;
        Object module = currentModule.invoke(camera);
        if (!photoModule.isInstance(module) || (Integer) moduleIndex.invoke(module) != PHOTO_MODE) return null;
        return module;
    }

    private SurfaceView previewSource() throws Exception {
        if (!Config.enabled(prefs, Config.CAMERA_PREVIEW, false) || !BluetoothCameraPreview.bluetoothAllowed(app)
                || activePhotoModule() == null) return null;
        Activity camera = focusedCamera.get();
        Object parent = previewParent.get(camera);
        if (!(parent instanceof android.view.View view)) return null;
        Field selected = Boolean.TRUE.equals(view.getTag()) ? directPreview : gpuPreview;
        Object surface = selected.get(camera);
        if (!(surface instanceof SurfaceView previewView) || previewView.getParent() != view
                || !previewView.isShown() || !previewView.getHolder().getSurface().isValid()) return null;
        return previewView;
    }

    private void updatePreview() throws Exception {
        main.removeCallbacks(retryPreview);
        if (!Config.enabled(prefs, Config.CAMERA_PREVIEW, false)) {
            closePreview();
            return;
        }
        Bundle request = SyncProvider.call(app, "camera_preview_request", null, null);
        long token = request == null ? 0 : request.getLong("session");
        if (token == previewToken) return;
        closePreview();
        if (token == 0 || !BluetoothCameraPreview.bluetoothAllowed(app)) return;
        long age = SystemClock.elapsedRealtime() - request.getLong("received");
        if (age < 0 || age > 10_000) return;
        if (focusedCamera.get() == null) return;
        if (previewSource() == null) {
            main.postDelayed(retryPreview, 140);
            return;
        }
        previewToken = token;
        reportPreview(token, "starting");
        preview = new BluetoothCameraPreview(app, request.getString("address"), () -> {
            try { return previewSource(); }
            catch (Exception e) { return null; }
        }, phase -> WatchModule.safely("report Watch7 camera preview", () -> reportPreview(token, phase)));
        preview.start();
    }

    private void reportPreview(long token, String phase) throws Exception {
        if (token != previewToken) return;
        streaming = "streaming".equals(phase);
        if ("closed".equals(phase) || "failed".equals(phase)) {
            preview = null;
            pendingPhotoModule = null;
        }
        Bundle result = new Bundle();
        result.putLong("session", token);
        result.putString("phase", phase);
        WatchModule.safely("read current camera lens", () -> {
            Object module = activePhotoModule();
            if (module != null) {
                Object manager = Reflect.invoke(module, "getCameraManager", new Class<?>[0]);
                result.putBoolean("front", (Boolean) Reflect.invoke(manager, "b0", new Class<?>[0]));
            }
        });
        SyncProvider.call(app, "camera_preview_report", null, result);
    }

    private void photoFinished(Object module, boolean success) {
        if (pendingPhotoModule != module || !streaming) return;
        pendingPhotoModule = null;
        pendingPhotoDeadline = 0;
        reportCapture(previewToken, success);
    }

    private void reportCapture(long session, boolean success) {
        if (session == 0) return;
        Bundle result = new Bundle();
        result.putLong("session", session);
        result.putBoolean("capture", success);
        SyncProvider.call(app, "camera_preview_report", null, result);
    }

    private void closePreview() {
        main.removeCallbacks(retryPreview);
        streaming = false;
        pendingPhotoModule = null;
        pendingPhotoDeadline = 0;
        if (preview != null) {
            preview.close();
            preview = null;
        }
    }

    static boolean canUseCameraNow(Context context) {
        KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
        PowerManager power = context.getSystemService(PowerManager.class);
        return keyguard != null && !keyguard.isKeyguardLocked() && !keyguard.isDeviceLocked()
            && power != null && power.isInteractive();
    }
}
