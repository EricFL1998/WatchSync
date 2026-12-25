package io.github.watchsync;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.PixelCopy;
import android.view.Surface;
import android.view.SurfaceView;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Captures only Xiaomi Camera's active preview surface and streams it to one bonded watch. */
final class BluetoothCameraPreview {
    private static final int SIZE = CameraPreviewWire.SIZE;
    static final int FPS = 30;
    private static final long FRAME_PERIOD_NS = 1_000_000_000L / FPS;
    private static final long RETRY_PERIOD_MS = 1000L / FPS;
    static final int BIT_RATE = 700_000;
    static final int I_FRAME_INTERVAL_SECONDS = 2;
    static final int PRIORITY_REALTIME = 0;
    static final int LOW_LATENCY_ENABLED = 1;
    static final int WRITE_QUEUE_CAPACITY = 2;
    static final int LUMA_MAX_MIN = 16;
    static final int LUMA_BRIGHT_CHANNEL = 12;
    private static final int LUMA_GRID = 24;
    private static final long LUMA_CHECK_INTERVAL_MS = 1000L;
    private static final long DARK_BEFORE_PROBE_MS = 1500L;
    private static final long PROBE_COOLDOWN_MS = 4000L;
    private static final int PROBE_BITMAP_SIZE = 96;
    private static final int MAX_PROBE_CANDIDATES = 8;
    private static final int MAX_PACKET = 512 * 1024;
    static final int CONNECT_ATTEMPTS = 24;
    static final int MAX_SURFACE_MISSES = 20;
    static final int MAX_READ_FAILURES = 15;
    static final int MAX_ENCODER_RECOVERIES = 4;
    private final Context context;
    private final String address;
    private final Supplier<SurfaceView> source;
    private final Supplier<List<SurfaceView>> candidates;
    private final BooleanSupplier cameraActive;
    private final Consumer<String> state;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final HandlerThread thread = new HandlerThread("Watch7 camera encoder");
    private final HandlerThread samplerThread = new HandlerThread("Watch7 camera sampler");
    private final HandlerThread probeThread = new HandlerThread("Watch7 camera probe callbacks");
    private final ExecutorService probeExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Watch7 surface probe job");
        t.setDaemon(true);
        return t;
    });
    private final BlockingQueue<byte[]> writeQueue = new ArrayBlockingQueue<>(WRITE_QUEUE_CAPACITY);
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean keyRequested = new AtomicBoolean();
    private final AtomicBoolean probeRunning = new AtomicBoolean();
    private final AtomicBoolean interruptionSeen = new AtomicBoolean();
    private final AtomicInteger readFailures = new AtomicInteger();
    private final AtomicInteger droppedFrames = new AtomicInteger();
    private final Runnable startupTimeout = () -> finish("failed");
    private volatile BluetoothSocket control;
    private volatile BluetoothSocket media;
    private volatile boolean paused;
    private volatile long firstPts = -1;
    private volatile OutputStream video;
    private Handler worker;
    private Handler sampler;
    private Handler probe;
    private Thread writerThread;
    private volatile Bitmap bitmap;
    private volatile SurfaceView overrideView;
    private volatile SurfaceView lastSampledView;
    private volatile boolean useFullFrame;
    private volatile long lastProbeStartMs;
    private volatile long darkSinceMs;
    private long lastLumaCheckMs;
    private long lastDarkLogMs;
    private boolean lastLumaUsable = true;
    private SurfaceView lastLoggedView;
    private Surface encoderSurface;
    private MediaCodec encoder;
    private long lastTimestampUs;
    private long nextSampleNanos;
    private boolean awaitingKeyFrame = true;
    private int sequence;
    private byte[] parameterSets = new byte[0];
    private int surfaceMisses;
    private int encoderRecoveries;

    BluetoothCameraPreview(Context context, String address, Supplier<SurfaceView> source,
            BooleanSupplier cameraActive, Consumer<String> state) {
        this(context, address, source, cameraActive, state, null);
    }

    BluetoothCameraPreview(Context context, String address, Supplier<SurfaceView> source,
            BooleanSupplier cameraActive, Consumer<String> state,
            Supplier<List<SurfaceView>> candidates) {
        this.context = context;
        this.address = address;
        this.source = source;
        this.candidates = candidates;
        this.cameraActive = cameraActive;
        this.state = state;
    }

    static boolean shouldTerminateOnTransientCaptureError(boolean streamedOnce, boolean cameraActive,
            int consecutiveErrors, int threshold) {
        if (streamedOnce && cameraActive) return false;
        return consecutiveErrors >= threshold;
    }

    static long nextFrameTimestampUs(long firstPtsUs, long samplePtsUs, long lastTimestampUs) {
        if (firstPtsUs < 0L) return 0L;
        long delta = Math.max(1L, samplePtsUs - firstPtsUs);
        return Math.max(lastTimestampUs + 1L, delta);
    }

    static boolean bluetoothAllowed(Context context) {
        return context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    void start() {
        thread.start();
        worker = new Handler(thread.getLooper());
        samplerThread.start();
        sampler = new Handler(samplerThread.getLooper());
        probeThread.start();
        probe = new Handler(probeThread.getLooper());
        writerThread = new Thread(this::writeLoop, "Watch7 camera bt writer");
        writerThread.start();
        main.postDelayed(startupTimeout, 18_000);
        worker.post(this::prepare);
    }

    private void prepare() {
        if (closed.get()) return;
        try {
            if (bondedDevice() == null) {
                DiagnosticLog.cameraError("bluetooth_prepare", new IOException("Watch not bonded or permission unavailable"));
                finish("failed");
                return;
            }
            DiagnosticLog.camera("bluetooth_prepare", "configure encoder");
            configureEncoder(false);
            bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888);
            signal("ready");
            worker.postDelayed(this::connect, 250);
        } catch (Exception e) {
            fail(e);
        }
    }

    private void configureEncoder(boolean preferSoftware) throws IOException {
        MediaCodec next = createAvcEncoder(preferSoftware);
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, SIZE, SIZE);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
        format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SECONDS);
        format.setInteger(MediaFormat.KEY_PRIORITY, PRIORITY_REALTIME);
        format.setInteger(MediaFormat.KEY_LOW_LATENCY, LOW_LATENCY_ENABLED);
        format.setFloat(MediaFormat.KEY_OPERATING_RATE, (float) FPS);
        if (supportsCbr(next)) {
            format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
        }
        Surface nextSurface = null;
        try {
            next.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            nextSurface = next.createInputSurface();
            next.start();
            encoder = next;
            encoderSurface = nextSurface;
            parameterSets = new byte[0];
            awaitingKeyFrame = true;
            keyRequested.set(true);
        } catch (RuntimeException e) {
            if (nextSurface != null) nextSurface.release();
            try { next.release(); } catch (RuntimeException ignored) { }
            throw e;
        }
    }

    private static boolean supportsCbr(MediaCodec codec) {
        try {
            MediaCodecInfo.EncoderCapabilities capabilities = codec.getCodecInfo()
                .getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).getEncoderCapabilities();
            return capabilities != null && capabilities.isBitrateModeSupported(
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static MediaCodec createAvcEncoder(boolean preferSoftware) throws IOException {
        if (preferSoftware) {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (!info.isEncoder() || !info.isSoftwareOnly()) continue;
                for (String type : info.getSupportedTypes()) {
                    if (MediaFormat.MIMETYPE_VIDEO_AVC.equalsIgnoreCase(type)) {
                        return MediaCodec.createByCodecName(info.getName());
                    }
                }
            }
        }
        return MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
    }

    @SuppressLint("MissingPermission")
    private BluetoothDevice bondedDevice() {
        if (!bluetoothAllowed(context) || !BluetoothAdapter.checkBluetoothAddress(address)) return null;
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) return null;
        BluetoothDevice peer = adapter.getRemoteDevice(address);
        return peer.getBondState() == BluetoothDevice.BOND_BONDED ? peer : null;
    }

    private void connect() {
        if (closed.get()) return;
        try {
            BluetoothDevice peer = bondedDevice();
            if (peer == null) throw new IOException("Camera peer is no longer bonded");
            connectSocket(peer, CameraPreviewWire.CONTROL, true);
            connectSocket(peer, CameraPreviewWire.MEDIA, false);
            if (closed.get()) return;
            DiagnosticLog.camera("bluetooth_connected", "control and media sockets connected");
            video = media.getOutputStream();
            new Thread(this::readControl, "Watch7 camera control").start();
            sampleSoon(0);
        } catch (Exception e) {
            fail(e);
        }
    }

    @SuppressLint("MissingPermission")
    private void connectSocket(BluetoothDevice peer, UUID service, boolean isControl) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < CONNECT_ATTEMPTS && !closed.get(); attempt++) {
            BluetoothSocket socket = peer.createRfcommSocketToServiceRecord(service);
            if (isControl) control = socket;
            else media = socket;
            try {
                if (closed.get()) throw new IOException("Camera preview was closed");
                socket.connect();
                return;
            } catch (IOException e) {
                closeSocket(socket);
                last = e;
                if (!closed.get()) SystemClock.sleep(250);
            }
        }
        throw new IOException("Watch7 RFCOMM service unavailable", last);
    }

    private void readControl() {
        BluetoothSocket socket = control;
        try (var input = new DataInputStream(socket.getInputStream())) {
            OutputStream replies = socket.getOutputStream();
            while (!closed.get()) {
                switch (CameraPreviewWire.readControl(input)) {
                    case "KPA_" -> CameraPreviewWire.sendControl(replies, "KPAR");
                    case "PAUS" -> paused = true;
                    case "RESU" -> {
                        keyRequested.set(true);
                        paused = false;
                    }
                    case "IDR_" -> keyRequested.set(true);
                    case "EOS_" -> {
                        CameraPreviewWire.sendControl(replies, "EOSR");
                        finish("closed");
                    }
                    default -> { /* Receiver reports do not drive the encoder. */ }
                }
            }
        } catch (Exception e) {
            fail(e);
        }
    }

    private void sampleSoon(long delayMs) {
        Handler target = sampler;
        if (!closed.get() && target != null) target.postDelayed(this::sample, Math.max(0L, delayMs));
    }

    private void scheduleNextSample() {
        long now = System.nanoTime();
        nextSampleNanos = Math.max(nextSampleNanos, now - FRAME_PERIOD_NS) + FRAME_PERIOD_NS;
        sampleSoon(Math.max(0L, (nextSampleNanos - now) / 1_000_000L));
    }

    private void sample() {
        if (closed.get()) return;
        SurfaceView view = currentView();
        if (view == null || !isValidSource(view)) {
            interruptionSeen.set(true);
            if (shouldTerminateOnTransientCaptureError(firstPts >= 0L, cameraActive.getAsBoolean(),
                    ++surfaceMisses, MAX_SURFACE_MISSES)) {
                finish("closed");
            } else {
                sampleSoon(RETRY_PERIOD_MS);
            }
            return;
        }
        if (view != lastLoggedView) {
            lastLoggedView = view;
            DiagnosticLog.camera("preview_source", describeSurface(view) + " fullFrame=" + useFullFrame);
        }
        if (paused) {
            sampleSoon(RETRY_PERIOD_MS);
            return;
        }
        Rect frame = new Rect(view.getHolder().getSurfaceFrame());
        int side = Math.min(frame.width(), frame.height());
        if (side < 2) {
            interruptionSeen.set(true);
            if (shouldTerminateOnTransientCaptureError(firstPts >= 0L, cameraActive.getAsBoolean(),
                    ++surfaceMisses, MAX_SURFACE_MISSES)) {
                finish("failed");
            } else {
                sampleSoon(RETRY_PERIOD_MS);
            }
            return;
        }
        surfaceMisses = 0;
        lastSampledView = view;
        Rect crop = new Rect((frame.width() - side) / 2, (frame.height() - side) / 2,
            (frame.width() + side) / 2, (frame.height() + side) / 2);
        try {
            if (useFullFrame) {
                PixelCopy.request(view.getHolder().getSurface(), null, bitmap, this::onPixelCopy, worker);
            } else {
                PixelCopy.request(view, crop, bitmap, this::onPixelCopy, worker);
            }
        } catch (RuntimeException e) {
            interruptionSeen.set(true);
            int failures = readFailures.incrementAndGet();
            if (shouldTerminateOnTransientCaptureError(firstPts >= 0L, cameraActive.getAsBoolean(),
                    failures, MAX_READ_FAILURES)) {
                fail(e);
            } else {
                sampleSoon(RETRY_PERIOD_MS);
            }
        }
    }

    private SurfaceView currentView() {
        SurfaceView override = overrideView;
        if (override != null) {
            if (isValidSource(override)) return override;
            overrideView = null;
        }
        return source.get();
    }

    private static boolean isValidSource(SurfaceView view) {
        try {
            return view != null && view.isShown() && view.getWidth() > 0 && view.getHeight() > 0
                && view.getHolder() != null && view.getHolder().getSurface() != null
                && view.getHolder().getSurface().isValid();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    static int maxColorChannel(int color) {
        int r = (color >> 16) & 0xFF;
        int g = (color >> 8) & 0xFF;
        int b = color & 0xFF;
        return Math.max(r, Math.max(g, b));
    }

    static boolean isPreviewLumaUsable(int maxChannel, int brightSamples, int totalSamples) {
        return totalSamples > 0 && maxChannel >= LUMA_MAX_MIN && brightSamples * 50 >= totalSamples;
    }

    private record Luma(int maxChannel, int bright, int total) {
        boolean usable() { return isPreviewLumaUsable(maxChannel, bright, total); }
    }

    private static Luma measureLuma(Bitmap bmp, int grid) {
        if (bmp == null || bmp.getWidth() <= 0 || bmp.getHeight() <= 0) return new Luma(0, 0, 0);
        int w = bmp.getWidth(), h = bmp.getHeight();
        int maxChannel = 0, bright = 0, total = 0;
        for (int gy = 0; gy < grid; gy++) {
            int y = Math.min(h - 1, (int) ((gy + 0.5f) * h / grid));
            for (int gx = 0; gx < grid; gx++) {
                int x = Math.min(w - 1, (int) ((gx + 0.5f) * w / grid));
                int ch = maxColorChannel(bmp.getPixel(x, y));
                if (ch > maxChannel) maxChannel = ch;
                if (ch >= LUMA_BRIGHT_CHANNEL) bright++;
                total++;
            }
        }
        return new Luma(maxChannel, bright, total);
    }

    static String describeSurface(SurfaceView view) {
        if (view == null) return "null";
        try {
            StringBuilder sb = new StringBuilder(view.getClass().getSimpleName());
            int id = view.getId();
            if (id != -1) {
                sb.append('@');
                try { sb.append(view.getResources().getResourceEntryName(id)); }
                catch (RuntimeException ignored) { sb.append(Integer.toHexString(id)); }
            }
            sb.append('(').append(view.getWidth()).append('x').append(view.getHeight()).append(')');
            sb.append(" frame=").append(view.getHolder().getSurfaceFrame());
            android.view.ViewParent p = view.getParent();
            if (p instanceof android.view.View pv) {
                sb.append(" parentTag=").append(String.valueOf(pv.getTag()));
            }
            sb.append(" shown=").append(view.isShown());
            return sb.toString();
        } catch (RuntimeException e) {
            return "describe_error:" + e.getClass().getSimpleName();
        }
    }

    private void checkPreviewLuma(SurfaceView view) {
        try {
            long now = SystemClock.uptimeMillis();
            if (now - lastLumaCheckMs < LUMA_CHECK_INTERVAL_MS) return;
            lastLumaCheckMs = now;
            Luma luma = measureLuma(bitmap, LUMA_GRID);
            if (luma.usable()) {
                darkSinceMs = 0L;
                if (!lastLumaUsable) {
                    lastLumaUsable = true;
                    DiagnosticLog.camera("preview_luma_ok", "max=" + luma.maxChannel + " view=" + describeSurface(view));
                }
                return;
            }
            lastLumaUsable = false;
            if (darkSinceMs == 0L) darkSinceMs = now;
            if (now - lastDarkLogMs >= 2000L) {
                lastDarkLogMs = now;
                DiagnosticLog.camera("preview_dark", "max=" + luma.maxChannel + " bright=" + luma.bright
                    + "/" + luma.total + " view=" + describeSurface(view) + " fullFrame=" + useFullFrame
                    + " override=" + (overrideView != null));
            }
            if (now - darkSinceMs >= DARK_BEFORE_PROBE_MS
                    && now - lastProbeStartMs >= PROBE_COOLDOWN_MS
                    && probeRunning.compareAndSet(false, true)) {
                Handler target = probe;
                if (target != null) {
                    probeExecutor.execute(() -> runAlternateProbe(view));
                } else {
                    probeRunning.set(false);
                }
            }
        } catch (RuntimeException e) {
            Log.w("WatchSync", "Watch7 preview luma check failed", e);
        }
    }

    private void runAlternateProbe(SurfaceView blackView) {
        try {
            if (closed.get()) return;
            List<SurfaceView> list = null;
            try { list = candidates != null ? candidates.get() : null; }
            catch (RuntimeException e) { Log.w("WatchSync", "Cannot list camera surfaces", e); }
            int candidateCount = list == null ? 0 : list.size();
            DiagnosticLog.camera("probe_start", "candidates=" + candidateCount
                + " current=" + describeSurface(blackView));
            if (!useFullFrame && blackView != null && isValidSource(blackView)) {
                Luma full = probeSurfaceLuma(blackView);
                if (full != null && full.usable()) {
                    useFullFrame = true;
                    keyRequested.set(true);
                    DiagnosticLog.camera("probe_full_frame", "current surface bright with full copy, max=" + full.maxChannel);
                    return;
                }
            }
            if (list != null) {
                int tried = 0;
                for (SurfaceView candidate : list) {
                    if (closed.get() || tried >= MAX_PROBE_CANDIDATES) break;
                    if (candidate == null || candidate == blackView || candidate == overrideView) continue;
                    if (!isValidSource(candidate)) continue;
                    tried++;
                    Luma luma = probeSurfaceLuma(candidate);
                    DiagnosticLog.camera("probe_candidate", "max=" + (luma == null ? -1 : luma.maxChannel)
                        + " bright=" + (luma == null ? -1 : luma.bright) + " view=" + describeSurface(candidate));
                    if (luma != null && luma.usable()) {
                        useFullFrame = false;
                        overrideView = candidate;
                        darkSinceMs = 0L;
                        interruptionSeen.set(true);
                        keyRequested.set(true);
                        DiagnosticLog.camera("surface_switch", describeSurface(blackView) + " -> "
                            + describeSurface(candidate) + " max=" + luma.maxChannel);
                        return;
                    }
                }
            }
            DiagnosticLog.camera("probe_exhausted", "no bright alternate SurfaceView found");
        } catch (Throwable t) {
            Log.w("WatchSync", "Watch7 alternate surface probe failed", t);
            DiagnosticLog.cameraError("probe_failed", t instanceof Exception e ? e : new IOException(String.valueOf(t)));
        } finally {
            lastProbeStartMs = SystemClock.uptimeMillis();
            probeRunning.set(false);
        }
    }

    private Luma probeSurfaceLuma(SurfaceView view) {
        Handler callbackHandler = probe;
        if (callbackHandler == null) return null;
        CountDownLatch latch = new CountDownLatch(1);
        int[] status = {PixelCopy.ERROR_UNKNOWN};
        Bitmap probeBitmap = Bitmap.createBitmap(PROBE_BITMAP_SIZE, PROBE_BITMAP_SIZE, Bitmap.Config.ARGB_8888);
        try {
            PixelCopy.request(view.getHolder().getSurface(), null, probeBitmap, result -> {
                status[0] = result;
                latch.countDown();
            }, callbackHandler);
            latch.await(700, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (RuntimeException e) {
            return null;
        }
        if (status[0] != PixelCopy.SUCCESS) return new Luma(-1, -1, 0);
        return measureLuma(probeBitmap, 12);
    }

    private void onPixelCopy(int result) {
        if (closed.get()) return;
        if (result == PixelCopy.SUCCESS && !paused) {
            readFailures.set(0);
            checkPreviewLuma(lastSampledView);
            if (interruptionSeen.getAndSet(false)) keyRequested.set(true);
            try {
                if (keyRequested.getAndSet(false) || sequence == 1 || sequence == 4) {
                    Bundle request = new Bundle();
                    request.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                    encoder.setParameters(request);
                }
                Canvas canvas = encoderSurface.lockHardwareCanvas();
                try { canvas.drawBitmap(bitmap, null, new Rect(0, 0, SIZE, SIZE), null); }
                finally { encoderSurface.unlockCanvasAndPost(canvas); }
                drain();
            } catch (IOException e) {
                fail(e);
                return;
            } catch (RuntimeException e) {
                if (!closed.get() && recoverEncoder(e)) {
                    scheduleNextSample();
                    return;
                }
                fail(e);
                return;
            }
        } else if (result != PixelCopy.SUCCESS) {
            interruptionSeen.set(true);
            int failures = readFailures.incrementAndGet();
            if (failures == 1) Log.w("WatchSync", "Watch7 preview surface copy returned " + result);
            if (shouldTerminateOnTransientCaptureError(firstPts >= 0L, cameraActive.getAsBoolean(),
                    failures, MAX_READ_FAILURES)) {
                fail(new IOException("Xiaomi preview surface copy failed: " + result));
                return;
            }
        }
        scheduleNextSample();
    }

    private boolean recoverEncoder(RuntimeException cause) {
        if (encoderRecoveries >= MAX_ENCODER_RECOVERIES) return false;
        encoderRecoveries++;
        Log.w("WatchSync", "Watch7 camera encoder interrupted; recovering (" + encoderRecoveries + ")", cause);
        releaseEncoderOnly();
        try {
            configureEncoder(true);
            return true;
        } catch (Exception e) {
            Log.w("WatchSync", "Watch7 camera encoder recovery failed", e);
            return false;
        }
    }

    static byte[] prependParameterSetsIfNeeded(byte[] frame, byte[] parameterSets) {
        if (frame == null || parameterSets == null || parameterSets.length == 0) return frame;
        if (startsWithSpsNal(frame)) return frame;
        return append(parameterSets, frame);
    }

    private static boolean startsWithSpsNal(byte[] data) {
        if (data.length >= 5 && data[0] == 0 && data[1] == 0 && data[2] == 0 && data[3] == 1) {
            return (data[4] & 0x1F) == 7;
        }
        if (data.length >= 4 && data[0] == 0 && data[1] == 0 && data[2] == 1) {
            return (data[3] & 0x1F) == 7;
        }
        return false;
    }

    private void drain() throws IOException {
        var info = new MediaCodec.BufferInfo();
        boolean firstDequeue = true;
        while (!closed.get() && !paused) {
            int index = encoder.dequeueOutputBuffer(info, firstDequeue ? 10_000 : 0);
            firstDequeue = false;
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat format = encoder.getOutputFormat();
                parameterSets = append(bufferBytes(format.getByteBuffer("csd-0")), bufferBytes(format.getByteBuffer("csd-1")));
                continue;
            }
            if (index < 0) return;
            try {
                if (info.size <= 0 || info.size > MAX_PACKET) continue;
                ByteBuffer output = encoder.getOutputBuffer(index);
                if (output == null) continue;
                output.position(info.offset).limit(info.offset + info.size);
                byte[] data = bufferBytes(output);
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    if (parameterSets.length == 0) parameterSets = data;
                    continue;
                }
                boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                if (awaitingKeyFrame && !key) continue;
                if (key) data = prependParameterSetsIfNeeded(data, parameterSets);
                long timestamp = nextFrameTimestampUs(firstPts, info.presentationTimeUs, lastTimestampUs);
                if (closed.get() || paused) return;
                enqueuePacket(CameraPreviewWire.framePacket(data, key, timestamp, sequence), key);
                sequence++;
                lastTimestampUs = timestamp;
                awaitingKeyFrame = false;
                if (firstPts < 0) {
                    firstPts = info.presentationTimeUs;
                    main.removeCallbacks(startupTimeout);
                    DiagnosticLog.camera("streaming", "first encoded frame queued (30 fps)");
                    signal("streaming");
                }
            } finally {
                encoder.releaseOutputBuffer(index, false);
            }
        }
    }

    private void enqueuePacket(byte[] packet, boolean key) {
        if (writeQueue.offer(packet)) return;
        int dropped = droppedFrames.incrementAndGet();
        keyRequested.set(true);
        if (dropped == 1 || dropped % 30 == 0) {
            DiagnosticLog.camera("bt_backpressure", "writer backlog full, dropped=" + dropped + " key=" + key);
        }
    }

    private void writeLoop() {
        try {
            while (!closed.get()) {
                byte[] packet = writeQueue.poll(200, TimeUnit.MILLISECONDS);
                if (packet == null) continue;
                OutputStream out = video;
                if (out == null) continue;
                try {
                    out.write(packet);
                    out.flush();
                } catch (IOException e) {
                    fail(e);
                    return;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static byte[] bufferBytes(ByteBuffer buffer) {
        if (buffer == null) return new byte[0];
        ByteBuffer read = buffer.duplicate();
        byte[] bytes = new byte[read.remaining()];
        read.get(bytes);
        return bytes;
    }

    private static byte[] append(byte[] first, byte[] second) {
        byte[] combined = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, combined, first.length, second.length);
        return combined;
    }

    private void signal(String phase) {
        main.post(() -> {
            if (!closed.get()) state.accept(phase);
        });
    }

    void close() { finish("closed"); }

    private void fail(Exception error) {
        if (!closed.get()) {
            DiagnosticLog.cameraError("preview_failed", error);
            Log.w("WatchSync", "Watch7 camera preview failed", error);
        }
        finish("failed");
    }

    private void finish(String phase) {
        if (!closed.compareAndSet(false, true)) return;
        main.removeCallbacks(startupTimeout);
        writeQueue.clear();
        closeSocket(media);
        closeSocket(control);
        if (writerThread != null) writerThread.interrupt();
        samplerThread.quitSafely();
        probeExecutor.shutdownNow();
        probeThread.quitSafely();
        overrideView = null;
        if (worker != null) worker.post(this::releaseEncoder);
        else releaseEncoder();
        main.post(() -> state.accept(phase));
    }

    private void releaseEncoderOnly() {
        try {
            if (encoder != null) {
                try { encoder.stop(); } catch (IllegalStateException ignored) { }
                try { encoder.release(); } catch (RuntimeException ignored) { }
                encoder = null;
            }
        } finally {
            if (encoderSurface != null) {
                encoderSurface.release();
                encoderSurface = null;
            }
        }
    }

    private void releaseEncoder() {
        try {
            releaseEncoderOnly();
        } finally {
            thread.quitSafely();
        }
    }

    boolean canCapture() { return !closed.get() && !paused; }

    private static void closeSocket(BluetoothSocket socket) {
        if (socket == null) return;
        try { socket.close(); } catch (IOException ignored) { }
    }
}
