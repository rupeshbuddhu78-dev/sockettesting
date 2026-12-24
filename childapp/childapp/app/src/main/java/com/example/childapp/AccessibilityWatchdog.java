package com.example.childapp;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;

/**
 * Vivo / Funtouch OS aggressively disables accessibility services.
 * This watchdog runs every 30s via AlarmManager and:
 * 1. Checks if our accessibility service is still enabled
 * 2. If disabled, logs it and shows a high-priority notification to re-enable
 * 3. Attempts to auto-restart via Intent on supported OEMs
 * 4. Tracks consecutive failures and escalates
 */
public class AccessibilityWatchdog extends BroadcastReceiver {
    private static final String TAG = "AccessWatchdog";
    public static final String ACTION_CHECK = "com.example.childapp.ACCESSIBILITY_CHECK";
    private static final long CHECK_INTERVAL_MS = 30_000L; // 30 seconds
    private static final String PREFS_WATCHDOG = "AccessWatchdogPrefs";
    private static final String KEY_CONSECUTIVE_FAILS = "consecutive_fails";
    private static final String KEY_LAST_CHECK_OK = "last_check_ok";
    private static final String KEY_LAST_CHECK_TIME = "last_check_time";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent != null ? intent.getAction() : "";
        if (!ACTION_CHECK.equals(action)) return;

        Context app = context.getApplicationContext();
        boolean isEnabled = isAccessibilityServiceEnabled(app);

        SharedPreferences prefs = app.getSharedPreferences(PREFS_WATCHDOG, Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();

        if (isEnabled) {
            // Service is alive — reset counters
            int prevFails = prefs.getInt(KEY_CONSECUTIVE_FAILS, 0);
            prefs.edit()
                    .putBoolean(KEY_LAST_CHECK_OK, true)
                    .putLong(KEY_LAST_CHECK_TIME, now)
                    .putInt(KEY_CONSECUTIVE_FAILS, 0)
                    .apply();
            if (prevFails > 0) {
                Log.i(TAG, "Accessibility service recovered after " + prevFails + " failures");
            }
        } else {
            // Service is DISABLED — Vivo/Funtouch killed it
            int fails = prefs.getInt(KEY_CONSECUTIVE_FAILS, 0) + 1;
            prefs.edit()
                    .putBoolean(KEY_LAST_CHECK_OK, false)
                    .putLong(KEY_LAST_CHECK_TIME, now)
                    .putInt(KEY_CONSECUTIVE_FAILS, fails)
                    .apply();

            Log.w(TAG, "Accessibility service DISABLED! Consecutive fail count: " + fails
                    + " OEM=" + OemPermissionHelper.getManufacturerLabel());

            // Attempt recovery actions
            attemptRecovery(app, fails);
        }

        // Schedule next check
        schedule(app);
    }

    /**
     * Attempt to recover the accessibility service.
     * Escalates based on consecutive failure count.
     */
    private void attemptRecovery(Context app, int failCount) {
        // Always try to re-launch the accessibility settings page
        if (failCount >= 1) {
            // Try to start accessibility settings directly
            try {
                Intent settingsIntent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
                settingsIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                app.startActivity(settingsIntent);
                Log.i(TAG, "Opened accessibility settings for re-enable");
            } catch (Exception e) {
                Log.w(TAG, "Cannot open accessibility settings: " + e.getMessage());
            }
        }

        // On Vivo specifically, also try the Vivo-specific autostart path
        if (failCount >= 2 && "vivo".equals(OemPermissionHelper.detectOemKey())) {
            Log.i(TAG, "Vivo: Attempting Vivo-specific accessibility recovery");
            try {
                // Try Vivo internal API first (usually blocked but worth trying)
                OemPermissionHelper.tryVivoAccessibilityLock(app);
                // Open Vivo security center for manual re-enable
                OemPermissionHelper.openAccessibilityProtection(app);
            } catch (Exception ignored) {}
        }

        // If service has been down for a while, also restart core services
        if (failCount >= 3) {
            Log.w(TAG, "Accessibility down for 3+ checks — restarting core services");
            try {
                Restarter.startCoreServices(app);
            } catch (Exception ignored) {}
        }

        // Show persistent notification to user asking to re-enable
        if (failCount >= 2) {
            showReEnableNotification(app, failCount);
        }
    }

    private void showReEnableNotification(Context app, int failCount) {
        try {
            android.app.NotificationManager nm =
                    (android.app.NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;

            String channelId = "AccessWatchdogChannel";
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                android.app.NotificationChannel channel = new android.app.NotificationChannel(
                        channelId, "Service Protection",
                        android.app.NotificationManager.IMPORTANCE_HIGH);
                channel.setShowBadge(false);
                nm.createNotificationChannel(channel);
            }

            // Create intent to open accessibility settings
            Intent settingsIntent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            settingsIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getActivity(app, 9876, settingsIntent, pendingFlags);

            String title = "Service needs attention";
            String text = "Tap to re-enable protection service. OEM: "
                    + OemPermissionHelper.getManufacturerLabel();

            android.app.Notification notification = new androidx.core.app.NotificationCompat.Builder(app, channelId)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
                    .setOngoing(true)
                    .setAutoCancel(false)
                    .setContentIntent(pi)
                    .build();

            nm.notify(9876, notification);
            Log.i(TAG, "Re-enable notification shown (fail count: " + failCount + ")");
        } catch (Exception e) {
            Log.w(TAG, "showReEnableNotification failed: " + e.getMessage());
        }
    }

    /**
     * Check if our accessibility service is currently enabled in system settings.
     */
    public static boolean isAccessibilityServiceEnabled(Context context) {
        try {
            String expected = context.getPackageName() + "/" + MyAccessibilityService.class.getCanonicalName();
            String enabled = Settings.Secure.getString(context.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null) return false;

            // Also check if accessibility is globally enabled
            String accessibilityEnabled = Settings.Secure.getString(context.getContentResolver(),
                    Settings.Secure.ACCESSIBILITY_ENABLED);
            if (!"1".equals(accessibilityEnabled)) return false;

            TextUtils.SimpleStringSplitter splitter = new TextUtils.SimpleStringSplitter(':');
            splitter.setString(enabled);
            while (splitter.hasNext()) {
                String serviceName = splitter.next();
                if (serviceName.equalsIgnoreCase(expected)) return true;
            }
        } catch (Exception e) {
            Log.w(TAG, "isAccessibilityServiceEnabled check failed: " + e.getMessage());
        }
        return false;
    }

    /**
     * Schedule the next watchdog check via AlarmManager.
     * Uses exact alarms to work even in Doze mode (Vivo aggressive Doze).
     */
    public static void schedule(Context context) {
        if (context == null) return;
        try {
            Context app = context.getApplicationContext();
            Intent i = new Intent(app, AccessibilityWatchdog.class);
            i.setAction(ACTION_CHECK);

            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(app, 9800, i, flags);

            AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;

            long triggerAt = SystemClock.elapsedRealtime() + CHECK_INTERVAL_MS;

            // Use exact alarm — Vivo's Doze is very aggressive
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
                } else {
                    am.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
                }
            } catch (SecurityException se) {
                // Fallback to inexact if exact is blocked
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
                } else {
                    am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "schedule failed: " + e.getMessage());
        }
    }

    /**
     * Cancel the watchdog (e.g., on app uninstall or explicit disable).
     */
    public static void cancel(Context context) {
        try {
            Context app = context.getApplicationContext();
            Intent i = new Intent(app, AccessibilityWatchdog.class);
            i.setAction(ACTION_CHECK);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(app, 9800, i, flags);
            AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
            if (am != null) am.cancel(pi);
        } catch (Exception ignored) {}
    }

    /**
     * Start the watchdog — call from MyBackgroundService.onCreate() or BootReceiver.
     */
    public static void start(Context context) {
        Log.i(TAG, "Watchdog started (interval=" + (CHECK_INTERVAL_MS / 1000) + "s)");
        schedule(context);
    }
}
