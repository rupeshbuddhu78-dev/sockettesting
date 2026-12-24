package com.example.childapp;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

/**
 * Pulse ONLY while locked / screen off. Unlocked use must not fire (ANR).
 * Vivo Android 16 freezes FGS on lock — exact alarm + socket nudge required.
 */
public class KeepAliveReceiver extends BroadcastReceiver {
    private static final String TAG = "KeepAlive";
    public static final String ACTION_PULSE = "com.example.childapp.KEEP_ALIVE_PULSE";
    private static final long PULSE_MS = 25_000L;

    public static boolean isScreenOff(Context context) {
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) {
                return !pm.isInteractive();
            }
            return !pm.isScreenOn();
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent != null ? intent.getAction() : "";
        if (!isScreenOff(context)) {
            Log.i(TAG, "skip pulse — screen on action=" + action);
            try { cancel(context); } catch (Exception ignored) {}
            return;
        }
        Log.i(TAG, "pulse action=" + action + " (screen off)");
        final PendingResult result = goAsync();
        final Context app = context.getApplicationContext();
        new Thread(() -> {
            PowerManager.WakeLock wl = null;
            try {
                PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "childapp:keepalive");
                    wl.acquire(8000L);
                }
            } catch (Exception ignored) {}
            try {
                if (MyBackgroundService.instance != null) {
                    MyBackgroundService.instance.nudgeFromLockPulse();
                } else if (isScreenOff(app)) {
                    Intent svc = new Intent(app, MyBackgroundService.class);
                    svc.setAction(ACTION_PULSE);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        app.startForegroundService(svc);
                    } else {
                        app.startService(svc);
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "pulse work: " + e.getMessage());
            }
            try {
                if (isScreenOff(app)) schedule(app);
                else cancel(app);
            } catch (Exception ignored) {}
            if (wl != null && wl.isHeld()) {
                try { wl.release(); } catch (Exception ignored) {}
            }
            try { result.finish(); } catch (Exception ignored) {}
        }, "keepalive-pulse").start();
    }

    public static void schedule(Context context) {
        if (context == null) return;
        if (!isScreenOff(context)) {
            cancel(context);
            return;
        }
        try {
            Context app = context.getApplicationContext();
            PendingIntent pi = pulseIntent(app);
            AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            long when = SystemClock.elapsedRealtime() + PULSE_MS;
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, when, pi);
                } else {
                    am.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, when, pi);
                }
            } catch (SecurityException se) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, when, pi);
                } else {
                    am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, when, pi);
                }
            }
            Log.i(TAG, "scheduled exact pulse in " + (PULSE_MS / 1000) + "s (screen off)");
        } catch (Exception e) {
            Log.w(TAG, "schedule: " + e.getMessage());
        }
    }

    public static void cancel(Context context) {
        try {
            Context app = context.getApplicationContext();
            AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
            if (am != null) am.cancel(pulseIntent(app));
            Log.i(TAG, "pulse cancelled (screen on)");
        } catch (Exception ignored) {}
    }

    private static PendingIntent pulseIntent(Context app) {
        Intent i = new Intent(app, KeepAliveReceiver.class);
        i.setAction(ACTION_PULSE);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(app, 8123, i, flags);
    }
}
