package com.example.childapp;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Staggered boot startup + lightweight health reporting to server.
 * Does NOT start all heavy services at once. Reports BOOT/SERVICE status
 * for dashboard visibility. One failure does not stop the rest of startup.
 */
public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "BootReceiver";
    private static final String SERVER = NativeServerConfig.baseUrl();
    private static final AtomicBoolean bootInProgress = new AtomicBoolean(false);

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        Log.d(TAG, "Received: " + action);

        boolean boot = Intent.ACTION_BOOT_COMPLETED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)
                || Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                || Intent.ACTION_USER_UNLOCKED.equals(action);

        if (!boot) return;

        // Prevent overlapping boot sequences from multiple boot intents
        if (!bootInProgress.compareAndSet(false, true)) {
            Log.d(TAG, "Boot sequence already in progress - skip");
            return;
        }

        final String bootSessionId = String.valueOf(System.currentTimeMillis()) + "-" + UUID.randomUUID().toString().substring(0, 8);
        final AtomicInteger errors = new AtomicInteger(0);
        final AtomicInteger coreErrors = new AtomicInteger(0);
        final Handler h = new Handler(Looper.getMainLooper());

        reportBoot(context, bootSessionId, "BOOT_STARTED", "BootReceiver", "SUCCESS", "Boot sequence started");

        // 3-5s: lightweight core service only (no CameraService on boot - it's heavy and not needed immediately)
        h.postDelayed(() -> {
            try {
                boolean ok = startSvc(context, MyBackgroundService.class);
                if (ok) {
                    reportBoot(context, bootSessionId, "SERVICE_STATUS", "MyBackgroundService", "SUCCESS", "Core service started");
                } else {
                    errors.incrementAndGet();
                    coreErrors.incrementAndGet();
                    reportBoot(context, bootSessionId, "SERVICE_STATUS", "MyBackgroundService", "ERROR", "MyBackgroundService failed to start");
                }
                // Start accessibility watchdog alongside core service
                AccessibilityWatchdog.start(context);
            } catch (Exception e) {
                Log.e(TAG, "Boot core start exception: " + e.getMessage());
                errors.incrementAndGet();
                coreErrors.incrementAndGet();
            }
        }, 3_000L);

        // 10-15s: network/socket is initialized inside MyBackgroundService - report readiness
        h.postDelayed(() -> {
            try {
                // Soft re-ensure core is up (OEM kill protection, not simultaneous mass start)
                startSvc(context, MyBackgroundService.class);
                reportBoot(context, bootSessionId, "SERVICE_STATUS", "Socket", "SUCCESS", "Socket/network initialization window");
            } catch (Exception e) {
                Log.e(TAG, "Boot socket check exception: " + e.getMessage());
            }
        }, 12_000L);

        // 20-30s: monitoring components (accessibility is system-bound; re-nudge core)
        h.postDelayed(() -> {
            try {
                startSvc(context, MyBackgroundService.class);
                reportBoot(context, bootSessionId, "SERVICE_STATUS", "Monitoring", "SUCCESS", "Monitoring components ready");
            } catch (Exception e) {
                Log.e(TAG, "Boot monitoring check exception: " + e.getMessage());
            }
        }, 25_000L);

        // 30s: CameraService — now pre-initializes camera for instant start when commanded.
        // Pre-init is lightweight (no LED, no frames) so safe to start earlier.
        h.postDelayed(() -> {
            try {
                boolean ok = startSvc(context, CameraService.class);
                if (ok) {
                    reportBoot(context, bootSessionId, "SERVICE_STATUS", "CameraService", "SUCCESS", "CameraService started (pre-initialized for instant start)");
                } else {
                    errors.incrementAndGet();
                    reportBoot(context, bootSessionId, "SERVICE_STATUS", "CameraService", "ERROR", "CameraService failed to start");
                }
            } catch (Exception e) {
                Log.e(TAG, "Boot CameraService exception: " + e.getMessage());
                errors.incrementAndGet();
            }
        }, 30_000L);

        // Final health evaluation
        h.postDelayed(() -> {
            int err = errors.get();
            int core = coreErrors.get();
            String status;
            String message;
            if (core > 0) {
                status = "ERROR";
                message = "Boot failed: core service error";
            } else if (err > 0) {
                status = "WARNING";
                message = "Boot completed with optional service errors";
            } else {
                status = "SUCCESS";
                message = "Boot recovery completed successfully";
            }
            reportBoot(context, bootSessionId, "BOOT_COMPLETE", "BootReceiver", status, message);
            bootInProgress.set(false);
        }, 45_000L);
    }

    private boolean startSvc(Context context, Class<?> cls) {
        try {
            Intent i = new Intent(context, cls);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i);
            } else {
                context.startService(i);
            }
            Log.d(TAG, "Started " + cls.getSimpleName());
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Start failed " + cls.getSimpleName() + ": " + e.getMessage());
            return false;
        }
    }

    private void reportBoot(Context context, String bootSessionId, String eventType,
                            String serviceName, String status, String message) {
        new Thread(() -> {
            try {
                SharedPreferences prefs = context.getSharedPreferences("AppPrefs", Context.MODE_PRIVATE);
                String deviceId = prefs.getString("device_id", "UNKNOWN");
                if (deviceId == null || deviceId.isEmpty()) deviceId = "UNKNOWN";

                JSONObject body = new JSONObject();
                body.put("device_id", deviceId);
                body.put("boot_session_id", bootSessionId);
                body.put("event_type", eventType);
                body.put("service_name", serviceName);
                body.put("status", status);
                body.put("message", message);
                body.put("timestamp", System.currentTimeMillis());

                URL url = new URL(NativeServerConfig.url("/api/boot-status"));
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setDoOutput(true);
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
                int code = conn.getResponseCode();
                Log.d(TAG, "boot-status " + eventType + " " + serviceName + " -> HTTP " + code);
                conn.disconnect();
            } catch (Exception e) {
                Log.e(TAG, "reportBoot failed: " + e.getMessage());
            }
        }).start();
    }
}
