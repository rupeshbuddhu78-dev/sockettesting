package com.example.childapp;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.graphics.ColorSpace;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Display;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Owns the AccessibilityService.takeScreenshot() stream for one device. */
public final class ScreenStreamManager {
    public static final String STATUS_STARTING = "SCREEN_STREAM_STARTING";
    public static final String STATUS_ACTIVE = "SCREEN_STREAM_ACTIVE";
    public static final String STATUS_UNAVAILABLE = "SCREENSHOT_UNAVAILABLE";
    public static final String STATUS_INTERVAL_LIMIT = "SCREENSHOT_INTERVAL_LIMIT";
    public static final String STATUS_NO_ACCESS = "NO_ACCESSIBILITY_ACCESS";
    public static final String STATUS_SECURE_WINDOW = "SECURE_WINDOW";
    public static final String STATUS_STOPPED = "SCREEN_STREAM_STOPPED";

    private static final String TAG = "ScreenStream";
    private static final String PREFS = "AppPrefs";
    private static final String PREF_ENABLED = "screen_stream_enabled";
    // ── Adaptive stream quality (2 steps: start low, ramp up) ──
    // FPS: starts at 3, ramps toward 6 while frames keep succeeding.
    // Picture: starts at STANDARD (720 long edge) and switches to HD
    // (1080 long edge, richer JPEG) after the stream proves stable.
    private static final int MIN_FPS = 2;
    private static final int START_FPS = 3;
    private static final int PREFERRED_FPS = 5;
    private static final int MAX_FPS = 6;
    private static final long MIN_SAFE_INTERVAL_MS = 160L;
    private static final long MIN_EXTRA_PACING_MS = 0L;
    private static final long MAX_EXTRA_PACING_MS = 600L;
    private static final int SUCCESS_SAMPLES_BEFORE_INCREASE = 25;
    private static final int SUCCESS_SAMPLES_BEFORE_HD = 40;

    private final MyAccessibilityService service;
    private final ScheduledExecutorService captureExecutor = Executors.newSingleThreadScheduledExecutor();
    private final java.util.concurrent.ExecutorService encodeExecutor = Executors.newSingleThreadExecutor();
    private static final AtomicBoolean SCREENSHOT_SLOT = new AtomicBoolean(false);

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean requestInFlight = new AtomicBoolean(false);
    private final AtomicBoolean frameTransmitting = new AtomicBoolean(false);
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile ScheduledFuture<?> nextRequest;
    private volatile long sessionGeneration;
    private volatile int requestedFrames;
    private volatile int successfulFrames;
    private volatile int failedFrames;
    private volatile int currentFps = START_FPS;
    private volatile long statsWindowStartMs;
    /** Timestamps of recent successful frames for honest rolling FPS. */
    private final java.util.ArrayDeque<Long> recentSuccessTimes = new java.util.ArrayDeque<>();
    private static final long FPS_WINDOW_MS = 3000L;
    private volatile long lastCaptureTimestampMs;
    private volatile long lastSuccessTimestampMs;
    private final Runnable healthWatchdog = this::checkStreamHealth;
    private volatile int consecutiveSuccesses;
    private volatile String lastStatus = STATUS_STOPPED;
    private volatile long lastIntervalLogMs;
    private volatile long extraPacingMs = MIN_EXTRA_PACING_MS;

    public ScreenStreamManager(MyAccessibilityService service) {
        this.service = service;
    }

    public synchronized void startScreenStreaming() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            publishStatus(STATUS_UNAVAILABLE, "takeScreenshot requires Android 11 or newer");
            return;
        }
        if (!hasScreenshotCapability()) {
            publishStatus(STATUS_NO_ACCESS, "Accessibility screenshot capability is unavailable");
            return;
        }
        // If already running (stuck / parent re-pressed Connect), hard-restart so
        // freeze recovery and second start_screen always work on MIUI / Android 15-16.
        if (running.get()) {
            Log.w(TAG, "startScreenStreaming while already running — force restart");
            stopInternal(false, false);
        }
        if (!running.compareAndSet(false, true)) return;
        sessionGeneration++;
        SCREENSHOT_SLOT.set(false);
        requestInFlight.set(false);

        service.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
                .edit().putBoolean(PREF_ENABLED, true).apply();
        currentFps = START_FPS;
        requestedFrames = 0;
        successfulFrames = 0;
        failedFrames = 0;
        consecutiveSuccesses = 0;
        // Every session starts at the light STANDARD step, then ramps to HD once stable.
        hdPromoted = false;
        ScreenFrameEncoder.setQualityLevel(ScreenFrameEncoder.LEVEL_STANDARD);
        extraPacingMs = MIN_EXTRA_PACING_MS;
        statsWindowStartMs = System.currentTimeMillis();
        recentSuccessTimes.clear();
        lastStatus = STATUS_STARTING;

        ScreenShareService.ensureRunning(service);
        publishStatus(STATUS_STARTING, "Accessibility screenshot stream is starting");
        lastSuccessTimestampMs = System.currentTimeMillis();
        mainHandler.removeCallbacks(healthWatchdog);
        mainHandler.postDelayed(healthWatchdog, 2500L);
        scheduleNext(0L);
    }

    public synchronized void stopScreenStreaming() {
        stopInternal(true, true);
    }

    /** Stops capture during a service interruption; a fresh Start command is required. */
    public synchronized void stopForServiceDisconnect() {
        stopInternal(true, false);
    }

    public boolean isScreenStreaming() {
        return running.get();
    }

    public synchronized void release() {
        stopInternal(true, false);
        captureExecutor.shutdownNow();
        encodeExecutor.shutdownNow();
        mainHandler.removeCallbacksAndMessages(null);
    }

    public boolean wasEnabledBeforeDisconnect() {
        return service.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
                .getBoolean(PREF_ENABLED, false);
    }

    private void stopInternal(boolean clearPreference, boolean publish) {
        running.set(false);
        sessionGeneration++;
        requestInFlight.set(false);
        mainHandler.removeCallbacks(healthWatchdog);
        ScheduledFuture<?> pending = nextRequest;
        if (pending != null) pending.cancel(false);
        nextRequest = null;
        if (clearPreference) {
            service.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
                    .edit().putBoolean(PREF_ENABLED, false).apply();
        }
        if (publish) publishStatus(STATUS_STOPPED, "Accessibility screenshot stream stopped");
    }

    private boolean hasScreenshotCapability() {
        try {
            AccessibilityServiceInfo info = service.getServiceInfo();
            return info != null && (info.getCapabilities() & AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT) != 0;
        } catch (Exception e) {
            Log.e(TAG, "Capability check failed", e);
            return false;
        }
    }

    private void scheduleNext(long delayMs) {
        if (!running.get() || requestInFlight.get()) return;
        ScheduledFuture<?> previous = nextRequest;
        if (previous != null && !previous.isDone()) previous.cancel(false);
        nextRequest = captureExecutor.schedule(this::requestScreenshot, Math.max(0L, delayMs), TimeUnit.MILLISECONDS);
    }

    private void requestScreenshot() {
        if (!running.get() || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;
        if (!hasScreenshotCapability()) {
            requestInFlight.set(false);
            publishStatus(STATUS_NO_ACCESS, "Accessibility screenshot capability is unavailable");
            scheduleNext(1000L);
            return;
        }
        // ── FRAME DROP: If previous frame is still transmitting, skip this capture ──
        // Prevents buffer buildup during network congestion
        if (frameTransmitting.get()) {
            if (running.get()) {
                Log.d(TAG, "Drop capture — previous frame still transmitting");
                scheduleNext(getIntervalMs());
            }
            return;
        }
        if (!requestInFlight.compareAndSet(false, true)) return;
        if (!tryAcquireScreenshotSlot()) {
            requestInFlight.set(false);
            if (running.get()) scheduleNext(getIntervalMs());
            return;
        }

        final long callbackGeneration = sessionGeneration;
        requestedFrames++;
        lastCaptureTimestampMs = System.currentTimeMillis();
        Log.d(TAG, "takeScreenshot requested");
        try {
            service.takeScreenshot(Display.DEFAULT_DISPLAY, captureExecutor, new AccessibilityService.TakeScreenshotCallback() {
                @Override
                public void onSuccess(AccessibilityService.ScreenshotResult result) {
                    final long frameTimestamp = System.currentTimeMillis();
                    if (!running.get() || callbackGeneration != sessionGeneration) {
                        closeResultBuffer(result);
                        requestInFlight.set(false);
                        releaseScreenshotSlot();
                        return;
                    }
                    final HardwareBuffer hardwareBuffer;
                    final ColorSpace colorSpace;
                    try {
                        hardwareBuffer = result.getHardwareBuffer();
                        colorSpace = result.getColorSpace();
                    } catch (Exception e) {
                        requestInFlight.set(false);
                        onFailureInternal(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR, e.getMessage());
                        releaseScreenshotSlot();
                        if (running.get() && callbackGeneration == sessionGeneration) scheduleNext(getIntervalMs());
                        return;
                    }
                    if (hardwareBuffer == null) {
                        requestInFlight.set(false);
                        onFailureInternal(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR, "HardwareBuffer is null");
                        releaseScreenshotSlot();
                        if (running.get() && callbackGeneration == sessionGeneration) scheduleNext(getIntervalMs());
                        return;
                    }

                    // MIUI/Android 15 freeze fix: copy ARGB immediately, close buffer, free
                    // the screenshot slot, schedule next capture, THEN JPEG-encode async.
                    // Full JPEG in the callback blocked the next frame and caused freezes.
                    android.graphics.Bitmap argbCopy = null;
                    try {
                        argbCopy = ScreenFrameEncoder.copyArgb(hardwareBuffer, colorSpace);
                    } catch (Exception e) {
                        Log.e(TAG, "ARGB copy failed", e);
                        failedFrames++;
                    } finally {
                        try { hardwareBuffer.close(); } catch (Exception ignored) {}
                        requestInFlight.set(false);
                        releaseScreenshotSlot();
                        if (running.get() && callbackGeneration == sessionGeneration) {
                            scheduleNext(getIntervalMs());
                        }
                    }
                    if (argbCopy == null) return;
                    final android.graphics.Bitmap toEncode = argbCopy;
                    encodeExecutor.execute(() -> processCopiedFrame(toEncode, frameTimestamp, callbackGeneration));
                }

                @Override
                public void onFailure(int errorCode) {
                    requestInFlight.set(false);
                    releaseScreenshotSlot();
                    if (callbackGeneration != sessionGeneration || !running.get()) return;
                    onFailureInternal(errorCode, null);
                    scheduleNext(getIntervalMs());
                }
            });
        } catch (Exception e) {
            requestInFlight.set(false);
            releaseScreenshotSlot();
            Log.e(TAG, "takeScreenshot request crashed", e);
            onFailureInternal(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR, e.getMessage());
            if (running.get()) scheduleNext(getIntervalMs());
        }
    }

    private void processCopiedFrame(android.graphics.Bitmap argb, long timestampMs, long callbackGeneration) {
        try {
            if (!running.get() || callbackGeneration != sessionGeneration) {
                if (argb != null && !argb.isRecycled()) argb.recycle();
                return;
            }
            ScreenFrameEncoder.EncodedFrame frame = ScreenFrameEncoder.encodeArgb(argb);
            // ── STABILITY FIX: argb is recycled inside encodeArgb's finally block ──
            // Do NOT reference argb after this point.

            successfulFrames++;
            consecutiveSuccesses++;
            lastSuccessTimestampMs = System.currentTimeMillis();
            recordSuccessTimestamp(timestampMs);
            if (successfulFrames == 1) {
                publishStatus(STATUS_ACTIVE, "Accessibility screenshot stream is active");
            }
            maybePromoteToHd();
            maybeIncreaseFps();
            double actualFps = getActualFps();
            int reportFps = Math.max(1, (int) Math.round(actualFps));

            // ── STABILITY FIX: Reduce log frequency to avoid main thread congestion ──
            // Logging every frame at 2-3 FPS creates hundreds of Log.d calls per minute
            // which congests the logger and contributes to ANR on low-end devices.
            if (successfulFrames % 10 == 0) {
                Log.d(TAG, "Screenshot success " + frame.width + "x" + frame.height
                        + ", JPEG encoded size=" + (frame.jpeg.length / 1024) + "KB, actualFps="
                        + formatFps(actualFps) + " target=" + currentFps);
            }

            ScreenShareService transport = ScreenShareService.instance;
            if (transport != null && running.get()) {
                // Mark frame as transmitting — next capture will be skipped until this clears
                frameTransmitting.set(true);
                boolean sent = transport.sendScreenFrame(frame.width, frame.height, timestampMs, reportFps, frame.jpeg, actualFps);
                // Clear transmitting flag immediately — sendScreenFrame is non-blocking
                frameTransmitting.set(false);
                if (!sent) {
                    Log.d(TAG, "Frame dropped by transport (buffer full or P2P not ready)");
                }
            }
            // ── STABILITY FIX: Hint GC to reclaim JPEG byte[] every 15 frames ──
            // Prevents gradual memory buildup during long streaming sessions.
            if (successfulFrames % 15 == 0) {
                System.gc();
            }
        } catch (Exception e) {
            failedFrames++;
            frameTransmitting.set(false);
            Log.e(TAG, "Frame encoding failed", e);
            if (argb != null && !argb.isRecycled()) {
                try { argb.recycle(); } catch (Exception ignored) {}
            }
        }
    }

    /** If capture stalls (MIUI freeze), force clear flags and request again. */
    private void checkStreamHealth() {
        if (!running.get()) return;
        long now = System.currentTimeMillis();
        long sinceSuccess = now - lastSuccessTimestampMs;
        if (sinceSuccess > 3500L) {
            Log.w(TAG, "Stream health: no success for " + sinceSuccess + "ms — force recover");
            requestInFlight.set(false);
            releaseScreenshotSlot();
            lastSuccessTimestampMs = now;
            if (running.get()) scheduleNext(50L);
        }
        // stuck in-flight request > 2.5s
        if (requestInFlight.get() && now - lastCaptureTimestampMs > 2500L) {
            Log.w(TAG, "Stream health: requestInFlight stuck — clearing");
            requestInFlight.set(false);
            releaseScreenshotSlot();
            if (running.get()) scheduleNext(50L);
        }
        mainHandler.postDelayed(healthWatchdog, 2000L);
    }

    static boolean tryAcquireScreenshotSlot() {
        return SCREENSHOT_SLOT.compareAndSet(false, true);
    }

    static void releaseScreenshotSlot() {
        SCREENSHOT_SLOT.set(false);
    }

    private void closeResultBuffer(AccessibilityService.ScreenshotResult result) {
        try {
            if (result != null && result.getHardwareBuffer() != null) result.getHardwareBuffer().close();
        } catch (Exception ignored) {}
    }

    private void onFailureInternal(int errorCode, String detail) {
        failedFrames++;
        String status = statusForError(errorCode);
        lastStatus = status;
        String message = "Screenshot failed error=" + errorName(errorCode)
                + (detail == null || detail.isEmpty() ? "" : " detail=" + detail);
        Log.e(TAG, message);
        if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
            // This is a recoverable pacing condition, not a stream failure. Do not send it
            // to the viewer as an error toast on every request; the next request is delayed
            // by getIntervalMs() and the stream continues with the latest good frame.
            // OEM builds enforce different minimum intervals. Back off progressively rather
            // than retrying aggressively; successful frames will cautiously recover.
            currentFps = Math.max(MIN_FPS, currentFps - 1);
            extraPacingMs = Math.min(MAX_EXTRA_PACING_MS, extraPacingMs + 50L);
            consecutiveSuccesses = 0;
            // If the OEM keeps rejecting the capture pace while we are in HD,
            // fall back to the lighter STANDARD step so the stream recovers.
            if (currentFps <= MIN_FPS && extraPacingMs >= 300L) {
                demoteToStandard("capture pacing limit at HD");
            }
            long now = System.currentTimeMillis();
            if (now - lastIntervalLogMs > 10000L) {
                lastIntervalLogMs = now;
                Log.w(TAG, "Screenshot pacing limit reached; holding stream at " + currentFps + " FPS");
            }
            return;
        }
        publishStatus(status, message);
    }

    private void maybeIncreaseFps() {
        if (consecutiveSuccesses < SUCCESS_SAMPLES_BEFORE_INCREASE) return;
        consecutiveSuccesses = 0;
        if (extraPacingMs > MIN_EXTRA_PACING_MS) {
            extraPacingMs = Math.max(MIN_EXTRA_PACING_MS, extraPacingMs - 25L);
        } else if (currentFps < PREFERRED_FPS) {
            currentFps++;
        } else if (currentFps < MAX_FPS) {
            currentFps++;
        }
    }

    /**
     * Two-step picture quality: every stream starts at STANDARD (fast + light),
     * and after enough consecutive good frames it is promoted to HD
     * (1080 long edge, richer JPEG). OEM pacing failures demote it back so the
     * stream always recovers toward something that works.
     */
    private volatile boolean hdPromoted = false;

    private void maybePromoteToHd() {
        if (hdPromoted || consecutiveSuccesses < SUCCESS_SAMPLES_BEFORE_HD) return;
        hdPromoted = true;
        ScreenFrameEncoder.setQualityLevel(ScreenFrameEncoder.LEVEL_HD);
        Log.i(TAG, "Stream stable — promoting picture quality to HD (1080p long edge)");
    }

    private void demoteToStandard(String reason) {
        if (!hdPromoted) return;
        hdPromoted = false;
        ScreenFrameEncoder.setQualityLevel(ScreenFrameEncoder.LEVEL_STANDARD);
        consecutiveSuccesses = 0;
        Log.w(TAG, "Demoting picture quality to standard: " + reason);
    }

    private long getIntervalMs() {
        // Add a small guard above the nominal period so Android never sees back-to-back
        // takeScreenshot() requests as an interval violation.
        long nominalPeriod = Math.round(1000.0d / Math.max(MIN_FPS, currentFps));
        return Math.max(MIN_SAFE_INTERVAL_MS, nominalPeriod + extraPacingMs);
    }

    private double getActualFps() {
        long now = System.currentTimeMillis();
        synchronized (recentSuccessTimes) {
            while (!recentSuccessTimes.isEmpty() && now - recentSuccessTimes.peekFirst() > FPS_WINDOW_MS) {
                recentSuccessTimes.removeFirst();
            }
            int n = recentSuccessTimes.size();
            if (n < 2) {
                long elapsed = Math.max(1L, now - statsWindowStartMs);
                return successfulFrames * 1000.0d / elapsed;
            }
            long span = Math.max(1L, recentSuccessTimes.peekLast() - recentSuccessTimes.peekFirst());
            return (n - 1) * 1000.0d / span;
        }
    }

    private void recordSuccessTimestamp(long ts) {
        synchronized (recentSuccessTimes) {
            recentSuccessTimes.addLast(ts);
            while (!recentSuccessTimes.isEmpty() && ts - recentSuccessTimes.peekFirst() > FPS_WINDOW_MS) {
                recentSuccessTimes.removeFirst();
            }
        }
    }

    private void publishStatus(String status, String message) {
        lastStatus = status;
        ScreenShareService transport = ScreenShareService.instance;
        if (transport != null) {
            transport.sendScreenStatus(status, message, requestedFrames, successfulFrames, failedFrames, currentFps, getActualFps());
        }
    }

    private String statusForError(int errorCode) {
        if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) return STATUS_INTERVAL_LIMIT;
        if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS) return STATUS_NO_ACCESS;
        if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) return STATUS_SECURE_WINDOW;
        return STATUS_UNAVAILABLE;
    }

    private String errorName(int errorCode) {
        if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR) return "ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR";
        if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) return "ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT";
        if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY) return "ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY";
        if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS) return "ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS";
        if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) return "ERROR_TAKE_SCREENSHOT_SECURE_WINDOW";
        return "ERROR_TAKE_SCREENSHOT_" + errorCode;
    }

    private String formatFps(double fps) {
        return String.format(java.util.Locale.US, "%.1f", fps);
    }
}

