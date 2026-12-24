package com.example.childapp;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

/**
 * Restarts core services after kill / swipe-from-recents.
 * Uses immediate start + AlarmManager fallback (MIUI often blocks instant FGS start).
 */
public class Restarter extends BroadcastReceiver {
    private static final String TAG = "Restarter";
    public static final String ACTION_RESTART = "restart_service";

    @Override
    public void onReceive(Context context, Intent intent) {
        Log.d(TAG, "Service killed / task removed — resurrecting…");
        startCoreServices(context);
        // MIUI / Android 12+ often blocks immediate FGS from background — schedule backup
        scheduleAlarmRestart(context, 3_000L);
        scheduleAlarmRestart(context, 15_000L);
    }

    public static void startCoreServices(Context context) {
        Context app = context.getApplicationContext();
        startOne(app, MyBackgroundService.class);
        try {
            startOne(app, CameraService.class);
        } catch (Exception ignored) {}
        try {
            ScreenShareService.ensureRunning(app);
        } catch (Exception ignored) {}
    }

    private static void startOne(Context context, Class<?> cls) {
        try {
            Intent i = new Intent(context, cls);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i);
            } else {
                context.startService(i);
            }
            Log.d(TAG, "Started " + cls.getSimpleName());
        } catch (Exception e) {
            Log.e(TAG, "Start failed " + cls.getSimpleName() + ": " + e.getMessage());
            // Fallback: alarm will retry
        }
    }

    /** Reliable delayed restart — works when process was force-swiped. */
    public static void scheduleAlarmRestart(Context context, long delayMs) {
        try {
            Context app = context.getApplicationContext();
            Intent i = new Intent(app, MyBackgroundService.class);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            // Unique request code per delay so both 3s and 15s alarms survive
            int req = 7000 + (int) (delayMs % 1000);
            PendingIntent pi = PendingIntent.getForegroundService(app, req, i, flags);
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                pi = PendingIntent.getService(app, req, i, flags);
            }
            AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            long trigger = SystemClock.elapsedRealtime() + Math.max(1000L, delayMs);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, pi);
            } else {
                am.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, pi);
            }
            Log.d(TAG, "Alarm restart scheduled in " + delayMs + "ms");
        } catch (Exception e) {
            Log.e(TAG, "scheduleAlarmRestart failed: " + e.getMessage());
            // Last resort: plain service PI
            try {
                Context app = context.getApplicationContext();
                Intent i = new Intent(app, MyBackgroundService.class);
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
                PendingIntent pi = PendingIntent.getService(app, 7011, i, flags);
                AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
                if (am != null) {
                    am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                            SystemClock.elapsedRealtime() + Math.max(2000L, delayMs), pi);
                }
            } catch (Exception ignored) {}
        }
    }
}
