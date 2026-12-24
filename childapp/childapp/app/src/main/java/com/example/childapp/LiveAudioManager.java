package com.example.childapp;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Process;
import android.util.Log;

import io.socket.client.Socket;

/**
 * Near-live PCM stream over Socket.IO (audio-stream event).
 * Uses MODE_IN_COMMUNICATION + VOICE_COMMUNICATION when possible so both
 * sides of a call can be heard on supported devices (OEM dependent).
 */
public class LiveAudioManager {

    private static final String TAG = "AudioSpy";

    private Socket mSocket;
    private String deviceId;
    private Context appContext;

    private final Object lock = new Object();
    private volatile boolean isRecording = false;
    private long sessionGeneration = 0L;
    private AudioRecord audioRecord;
    private Thread recordingThread;

    private int savedMode = AudioManager.MODE_NORMAL;
    private boolean modeChanged = false;
    private boolean speakerWasOn = false;

    private static final int SAMPLE_RATE = 16000;
    private static final int CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO;
    private static final int AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT;

    public LiveAudioManager(Socket socket, String deviceId) {
        this.mSocket = socket;
        this.deviceId = deviceId;
    }

    public void setContext(Context ctx) {
        if (ctx != null) this.appContext = ctx.getApplicationContext();
    }

    public void updateSocket(Socket socket) {
        this.mSocket = socket;
    }

    public boolean isStreaming() {
        return isRecording;
    }

    @SuppressLint("MissingPermission")
    public void startAudioStream() {
        startAudioStream(false);
    }

    /** @param callMode true during phone call — prefer VOICE_COMMUNICATION + MODE_IN_COMMUNICATION */
    @SuppressLint("MissingPermission")
    public void startAudioStream(boolean callMode) {
        final long sessionToken;
        synchronized (lock) {
            if (isRecording) {
                Log.d(TAG, "Duplicate start ignored: mic already recording");
                return;
            }
            sessionToken = ++sessionGeneration;
        }
        new Thread(() -> {
            synchronized (lock) {
                if (sessionGeneration != sessionToken) {
                    Log.d(TAG, "Stale mic start cancelled before initialization");
                    return;
                }
                Log.d(TAG, "Initializing mic (callMode=" + callMode + ", session=" + sessionToken + ")...");

                try {
                    releaseMicHardware();
                    if (appContext != null) enterCommunicationMode(appContext, callMode);

                    int minBufSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT);
                    int bufferSize = Math.max(minBufSize, 4096);

                    // Redmi/MIUI often gives STATE_INITIALIZED + silence on MIC (1)
                    // from a background FGS. Prefer VOICE_COMMUNICATION / CAMCORDER.
                    int[] sources = new int[]{
                                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                                MediaRecorder.AudioSource.CAMCORDER,
                                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                                MediaRecorder.AudioSource.MIC
                            };

                    audioRecord = null;
                    for (int source : sources) {
                        try {
                            AudioRecord ar = new AudioRecord(source, SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT, bufferSize);
                            if (ar.getState() == AudioRecord.STATE_INITIALIZED) {
                                audioRecord = ar;
                                Log.d(TAG, "AudioRecord source OK: " + source);
                                break;
                            }
                            ar.release();
                        } catch (Exception e) {
                            Log.e(TAG, "source " + source + " fail: " + e.getMessage());
                        }
                    }

                    if (sessionGeneration != sessionToken) {
                        Log.d(TAG, "Stale mic start cancelled during initialization");
                        releaseMicHardware();
                        if (appContext != null) restoreAudioMode(appContext);
                        return;
                    }

                    if (audioRecord == null || audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                        Log.e(TAG, "Mic init failed; session=" + sessionToken);
                        if (appContext != null) restoreAudioMode(appContext);
                        return;
                    }

                    audioRecord.startRecording();
                    if (sessionGeneration != sessionToken) {
                        Log.d(TAG, "Mic start cancelled by newer stop command");
                        releaseMicHardware();
                        if (appContext != null) restoreAudioMode(appContext);
                        return;
                    }
                    if (audioRecord.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                        Log.e(TAG, "Mic start failed: AudioRecord is not RECORDING after startRecording()");
                        releaseMicHardware();
                        if (appContext != null) restoreAudioMode(appContext);
                        return;
                    }
                    isRecording = true;
                    Log.d(TAG, "Mic streaming; buffer=" + bufferSize + ", source=" + audioRecord.getAudioSource());

                    final int bufSize = bufferSize;
                    recordingThread = new Thread(() -> {
                        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
                        byte[] buffer = new byte[bufSize];
                        while (isRecording && sessionGeneration == sessionToken) {
                            try {
                                AudioRecord recorder = audioRecord;
                                if (recorder == null) break;
                                int bytesRead = recorder.read(buffer, 0, buffer.length);
                                if (bytesRead > 0) {
                                    if (mSocket != null && mSocket.connected()) {
                                        byte[] validData = new byte[bytesRead];
                                        System.arraycopy(buffer, 0, validData, 0, bytesRead);
                                        mSocket.emit("audio-stream", (Object) validData);
                                    }
                                } else if (bytesRead < 0) {
                                    Log.e(TAG, "AudioRecord.read returned " + bytesRead + "; stopping mic session");
                                    isRecording = false;
                                    break;
                                } else {
                                    try { Thread.sleep(5L); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); break; }
                                }
                            } catch (Exception e) {
                                Log.e(TAG, "AudioRecord loop break: " + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
                                isRecording = false;
                                break;
                            }
                        }
                        if (!isRecording) {
                            synchronized (lock) {
                                releaseMicHardware();
                                if (appContext != null) restoreAudioMode(appContext);
                            }
                        }
                        Log.d(TAG, "Loop ended; isRecording=" + isRecording);
                    });
                    recordingThread.start();
                } catch (Exception e) {
                    Log.e(TAG, "Start error: " + e.getMessage());
                    releaseMicHardware();
                    if (appContext != null) restoreAudioMode(appContext);
                }
            }
        }).start();
    }

    public void stopAudioStream() {
        synchronized (lock) {
            sessionGeneration++;
            boolean wasRecording = isRecording;
            isRecording = false;
            Log.d(TAG, "Stop requested; wasRecording=" + wasRecording + " — releasing mic synchronously");
            releaseMicHardware();
            if (recordingThread != null) {
                recordingThread.interrupt();
                recordingThread = null;
            }
            if (appContext != null) restoreAudioMode(appContext);
        }
    }

    private void enterCommunicationMode(Context context, boolean callMode) {
        // ── NO DUCKING FIX ──
        // Normal live mic (parent listening) must NOT change the audio mode or
        // request audio focus: MODE_IN_COMMUNICATION ducks YouTube / Instagram /
        // music volume on every OEM. Media playback stays at full volume.
        // Communication mode is ONLY needed while recording during a phone call.
        if (!callMode) {
            Log.d(TAG, "Normal mic mode — audio mode untouched (no media ducking)");
            return;
        }
        try {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            savedMode = am.getMode();
            speakerWasOn = am.isSpeakerphoneOn();
            am.setMode(AudioManager.MODE_IN_COMMUNICATION);
            modeChanged = true;
            am.requestAudioFocus(null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT);
        } catch (Exception e) {
            Log.e(TAG, "enterCommunicationMode: " + e.getMessage());
        }
    }

    private void restoreAudioMode(Context context) {
        if (!modeChanged) return;
        try {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            am.setMode(savedMode);
            am.setSpeakerphoneOn(speakerWasOn);
            am.abandonAudioFocus(null);
            modeChanged = false;
        } catch (Exception e) {
            Log.e(TAG, "restoreAudioMode: " + e.getMessage());
        }
    }

    private void releaseMicHardware() {
        try {
            if (audioRecord != null) {
                try {
                    if (audioRecord.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                        audioRecord.stop();
                    }
                } catch (Exception ignored) {}
                try { audioRecord.release(); } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            Log.e(TAG, "Release error: " + e.getMessage());
        } finally {
            audioRecord = null;
        }
    }
}
