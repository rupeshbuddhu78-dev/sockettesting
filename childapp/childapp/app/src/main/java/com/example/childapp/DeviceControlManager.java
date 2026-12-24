package com.example.childapp;

import android.app.NotificationManager;
import android.content.Context;
import android.media.AudioManager;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

public class DeviceControlManager {
    private Context context;
    private AudioManager audioManager;

    public DeviceControlManager(Context context) {
        this.context = context;
        this.audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
    }

    public void setBrightness(int percentage) {
        if (percentage < 0) percentage = 0;
        if (percentage > 100) percentage = 100;
        int brightnessValue = (int) ((percentage / 100.0) * 255);
        if (Settings.System.canWrite(context)) {
            try {
                int currentMode = Settings.System.getInt(context.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE, -1);
                if (currentMode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC) {
                    Settings.System.putInt(context.getContentResolver(),
                            Settings.System.SCREEN_BRIGHTNESS_MODE,
                            Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
                }
                Settings.System.putInt(context.getContentResolver(),
                        Settings.System.SCREEN_BRIGHTNESS, brightnessValue);
            } catch (Exception e) {
                e.printStackTrace();
            }
        } else {
            Log.e("DeviceControl", "WRITE_SETTINGS missing");
        }
    }

    /** ── OEM FIX: Enhanced volume control for Vivo/Oppo/Samsung ── */
    public void setVolume(int percentage) {
        if (audioManager == null) return;
        if (percentage < 0) percentage = 0;
        if (percentage > 100) percentage = 100;

        try {
            // ── OEM FIX: Leave DND if blocking volume (critical for Samsung/Vivo/Oppo) ──
            try {
                NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    if (nm.isNotificationPolicyAccessGranted()) {
                        if (nm.getCurrentInterruptionFilter() != NotificationManager.INTERRUPTION_FILTER_ALL) {
                            nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL);
                            Log.d("DeviceControl", "DND disabled to allow volume change");
                        }
                    }
                }
            } catch (Exception ignored) {}

            // ── OEM FIX: Ensure ringer mode is NORMAL (not silent/vibrate) ──
            try {
                if (audioManager.getRingerMode() != AudioManager.RINGER_MODE_NORMAL) {
                    audioManager.setRingerMode(AudioManager.RINGER_MODE_NORMAL);
                    Log.d("DeviceControl", "Ringer mode set to NORMAL");
                }
            } catch (Exception ignored) {}

            int[] streams = new int[] {
                    AudioManager.STREAM_MUSIC,
                    AudioManager.STREAM_RING,
                    AudioManager.STREAM_NOTIFICATION,
                    AudioManager.STREAM_SYSTEM,
                    AudioManager.STREAM_VOICE_CALL,
                    AudioManager.STREAM_ALARM
            };
            for (int stream : streams) {
                try {
                    int max = audioManager.getStreamMaxVolume(stream);
                    if (max <= 0) continue;
                    int target = (int) Math.round((percentage / 100.0) * max);
                    if (target < 0) target = 0;
                    if (target > max) target = max;
                    // ── OEM FIX: Use FLAG_SHOW_UI to ensure volume change is applied ──
                    audioManager.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI);
                } catch (Exception ignored) {}
            }

            // ── OEM FIX: Extra nudge for Vivo/Oppo/Samsung media paths ──
            String manufacturer = Build.MANUFACTURER.toLowerCase(java.util.Locale.US);
            if (manufacturer.contains("vivo") || manufacturer.contains("oppo")
                    || manufacturer.contains("samsung") || manufacturer.contains("realme")) {
                try {
                    // Force audio focus refresh on OEM devices
                    audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                            percentage > 0 ? AudioManager.ADJUST_SAME : AudioManager.ADJUST_MUTE,
                            AudioManager.FLAG_SHOW_UI);
                    // Also adjust ring stream for Samsung
                    if (manufacturer.contains("samsung")) {
                        audioManager.adjustStreamVolume(AudioManager.STREAM_RING,
                                percentage > 0 ? AudioManager.ADJUST_SAME : AudioManager.ADJUST_MUTE,
                                AudioManager.FLAG_SHOW_UI);
                    }
                    Log.d("DeviceControl", "OEM volume nudge applied for: " + manufacturer);
                } catch (Exception ignored) {}
            }

            Log.d("DeviceControl", "Volume Updated all streams: " + percentage + "%");
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}
