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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

final class CameraShutterBridge {
    static final String EXTRA_WATCH_SESSION = BuildConfig.APPLICATION_ID + ".camera_session";
    private static final int PHOTO_MODE = 163;
    private static final long MIN_SHUTTER_INTERVAL_NS = 750_000_000L;
    private final Context app;
    private final SharedPreferences prefs;
    private final CameraModuleAccess moduleAccess;
    private volatile Object currentModule;
    private final Class<?> photoModule;
    private final Method moduleIndex;
    private final Method keyDown;
    private final Field previewParent;
    private final Field gpuPreview;
    private final Field directPreview;
    private final Handler main = new Handler(Looper.getMainLooper());
    private WeakReference<Activity> focusedCamera = new WeakReference<>(null);
    private WeakReference<Activity> watchOpenedCamera = new WeakReference<>(null);
    private long watchOpenedSession;
    private boolean cameraResumed;
    private final Runnable retryPreview = () -> WatchModule.safely("wait for Xiaomi Camera preview", this::updatePreview);
    private final Runnable delayedClosePreview = () -> WatchModule.safely("close Xiaomi Camera preview after pause", () -> {
        if (!cameraResumed) closePreview();
    });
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
            if (camera.isInstance(chain.getThisObject())) {
                WatchModule.safely("track Xiaomi Camera focus", () ->
                    bridge.onFocus((Activity) chain.getThisObject(), (Boolean) chain.getArg(0)));
            }
            return result;
        });
        WatchModule.safely("track a camera opened by the watch", () -> {
            owner.hook(Reflect.method(camera, "onCreate", Bundle.class)).intercept(chain -> {
                if (camera.isInstance(chain.getThisObject())) {
                    Activity activity = (Activity) chain.getThisObject();
                    bridge.recordCameraLaunch(activity, activity.getIntent(), false);
                }
                return chain.proceed();
            });
            owner.hook(Reflect.method(camera, "onNewIntent", Intent.class)).intercept(chain -> {
                if (camera.isInstance(chain.getThisObject())) {
                    Activity activity = (Activity) chain.getThisObject();
                    boolean alreadyResumed = bridge.cameraResumed && bridge.focusedCamera.get() == activity;
                    bridge.recordCameraLaunch(activity, (Intent) chain.getArg(0), alreadyResumed);
                }
                return chain.proceed();
            });
        });
        WatchModule.safely("track Xiaomi Camera lifecycle", () -> {
            owner.hook(Reflect.method(camera, "onResume")).intercept(chain -> {
                Object result = chain.proceed();
                if (camera.isInstance(chain.getThisObject())) {
                    WatchModule.safely("track Xiaomi Camera resume", () ->
                        bridge.onResume((Activity) chain.getThisObject()));
                }
                return result;
            });
            owner.hook(Reflect.method(camera, "onPause")).intercept(chain -> {
                if (camera.isInstance(chain.getThisObject())) {
                    WatchModule.safely("track Xiaomi Camera pause", () ->
                        bridge.onPause((Activity) chain.getThisObject()));
                }
                return chain.proceed();
            });
            owner.hook(Reflect.method(camera, "onStop")).intercept(chain -> {
                if (camera.isInstance(chain.getThisObject())) {
                    WatchModule.safely("track Xiaomi Camera stop", () ->
                        bridge.onStop((Activity) chain.getThisObject()));
                }
                return chain.proceed();
            });
            owner.hook(Reflect.method(camera, "onDestroy")).intercept(chain -> {
                if (camera.isInstance(chain.getThisObject())) {
                    WatchModule.safely("track Xiaomi Camera destroy", () ->
                        bridge.onStop((Activity) chain.getThisObject()));
                }
                return chain.proceed();
            });
        });
        WatchModule.safely("capture the active Xiaomi Camera module", () ->
            owner.hook(Reflect.method(bridge.photoModule, "onCameraOpened")).intercept(chain -> {
                bridge.currentModule = chain.getThisObject();
                return chain.proceed();
            }));
        WatchModule.safely("release the active Xiaomi Camera module", () ->
            owner.hook(Reflect.method(bridge.photoModule, "onActionStop")).intercept(chain -> {
                if (bridge.currentModule == chain.getThisObject()) bridge.currentModule = null;
                return chain.proceed();
            }));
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
        moduleAccess = new CameraModuleAccess(camera);
        DiagnosticLog.camera("camera_module", moduleAccess.usesLegacy() ? "legacy g2"
            : moduleAccess.available() ? "ms/o" : "module capture");
        photoModule = Reflect.type(loader, "com.android.camera.module.Camera2Module");
        moduleIndex = optional(photoModule, "getModuleIndex");
        keyDown = Reflect.method(photoModule, "onKeyDown", int.class, KeyEvent.class);
        previewParent = optionalField(camera, "w0");
        gpuPreview = optionalField(camera, "x0");
        directPreview = optionalField(camera, "y0");
    }

    static long resolveWatchOpenedSession(long currentSession, boolean sameWatchCamera,
            long intentSession, boolean alreadyResumed) {
        if (intentSession == 0L) {
            return sameWatchCamera ? 0L : currentSession;
        }
        if (sameWatchCamera || !alreadyResumed) {
            return intentSession;
        }
        return currentSession;
    }

    private void recordCameraLaunch(Activity camera, Intent intent, boolean alreadyResumed) {
        long session = intent == null ? 0L : intent.getLongExtra(EXTRA_WATCH_SESSION, 0L);
        if (session != 0L) DiagnosticLog.camera("camera_launch", "watch-linked camera intent");
        boolean sameWatchCamera = watchOpenedCamera.get() == camera;
        long resolved = resolveWatchOpenedSession(watchOpenedSession, sameWatchCamera, session, alreadyResumed);
        if (resolved == 0L) {
            if (sameWatchCamera) {
                watchOpenedCamera.clear();
                watchOpenedSession = 0L;
            }
        } else if (resolved != watchOpenedSession || !sameWatchCamera) {
            watchOpenedCamera = new WeakReference<>(camera);
            watchOpenedSession = resolved;
        }
    }

    private void onResume(Activity camera) {
        main.removeCallbacks(delayedClosePreview);
        focusedCamera = new WeakReference<>(camera);
        cameraResumed = true;
        if (focusedSince == 0L) focusedSince = SystemClock.elapsedRealtimeNanos();
        ensureObserverAndStart();
    }

    private void onPause(Activity camera) {
        if (focusedCamera.get() != camera) return;
        cameraResumed = false;
        main.removeCallbacks(delayedClosePreview);
        main.postDelayed(delayedClosePreview, 600);
    }

    private void onStop(Activity camera) {
        if (watchOpenedCamera.get() == camera) {
            watchOpenedCamera.clear();
            watchOpenedSession = 0L;
        }
        if (focusedCamera.get() != camera) return;
        cameraResumed = false;
        main.removeCallbacks(delayedClosePreview);
        focusedCamera.clear();
        previewToken = 0L;
        closePreview();
    }

    private void onFocus(Activity camera, boolean hasFocus) {
        if (!hasFocus) {
            // Do not tear down Bluetooth preview on transient focus loss (toasts, HUD, camera overlays).
            // Preview stops cleanly on onPause (after a brief grace period) or onStop/onDestroy.
            return;
        }
        main.removeCallbacks(delayedClosePreview);
        focusedCamera = new WeakReference<>(camera);
        cameraResumed = true;
        focusedSince = SystemClock.elapsedRealtimeNanos();
        ensureObserverAndStart();
    }

    private void ensureObserverAndStart() {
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
            module = activePhotoModule(true);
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

    private Object activePhotoModule(boolean requireWindowFocus) throws Exception {
        Activity camera = focusedCamera.get();
        if (camera == null || !cameraResumed || (requireWindowFocus && !camera.hasWindowFocus())
                || !canUseCameraNow(camera) || camera.isFinishing() || camera.isDestroyed()) return null;
        Intent launch = camera.getIntent();
        String action = launch == null ? null : launch.getAction();
        if (!Intent.ACTION_MAIN.equals(action) && !MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA.equals(action)) return null;
        Object module = currentModule;
        if (!photoModule.isInstance(module)) module = moduleAccess.get(camera);
        if (!photoModule.isInstance(module)) return null;
        if (moduleIndex != null && (Integer) moduleIndex.invoke(module) != PHOTO_MODE) return null;
        return module;
    }

    private boolean isCameraForegroundActive() {
        Activity camera = focusedCamera.get();
        return cameraResumed && camera != null && !camera.isFinishing() && !camera.isDestroyed()
            && canUseCameraNow(app);
    }

    private SurfaceView previewSource() throws Exception {
        if (!Config.enabled(prefs, Config.CAMERA_PREVIEW, false) || !BluetoothCameraPreview.bluetoothAllowed(app)
                || activePhotoModule(false) == null) return null;
        Activity camera = focusedCamera.get();
        Object found = previewParent == null ? camera.findViewById(android.R.id.content) : previewParent.get(camera);
        if (!(found instanceof android.view.View view)) return null;
        boolean preferDirect = Boolean.TRUE.equals(view.getTag());
        SurfaceView primary = validPreviewSurface(camera, view, preferDirect ? directPreview : gpuPreview);
        if (primary != null) return primary;
        SurfaceView secondary = validPreviewSurface(camera, view, preferDirect ? gpuPreview : directPreview);
        if (secondary != null) return secondary;
        return view instanceof android.view.ViewGroup group ? findPreviewSurface(group) : null;
    }

    private static SurfaceView validPreviewSurface(Activity camera, android.view.View parent, Field field)
            throws Exception {
        if (field == null) return null;
        Object surface = field.get(camera);
        if (!(surface instanceof SurfaceView previewView) || previewView.getParent() != parent
                || !previewView.isShown() || !previewView.getHolder().getSurface().isValid()) return null;
        return previewView;
    }

    private static SurfaceView findPreviewSurface(android.view.ViewGroup group) {
        for (int i = 0; i < group.getChildCount(); i++) {
            android.view.View child = group.getChildAt(i);
            if (child instanceof SurfaceView view && view.isShown() && view.getWidth() > 0 && view.getHeight() > 0
                    && view.getHolder().getSurface().isValid()) return view;
            if (child instanceof android.view.ViewGroup nested) {
                SurfaceView found = findPreviewSurface(nested);
                if (found != null) return found;
            }
        }
        return null;
    }

    static long areaOf(int width, int height) {
        return width > 0 && height > 0 ? (long) width * height : 0L;
    }

    private List<SurfaceView> previewCandidates() {
        List<SurfaceView> empty = new ArrayList<>();
        Activity camera = focusedCamera.get();
        if (camera == null || camera.isFinishing() || camera.isDestroyed()) return empty;
        List<SurfaceView> holder = new ArrayList<>();
        CountDownLatch latch = new CountDownLatch(1);
        main.post(() -> {
            try {
                android.view.View root = camera.getWindow().getDecorView();
                List<SurfaceView> found = new ArrayList<>();
                int[] textures = new int[1];
                collectSurfacesOnUi(root, found, textures);
                found.sort((a, b) -> Long.compare(
                    areaOf(b.getWidth(), b.getHeight()), areaOf(a.getWidth(), a.getHeight())));
                holder.addAll(found);
                StringBuilder summary = new StringBuilder("textureViews=").append(textures[0])
                    .append(" surfaces=").append(found.size());
                for (int i = 0; i < Math.min(8, found.size()); i++) {
                    summary.append(" ; ").append(BluetoothCameraPreview.describeSurface(found.get(i)));
                }
                DiagnosticLog.camera("surface_inventory", summary.toString());
            } catch (RuntimeException e) {
                DiagnosticLog.cameraError("surface_inventory", e);
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(800, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return new ArrayList<>(holder);
    }

    private static void collectSurfacesOnUi(android.view.View view, List<SurfaceView> found, int[] textures) {
        if (view instanceof android.view.TextureView) textures[0]++;
        if (view instanceof SurfaceView surface && surface.isShown()
                && surface.getWidth() > 0 && surface.getHeight() > 0
                && surface.getHolder() != null && surface.getHolder().getSurface() != null
                && surface.getHolder().getSurface().isValid()) {
            found.add(surface);
        }
        if (view instanceof android.view.ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                android.view.View child = group.getChildAt(i);
                if (child != null) collectSurfacesOnUi(child, found, textures);
            }
        }
    }

    private static Method optional(Class<?> type, String name) {
        try {
            return Reflect.method(type, name);
        } catch (NoSuchMethodException unavailable) {
            return null;
        }
    }

    private static Field optionalField(Class<?> type, String name) {
        try {
            return Reflect.field(type, name);
        } catch (NoSuchFieldException unavailable) {
            return null;
        }
    }

    static boolean isWatchCameraClose(long openedSession, long closedSession) {
        return openedSession > 0L && openedSession == closedSession;
    }

    private void updatePreview() throws Exception {
        main.removeCallbacks(retryPreview);
        if (!Config.enabled(prefs, Config.CAMERA_PREVIEW, false) && watchOpenedSession == 0L) {
            closePreview();
            return;
        }
        Bundle request = SyncProvider.call(app, "camera_preview_request", null, null);
        if (request != null && isWatchCameraClose(watchOpenedSession, request.getLong("closed_session"))) {
            DiagnosticLog.camera("camera_close", "closing watch-linked camera");
            Activity camera = watchOpenedCamera.get();
            watchOpenedCamera.clear();
            watchOpenedSession = 0L;
            if (camera != null && !camera.isFinishing() && !camera.isDestroyed()) camera.finish();
        }
        long token = request == null ? 0 : request.getLong("session");
        if (token == previewToken) return;
        closePreview();
        if (token == 0) {
            previewToken = 0L;
            return;
        }
        if (!Config.enabled(prefs, Config.CAMERA_PREVIEW, false)
                || !BluetoothCameraPreview.bluetoothAllowed(app)) return;
        long age = SystemClock.elapsedRealtime() - request.getLong("received");
        if (age < 0 || age > 20_000) return;
        Activity active = focusedCamera.get();
        if (active == null || !cameraResumed) return;
        if (previewSource() == null) {
            main.postDelayed(retryPreview, 140);
            return;
        }
        if (watchOpenedSession > 0L && watchOpenedCamera.get() == active) {
            watchOpenedSession = token;
        }
        previewToken = token;
        reportPreview(token, "starting");
        preview = new BluetoothCameraPreview(app, request.getString("address"), () -> {
            try { return previewSource(); }
            catch (Exception e) { return null; }
        }, this::isCameraForegroundActive,
            phase -> WatchModule.safely("report Watch7 camera preview", () -> reportPreview(token, phase)),
            this::previewCandidates);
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
            Object module = activePhotoModule(false);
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
