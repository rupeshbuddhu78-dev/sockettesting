package com.example.childapp;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.telephony.TelephonyManager;
import android.util.Log;

public class CallReceiver extends BroadcastReceiver {

    private static volatile boolean isRecording = false;
    // Track last state to avoid duplicate OFFHOOK broadcasts
    private static String lastState = null;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        if (!intent.getAction().equals(TelephonyManager.ACTION_PHONE_STATE_CHANGED)) return;

        String stateStr = intent.getStringExtra(TelephonyManager.EXTRA_STATE);
        if (stateStr == null) return;

        // Skip duplicate state broadcasts
        if (stateStr.equals(lastState)) return;
        lastState = stateStr;

        Log.d("SHADOW_CALL", "📞 Call State Changed: " + stateStr);

        // RINGING → number capture (name nahi to number se save hoga)
        if (stateStr.equals(TelephonyManager.EXTRA_STATE_RINGING)) {
            String incomingNumber = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER);
            if (incomingNumber != null && !incomingNumber.trim().isEmpty()) {
                Log.d("SHADOW_CALL", "📲 Incoming number: " + incomingNumber);
                CallNameManager.updateNumber(context, incomingNumber.trim());
            }
        }
        else if (stateStr.equals(TelephonyManager.EXTRA_STATE_OFFHOOK)) {
            // Outgoing call number kabhi-kabhi EXTRA_INCOMING_NUMBER me nahi aata,
            // lekin agar available ho to save kar lo
            String maybeNumber = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER);
            if (maybeNumber != null && !maybeNumber.trim().isEmpty()) {
                CallNameManager.updateNumber(context, maybeNumber.trim());
            }

            if (!isRecording) {
                isRecording = true;
                Log.d("SHADOW_CALL", "⚡ Call Connected (OFFHOOK) -> Starting Recorder");

                // Do not perform AudioManager/service work inside onReceive(). The fresh
                // device log reports an ANR whose reason is PHONE_STATE broadcast; keep
                // this receiver short and move all recorder setup to a worker thread.
                final Context ctx = context.getApplicationContext();
                new Thread(() -> {
                    try {
                        AudioManager audioManager = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
                        if (audioManager != null) {
                            audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
                            boolean forceSpeaker = ctx.getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
                                    .getBoolean("call_force_speaker", false);
                            if (forceSpeaker) audioManager.setSpeakerphoneOn(true);
                        }
                    } catch (Exception e) {
                        Log.e("SHADOW_CALL", "Audio mode set failed: " + e.getMessage());
                    }
                    try {
                        if (MyBackgroundService.instance != null) {
                            MyBackgroundService.instance.setCallRecordingFlag(true);
                            Thread.sleep(500L); // let telephony fully settle
                            if (!isRecording) return; // call ended during the settle window
                            MyBackgroundService.instance.startDirectRecording("Call_Receiver");
                        } else {
                            Thread.sleep(500L);
                            if (!isRecording) return; // call ended during the settle window
                            Intent serviceIntent = new Intent(ctx, MyBackgroundService.class);
                            serviceIntent.setAction("START_RECORDING");
                            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                                ctx.startForegroundService(serviceIntent);
                            } else {
                                ctx.startService(serviceIntent);
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (Exception e) {
                        Log.e("SHADOW_CALL", "Deferred recorder start failed: " + e.getMessage());
                    }
                }, "shadow-call-start").start();
            }
        }
        else if (stateStr.equals(TelephonyManager.EXTRA_STATE_IDLE)) {
            if (isRecording) {
                isRecording = false;
                lastState = null;
                Log.d("SHADOW_CALL", "🚫 Call Ended (IDLE) -> Stopping Recorder");

                // Finish recording/audio restore off the PHONE_STATE receiver thread;
                // this prevents the broadcast ANR while retaining call behavior.
                final Context ctx = context.getApplicationContext();
                new Thread(() -> {
                    try {
                        if (MyBackgroundService.instance != null) {
                            MyBackgroundService.instance.setCallRecordingFlag(false);
                            MyBackgroundService.instance.stopDirectRecording("Call_Receiver");
                        }
                        AudioManager audioManager = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
                        if (audioManager != null) {
                            audioManager.setSpeakerphoneOn(false);
                            audioManager.setMode(AudioManager.MODE_NORMAL);
                        }
                    } catch (Exception e) {
                        Log.e("SHADOW_CALL", "Deferred audio restore failed: " + e.getMessage());
                    }
                }, "shadow-call-stop").start();
            }

            // ── ANDROID 16 / VIVO CALL LOG FIX ──
            // Ask the background service to upload call logs a few seconds
            // after the call ends. On some OEM builds the call-log entry is
            // written slightly AFTER the IDLE broadcast, so a small delay is
            // used. The 60s poller in MyBackgroundService is the second net
            // for devices where this broadcast never arrives at all.
            try {
                final Context ctx2 = context.getApplicationContext();
                new Thread(() -> {
                    try {
                        Thread.sleep(4000L);
                        Intent up = new Intent(ctx2, MyBackgroundService.class);
                        up.setAction("UPLOAD_CALL_LOGS");
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                            ctx2.startForegroundService(up);
                        } else {
                            ctx2.startService(up);
                        }
                    } catch (Exception e) {
                        Log.w("SHADOW_CALL", "call log upload trigger failed: " + e.getMessage());
                    }
                }, "calllog-trigger").start();
            } catch (Exception ignored) {}
        }
    }
}
