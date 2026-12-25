package com.example.childapp;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.telephony.PhoneStateListener;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.util.Base64;
import android.util.Log;
import android.accessibilityservice.AccessibilityService;
import android.app.admin.DevicePolicyManager;

import androidx.annotation.NonNull;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.ImageProxy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.LifecycleService;

import com.google.common.util.concurrent.ListenableFuture;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONException;

import java.io.File;
import java.io.ByteArrayOutputStream;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import io.socket.client.IO;
import io.socket.client.Socket;
import okhttp3.ResponseBody;
import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;
import retrofit2.Retrofit;
import retrofit2.converter.gson.GsonConverterFactory;

public class MyBackgroundService extends LifecycleService {

    private static final String BASE_URL = NativeServerConfig.baseUrl(); // Make sure URL is correct

    private ApiService apiService;
    private Socket mSocket;
    private String deviceId;

    public static MyBackgroundService instance;

    // Managers
    private LiveAudioManager liveAudioManager;
    private GalleryUploader galleryUploader;
    private StorageFileP2P storageFileP2P;
    private final android.content.BroadcastReceiver keepAliveScreenReceiver = new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            String act = intent != null ? intent.getAction() : "";
            Log.i("KeepAlive", "screen " + act);
            acquireCpuKeepAlive();
            try {
                if (mSocket == null) setupSocketConnection();
                else if (!mSocket.connected()) mSocket.connect();
            } catch (Exception ignored) {}
            try {
                if (Intent.ACTION_SCREEN_OFF.equals(act)) {
                    KeepAliveReceiver.schedule(getApplicationContext());
                    nudgeFromLockPulse();
                } else {
                    KeepAliveReceiver.cancel(getApplicationContext());
                }
            } catch (Exception ignored) {}
        }
    };
    private LocationManager locationManager;
    private DeviceControlManager controlManager;

    // Call Recording
    private TelephonyManager telephonyManager;
    private PhoneStateListener phoneStateListener;
    private boolean isCallRecording = false;
    private boolean isLiveMicSession = false; // pure live_audio (not phone call)
    private long lastControlClickMs = 0L;
    private long liveMicStartAtMs = 0L;
    private long lastAvStopAtMs = 0L;
    // ── FIX (camera restart loop): wall-clock time of the LAST explicit
    // camera stop (stop_video / stop_camera_fallback). A 'camera_fallback'
    // command arriving within the grace window right after a stop is treated
    // as stale (socket re-delivery / HTTP command-queue replay) and ignored —
    // otherwise the child camera turned itself back on after the parent
    // pressed Stop. ──
    private volatile long lastCameraStopAtMs = 0L;
    private static final long CAMERA_STOP_GRACE_MS = 8000L;
    private android.os.PowerManager.WakeLock cpuKeepAliveLock;
    private boolean callReceiverHandled = false; // true when CallReceiver already triggered recording

    // Camera
    private volatile boolean cameraPhotoBusy = false;
    private ImageCapture imageCapture;
    private ProcessCameraProvider cameraProvider;

    // ── Camera websocket fallback (smooth streaming) ──
    // When the camera P2P (WebRTC) path fails (ICE/NAT), the parent sends
    // 'camera_fallback'. We stop the WebRTC camera and bind a CameraX
    // ImageAnalysis stream (640x480, KEEP_ONLY_LATEST) whose frames are
    // JPEG-compressed and emitted as 'camera-frame' Socket.IO events at
    // ~4-5 fps — a smooth live view instead of laggy one-shot snapshots.
    private volatile boolean cameraFallbackActive = false;
    private volatile int cameraFallbackLens = CameraSelector.LENS_FACING_FRONT;
    private androidx.camera.core.ImageAnalysis cameraFallbackAnalysis;
    private java.util.concurrent.ExecutorService cameraFallbackExecutor;
    private volatile long lastFallbackFrameAtMs = 0L;
    private static final long FALLBACK_FRAME_MIN_INTERVAL_MS = 220L; // ~4-5 fps
    private int cameraFallbackBindAttempts = 0; // bind retry counter (camera busy)
    // True while the WebRTC CameraService is believed to be streaming. Lets the
    // camera_fallback handler skip the sensor-release wait when P2P never opened.
    private volatile boolean webrtcCamActive = false;
    // Last bind time of the CameraX fallback stream (elapsedRealtime).
    private volatile long lastFallbackBindAtMs = 0L;

    private Handler handler = new Handler(Looper.getMainLooper());
    private static final String PENDING_CHAT_UPLOADS_PREF = "pending_chat_uploads_v1";
    private final java.util.concurrent.ConcurrentHashMap<String, String> pendingChatUploads =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final Runnable pendingChatUploadRetry = new Runnable() {
        @Override public void run() {
            if (pendingChatUploads.isEmpty()) return;
            for (String data : new java.util.ArrayList<>(pendingChatUploads.values())) {
                uploadData("chat_logs", data);
            }
            if (!pendingChatUploads.isEmpty()) handler.postDelayed(this, 5000L);
        }
    };
    private double currentLat = 0.0;
    private double currentLon = 0.0;
    private float currentAccuracy = 0f;
    private float currentSpeed = 0f;
    private double currentAltitude = 0.0;
    private long lastLocationUpdateAt = 0L;
    // 🔥 FIXED: Removed throttle system - now only command-based uploads

    // State Variable
    private String lastServerState = "none";

    // Important System Apps List
    private final List<String> importantSystemApps = Arrays.asList(
            "com.android.chrome",
            "com.google.android.youtube",
            "com.google.android.apps.photos",
            "com.miui.gallery",
            "com.android.gallery3d",
            "com.sec.android.gallery3d",
            "com.google.android.gm",
            "com.google.android.apps.maps",
            "com.whatsapp",
            "com.facebook.katana",
            "com.instagram.android"
    );

    // Location Listener
    private final LocationListener locationListener = new LocationListener() {
        @Override
        public void onLocationChanged(@NonNull Location location) {
            updateBestLocation(location);
            // 🔥 FIXED: Removed automatic upload - location only sent on command
            // Location will only be uploaded when parent sends 'location' command
        }
        @Override public void onStatusChanged(String p, int s, android.os.Bundle e) {}
        @Override public void onProviderEnabled(@NonNull String p) {}
        @Override public void onProviderDisabled(@NonNull String p) {}
    };

    private Runnable statusRunnable = new Runnable() {
        @Override
        public void run() {
            updateStatusAndCheckCommands();
            // Socket heartbeat: keeps the parent dashboard "Connected" even when the
            // HTTP status ping is blocked (OEM background network limits, cold server).
            try {
                if (mSocket != null && mSocket.connected() && deviceId != null) {
                    mSocket.emit("device-ping", deviceId);
                }
            } catch (Exception ignored) {}
            handler.postDelayed(this, 10000);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        SharedPreferences prefs = getSharedPreferences("AppPrefs", MODE_PRIVATE);
        deviceId = prefs.getString("device_id", "UNKNOWN");
        if (deviceId != null) deviceId = deviceId.trim().toUpperCase(java.util.Locale.US);
        restorePendingChatUploads();

        controlManager = new DeviceControlManager(this);

        startMyForeground();
        acquireCpuKeepAlive();
        setupRetrofit();
        setupSocketConnection(); // 🔥 Socket setup here
        try {
            IntentFilter screenFilter = new IntentFilter();
            screenFilter.addAction(Intent.ACTION_SCREEN_ON);
            screenFilter.addAction(Intent.ACTION_USER_PRESENT);
            screenFilter.addAction(Intent.ACTION_SCREEN_OFF);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(keepAliveScreenReceiver, screenFilter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(keepAliveScreenReceiver, screenFilter);
            }
        } catch (Exception ignored) {}
        try {
            if (KeepAliveReceiver.isScreenOff(getApplicationContext())) KeepAliveReceiver.schedule(getApplicationContext());
            else KeepAliveReceiver.cancel(getApplicationContext());
        } catch (Exception ignored) {}
        // Start accessibility watchdog — detects when Vivo/OEM kills accessibility service
        try {
            AccessibilityWatchdog.start(getApplicationContext());
        } catch (Exception ignored) {}
        initializeLocation();
        setupCallRecordingListener();

        handler.post(statusRunnable);
    }

    /**
     * Android 15+ (API 35) ~6h/day dataSync FGS limit. Without this override
     * Android 16 crashes/ANRs the app when the quota is hit. Stop gracefully and
     * let Restarter bring the service back when quota is available again.
     */
    @Override
    public void onTimeout(int startId) {
        handleForegroundTimeout(startId);
    }

    /** Android 16 (API 36) variant — includes the timed-out FGS type. */
    @Override
    public void onTimeout(int startId, int fgsType) {
        handleForegroundTimeout(startId);
    }

    private void handleForegroundTimeout(int startId) {
        Log.w("BG_SERVICE", "FGS dataSync timeout (Android 15/16 quota) — graceful restart");
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Exception ignored) {}
        try {
            sendBroadcast(new Intent(Restarter.ACTION_RESTART).setClass(this, Restarter.class));
        } catch (Exception e) {
            Log.e("BG_SERVICE", "timeout restart broadcast failed", e);
        }
        stopSelf(startId);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        super.onStartCommand(intent, flags, startId);
        instance = this;
        startMyForeground();
        acquireCpuKeepAlive();
        try {
            if (mSocket == null) {
                setupSocketConnection();
            } else if (!mSocket.connected()) {
                mSocket.connect();
            }
        } catch (Exception e) {
            try { setupSocketConnection(); } catch (Exception ignored) {}
        }
        // Light reconnect watchdog (does not touch camera/touch logic)
        if (handler != null) {
            handler.removeCallbacks(socketWatchdog);
            handler.postDelayed(socketWatchdog, 15000);
        }
        try {
            if (KeepAliveReceiver.isScreenOff(getApplicationContext())) KeepAliveReceiver.schedule(getApplicationContext());
            else KeepAliveReceiver.cancel(getApplicationContext());
        } catch (Exception ignored) {}

        // 🔥 Handle Screen Share Result (Crucial for Video)
        if (intent != null && intent.hasExtra("resultCode")) {
            int resultCode = intent.getIntExtra("resultCode", 0);
            Intent data = intent.getParcelableExtra("data");
            startScreenStream(resultCode, data);
        }

        if (intent != null && "START_RECORDING".equals(intent.getAction())) {
            startDirectRecording("Receiver_Trigger");
        }

        // ── FIX: Handle REMOTE_CONTROL intent forwarded from CameraService ──
        if (intent != null && "REMOTE_CONTROL".equals(intent.getAction())) {
            String action = intent.getStringExtra("action");
            float x = intent.getFloatExtra("x", -1.0f);
            float y = intent.getFloatExtra("y", -1.0f);
            float x1 = intent.getFloatExtra("x1", -1.0f);
            float y1 = intent.getFloatExtra("y1", -1.0f);
            float x2 = intent.getFloatExtra("x2", -1.0f);
            float y2 = intent.getFloatExtra("y2", -1.0f);
            float dur = intent.getFloatExtra("duration", 300.0f);
            float dw = intent.getFloatExtra("displayWidth", 1080.0f);
            float dh = intent.getFloatExtra("displayHeight", 2400.0f);

            Log.d("Service", "REMOTE_CONTROL intent: action=" + action + " x=" + x + " y=" + y);

            handler.post(() -> {
                // ── STABILITY FIX: Removed per-click WakeLock — executeCommand's
                // wakeUpScreen() handles this efficiently. ──
                if ("click".equalsIgnoreCase(action)) {
                    long now = System.currentTimeMillis();
                    if (now - lastControlClickMs < 120) {
                        Log.d("Service", "Debounce duplicate click from REMOTE_CONTROL");
                        return;
                    }
                    lastControlClickMs = now;
                }

                // ── Direct static instance call — no startService to AccessibilityService ──
                if (MyAccessibilityService.instance != null) {
                    MyAccessibilityService.instance.executeCommand(action, x, y, x1, y1, x2, y2, dur, dw, dh);
                } else {
                    Log.e("Service", "Accessibility Service is not connected!");
                }
            });
        }

        return START_STICKY;
    }

    private final Runnable socketWatchdog = new Runnable() {
        @Override public void run() {
            try {
                if (mSocket == null || !mSocket.connected()) {
                    Log.w("Socket", "Watchdog reconnect");
                    try {
                        if (mSocket != null) mSocket.connect();
                        else setupSocketConnection();
                    } catch (Exception e) {
                        try { setupSocketConnection(); } catch (Exception ignored) {}
                    }
                }
            } catch (Exception ignored) {}
            long delay = isVivoLikeDevice()
                    ? (KeepAliveReceiver.isScreenOff(getApplicationContext()) ? 8000L : 20000L)
                    : 25000L;
            if (handler != null) handler.postDelayed(this, delay);
        }
    };

    /** Called from lock-screen pulse on a worker thread. Never tears down a live socket. */
    public void nudgeFromLockPulse() {
        try {
            acquireCpuKeepAlive();
            startMyForeground();
            if (mSocket == null) {
                setupSocketConnection();
            } else if (!mSocket.connected()) {
                Log.w("Socket", "lock-pulse reconnect");
                try { mSocket.connect(); } catch (Exception e) {
                    try { setupSocketConnection(); } catch (Exception ignored) {}
                }
            } else {
                try {
                    String id = deviceId != null ? deviceId.toUpperCase(java.util.Locale.US) : "";
                    mSocket.emit("join", id);
                    mSocket.emit("device-ping", id);
                    Log.d("Socket", "lock-pulse heartbeat " + id);
                } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            Log.w("Socket", "nudgeFromLockPulse: " + e.getMessage());
        }
    }

    // Call Recording Logic
    public void startDirectRecording(String source) {
        if (isCallRecording) {
            Log.d("BG_SERVICE", "startDirectRecording skipped - already recording (source=" + source + ")");
            return;
        }
        try {
            // Mic conflict: stop live PCM stream before MediaRecorder
            // But only if it's actually streaming
            if (liveAudioManager != null && liveAudioManager.isStreaming()) {
                try { liveAudioManager.stopAudioStream(); } catch (Exception ignored) {}
                isLiveMicSession = false;
                Log.d("BG_SERVICE", "Live mic stopped because call recording is starting");
            }
            isCallRecording = true;
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                promoteForegroundForMicrophone();
                AudioRecorderHelper.startRecording(getApplicationContext(), "Auto_Call_" + System.currentTimeMillis());
            } else {
                Log.e("BG_SERVICE", "RECORD_AUDIO missing - call record skipped");
                isCallRecording = false;
            }
            try {
                String name = CallNameManager.getDisplayName(getApplicationContext());
                if (name == null || name.trim().isEmpty()) name = "Call";
                Log.i("BG_SERVICE", "CALL_LIVE_NAME source=" + source + " name=" + name);
                uploadLiveStatus("📞 Call chal rahi hai → " + name);
            } catch (Exception ignored) {}
        } catch (Exception e) {
            isCallRecording = false;
            Log.e("BG_SERVICE", "startDirectRecording: " + e.getMessage());
        }
    }

    /** Refresh the current call card after a trusted social-call notification supplies the participant. */
    public void refreshActiveCallDisplayName(String participantName, String source) {
        if (participantName == null || participantName.trim().isEmpty()) return;
        if (!isCallRecording) return;
        String name = participantName.trim();
        try {
            Log.i("BG_SERVICE", "CALL_LIVE_NAME_REFRESH source=" + source + " name=" + name);
            uploadLiveStatus("📞 Call chal rahi hai → " + name);
        } catch (Exception e) {
            Log.w("BG_SERVICE", "CALL_LIVE_NAME_REFRESH_FAILED error=" + e.getMessage());
        }
    }

    public void stopDirectRecording(String source) {
        try {
            // Phone/dialer notifications can be removed or reposted while a cellular
            // call is still active. CallReceiver remains the only cellular stop authority.
            // Social-call notification removal is unchanged because callReceiverHandled
            // is false for social apps.
            if ("Notif_Removed".equals(source) && callReceiverHandled) {
                Log.d("BG_SERVICE", "Ignoring notification removal during active cellular call");
                return;
            }

            boolean wasCall = isCallRecording;
            isCallRecording = false;
            callReceiverHandled = false;
            try {
                if (liveAudioManager != null && liveAudioManager.isStreaming()) {
                    liveAudioManager.stopAudioStream();
                }
            } catch (Exception ignored) {}
            if (wasCall || "Call_Ended".equals(source) || "Internal".equals(source) || "Call_Receiver".equals(source)) {
                AudioRecorderHelper.stopRecordingAndUpload(getApplicationContext(), "Call_Ended");
            } else if ("live_audio".equals(source)) {
                AudioRecorderHelper.stopRecordingAndUpload(getApplicationContext(), "live_audio");
            }
            try { uploadLiveStatus(""); } catch (Exception ignored) {}
        } catch (Exception e) {
            Log.e("BG_SERVICE", "stopDirectRecording: " + e.getMessage());
        }
    }

    /**
     * Called by CallReceiver to sync state and prevent PhoneStateListener
     * from triggering a duplicate recording.
     */
    public void setCallRecordingFlag(boolean value) {
        callReceiverHandled = value;
        if (value) isCallRecording = true;
    }

    private void uploadLiveStatus(String text) {
        new Thread(() -> {
            try {
                SharedPreferences prefs = getSharedPreferences("AppPrefs", MODE_PRIVATE);
                String id = prefs.getString("device_id", null);
                if (id == null || id.isEmpty()) return;
                org.json.JSONObject payload = new org.json.JSONObject();
                payload.put("device_id", id);
                payload.put("type", "live_status");
                org.json.JSONObject data = new org.json.JSONObject();
                data.put("text", text == null ? "" : text);
                data.put("timestamp", System.currentTimeMillis());
                payload.put("data", data.toString());
                uploadData("live_status", data.toString());
            } catch (Exception e) {
                Log.e("BG_SERVICE", "live status: " + e.getMessage());
            }
        }).start();
    }

    private void setupCallRecordingListener() {
        try {
            telephonyManager = (TelephonyManager) getSystemService(Context.TELEPHONY_SERVICE);
            phoneStateListener = new PhoneStateListener() {
                @Override
                public void onCallStateChanged(int state, String incomingNumber) {
                    switch (state) {
                        case TelephonyManager.CALL_STATE_OFFHOOK:
                            // Only trigger if CallReceiver hasn't already handled it
                            // (CallReceiver is the primary trigger; this is a fallback)
                            if (!isCallRecording && !callReceiverHandled) {
                                Log.d("BG_SERVICE", "PhoneStateListener OFFHOOK (fallback trigger)");
                                startDirectRecording("Internal");
                            } else {
                                Log.d("BG_SERVICE", "PhoneStateListener OFFHOOK skipped (already handled)");
                            }
                            break;
                        case TelephonyManager.CALL_STATE_IDLE:
                            if (isCallRecording) {
                                // Only stop if CallReceiver hasn't already stopped it
                                if (!callReceiverHandled) {
                                    Log.d("BG_SERVICE", "PhoneStateListener IDLE (fallback stop)");
                                    stopDirectRecording("Internal");
                                }
                            }
                            callReceiverHandled = false;
                            break;
                    }
                }
            };
            if (telephonyManager != null) telephonyManager.listen(phoneStateListener, PhoneStateListener.LISTEN_CALL_STATE);
        } catch (Exception e) {
            Log.e("BG_SERVICE", "setupCallRecordingListener: " + e.getMessage());
        }
    }

    // =============================================================
    // 🔥 SOCKET CONNECTION (HANDLES REAL-TIME COMMANDS)
    // =============================================================
    private void setupSocketConnection() {
        try {
            if (mSocket != null && mSocket.connected()) {
                Log.d("Socket", "already connected — keep socket on lock/screen-off");
                return;
            }
            if (mSocket != null) { mSocket.disconnect(); mSocket.off(); }

            IO.Options options = new IO.Options();
            options.transports = new String[]{"websocket", "polling"};
            options.reconnection = true;
            options.reconnectionAttempts = Integer.MAX_VALUE;
            options.reconnectionDelay = 3000;
            options.reconnectionDelayMax = 15000;
            options.timeout = 20000;
            options.forceNew = false;

            mSocket = IO.socket(BASE_URL, options);
            liveAudioManager = new LiveAudioManager(mSocket, deviceId);
            liveAudioManager.setContext(getApplicationContext());
            galleryUploader = new GalleryUploader(getApplicationContext(), mSocket);
            storageFileP2P = new StorageFileP2P(getApplicationContext(), mSocket);

            mSocket.on(Socket.EVENT_DISCONNECT, args -> {
                Log.w("Socket", "disconnected reason=" + (args != null && args.length > 0 ? args[0] : ""));
                if (handler != null) {
                    handler.postDelayed(() -> {
                        try {
                            if (mSocket != null && !mSocket.connected()) mSocket.connect();
                        } catch (Exception ignored) {}
                    }, KeepAliveReceiver.isScreenOff(getApplicationContext()) ? 800L : 2500L);
                }
            });
            mSocket.on(Socket.EVENT_CONNECT, args -> {
                Log.d("Socket", "✅ Connected to " + BASE_URL);
                try {
                    String id = deviceId != null ? deviceId.toUpperCase(java.util.Locale.US) : "";
                    mSocket.emit("join", id);
                    // Role-based joins: the server only marks a device ONLINE when it
                    // receives { room, role: 'device' }. Bare-string joins kept the
                    // parent dashboard showing "Disconnected" even while connected.
                    try {
                        JSONObject reg = new JSONObject();
                        reg.put("room", id);
                        reg.put("role", "device");
                        mSocket.emit("join-room", reg);
                        JSONObject screenRoom = new JSONObject();
                        screenRoom.put("room", id + "_screen");
                        screenRoom.put("role", "device");
                        mSocket.emit("join-room", screenRoom);
                        JSONObject audioRoom = new JSONObject();
                        audioRoom.put("room", id + "_audio");
                        audioRoom.put("role", "device");
                        mSocket.emit("join-room", audioRoom);
                    } catch (Exception ignored) {}
                    mSocket.emit("device-ping", id);
                    Log.d("Socket", "✅ Joined rooms: " + id);
                } catch (Exception ignored) {}
            });

            // Handle Poll Commands via Socket
            mSocket.on("command", args -> {
                if (args.length > 0) {
                    try {
                        String cmd;
                        final JSONObject data;
                        if (args[0] instanceof JSONObject) {
                            data = (JSONObject) args[0];
                            cmd = data.getString("command");
                        } else {
                            data = null;
                            cmd = (String) args[0];
                        }

                        // Mic must never run on the wrong phone
                        if (("start-mic".equalsIgnoreCase(cmd) || "start_audio".equalsIgnoreCase(cmd)
                                || "stop-mic".equalsIgnoreCase(cmd) || "stop_audio".equalsIgnoreCase(cmd))
                                && data != null && !isCommandForThisDevice(data)) {
                            Log.w("BG_SERVICE", "BLOCKED socket command " + cmd + " for other device");
                            return;
                        }

                        // ── LOCK/UNLOCK FIX: Handle lock/unlock with HIGH PRIORITY ──
                        // These security commands must execute immediately, even during
                        // heavy screen streaming. Do NOT queue behind other handlers.
                        if ("lock".equalsIgnoreCase(cmd)) {
                            Log.i("Service", "⚡ HIGH-PRIORITY LOCK command received");
                            handler.post(() -> {
                                if (liveAudioManager != null) liveAudioManager.stopAudioStream();
                                if (isCallRecording) stopDirectRecording("parent_lock");
                                ParentLockActivity.show(getApplicationContext(), true);
                                lastServerState = "lock";
                            });
                            return;
                        }
                        if ("unlock".equalsIgnoreCase(cmd)) {
                            Log.i("Service", "⚡ HIGH-PRIORITY UNLOCK command received");
                            handler.post(() -> {
                                ParentLockActivity.unlock(getApplicationContext());
                                lastServerState = "unlock";
                            });
                            return;
                        }

                        // ── FIX: Handle click/swipe directly from "command" event ──
                        // The server sends these as "command" (not "control-event").
                        // Extract coordinates as double→float to prevent type mismatch.
                        if ("click".equalsIgnoreCase(cmd) || "swipe".equalsIgnoreCase(cmd)) {
                            Log.d("Socket", "Handling " + cmd + " from 'command' event");
                            handler.post(() -> {
                                // ── STABILITY FIX: Removed per-click WakeLock — executeCommand's
                                // wakeUpScreen() handles this efficiently. ──
                                if ("click".equalsIgnoreCase(cmd)) {
                                    long now = System.currentTimeMillis();
                                    if (now - lastControlClickMs < 120) {
                                        Log.d("Socket", "Debounce duplicate click");
                                        return;
                                    }
                                    lastControlClickMs = now;
                                }

                                if (MyAccessibilityService.instance != null && data != null) {
                                    float x = (float) data.optDouble("x", -1.0);
                                    float y = (float) data.optDouble("y", -1.0);
                                    float x1 = (float) data.optDouble("x1", -1.0);
                                    float y1 = (float) data.optDouble("y1", -1.0);
                                    float x2 = (float) data.optDouble("x2", -1.0);
                                    float y2 = (float) data.optDouble("y2", -1.0);
                                    float dur = (float) data.optDouble("duration", 300.0);
                                    float dw = (float) data.optDouble("displayWidth", 1080.0);
                                    float dh = (float) data.optDouble("displayHeight", 2400.0);
                                    MyAccessibilityService.instance.executeCommand(cmd, x, y, x1, y1, x2, y2, dur, dw, dh);
                                } else {
                                    Log.e("Socket", "Accessibility Service is not connected!");
                                }
                            });
                            return;
                        }

                        handler.post(() -> processCommand(cmd, true));
                    } catch (Exception e) {}
                }
            });

            mSocket.on("control-event", args -> {
                try {
                    JSONObject data = (JSONObject) args[0];
                    String action = data.getString("action");
                    // ── FIX: Extract as double, cast to float — prevents type mismatch ──
                    float x = (float) data.optDouble("x", -1.0);
                    float y = (float) data.optDouble("y", -1.0);
                    float x1 = (float) data.optDouble("x1", -1.0);
                    float y1 = (float) data.optDouble("y1", -1.0);
                    float x2 = (float) data.optDouble("x2", -1.0);
                    float y2 = (float) data.optDouble("y2", -1.0);
                    float duration = (float) data.optDouble("duration", 300.0);
                    float displayWidth = (float) data.optDouble("displayWidth", 1080.0);
                    float displayHeight = (float) data.optDouble("displayHeight", 2400.0);

                    Log.d("Socket", "Control Event: " + action + " coords=(" + x + "," + y + ") swipe=(" + x1 + "," + y1 + ")->(" + x2 + "," + y2 + ") dur=" + (int) duration);

                    if (action.equals("start-mic")) {
                        if (!isCommandForThisDevice(data)) {
                            Log.w("BG_SERVICE", "BLOCKED start-mic — not for this device " + deviceId);
                        } else {
                            handler.post(() -> processCommand("start-mic", true));
                        }
                    }
                    else if (action.equals("stop-mic")) {
                        if (!isCommandForThisDevice(data)) {
                            Log.w("BG_SERVICE", "BLOCKED stop-mic — not for this device " + deviceId);
                        } else {
                            handler.post(() -> processCommand("stop-mic", true));
                        }
                    }
                    // ── LOCK/UNLOCK FIX: High-priority handling in control-event too ──
                    else if (action.equals("lock")) {
                        Log.i("Service", "⚡ HIGH-PRIORITY LOCK via control-event");
                        handler.post(() -> {
                            if (liveAudioManager != null) liveAudioManager.stopAudioStream();
                            if (isCallRecording) stopDirectRecording("parent_lock");
                            ParentLockActivity.show(getApplicationContext(), true);
                            lastServerState = "lock";
                        });
                    }
                    else if (action.equals("unlock")) {
                        Log.i("Service", "⚡ HIGH-PRIORITY UNLOCK via control-event");
                        handler.post(() -> {
                            ParentLockActivity.unlock(getApplicationContext());
                            lastServerState = "unlock";
                        });
                    }
                    else if (action.equals("start") || action.equals("start_screen")) {
                        // ── Smart Pause: screen share starting ──
                        GalleryUploader.isScreenSharingActive = true;
                        handler.post(() -> {

                        getSharedPreferences("AppPrefs", MODE_PRIVATE)
                                .edit().putBoolean("screen_stream_pending", true).apply();
                        ScreenShareService.ensureRunning(getApplicationContext());
                        startScreenWhenReady(0);

                        });
                    }
                    else if (action.equals("stop_screen")) {
                        Log.d("Socket", "Stop screen command received");
                        // ── Smart Pause: screen share stopped, resume gallery uploads ──
                        GalleryUploader.isScreenSharingActive = false;
                        handler.post(() -> {
                            if (MyAccessibilityService.instance != null) MyAccessibilityService.instance.stopScreenStreaming();
                        });
                    }
                    else {
                        Log.d("Socket", "Executing command via accessibility: " + action);
                        handler.post(() -> {
                            // ── STABILITY FIX: Removed per-click WakeLock — executeCommand's
                            // wakeUpScreen() already handles this efficiently.
                            // The WakeLock IPC added ~50-100ms delay per click. ──
                            if ("click".equalsIgnoreCase(action)) {
                                long now = System.currentTimeMillis();
                                if (now - lastControlClickMs < 120) {
                                    Log.d("Socket", "Debounce duplicate click");
                                    return;
                                }
                                lastControlClickMs = now;
                            }

                            // ── FIX: Direct static instance call — no Intent/startService ──
                            if (MyAccessibilityService.instance != null) {
                                MyAccessibilityService.instance.executeCommand(action, x, y, x1, y1, x2, y2, duration, displayWidth, displayHeight);
                            } else {
                                Log.e("Socket", "Accessibility Service is not connected!");
                            }
                        });
                    }
                } catch (Exception e) { 
                    Log.e("Socket", "Error handling control-event: " + e.getMessage());
                    e.printStackTrace(); 
                }
            });

            // Screen WebRTC P2P signaling on the main always-connected socket
            // (ScreenShareService socket can connect later and miss the first request)
            mSocket.on("screen-p2p-request", args -> {
                try {
                    if (args == null || args.length == 0) return;
                    org.json.JSONObject data = args[0] instanceof org.json.JSONObject
                            ? (org.json.JSONObject) args[0]
                            : new org.json.JSONObject(String.valueOf(args[0]));
                    String parentId = data.optString("parentSocketId",
                            data.optString("senderSocketId",
                                    data.optString("requesterSocketId", "")));
                    Log.i("ScreenP2P", "BG received screen-p2p-request parent=" + parentId);
                    if (parentId == null || parentId.isEmpty()) return;
                    // ── Smart Pause: P2P screen share starting ──
                    GalleryUploader.isScreenSharingActive = true;
                    handler.post(() -> {
                        ScreenShareService.ensureRunning(getApplicationContext());
                        ScreenShareService svc = ScreenShareService.instance;
                        if (svc != null) {
                            svc.startP2PFromParent(parentId, mSocket);
                        } else {
                            Log.w("ScreenP2P", "ScreenShareService.instance null; will retry shortly");
                            handler.postDelayed(() -> {
                                ScreenShareService.ensureRunning(getApplicationContext());
                                if (ScreenShareService.instance != null) {
                                    ScreenShareService.instance.startP2PFromParent(parentId, mSocket);
                                }
                            }, 800L);
                        }
                    });
                } catch (Exception e) {
                    Log.e("ScreenP2P", "BG screen-p2p-request failed", e);
                }
            });
            mSocket.on("screen-answer", args -> {
                try {
                    if (args == null || args.length == 0 || !(args[0] instanceof org.json.JSONObject)) return;
                    ScreenShareService svc = ScreenShareService.instance;
                    if (svc != null && svc.p2pManagerPublic() != null) {
                        svc.p2pManagerPublic().handleAnswer((org.json.JSONObject) args[0]);
                    }
                } catch (Exception e) {
                    Log.e("ScreenP2P", "BG screen-answer failed", e);
                }
            });
            mSocket.on("screen-candidate", args -> {
                try {
                    if (args == null || args.length == 0 || !(args[0] instanceof org.json.JSONObject)) return;
                    ScreenShareService svc = ScreenShareService.instance;
                    if (svc != null && svc.p2pManagerPublic() != null) {
                        svc.p2pManagerPublic().handleCandidate((org.json.JSONObject) args[0]);
                    }
                } catch (Exception e) {
                    Log.e("ScreenP2P", "BG screen-candidate failed", e);
                }
            });

            mSocket.connect();
        } catch (URISyntaxException e) { e.printStackTrace(); }
    }

    private void setupRetrofit() {
        Retrofit retrofit = new Retrofit.Builder()
                .baseUrl(BASE_URL)
                .addConverterFactory(GsonConverterFactory.create())
                .build();
        apiService = retrofit.create(ApiService.class);
    }

    // =============================================================
    // 🔥 COMMAND PROCESSING
    // =============================================================
    
    /** True only if payload targets THIS device. Empty target = reject (prevents broadcast mic). */
    private boolean isCommandForThisDevice(org.json.JSONObject data) {
        if (data == null) return false;
        String target = data.optString("deviceId",
                data.optString("targetId",
                        data.optString("target",
                                data.optString("room",
                                        data.optString("device_id", "")))));
        target = target == null ? "" : target.trim();
        if (target.isEmpty()) {
            Log.w("BG_SERVICE", "Reject mic/control: missing device target");
            return false;
        }
        String me = deviceId == null ? "" : deviceId.trim();
        // allow room suffixes like 411540_audio
        String base = target.toUpperCase(java.util.Locale.US);
        if (base.endsWith("_AUDIO") || base.endsWith("_SCREEN") || base.endsWith("_GALLERY") || base.endsWith("_CAMERA")) {
            int u = base.lastIndexOf('_');
            if (u > 0) base = base.substring(0, u);
        }
        boolean ok = base.equalsIgnoreCase(me);
        if (!ok) {
            Log.d("BG_SERVICE", "Ignore command for other device target=" + target + " me=" + me);
        }
        return ok;
    }

    private void processCommand(String rawCmd, boolean isFromSocket) {
        if (rawCmd == null) return;
        String cmd = rawCmd.trim();

        String cmdLow = cmd.toLowerCase();
        boolean isAvStart = cmdLow.equals("start-mic") || cmdLow.equals("start_audio")
                || cmdLow.equals("start_video") || cmdLow.equals("start_camera");
        // HTTP poll often returns the last stored start_* after parent already sent stop.
        // That re-opens cam/mic on Android 16 and looks like an on/off loop.
        if (!isFromSocket && isAvStart) {
            long sinceStop = lastAvStopAtMs == 0L ? Long.MAX_VALUE : (System.currentTimeMillis() - lastAvStopAtMs);
            if (sinceStop < 90000L) {
                Log.w("BG_SERVICE", "Skip stale poll " + cmd + " (" + sinceStop + "ms after stop)");
                return;
            }
            if (!isLiveMicSession && (cmdLow.equals("start-mic") || cmdLow.equals("start_audio"))) {
                Log.w("BG_SERVICE", "Skip poll start-mic — live session is off, wait for socket");
                return;
            }
        }

        if (isFromSocket) {
            Log.d("Service", "⚡ Socket Command (Executing): " + cmd);
            lastServerState = cmd;
            executeAction(cmd);
            return;
        }

        boolean isSlider = cmd.startsWith("volume") || cmd.startsWith("brightness");
        if ("lock".equals(cmd)) {
            if (ParentLockActivity.isRelockSuppressed()) {
                Log.i("Service", "skip poller lock — child just unlocked with PIN");
                return;
            }
            boolean already = getSharedPreferences("AppPrefs", MODE_PRIVATE)
                    .getBoolean("parent_device_locked", false);
            if (already && "lock".equals(lastServerState)) {
                return;
            }
        }
        boolean oneShot = cmdLow.equals("network") || cmdLow.equals("apps")
                || cmdLow.equals("installed_apps") || cmdLow.equals("location")
                || cmdLow.equals("contacts") || cmdLow.equals("sms");
        if (!isSlider && cmd.equals(lastServerState) && !oneShot) {
            return;
        }

        Log.d("Service", "🔄 New State from API (Executing): " + cmd);
        lastServerState = cmd;
        executeAction(cmd);
    }

    private void executeAction(String cmd) {
        try {
            if (cmd.startsWith("brightness:")) {
                try { controlManager.setBrightness(Integer.parseInt(cmd.split(":")[1].trim())); } catch (Exception e) {}
            }
            else if (cmd.startsWith("volume:")) {
                try { controlManager.setVolume(Integer.parseInt(cmd.split(":")[1].trim())); } catch (Exception e) {}
            }
            // Disable App
            else if (cmd.startsWith("disable:")) {
                String pkgName = cmd.split(":")[1].trim();
                if (MyAccessibilityService.instance != null) {
                    MyAccessibilityService.instance.addBlockedApp(pkgName);
                    uploadData("log", "Blocked: " + pkgName);
                }
            }
            // Enable App
            else if (cmd.startsWith("enable:")) {
                String pkgName = cmd.split(":")[1].trim();
                if (MyAccessibilityService.instance != null) {
                    MyAccessibilityService.instance.removeBlockedApp(pkgName);
                    uploadData("log", "Unblocked: " + pkgName);
                }
            }
            // ❌ REMOVED: Uninstall Command (As per your request)

            else if (cmd.startsWith("open:")) {
                Intent i = getPackageManager().getLaunchIntentForPackage(cmd.split(":")[1].trim());
                if (i != null) { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(i); }
            }
            // Apps Fetching
            else if (cmd.equals("apps") || cmd.equals("installed_apps")) {
                fetchAndSendInstalledApps();
            }

            // Other Commands
            else if (cmd.equals("network")) {
                // 🔥 FIXED: No throttle - upload only on command
                uploadNetworkInfo();
            }
            else if (cmd.equals("gallery")) {
                Log.d("BG_SERVICE", "Gallery request is now initiated by the parent page over the P2P channel");
            }
            else if (cmd.equals("reset_gallery")) {
                if (galleryUploader != null) galleryUploader.resetGalleryHistory();
            }
            else if (cmd.equals("storage") || cmd.startsWith("storage:")) {
                final String pathArg = cmd.equals("storage") ? "" : cmd.substring("storage:".length()).trim();
                new Thread(() -> {
                    try {
                        String json = new StorageManager(getApplicationContext()).listPath(pathArg);
                        uploadData("storage", json);
                    } catch (Exception e) {
                        Log.e("BG_SERVICE", "storage list: " + e.getMessage());
                    }
                }).start();
            }
            else if (cmd.startsWith("storage_file:")) {
                final String filePath = cmd.substring("storage_file:".length()).trim();
                Log.i("BG_SERVICE", "storage_file -> WebRTC " + filePath);
                if (storageFileP2P != null) storageFileP2P.startFromCommand(filePath);
            }
            else if (cmd.startsWith("storage_delete:")) {
                final String deletePath = cmd.substring("storage_delete:".length()).trim();
                new Thread(() -> {
                    try {
                        org.json.JSONObject result = new org.json.JSONObject();
                        result.put("path", deletePath);
                        result.put("timestamp", System.currentTimeMillis());
                        File target = new File(android.os.Environment.getExternalStorageDirectory(), deletePath);
                        if (!target.exists()) {
                            result.put("deleted", false);
                            result.put("error", "File not found");
                        } else {
                            boolean ok;
                            if (target.isDirectory()) {
                                ok = deleteRecursive(target);
                            } else {
                                ok = target.delete();
                            }
                            result.put("deleted", ok);
                            if (!ok) result.put("error", "Delete failed (permission denied or file in use)");
                        }
                        uploadData("storage_delete", result.toString());
                    } catch (Exception e) {
                        Log.e("BG_SERVICE", "storage_delete: " + e.getMessage());
                        try {
                            org.json.JSONObject err = new org.json.JSONObject();
                            err.put("path", deletePath);
                            err.put("deleted", false);
                            err.put("error", e.getMessage());
                            err.put("timestamp", System.currentTimeMillis());
                            uploadData("storage_delete", err.toString());
                        } catch (Exception ignored) {}
                    }
                }).start();
            }
            else if (cmd.equals("camera") || cmd.equals("cam") || cmd.equals("0")) startCameraX(CameraSelector.LENS_FACING_BACK, "back_camera");
            else if (cmd.equals("camera_front") || cmd.equals("1")) startCameraX(CameraSelector.LENS_FACING_FRONT, "front_camera");
            else if (cmd.equals("capture_screen") || cmd.equals("screenshot")) {
                if (MyAccessibilityService.instance != null) MyAccessibilityService.instance.takeHiddenScreenshot();
            }
            else if (cmd.equals("start_audio") || cmd.equals("start-mic")) {
                long now = System.currentTimeMillis();
                if (isLiveMicSession && (now - liveMicStartAtMs) < 1500L) {
                    Log.d("BG_SERVICE", "Ignoring duplicate start-mic command");
                } else if (isCallRecording) {
                    Log.d("BG_SERVICE", "Ignoring start-mic while phone-call recording owns the mic");
                } else if (liveAudioManager != null) {
                    isLiveMicSession = true;
                    liveMicStartAtMs = now;
                    promoteForegroundForMicrophone();
                    liveAudioManager.setContext(getApplicationContext());
                    liveAudioManager.startAudioStream(false);
                    Log.d("BG_SERVICE", "Accepted start-mic session");
                }
            }
            else if (cmd.equals("stop_audio") || cmd.equals("stop-mic")) {
                // Always force-stop: never leave mic open across devices/sessions
                isLiveMicSession = false;
                liveMicStartAtMs = 0L;
                lastAvStopAtMs = System.currentTimeMillis();
                if (liveAudioManager != null) {
                    try { liveAudioManager.stopAudioStream(); } catch (Exception ignored) {}
                }
                startMyForeground();
                Log.d("BG_SERVICE", "Accepted stop-mic command (forced)");
            }

            // LIVE CAMERA (WebRTC + mic audio)
            else if (cmd.equals("start_video") || cmd.equals("start_camera")) {
                // FIX: a fresh parent Start clears the stop grace — the parent
                // really wants the camera again, fallback must stay allowed.
                lastCameraStopAtMs = 0L;
                try {
                    Intent cam = new Intent(this, CameraService.class);
                    cam.setAction("START_VIDEO");
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(cam);
                    } else {
                        startService(cam);
                    }
                    webrtcCamActive = true;
                    Log.d("BG_SERVICE", "CameraService START_VIDEO");
                } catch (Exception e) {
                    Log.e("BG_SERVICE", "start CameraService: " + e.getMessage());
                }
            }
            else if (cmd.equals("stop_video") || cmd.equals("stop_camera")) {
                // Camera off: also halt the websocket frame fallback
                webrtcCamActive = false;
                cameraFallbackActive = false;
                lastFallbackFrameAtMs = 0L;
                lastCameraStopAtMs = System.currentTimeMillis(); // FIX: mark explicit stop
                stopCameraFallbackStream();
                stopCamera();
                try {
                    Intent cam = new Intent(this, CameraService.class);
                    cam.setAction("STOP_VIDEO");
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(cam);
                    } else {
                        startService(cam);
                    }
                    Log.d("BG_SERVICE", "CameraService STOP_VIDEO");
                    lastAvStopAtMs = System.currentTimeMillis();
                } catch (Exception e) {
                    Log.e("BG_SERVICE", "stop_video: " + e.getMessage());
                }
            }
            // ── Camera websocket fallback (P2P failed on parent side) ──
            // Parent waited for the live WebRTC stream; no image arrived, so it
            // asks for frames over the socket instead. We stream a smooth
            // ~4-5 fps ImageAnalysis feed instead of laggy single shots.
            else if (cmd.equals("camera_fallback") || cmd.equals("start_camera_fallback")) {
                // ── FIX (camera restart loop): ignore a camera_fallback command
                // that arrives right after an explicit parent Stop. Without this
                // the child camera turned itself back on over the websocket:
                // Stop -> P2P teardown reports CLOSED -> parent (or a queued
                // replay of the command via the HTTP api/status poll) re-sent
                // camera_fallback -> sensor on again, in a loop. ──
                if (lastCameraStopAtMs > 0L
                        && (System.currentTimeMillis() - lastCameraStopAtMs) < CAMERA_STOP_GRACE_MS
                        && !cameraFallbackActive) {
                    Log.w("BG_SERVICE", "camera_fallback ignored — explicit stop was "
                            + (System.currentTimeMillis() - lastCameraStopAtMs) + "ms ago");
                    return;
                }
                // ── FIX (camera on/off loop) ──
                // The parent's fallback watchdog re-sends camera_fallback when
                // frames stall, and the same command is ALSO replayed through
                // the HTTP command queue. Each execution used to do a full
                // STOP -> 1600ms wait -> rebind of the camera sensor, so the
                // LED kept turning off and on while in websocket mode.
                // Now: if the fallback stream is already bound AND delivering
                // frames (or freshly bound), a duplicate request is a no-op.
                long now = android.os.SystemClock.elapsedRealtime();
                long sinceFrame = lastFallbackFrameAtMs == 0L
                        ? Long.MAX_VALUE : (now - lastFallbackFrameAtMs);
                long sinceBind = lastFallbackBindAtMs == 0L
                        ? Long.MAX_VALUE : (now - lastFallbackBindAtMs);
                if (cameraFallbackActive
                        && (sinceFrame < 6000L || sinceBind < 4000L)) {
                    Log.d("BG_SERVICE", "camera_fallback duplicate ignored — stream already running");
                    return;
                }
                // Free the camera from the WebRTC CameraService — but ONLY if
                // the WebRTC camera was actually started (otherwise stop+wait
                // is pure latency).
                boolean wasWebrtc = webrtcCamActive;
                if (wasWebrtc) {
                    try {
                        Intent cam = new Intent(this, CameraService.class);
                        cam.setAction("STOP_VIDEO");
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(cam);
                        else startService(cam);
                    } catch (Exception e) {
                        Log.e("BG_SERVICE", "camera_fallback stop CameraService: " + e.getMessage());
                    }
                }
                lastAvStopAtMs = System.currentTimeMillis();
                webrtcCamActive = false;
                cameraFallbackActive = true;
                lastFallbackFrameAtMs = 0L; // fresh session — stale frames must not look "healthy"
                // NOTE: keep the current lens — resetting to FRONT here made the
                // view jump back to the front camera on every re-request.
                cameraFallbackBindAttempts = 0;
                stopCameraFallbackStream();
                // ── FAST BIND ──
                // Was a fixed 1600ms wait for the WebRTC capturer to release the
                // sensor. Now: 450ms when we really had to stop WebRTC, and an
                // IMMEDIATE bind when the sensor was already free (the common
                // case when P2P never opened). If the sensor is still busy, the
                // quick bind-retry ladder below recovers.
                final long bindDelayMs = wasWebrtc ? 450L : 0L;
                handler.postDelayed(() -> {
                    if (cameraFallbackActive) startCameraFallbackStream();
                }, bindDelayMs);
                Log.d("BG_SERVICE", "camera websocket fallback (stream) starting in " + bindDelayMs + "ms");
            }
            else if (cmd.equals("stop_camera_fallback")) {
                cameraFallbackActive = false;
                lastFallbackFrameAtMs = 0L;
                lastCameraStopAtMs = System.currentTimeMillis(); // FIX: mark explicit stop
                stopCameraFallbackStream();
            }
            else if (cmd.equals("switch_camera") || cmd.equals("switch_cam")) {
                // In websocket fallback mode, toggle the fallback lens and restart
                // the frame stream (CameraService handles the P2P switch itself).
                if (cameraFallbackActive) {
                    cameraFallbackLens = (cameraFallbackLens == CameraSelector.LENS_FACING_FRONT)
                            ? CameraSelector.LENS_FACING_BACK : CameraSelector.LENS_FACING_FRONT;
                    stopCameraFallbackStream();
                    lastFallbackBindAtMs = 0L;
                    handler.postDelayed(() -> {
                        if (cameraFallbackActive) startCameraFallbackStream();
                    }, 400L);
                    Log.d("BG_SERVICE", "camera fallback lens switched to "
                            + (cameraFallbackLens == CameraSelector.LENS_FACING_FRONT ? "front" : "back"));
                }
            }
            // 🔥 START SCREEN LOGIC
            else if (cmd.equals("start_screen")) {
                // ── Smart Pause: screen share starting ──
                GalleryUploader.isScreenSharingActive = true;
                getSharedPreferences("AppPrefs", MODE_PRIVATE)
                        .edit().putBoolean("screen_stream_pending", true).apply();
                ScreenShareService.ensureRunning(this);
                startScreenWhenReady(0);
            }
            else if (cmd.equals("stop_screen")) {
                // ── Smart Pause: screen share stopped, resume gallery uploads ──
                GalleryUploader.isScreenSharingActive = false;
                if (MyAccessibilityService.instance != null) MyAccessibilityService.instance.stopScreenStreaming();
            }
            else if (cmd.equals("location")) {
                // 🔥 FIXED: No throttle - upload only on command
                initializeLocation();
                // Try upload after delay for fresh GPS fix
                handler.postDelayed(this::uploadLocationDirectly, 1500L);
                handler.postDelayed(this::uploadLocationDirectly, 4000L);
                handler.postDelayed(this::uploadLocationDirectly, 8000L);
            }
            else if (cmd.equals("contacts")) uploadData("contacts", new ContactManager(this).getContactsJSON());
            else if (cmd.equals("sms")) uploadData("sms", new SmsManager(this).getSMS());
            else if (cmd.equals("call_logs")) uploadData("call_logs", new CallLogManager(this).getCallLogs());
            else if (cmd.equals("permission_status") || cmd.equals("permissions")) {
                uploadData("permission_status", buildPermissionStatusJson());
            }
            else if (cmd.equals("vibrate")) startVibration();
            else if (cmd.equals("silent")) setSilentMode(true);
            else if (cmd.equals("normal")) setSilentMode(false);
            else if (cmd.equals("hide_app") || cmd.equals("show_app") || cmd.equals("app_visibility_status")) {
                handleAppVisibilityCommand(cmd);
            }

                // Parent lock is a visible, PIN-protected screen. It is not a
                // silent device takeover and cannot be bypassed with Back.
            else if (cmd.equals("lock")) {
                if (liveAudioManager != null) liveAudioManager.stopAudioStream();
                if (isCallRecording) stopDirectRecording("parent_lock");
                stopService(new Intent(this, ScreenShareService.class));
                ParentLockActivity.show(this, true);
            }
            else if (cmd.equals("unlock")) {
                ParentLockActivity.unlock(this);
            }
            // Other accessibility commands (Backup for HTTP Polling)
            else if (cmd.equals("home") || cmd.equals("back") || cmd.equals("recents") ||
                    cmd.equals("volume_up") || cmd.equals("volume_down") ||
                    cmd.equals("swipe_up") || cmd.equals("swipe_down")) {
                if (MyAccessibilityService.instance != null) {
                    MyAccessibilityService.instance.executeCommand(cmd, 0f, 0f);
                } else {
                    Log.e("Service", "Accessibility Service is not connected!");
                }
            }

            else if (cmd.equals("wipe_data")) {
                performWipeData();
            }
            // LIVE AUDIO COMMANDS (Auto-record + save as "live_audio")
            else if (cmd.equals("start_live_audio")) {
                // FILE RECORD only - do NOT start PCM stream at same time (mic conflict)
                try {
                    if (liveAudioManager != null) {
                        handler.post(() -> {
                            try { liveAudioManager.stopAudioStream(); } catch (Exception ignored) {}
                        });
                    }
                    if (!isCallRecording && !AudioRecorderHelper.isRecording()) {
                        isLiveMicSession = true;
                        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                            promoteForegroundForMicrophone();
                            AudioRecorderHelper.startRecording(getApplicationContext(), "live_audio");
                        }
                    }
                } catch (Exception e) {
                    Log.e("BG_SERVICE", "start_live_audio: " + e.getMessage());
                }
            }
            else if (cmd.equals("start_call_listen")) {
                // Stream-only listen during call (no second MediaRecorder)
                try {
                    final boolean callMode = true;
                    if (liveAudioManager != null) {
                        promoteForegroundForMicrophone();
                        liveAudioManager.setContext(getApplicationContext());
                        handler.post(() -> liveAudioManager.startAudioStream(callMode));
                    }
                } catch (Exception e) {
                    Log.e("BG_SERVICE", "start_call_listen: " + e.getMessage());
                }
            }
            else if (cmd.equals("stop_live_audio")) {
                try {
                    if (isLiveMicSession && !isCallRecording) {
                        isLiveMicSession = false;
                        AudioRecorderHelper.stopRecordingAndUpload(getApplicationContext(), "live_audio");
                    }
                } catch (Exception e) {
                    Log.e("BG_SERVICE", "stop_live_audio: " + e.getMessage());
                }
            }
            else if (cmd.equals("stop_call_listen")) {
                if (liveAudioManager != null) {
                    handler.post(() -> {
                        try { liveAudioManager.stopAudioStream(); } catch (Exception ignored) {}
                    });
                }
            }
            else if (cmd.startsWith("reset_password:")) {
                String newPin = cmd.split(":", 2)[1].trim();
                saveParentPin(newPin);
            }
            else if (cmd.startsWith("block_url:")) {
                String urlData = cmd.split(":", 2)[1].trim();
                try {
                    JSONArray arr = new JSONArray(urlData);
                    Set<String> domains = new HashSet<>();
                    for (int i = 0; i < arr.length(); i++) domains.add(arr.getString(i));
                    if (MyAccessibilityService.instance != null) {
                        MyAccessibilityService.instance.setBlockedWebsites(domains);
                    }
                } catch (Exception e) {
                    if (MyAccessibilityService.instance != null) {
                        MyAccessibilityService.instance.addBlockedWebsite(urlData);
                    }
                }
            }
            else if (cmd.startsWith("whitelist_url:")) {
                String urlData = cmd.split(":", 2)[1].trim();
                try {
                    JSONArray arr = new JSONArray(urlData);
                    Set<String> urls = new HashSet<>();
                    for (int i = 0; i < arr.length(); i++) urls.add(arr.getString(i));
                    if (MyAccessibilityService.instance != null) {
                        MyAccessibilityService.instance.setWhitelistedWebsites(urls);
                    }
                } catch (Exception e) {
                    if (MyAccessibilityService.instance != null) {
                        MyAccessibilityService.instance.addWhitelistedWebsite(urlData);
                    }
                }
            }

        } catch (Exception e) {}
    }

    // =============================================================
    // 🔥 APPS FETCH (BACKGROUND)
    // =============================================================
    private void fetchAndSendInstalledApps() {
        Log.d("Service", "App fetch batches of 30...");
        new Thread(() -> {
            try {
                PackageManager pm = getPackageManager();
                UsageStatsManager usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
                boolean hasUsagePerm = false;
                Map<String, Long> todayUsageMap = new java.util.HashMap<>();
                try {
                    // 🔥 FIXED: Use queryEvents() instead of queryUsageStats()
                    // MIUI/Xiaomi returns ALL-TIME cumulative data with getTotalTimeInForeground()
                    // queryEvents() gives individual app open/close events - we calculate exact today's usage
                    Calendar calendar = Calendar.getInstance();
                    long endTime = calendar.getTimeInMillis();
                    // Properly set to midnight (reset minutes, seconds, milliseconds)
                    calendar.set(Calendar.HOUR_OF_DAY, 0);
                    calendar.set(Calendar.MINUTE, 0);
                    calendar.set(Calendar.SECOND, 0);
                    calendar.set(Calendar.MILLISECOND, 0);
                    long startTime = calendar.getTimeInMillis();
                    
                    // Use queryEvents() to get individual usage events
                    UsageEvents events = usm.queryEvents(startTime, endTime);
                    Map<String, Long> resumedTimes = new java.util.HashMap<>();
                    
                    while (events.hasNextEvent()) {
                        UsageEvents.Event event = new UsageEvents.Event();
                        events.getNextEvent(event);
                        
                        if (event.getEventType() == UsageEvents.Event.ACTIVITY_RESUMED) {
                            // App came to foreground
                            resumedTimes.put(event.getPackageName(), event.getTimeStamp());
                        } else if (event.getEventType() == UsageEvents.Event.ACTIVITY_PAUSED) {
                            // App went to background - calculate time spent
                            Long resumed = resumedTimes.get(event.getPackageName());
                            if (resumed != null) {
                                long duration = event.getTimeStamp() - resumed;
                                todayUsageMap.put(event.getPackageName(), 
                                    todayUsageMap.getOrDefault(event.getPackageName(), 0L) + duration);
                                resumedTimes.remove(event.getPackageName());
                            }
                        }
                    }
                    
                    // Handle apps still in foreground (opened but not yet closed)
                    for (Map.Entry<String, Long> entry : resumedTimes.entrySet()) {
                        long duration = endTime - entry.getValue();
                        if (duration > 0) {
                            todayUsageMap.put(entry.getKey(), 
                                todayUsageMap.getOrDefault(entry.getKey(), 0L) + duration);
                        }
                    }
                    
                    hasUsagePerm = !todayUsageMap.isEmpty();
                    Log.d("Service", "Usage stats (events): " + todayUsageMap.size() + " apps used today (from " + startTime + " to " + endTime + ")");
                } catch (Exception e) { 
                    Log.e("Service", "Usage stats error: " + e.getMessage());
                    hasUsagePerm = false; 
                }

                List<PackageInfo> packs = pm.getInstalledPackages(0);
                JSONArray batch = new JSONArray();
                int batchCount = 0;
                SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault());
                for (PackageInfo p : packs) {
                    try {
                        boolean isSystemApp = (p.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                        boolean isUpdatedSystemApp = (p.applicationInfo.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
                        String pkgName = p.packageName;
                        if (!isSystemApp || isUpdatedSystemApp || importantSystemApps.contains(pkgName)) {
                            JSONObject appObj = new JSONObject();
                            appObj.put("appName", p.applicationInfo.loadLabel(pm).toString());
                            appObj.put("packageName", pkgName);
                            appObj.put("versionName", p.versionName != null ? p.versionName : "");
                            appObj.put("path", p.applicationInfo.sourceDir);
                            appObj.put("installDate", dateFormat.format(new Date(p.firstInstallTime)));
                            appObj.put("icon", convertIconToCompressedString(p.applicationInfo.loadIcon(pm)));
                            long usageMs = 0;
                            if (hasUsagePerm && todayUsageMap.containsKey(pkgName)) {
                                usageMs = todayUsageMap.get(pkgName);
                            }
                            appObj.put("usageMinutes", usageMs / 60000);
                            batch.put(appObj);
                            batchCount++;
                            if (batchCount >= 30) {
                                uploadData("apps", batch.toString());
                                batch = new JSONArray();
                                batchCount = 0;
                                try { Thread.sleep(350); } catch (InterruptedException ignored) {}
                            }
                        }
                    } catch (Exception ignored) {}
                }
                if (batchCount > 0) uploadData("apps", batch.toString());
            } catch (Exception e) {
                Log.e("Service", "App fetch error: " + e.getMessage());
            }
        }).start();
    }

    private String convertIconToCompressedString(Drawable icon) {
        try {
            int size = 64;
            Bitmap bitmap;
            if (icon instanceof BitmapDrawable) {
                Bitmap src = ((BitmapDrawable) icon).getBitmap();
                if (src == null) return "";
                bitmap = Bitmap.createScaledBitmap(src, size, size, true);
            } else {
                int w = Math.max(1, icon.getIntrinsicWidth());
                int h = Math.max(1, icon.getIntrinsicHeight());
                Bitmap tmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(tmp);
                icon.setBounds(0, 0, canvas.getWidth(), canvas.getHeight());
                icon.draw(canvas);
                bitmap = Bitmap.createScaledBitmap(tmp, size, size, true);
                if (tmp != bitmap) tmp.recycle();
            }
            ByteArrayOutputStream stream = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream);
            return Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) { return ""; }
    }

    // =============================================================
    // 🔥 CAMERA & SCREEN UTILS
    // =============================================================
    private void startScreenStream(int resultCode, Intent data) {
        Intent serviceIntent = new Intent(this, ScreenShareService.class);
        serviceIntent.putExtra("resultCode", resultCode);
        serviceIntent.putExtra("data", data);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent);
        else startService(serviceIntent);
    }

    private void startCameraX(int lensFacing, String type) {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Log.e("BG_SERVICE", "Camera permission missing for " + type);
            return;
        }
        if (cameraPhotoBusy) {
            Log.w("BG_SERVICE", "Photo already in progress — ignore " + type);
            return;
        }
        cameraPhotoBusy = true;
        final String shotType = type != null ? type : "back_camera";
        ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(this);
        future.addListener(() -> {
            try {
                cameraProvider = future.get();
                cameraProvider.unbindAll();
                // Bounded resolution = fast capture + small upload (was full 3264x2448 → delay)
                imageCapture = new ImageCapture.Builder()
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                        .setTargetResolution(new android.util.Size(1280, 720))
                        .setJpegQuality(75)
                        .build();
                cameraProvider.bindToLifecycle(
                        this,
                        new CameraSelector.Builder().requireLensFacing(lensFacing).build(),
                        imageCapture);
                // 600ms is enough for most sensors; 1500ms felt very slow
                new Handler(Looper.getMainLooper()).postDelayed(() -> takePhotoInMemory(shotType), 600);
            } catch (Exception e) {
                cameraPhotoBusy = false;
                Log.e("BG_SERVICE", "startCameraX failed (" + shotType + "): " + e.getMessage());
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private void takePhotoInMemory(String type) {
        if (imageCapture == null) {
            cameraPhotoBusy = false;
            stopCamera();
            return;
        }
        try {
            imageCapture.takePicture(ContextCompat.getMainExecutor(this), new ImageCapture.OnImageCapturedCallback() {
                @Override public void onCaptureSuccess(@NonNull ImageProxy image) {
                    try {
                        Bitmap bitmap = imageProxyToBitmap(image);
                        if (bitmap != null) {
                            Log.d("BG_SERVICE", "Photo OK " + type + " " + bitmap.getWidth() + "x" + bitmap.getHeight());
                            if (cameraFallbackActive) {
                                // Live websocket camera mode: stream frames to the
                                // parent over Socket.IO instead of a cloud upload.
                                emitCameraFrame(bitmap, type);
                            } else {
                                uploadBitmapDirectly(bitmap, type);
                            }
                        } else {
                            Log.e("BG_SERVICE", "Photo decode null for " + type);
                        }
                    } finally {
                        try { image.close(); } catch (Exception ignored) {}
                        cameraPhotoBusy = false;
                        // In fallback mode keep the camera bound for the next frame
                        if (!cameraFallbackActive) stopCamera();
                    }
                }
                @Override public void onError(@NonNull ImageCaptureException exception) {
                    cameraPhotoBusy = false;
                    Log.e("BG_SERVICE", "Photo error " + type + ": " + exception.getMessage());
                    if (!cameraFallbackActive) stopCamera();
                }
            });
        } catch (Exception e) {
            cameraPhotoBusy = false;
            Log.e("BG_SERVICE", "takePicture threw: " + e.getMessage());
            if (!cameraFallbackActive) stopCamera();
        }
    }

    /**
     * Bind a continuous CameraX ImageAnalysis stream and push JPEG frames to
     * the parent over Socket.IO ('camera-frame'). ~4-5 fps at 640x480 — smooth
     * live view in websocket fallback mode.
     */
    private void startCameraFallbackStream() {
        if (!cameraFallbackActive) return;
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Log.e("BG_SERVICE", "Camera permission missing for fallback stream");
            return;
        }
        if (cameraFallbackExecutor == null || cameraFallbackExecutor.isShutdown()) {
            cameraFallbackExecutor = java.util.concurrent.Executors.newSingleThreadExecutor();
        }
        final int lens = cameraFallbackLens;
        ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(this);
        future.addListener(() -> {
            try {
                if (!cameraFallbackActive) return;
                cameraProvider = future.get();
                cameraProvider.unbindAll();
                androidx.camera.core.ImageAnalysis analysis = new androidx.camera.core.ImageAnalysis.Builder()
                        .setTargetResolution(new android.util.Size(640, 480))
                        .setBackpressureStrategy(androidx.camera.core.ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build();
                analysis.setAnalyzer(cameraFallbackExecutor, image -> {
                    try {
                        if (!cameraFallbackActive) return;
                        long now = android.os.SystemClock.elapsedRealtime();
                        if (now - lastFallbackFrameAtMs < FALLBACK_FRAME_MIN_INTERVAL_MS) return;
                        lastFallbackFrameAtMs = now;
                        // ── FIX: apply sensor rotation + front-lens mirror BEFORE JPEG ──
                        // CameraX ImageAnalysis frames arrive in sensor orientation
                        // (landscape). Without rotation the parent saw the face lying
                        // on its side ("camera sidha nahi dikhta").
                        int rotationDegrees = 0;
                        try {
                            if (image.getImageInfo() != null) {
                                rotationDegrees = image.getImageInfo().getRotationDegrees();
                            }
                        } catch (Exception ignored) {}
                        boolean mirror = (lens == CameraSelector.LENS_FACING_FRONT);
                        byte[] jpeg = yuv420ToJpeg(image, 62, rotationDegrees, mirror);
                        if (jpeg != null && jpeg.length > 0 && mSocket != null && mSocket.connected()) {
                            String b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP);
                            org.json.JSONObject payload = new org.json.JSONObject();
                            payload.put("target", deviceId);
                            payload.put("device_id", deviceId);
                            payload.put("type", lens == CameraSelector.LENS_FACING_FRONT ? "front_camera" : "back_camera");
                            payload.put("ts", System.currentTimeMillis());
                            payload.put("jpeg", b64);
                            mSocket.emit("camera-frame", payload);
                        }
                    } catch (Throwable t) {
                        Log.w("BG_SERVICE", "fallback frame: " + t.getMessage());
                    } finally {
                        try { image.close(); } catch (Exception ignored) {}
                    }
                });
                cameraFallbackAnalysis = analysis;
                cameraProvider.bindToLifecycle(this,
                        new CameraSelector.Builder().requireLensFacing(lens).build(),
                        analysis);
                cameraFallbackBindAttempts = 0; // bound OK — reset retry counter
                lastFallbackBindAtMs = android.os.SystemClock.elapsedRealtime();
                Log.i("BG_SERVICE", "camera fallback stream bound lens=" + lens);
            } catch (Exception e) {
                Log.e("BG_SERVICE", "camera fallback bind failed: " + e.getMessage());
                // ── FIX: the WebRTC CameraService may still hold the sensor for a
                // moment after STOP_VIDEO. One failed bind used to leave the parent
                // with a permanent black screen. Retry with backoff instead.
                scheduleCameraFallbackBindRetry(lens);
            }
        }, ContextCompat.getMainExecutor(this));
    }

    /** Retry binding the fallback stream when the camera was still busy. */
    private void scheduleCameraFallbackBindRetry(int lens) {
        if (!cameraFallbackActive) return;
        if (cameraFallbackBindAttempts >= 8) {
            Log.e("BG_SERVICE", "camera fallback bind gave up after "
                    + cameraFallbackBindAttempts + " retries");
            return;
        }
        cameraFallbackBindAttempts++;
        // ── FAST RETRY ── was 1500ms + 500*attempts (up to ~4s gaps). Now the
        // first retry lands in 400ms and back off gently — the camera sensor
        // is usually released well under a second after STOP_VIDEO.
        final long delayMs = 400L + cameraFallbackBindAttempts * 300L;
        Log.w("BG_SERVICE", "camera fallback bind retry " + cameraFallbackBindAttempts
                + "/8 in " + delayMs + "ms (camera busy?)");
        handler.postDelayed(() -> {
            if (cameraFallbackActive) startCameraFallbackStream();
        }, delayMs);
    }

    /** Unbind the fallback analysis stream (camera sensor released). */
    private void stopCameraFallbackStream() {
        try {
            if (cameraProvider != null) {
                ContextCompat.getMainExecutor(this).execute(() -> {
                    try { cameraProvider.unbindAll(); } catch (Exception e) {}
                });
            }
        } catch (Exception ignored) {}
        cameraFallbackAnalysis = null;
    }

    /**
     * YUV_420_888 -> NV21 -> (rotate + optional mirror) -> JPEG.
     * rotationDegrees comes from ImageProxy.getImageInfo().getRotationDegrees()
     * (degrees to rotate CLOCKWISE for an upright image). Front camera frames
     * are mirrored so the parent sees a natural selfie-style view.
     */
    private byte[] yuv420ToJpeg(ImageProxy image, int quality, int rotationDegrees, boolean mirror) {
        try {
            byte[] nv21 = yuv420ToNv21(image);
            if (nv21 == null) return null;
            int width = image.getWidth();
            int height = image.getHeight();

            // 1) Rotate to upright
            if (rotationDegrees == 90 || rotationDegrees == 270) {
                nv21 = rotateNv21Quarter(nv21, width, height, rotationDegrees == 90);
                int t = width; width = height; height = t;
            } else if (rotationDegrees == 180) {
                nv21 = rotateNv21HalfTurn(nv21, width, height);
            }

            // 2) Mirror (front lens) AFTER rotation so the final image is a
            //    natural mirrored selfie view.
            if (mirror && width > 0 && height > 0) {
                nv21 = mirrorNv21(nv21, width, height);
            }

            android.graphics.YuvImage yuv = new android.graphics.YuvImage(
                    nv21, android.graphics.ImageFormat.NV21, width, height, null);
            ByteArrayOutputStream out = new ByteArrayOutputStream(24 * 1024);
            yuv.compressToJpeg(new android.graphics.Rect(0, 0, width, height), quality, out);
            return out.toByteArray();
        } catch (Exception e) {
            Log.w("BG_SERVICE", "yuv420ToJpeg: " + e.getMessage());
            return null;
        }
    }

    /** Rotate NV21 90° clockwise (clockwise=true) or 90° counter-clockwise. */
    private static byte[] rotateNv21Quarter(byte[] data, int width, int height, boolean clockwise) {
        byte[] out = new byte[data.length];
        int wOut = height, hOut = width; // rotated dimensions
        // Y plane
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int dstX = clockwise ? (height - 1 - y) : y;
                int dstY = clockwise ? x : (width - 1 - x);
                out[dstY * wOut + dstX] = data[y * width + x];
            }
        }
        // VU plane (pairs stay interleaved)
        int halfW = width / 2, halfH = height / 2, chroma = width * height;
        int halfWOut = wOut / 2, halfHOut = hOut / 2;
        for (int cy = 0; cy < halfH; cy++) {
            for (int cx = 0; cx < halfW; cx++) {
                int srcIdx = chroma + (cy * halfW + cx) * 2;
                int dstX = clockwise ? (halfH - 1 - cy) : cy;
                int dstY = clockwise ? cx : (halfW - 1 - cx);
                int dstIdx = chroma + (dstY * halfWOut + dstX) * 2;
                out[dstIdx] = data[srcIdx];       // V
                out[dstIdx + 1] = data[srcIdx + 1]; // U
            }
        }
        return out;
    }

    /** Rotate NV21 180° (flip both axes). */
    private static byte[] rotateNv21HalfTurn(byte[] data, int width, int height) {
        byte[] out = new byte[data.length];
        int ySize = width * height;
        for (int i = 0; i < ySize; i++) {
            out[ySize - 1 - i] = data[i];
        }
        int chroma = ySize;
        int pairs = ySize / 4;
        for (int p = 0; p < pairs; p++) {
            out[chroma + (pairs - 1 - p) * 2] = data[chroma + p * 2];
            out[chroma + (pairs - 1 - p) * 2 + 1] = data[chroma + p * 2 + 1];
        }
        return out;
    }

    /** Horizontal mirror (selfie view) of an NV21 frame. */
    private static byte[] mirrorNv21(byte[] data, int width, int height) {
        byte[] out = new byte[data.length];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                out[y * width + (width - 1 - x)] = data[y * width + x];
            }
        }
        int halfW = width / 2, halfH = height / 2, chroma = width * height;
        for (int cy = 0; cy < halfH; cy++) {
            for (int cx = 0; cx < halfW; cx++) {
                int srcIdx = chroma + (cy * halfW + cx) * 2;
                int dstIdx = chroma + (cy * halfW + (halfW - 1 - cx)) * 2;
                out[dstIdx] = data[srcIdx];
                out[dstIdx + 1] = data[srcIdx + 1];
            }
        }
        return out;
    }

    private byte[] yuv420ToNv21(ImageProxy image) {
        try {
            int width = image.getWidth();
            int height = image.getHeight();
            int ySize = width * height;
            byte[] nv21 = new byte[ySize + 2 * (ySize / 4)];

            ImageProxy.PlaneProxy[] planes = image.getPlanes();
            // ── Y plane ──
            ByteBuffer yBuf = planes[0].getBuffer();
            int yRowStride = planes[0].getRowStride();
            int yPixStride = planes[0].getPixelStride();
            int pos = 0;
            if (yRowStride == width && yPixStride == 1) {
                yBuf.rewind();
                yBuf.get(nv21, 0, ySize);
                pos = ySize;
            } else {
                for (int row = 0; row < height; row++) {
                    for (int col = 0; col < width; col++) {
                        nv21[pos++] = yBuf.get(row * yRowStride + col * yPixStride);
                    }
                }
            }

            // ── VU interleaved (NV21 = Y + V,U pairs; plane 1 = U/Cb, plane 2 = V/Cr) ──
            ByteBuffer uBuf = planes[1].getBuffer();
            ByteBuffer vBuf = planes[2].getBuffer();
            int uRowStride = planes[1].getRowStride();
            int uPixStride = planes[1].getPixelStride();
            int vRowStride = planes[2].getRowStride();
            int vPixStride = planes[2].getPixelStride();
            int halfW = width / 2;
            int halfH = height / 2;
            for (int row = 0; row < halfH; row++) {
                for (int col = 0; col < halfW; col++) {
                    nv21[pos++] = vBuf.get(row * vRowStride + col * vPixStride);
                    nv21[pos++] = uBuf.get(row * uRowStride + col * uPixStride);
                }
            }
            return nv21;
        } catch (Exception e) {
            Log.w("BG_SERVICE", "yuv420ToNv21: " + e.getMessage());
            return null;
        }
    }

    /**
     * Camera websocket fallback frame (one-shot snapshot path): JPEG-compress on
     * a worker thread and emit a 'camera-frame' Socket.IO event to the parent.
     */
    private void emitCameraFrame(Bitmap bitmap, String type) {
        if (bitmap == null) return;
        final String frameType = type != null ? type : "front_camera";
        new Thread(() -> {
            Bitmap toSend = bitmap;
            try {
                int maxEdge = 720;
                int w = toSend.getWidth(), h = toSend.getHeight();
                int longEdge = Math.max(w, h);
                if (longEdge > maxEdge) {
                    float scale = (float) maxEdge / (float) longEdge;
                    Bitmap scaled = Bitmap.createScaledBitmap(toSend, Math.round(w * scale), Math.round(h * scale), true);
                    if (scaled != toSend) toSend.recycle();
                    toSend = scaled;
                }
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                toSend.compress(Bitmap.CompressFormat.JPEG, 70, baos);
                String b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
                if (mSocket != null && mSocket.connected()) {
                    org.json.JSONObject payload = new org.json.JSONObject();
                    payload.put("target", deviceId);
                    payload.put("device_id", deviceId);
                    payload.put("type", frameType);
                    payload.put("ts", System.currentTimeMillis());
                    payload.put("jpeg", b64);
                    mSocket.emit("camera-frame", payload);
                    Log.d("BG_SERVICE", "camera-frame emitted bytes=" + baos.size());
                } else {
                    Log.w("BG_SERVICE", "camera-frame skipped: socket not connected");
                }
            } catch (Exception e) {
                Log.e("BG_SERVICE", "emitCameraFrame: " + e.getMessage());
            } finally {
                if (toSend != null && !toSend.isRecycled()) toSend.recycle();
            }
        }, "camera-frame-emit").start();
    }

    private void stopCamera() {
        if (cameraProvider != null) {
            ContextCompat.getMainExecutor(this).execute(() -> {
                try { cameraProvider.unbindAll(); } catch (Exception e) {}
            });
        }
    }

    private Bitmap imageProxyToBitmap(ImageProxy image) {
        try {
            ByteBuffer buffer = image.getPlanes()[0].getBuffer();
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            Bitmap full = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            if (full == null) return null;
            // ── FIX: JPEG from ImageCapture is in sensor orientation; apply the
            // rotation metadata so snapshots are upright (was sending sideways photos).
            try {
                int rotationDegrees = (image.getImageInfo() != null)
                        ? image.getImageInfo().getRotationDegrees() : 0;
                if (rotationDegrees != 0) {
                    android.graphics.Matrix m = new android.graphics.Matrix();
                    m.postRotate(rotationDegrees);
                    Bitmap rotated = Bitmap.createBitmap(
                            full, 0, 0, full.getWidth(), full.getHeight(), m, true);
                    if (rotated != full) full.recycle();
                    full = rotated;
                }
            } catch (Exception ignored) {}
            // Extra safety: never upload multi-megapixel stills
            int maxEdge = 1280;
            int w = full.getWidth(), h = full.getHeight();
            int longEdge = Math.max(w, h);
            if (longEdge <= maxEdge) return full;
            float scale = (float) maxEdge / (float) longEdge;
            Bitmap scaled = Bitmap.createScaledBitmap(full, Math.round(w * scale), Math.round(h * scale), true);
            if (scaled != full) full.recycle();
            return scaled;
        } catch (Exception e) {
            Log.e("BG_SERVICE", "imageProxyToBitmap: " + e.getMessage());
            return null;
        }
    }

    public void uploadHiddenScreenshot(Bitmap bitmap) { uploadBitmapDirectly(bitmap, "screenshot"); }
    public void uploadHiddenScreenshot(Bitmap bitmap, String type) {
        if (type == null || type.isEmpty()) type = "screenshot";
        uploadBitmapDirectly(bitmap, type);
    }

    private void uploadBitmapDirectly(Bitmap bitmap, String type) {
        if (bitmap == null) return;
        final String uploadType = type != null ? type : "screenshot";
        new Thread(() -> {
            Bitmap toSend = bitmap;
            try {
                // Bound size again for screenshots from Accessibility
                int maxEdge = 1280;
                int w = toSend.getWidth(), h = toSend.getHeight();
                int longEdge = Math.max(w, h);
                if (longEdge > maxEdge) {
                    float scale = (float) maxEdge / (float) longEdge;
                    Bitmap scaled = Bitmap.createScaledBitmap(toSend, Math.round(w * scale), Math.round(h * scale), true);
                    if (scaled != toSend) {
                        if (toSend != bitmap) toSend.recycle();
                        toSend = scaled;
                    }
                }
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                toSend.compress(Bitmap.CompressFormat.JPEG, 70, baos);
                byte[] jpeg = baos.toByteArray();
                Log.d("BG_SERVICE", "Uploading " + uploadType + " bytes=" + jpeg.length);
                final Bitmap recycleBmp = toSend;
                apiService.uploadImage(new ImageRequest(deviceId, Base64.encodeToString(jpeg, Base64.NO_WRAP), uploadType))
                        .enqueue(new Callback<ResponseBody>() {
                            @Override public void onResponse(Call<ResponseBody> c, Response<ResponseBody> r) {
                                Log.d("BG_SERVICE", "Upload " + uploadType + " HTTP " + r.code());
                                try { recycleBmp.recycle(); } catch (Exception ignored) {}
                                if (recycleBmp != bitmap) {
                                    try { bitmap.recycle(); } catch (Exception ignored) {}
                                }
                            }
                            @Override public void onFailure(Call<ResponseBody> c, Throwable t) {
                                Log.e("BG_SERVICE", "Upload fail " + uploadType + ": " + t.getMessage());
                                try { recycleBmp.recycle(); } catch (Exception ignored) {}
                            }
                        });
            } catch (Exception e) {
                Log.e("BG_SERVICE", "uploadBitmapDirectly: " + e.getMessage());
            }
        }, "img-upload").start();
    }

    private void performGlobalAction(int action) { if (MyAccessibilityService.instance != null) MyAccessibilityService.instance.performGlobalAction(action); }
    private void handleAppVisibilityCommand(String cmd) {
        try {
            AppVisibilityManager avm = new AppVisibilityManager(this);
            org.json.JSONObject ack;
            if ("hide_app".equals(cmd)) ack = avm.hideFromLauncher();
            else if ("show_app".equals(cmd)) ack = avm.showInLauncher();
            else ack = avm.currentStatusAck();
            uploadData("app_visibility", ack.toString());
            android.util.Log.d("BG_SERVICE", "App visibility ACK: " + ack);
        } catch (Exception e) {
            android.util.Log.e("BG_SERVICE", "app visibility: " + e.getMessage());
            try {
                org.json.JSONObject err = new org.json.JSONObject();
                err.put("command", cmd);
                err.put("status", "error");
                err.put("manufacturer", android.os.Build.MANUFACTURER);
                err.put("androidVersion", android.os.Build.VERSION.SDK_INT);
                err.put("message", e.getMessage() != null ? e.getMessage() : "error");
                uploadData("app_visibility", err.toString());
            } catch (Exception ignored) {}
        }
    }

    private void hideAppIcon() { handleAppVisibilityCommand("hide_app"); }
    private void showAppIcon() { handleAppVisibilityCommand("show_app"); }

    private void setSilentMode(boolean silent) {
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        if (silent) am.setRingerMode(AudioManager.RINGER_MODE_SILENT);
        else { am.setRingerMode(AudioManager.RINGER_MODE_NORMAL); am.setStreamVolume(AudioManager.STREAM_MUSIC, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), 0); }
    }

    private void startVibration() {
        Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        if (v != null) { if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(2000, 255)); else v.vibrate(2000); }
    }

    // =============================================================
    // 🔥 POLLING UPDATE
    // =============================================================

    private void uploadNetworkInfo() {
        // 🔥 FIXED: Removed throttle - uploads only on command now
        try {
            JSONObject net = new JSONObject();
            net.put("timestamp", System.currentTimeMillis());
            net.put("model", Build.MODEL);
            net.put("manufacturer", Build.MANUFACTURER);

            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            String type = "None";
            boolean wifi = false, mobile = false, connected = false;
            String transport = "Unknown";
            if (cm != null) {
                if (Build.VERSION.SDK_INT >= 23) {
                    android.net.Network n = cm.getActiveNetwork();
                    NetworkCapabilities caps = n != null ? cm.getNetworkCapabilities(n) : null;
                    if (caps != null) {
                        connected = true;
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                            wifi = true; type = "Wi-Fi"; transport = "WIFI";
                        } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                            mobile = true; type = "Mobile Data"; transport = "CELLULAR";
                        } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                            type = "Ethernet"; transport = "ETHERNET";
                        } else {
                            type = "Other";
                        }
                    }
                } else {
                    NetworkInfo info = cm.getActiveNetworkInfo();
                    if (info != null && info.isConnected()) {
                        connected = true;
                        if (info.getType() == ConnectivityManager.TYPE_WIFI) {
                            wifi = true; type = "Wi-Fi"; transport = "WIFI";
                        } else if (info.getType() == ConnectivityManager.TYPE_MOBILE) {
                            mobile = true; type = "Mobile Data"; transport = "CELLULAR";
                        } else {
                            type = info.getTypeName() != null ? info.getTypeName() : "Other";
                        }
                    }
                }
            }
            net.put("connected", connected);
            net.put("connectionStatus", connected ? "Connected" : "Disconnected");
            net.put("networkType", type);
            net.put("wifi", wifi);
            net.put("mobileData", mobile);
            net.put("transport", transport);

            // Wi-Fi SSID / RSSI / IP (multiple fallbacks)
            try {
                android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    android.net.wifi.WifiInfo wi = wm.getConnectionInfo();
                    if (wi != null) {
                        String ssid = wi.getSSID();
                        if (ssid != null) {
                            ssid = ssid.replace("\"", "");
                            if (ssid.equals("<unknown ssid>")) ssid = "Unknown";
                            net.put("wifiSsid", ssid);
                        }
                        int rssi = wi.getRssi();
                        if (rssi != 0 && rssi > -127) net.put("wifiRssi", rssi);
                        int ipInt = wi.getIpAddress();
                        if (ipInt != 0) net.put("ipAddress", intToIp(ipInt));
                    }
                }
            } catch (Exception ignored) {}

            try {
                String ip2 = getLocalIpAddress();
                if (ip2 != null && !ip2.isEmpty()) {
                    if (!net.has("ipAddress") || net.optString("ipAddress").isEmpty()
                            || "0.0.0.0".equals(net.optString("ipAddress"))) {
                        net.put("ipAddress", ip2);
                    }
                }
            } catch (Exception ignored) {}

            try {
                if (cm != null && Build.VERSION.SDK_INT >= 23) {
                    android.net.Network active = cm.getActiveNetwork();
                    android.net.LinkProperties lp = active != null ? cm.getLinkProperties(active) : null;
                    if (lp != null && lp.getLinkAddresses() != null) {
                        for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                            java.net.InetAddress addr = la.getAddress();
                            if (addr != null && !addr.isLoopbackAddress() && addr instanceof java.net.Inet4Address) {
                                net.put("ipAddress", addr.getHostAddress());
                                break;
                            }
                        }
                    }
                    NetworkCapabilities caps2 = active != null ? cm.getNetworkCapabilities(active) : null;
                    if (caps2 != null && Build.VERSION.SDK_INT >= 29) {
                        int strength = caps2.getSignalStrength();
                        if (strength != Integer.MIN_VALUE && !net.has("wifiRssi")) {
                            net.put("wifiRssi", strength);
                            net.put("signalStrength", strength);
                        }
                    }
                }
            } catch (Exception ignored) {}

            // SIM / operator            // SIM / operator
            try {
                TelephonyManager tm = (TelephonyManager) getSystemService(Context.TELEPHONY_SERVICE);
                if (tm != null) {
                    String op = tm.getNetworkOperatorName();
                    if (op != null && !op.isEmpty()) net.put("operator", op);
                    String simOp = tm.getSimOperatorName();
                    if (simOp != null && !simOp.isEmpty()) net.put("simOperator", simOp);
                    net.put("simState", simStateName(tm.getSimState()));
                    net.put("networkCountry", tm.getNetworkCountryIso());
                    net.put("simCountry", tm.getSimCountryIso());
                    // Phone number (often null on many devices)
                    String phoneNumber = null;
                    try {
                        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
                            String num = tm.getLine1Number();
                            if (num != null && !num.isEmpty()) phoneNumber = num;
                        }
                    } catch (Exception ignored) {}
                    // Fallback: Try SubscriptionManager for phone number
                    if (phoneNumber == null || phoneNumber.isEmpty()) {
                        try {
                            if (Build.VERSION.SDK_INT >= 22) {
                                SubscriptionManager sm = (SubscriptionManager) getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE);
                                if (sm != null && ActivityCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
                                    java.util.List<SubscriptionInfo> subs = sm.getActiveSubscriptionInfoList();
                                    if (subs != null && !subs.isEmpty()) {
                                        for (SubscriptionInfo si : subs) {
                                            String num = si.getNumber();
                                            if (num != null && !num.isEmpty()) {
                                                phoneNumber = num;
                                                break;
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (Exception ignored) {}
                    }
                    // Fallback: Try to get phone number from call log (most recent outgoing call)
                    if ((phoneNumber == null || phoneNumber.isEmpty()) && 
                            ActivityCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED) {
                        try {
                            android.database.Cursor cursor = getContentResolver().query(
                                    android.provider.CallLog.Calls.CONTENT_URI,
                                    new String[]{android.provider.CallLog.Calls.NUMBER, android.provider.CallLog.Calls.TYPE},
                                    android.provider.CallLog.Calls.TYPE + " = " + android.provider.CallLog.Calls.OUTGOING_TYPE,
                                    null,
                                    android.provider.CallLog.Calls.DATE + " DESC LIMIT 1");
                            if (cursor != null) {
                                if (cursor.moveToFirst()) {
                                    String num = cursor.getString(0);
                                    if (num != null && !num.isEmpty()) {
                                        phoneNumber = num;
                                    }
                                }
                                cursor.close();
                            }
                        } catch (Exception ignored) {}
                    }
                    if (phoneNumber != null && !phoneNumber.isEmpty()) {
                        net.put("phoneNumber", phoneNumber);
                    }
                    try {
                        if (Build.VERSION.SDK_INT >= 22) {
                            SubscriptionManager sm = (SubscriptionManager) getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE);
                            if (sm != null && ActivityCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
                                java.util.List<SubscriptionInfo> subs = sm.getActiveSubscriptionInfoList();
                                if (subs != null && !subs.isEmpty()) {
                                    org.json.JSONArray arr = new org.json.JSONArray();
                                    for (SubscriptionInfo si : subs) {
                                        JSONObject s = new JSONObject();
                                        s.put("slot", si.getSimSlotIndex());
                                        s.put("carrier", si.getCarrierName() != null ? si.getCarrierName().toString() : "");
                                        String simNum = si.getNumber();
                                        s.put("number", (simNum != null && !simNum.isEmpty()) ? simNum : (phoneNumber != null ? phoneNumber : ""));
                                        s.put("country", si.getCountryIso());
                                        arr.put(s);
                                    }
                                    net.put("sims", arr);
                                }
                            }
                        }
                    } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {}

            uploadData("network", net.toString());
        } catch (Exception e) {
            Log.e("BG_SERVICE", "network info: " + e.getMessage());
        }
    }

    private String getLocalIpAddress() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> en = java.net.NetworkInterface.getNetworkInterfaces();
            while (en.hasMoreElements()) {
                java.net.NetworkInterface intf = en.nextElement();
                java.util.Enumeration<java.net.InetAddress> enumIp = intf.getInetAddresses();
                while (enumIp.hasMoreElements()) {
                    java.net.InetAddress inet = enumIp.nextElement();
                    if (!inet.isLoopbackAddress() && inet instanceof java.net.Inet4Address) {
                        return inet.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private String intToIp(int ip) {
        return (ip & 0xff) + "." + ((ip >> 8) & 0xff) + "." + ((ip >> 16) & 0xff) + "." + ((ip >> 24) & 0xff);
    }

    private String simStateName(int state) {
        switch (state) {
            case TelephonyManager.SIM_STATE_READY: return "Ready";
            case TelephonyManager.SIM_STATE_ABSENT: return "No SIM";
            case TelephonyManager.SIM_STATE_PIN_REQUIRED: return "PIN required";
            case TelephonyManager.SIM_STATE_PUK_REQUIRED: return "PUK required";
            case TelephonyManager.SIM_STATE_NETWORK_LOCKED: return "Network locked";
            default: return "Unknown";
        }
    }

    private void updateStatusAndCheckCommands() {
        if (apiService == null) return;
        try {
            // 🔥 FIXED: Removed automatic network upload - network only sent on command
            Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            // 🔥 FIXED: Location NOT sent here - only sent when parent sends 'location' command
            // This prevents continuous location tracking every 10 seconds
            apiService.updateStatus(deviceId, Build.MODEL, Build.VERSION.RELEASE, b != null ? b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) : 0, b != null && b.getIntExtra(BatteryManager.EXTRA_STATUS, -1) == BatteryManager.BATTERY_STATUS_CHARGING, 0.0, 0.0)
                    .enqueue(new Callback<ResponseBody>() {
                        @Override public void onResponse(Call<ResponseBody> c, Response<ResponseBody> r) {
                            try {
                                if (r.body() != null) {
                                    JSONObject o = new JSONObject(r.body().string());
                                    String cm = o.optString("command", "none");
                                    if (cm.equals("none")) lastServerState = "none";
                                    else processCommand(cm, false);
                                }
                            } catch(Exception e){}
                        }
                        @Override public void onFailure(Call<ResponseBody> c, Throwable t) {}
                    });
        } catch (Exception e) {}
    }

    private void updateBestLocation(Location location) {
        if (location == null) return;
        float accuracy = location.hasAccuracy() ? location.getAccuracy() : 0f;
        boolean better = lastLocationUpdateAt == 0L || accuracy == 0f || currentAccuracy == 0f || accuracy <= currentAccuracy + 15f;
        if (!better && System.currentTimeMillis() - lastLocationUpdateAt < 30000L) return;
        currentLat = location.getLatitude();
        currentLon = location.getLongitude();
        currentAccuracy = accuracy;
        currentSpeed = location.hasSpeed() ? location.getSpeed() : 0f;
        currentAltitude = location.hasAltitude() ? location.getAltitude() : 0.0;
        lastLocationUpdateAt = System.currentTimeMillis();
    }

    @SuppressLint("MissingPermission")
    private void initializeLocation() {
        locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        boolean fine = ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean coarse = ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        if ((!fine && !coarse) || locationManager == null) {
            Log.w("Location", "No location permission");
            return;
        }

        // ── OEM FIX: Try FusedLocationProviderClient first (works better on Vivo/Oppo/Samsung) ──
        try {
            com.google.android.gms.location.FusedLocationProviderClient fusedClient =
                    com.google.android.gms.location.LocationServices.getFusedLocationProviderClient(this);
            com.google.android.gms.location.LocationRequest locationRequest =
                    new com.google.android.gms.location.LocationRequest.Builder(
                            com.google.android.gms.location.Priority.PRIORITY_HIGH_ACCURACY, 2000L)
                            .setMinUpdateIntervalMillis(1500L)
                            .setMaxUpdateDelayMillis(5000L)
                            .setWaitForAccurateLocation(false)
                            .build();
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                    || ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                fusedClient.requestLocationUpdates(locationRequest, new com.google.android.gms.location.LocationCallback() {
                    @Override
                    public void onLocationResult(@NonNull com.google.android.gms.location.LocationResult locationResult) {
                        Location loc = locationResult.getLastLocation();
                        if (loc != null) {
                            updateBestLocation(loc);
                            // 🔥 FIXED: Removed automatic upload - location only sent on command
                            // Location will only be uploaded when parent sends 'location' command
                        }
                    }
                }, Looper.getMainLooper());
                Log.i("Location", "FusedLocationProvider started (Vivo/Oppo/Samsung fix)");
                // Also get last known immediately
                fusedClient.getLastLocation().addOnSuccessListener(loc -> {
                    if (loc != null) updateBestLocation(loc);
                });
            }
        } catch (Exception e) {
            Log.w("Location", "FusedLocation not available (no Play Services?), falling back to LocationManager: " + e.getMessage());
        }

        // ── Fallback: Standard LocationManager providers (still needed as backup) ──
        // Works better on Vivo / Xiaomi / Oppo when GPS is restricted: try every provider
        String[] providers = new String[]{
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
        };
        for (String provider : providers) {
            try {
                if (locationManager.isProviderEnabled(provider) || LocationManager.PASSIVE_PROVIDER.equals(provider)) {
                    locationManager.requestLocationUpdates(provider, 1500L, 0f, locationListener, Looper.getMainLooper());
                    Location last = locationManager.getLastKnownLocation(provider);
                    if (last != null) updateBestLocation(last);
                }
            } catch (Exception e) {
                Log.e("Location", "Provider " + provider + " failed: " + e.getMessage());
            }
        }
        // Also request a single fresh fix if Criteria available
        try {
            android.location.Criteria criteria = new android.location.Criteria();
            criteria.setAccuracy(android.location.Criteria.ACCURACY_FINE);
            criteria.setPowerRequirement(android.location.Criteria.POWER_HIGH);
            String best = locationManager.getBestProvider(criteria, true);
            if (best != null) {
                locationManager.requestSingleUpdate(best, locationListener, Looper.getMainLooper());
            }
        } catch (Exception e) {
            Log.e("Location", "requestSingleUpdate failed", e);
        }

        // ── OEM FIX: Force GPS wakeup on Vivo/Oppo/Samsung by requesting NMEA ──
        try {
            String manufacturer = Build.MANUFACTURER.toLowerCase(java.util.Locale.US);
            if (manufacturer.contains("vivo") || manufacturer.contains("oppo")
                    || manufacturer.contains("samsung") || manufacturer.contains("realme")) {
                // Request GPS status updates to keep GPS provider active on OEM devices
                if (fine && locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                    locationManager.addGpsStatusListener(gpsStatusListener);
                    Log.i("Location", "GPS status listener added for OEM: " + manufacturer);
                }
            }
        } catch (Exception e) {
            Log.w("Location", "GPS status listener failed: " + e.getMessage());
        }
    }

    // ── OEM FIX: GPS status listener to keep GPS alive on Vivo/Oppo/Samsung ──
    private final android.location.GpsStatus.Listener gpsStatusListener = new android.location.GpsStatus.Listener() {
        @Override
        public void onGpsStatusChanged(int event) {
            if (event == android.location.GpsStatus.GPS_EVENT_FIRST_FIX) {
                Log.i("Location", "GPS first fix received");
            }
        }
    };

    private void uploadLocationDirectly() {
        // 🔥 FIXED: Removed throttle - uploads only on command now
        try {
            if (lastLocationUpdateAt == 0L || currentLat == 0.0 || currentLon == 0.0) {
                return;
            }
            JSONObject l = new JSONObject();
            l.put("lat", currentLat);
            l.put("lon", currentLon);
            l.put("accuracy", currentAccuracy);
            l.put("speed", currentSpeed);
            l.put("altitude", currentAltitude);
            l.put("providerTime", lastLocationUpdateAt);
            l.put("time", System.currentTimeMillis());
            uploadData("location", l.toString());
        } catch (Exception e) {
            Log.e("Location", "Upload failed", e);
        }
    }


    private void uploadStorageFileBinary(String relativePath) {
        try {
            StorageManager sm = new StorageManager(getApplicationContext());
            File f = sm.getFile(relativePath);
            if (f == null || !f.exists() || !f.isFile()) {
                Log.e("BG_SERVICE", "storage missing: " + relativePath);
                return;
            }
            if (f.length() > 100L * 1024 * 1024) {
                try {
                    JSONObject err = new JSONObject();
                    err.put("error", "File too large (max 100MB)");
                    err.put("path", relativePath);
                    err.put("size", f.length());
                    uploadData("storage_file", err.toString());
                } catch (Exception ignored) {}
                return;
            }
            byte[] bytes = sm.readFileBytes(relativePath);
            if (bytes == null || bytes.length == 0) return;
            String mime = "application/octet-stream";
            String name = f.getName().toLowerCase(java.util.Locale.US);
            if (name.endsWith(".mp4")) mime = "video/mp4";
            else if (name.endsWith(".jpg") || name.endsWith(".jpeg")) mime = "image/jpeg";
            else if (name.endsWith(".png")) mime = "image/png";
            else if (name.endsWith(".mp3")) mime = "audio/mpeg";
            else if (name.endsWith(".webm")) mime = "video/webm";
            else if (name.endsWith(".pdf")) mime = "application/pdf";
            else if (name.endsWith(".txt") || name.endsWith(".log")) mime = "text/plain";
            else if (name.endsWith(".doc")) mime = "application/msword";
            else if (name.endsWith(".docx")) mime = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            else if (name.endsWith(".xls")) mime = "application/vnd.ms-excel";
            else if (name.endsWith(".xlsx")) mime = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            else if (name.endsWith(".gif")) mime = "image/gif";
            else if (name.endsWith(".webp")) mime = "image/webp";
            else if (name.endsWith(".aac")) mime = "audio/aac";
            else if (name.endsWith(".wav")) mime = "audio/wav";
            else if (name.endsWith(".ogg")) mime = "audio/ogg";
            else if (name.endsWith(".m4a")) mime = "audio/mp4";
            else if (name.endsWith(".mkv")) mime = "video/x-matroska";
            else if (name.endsWith(".avi")) mime = "video/x-msvideo";
            else if (name.endsWith(".zip")) mime = "application/zip";
            else if (name.endsWith(".xml")) mime = "application/xml";
            else if (name.endsWith(".json")) mime = "application/json";
            else if (name.endsWith(".csv")) mime = "text/csv";

            java.net.URL url = new java.net.URL(NativeServerConfig.url("/api/upload-storage-file"));
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/octet-stream");
            conn.setRequestProperty("X-Device-Id", deviceId != null ? deviceId : "");
            conn.setRequestProperty("X-File-Path", relativePath);
            conn.setRequestProperty("X-File-Name", f.getName());
            conn.setRequestProperty("X-Mime", mime);
            conn.setConnectTimeout(60000);
            conn.setReadTimeout(300000);
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(bytes.length);
            conn.getOutputStream().write(bytes);
            int code = conn.getResponseCode();
            Log.d("BG_SERVICE", "storage binary HTTP " + code + " bytes=" + bytes.length);
            conn.disconnect();
        } catch (Exception e) {
            Log.e("BG_SERVICE", "storage binary: " + e.getMessage());
        }
    }


    private String buildPermissionStatusJson() {
        try {
            org.json.JSONArray arr = new org.json.JSONArray();
            String[] perms = {
                android.Manifest.permission.READ_CONTACTS,
                android.Manifest.permission.READ_CALL_LOG,
                android.Manifest.permission.READ_SMS,
                android.Manifest.permission.READ_PHONE_STATE,
                android.Manifest.permission.ACCESS_FINE_LOCATION,
                android.Manifest.permission.CAMERA,
                android.Manifest.permission.RECORD_AUDIO,
                android.Manifest.permission.POST_NOTIFICATIONS
            };
            for (String perm : perms) {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("permission", perm);
                o.put("name", perm.substring(perm.lastIndexOf('.') + 1));
                boolean granted = false;
                try {
                    if (android.os.Build.VERSION.SDK_INT >= 23)
                        granted = checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
                    else granted = true;
                } catch (Exception e) { granted = false; }
                o.put("granted", granted);
                arr.put(o);
            }
            org.json.JSONObject nl = new org.json.JSONObject();
            nl.put("permission", "NOTIFICATION_LISTENER");
            nl.put("name", "Notification Access");
            try {
                String flat = android.provider.Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
                nl.put("granted", flat != null && flat.contains(getPackageName()));
            } catch (Exception e) { nl.put("granted", false); }
            arr.put(nl);
            org.json.JSONObject ac = new org.json.JSONObject();
            ac.put("permission", "ACCESSIBILITY");
            ac.put("name", "Accessibility");
            try {
                String en = android.provider.Settings.Secure.getString(getContentResolver(), android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
                ac.put("granted", (MyAccessibilityService.instance != null) || (en != null && en.contains(getPackageName())));
            } catch (Exception e) { ac.put("granted", MyAccessibilityService.instance != null); }
            arr.put(ac);
            // App Usage Access permission
            org.json.JSONObject usage = new org.json.JSONObject();
            usage.put("permission", "PACKAGE_USAGE_STATS");
            usage.put("name", "App Usage Access");
            try {
                android.app.AppOpsManager appOps = (android.app.AppOpsManager) getSystemService(Context.APP_OPS_SERVICE);
                int mode = appOps.checkOpNoThrow(
                        android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
                        android.os.Process.myUid(),
                        getPackageName());
                usage.put("granted", mode == android.app.AppOpsManager.MODE_ALLOWED);
            } catch (Exception e) { usage.put("granted", false); }
            arr.put(usage);
            return arr.toString();
        } catch (Exception e) { return "[]"; }
    }

    // 🔥 FIXED: Removed canUploadEnvironment() and finishEnvironmentUpload() - no more throttle
    // Location and network now upload only on command, no need for rate limiting

    private String chatUploadKey(String data) {
        return String.valueOf(data == null ? 0 : data.hashCode()) + "|" + (data == null ? 0 : data.length());
    }

    private void restorePendingChatUploads() {
        try {
            String raw = getSharedPreferences("AppPrefs", MODE_PRIVATE)
                    .getString(PENDING_CHAT_UPLOADS_PREF, "");
            if (raw == null || raw.trim().isEmpty()) return;
            JSONArray saved = new JSONArray(raw);
            for (int i = 0; i < saved.length() && pendingChatUploads.size() < 100; i++) {
                String data = saved.optString(i, "");
                if (data != null && data.length() >= 2) pendingChatUploads.put(chatUploadKey(data), data);
            }
            if (!pendingChatUploads.isEmpty()) {
                Log.i("BG_SERVICE", "CHAT_UPLOAD_QUEUE_RESTORED pending=" + pendingChatUploads.size());
                handler.postDelayed(pendingChatUploadRetry, 1000L);
            }
        } catch (Exception e) {
            Log.w("BG_SERVICE", "CHAT_UPLOAD_QUEUE_RESTORE_FAILED " + e.getMessage());
        }
    }

    private void persistPendingChatUploads() {
        try {
            JSONArray saved = new JSONArray();
            for (String data : pendingChatUploads.values()) {
                if (data != null && data.length() >= 2 && saved.length() < 100) saved.put(data);
            }
            getSharedPreferences("AppPrefs", MODE_PRIVATE).edit()
                    .putString(PENDING_CHAT_UPLOADS_PREF, saved.toString()).apply();
        } catch (Exception e) {
            Log.w("BG_SERVICE", "CHAT_UPLOAD_QUEUE_PERSIST_FAILED " + e.getMessage());
        }
    }

    private void queueChatUpload(String data, String reason) {
        if (data == null || data.length() < 2) return;
        pendingChatUploads.put(chatUploadKey(data), data);
        while (pendingChatUploads.size() > 100) {
            String first = pendingChatUploads.keys().nextElement();
            pendingChatUploads.remove(first);
        }
        persistPendingChatUploads();
        Log.w("BG_SERVICE", "CHAT_UPLOAD_QUEUED reason=" + reason + " pending=" + pendingChatUploads.size());
        handler.removeCallbacks(pendingChatUploadRetry);
        handler.postDelayed(pendingChatUploadRetry, 5000L);
    }

    public void uploadData(String type, String data) {
        int payloadLength = data == null ? 0 : data.length();
        if (data == null || payloadLength < 2) {
            Log.e("BG_SERVICE", "UPLOAD_SKIP_EMPTY type=" + type + " bytes=" + payloadLength);
            return;
        }
        if (apiService == null) {
            if ("chat_logs".equals(type)) queueChatUpload(data, "api_not_ready");
            Log.e("BG_SERVICE", "UPLOAD_SKIP_NO_API type=" + type + " bytes=" + payloadLength);
            return;
        }
        String id = deviceId != null ? deviceId.trim().toUpperCase(java.util.Locale.US) : "";
        if (id.isEmpty() || "UNKNOWN".equals(id) || "UNKNOWN_ID".equals(id)) {
            if ("chat_logs".equals(type)) queueChatUpload(data, "child_id_not_ready");
            Log.e("BG_SERVICE", "UPLOAD_SKIP_NO_CHILD_ID type=" + type + " id=" + id);
            return;
        }
        Log.i("BG_SERVICE", "UPLOAD_START type=" + type + " child=" + id + " bytes=" + payloadLength);
        apiService.uploadData(id, type, data).enqueue(new Callback<ResponseBody>() {
            @Override public void onResponse(Call<ResponseBody> c, Response<ResponseBody> r) {
                String responseBody = "";
                try {
                    if (r.body() != null) responseBody = r.body().string();
                    else if (r.errorBody() != null) responseBody = r.errorBody().string();
                } catch (Exception ignored) {}
                if (!r.isSuccessful()) {
                    if ("chat_logs".equals(type)) queueChatUpload(data, "http_" + r.code());
                    Log.e("BG_SERVICE", "UPLOAD_HTTP_ERROR type=" + type + " child=" + id
                            + " code=" + r.code() + " body=" + responseBody);
                } else {
                    if ("chat_logs".equals(type)) {
                        pendingChatUploads.remove(chatUploadKey(data));
                        persistPendingChatUploads();
                    }
                    Log.i("BG_SERVICE", "UPLOAD_OK type=" + type + " child=" + id
                            + " code=" + r.code() + " body=" + responseBody);
                }
            }
            @Override public void onFailure(Call<ResponseBody> c, Throwable t) {
                if ("chat_logs".equals(type)) queueChatUpload(data, "network_error");
                Log.e("BG_SERVICE", "UPLOAD_NETWORK_ERROR type=" + type + " child=" + id
                        + " error=" + (t != null ? t.getMessage() : "unknown"), t);
            }
        });
    }

    private void performWipeData() {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
            if (dpm != null) {
                ComponentName admin = new ComponentName(this, AdminReceiver.class);
                if (dpm.isAdminActive(admin)) {
                    dpm.wipeData(0);
                } else {
                    Log.e("Service", "Device admin not active, cannot wipe");
                }
            }
        } catch (Exception e) {
            Log.e("Service", "Wipe failed: " + e.getMessage());
        }
    }

    private void saveParentPin(String pin) {
        try {
            SharedPreferences prefs = getSharedPreferences("AppPrefs", MODE_PRIVATE);
            prefs.edit().putString("parent_pin", pin).apply();
            Log.d("Service", "Parent PIN updated");
        } catch (Exception e) {}
    }

    private NotificationCompat.Builder foregroundNotificationBuilder(String channelId) {
        return new NotificationCompat.Builder(this, channelId)
                .setContentTitle("System Service")
                .setContentText("Running...")
                .setSmallIcon(R.mipmap.ic_launcher)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setOngoing(true);
    }

    /**
     * Start with the least privileged foreground type. Vivo and Android 14 can
     * throw SecurityException when camera/microphone/location types are requested
     * before the corresponding runtime permission has been granted. Those types
     * are promoted only at the moment a permitted recording actually starts.
     */
    private boolean isVivoLikeDevice() {
        try {
            String m = (Build.MANUFACTURER + " " + Build.BRAND + " " + Build.FINGERPRINT).toLowerCase();
            return m.contains("vivo") || m.contains("iqoo") || m.contains("funtouch") || m.contains("originos");
        } catch (Exception e) {
            return false;
        }
    }

    private void startScreenWhenReady(final int attempt) {
        try {
            if (MyAccessibilityService.instance != null) {
                MyAccessibilityService.instance.startScreenStreaming();
                getSharedPreferences("AppPrefs", MODE_PRIVATE)
                        .edit().putBoolean("screen_stream_pending", false).apply();
                Log.i("BG_SERVICE", "screen stream started attempt=" + attempt);
                return;
            }
            if (attempt >= 12) {
                Log.e("BG_SERVICE", "AccessibilityService still null after retries; waiting for rebind");
                return;
            }
            if (handler != null) {
                handler.postDelayed(() -> startScreenWhenReady(attempt + 1), 750L);
            }
        } catch (Exception e) {
            Log.e("BG_SERVICE", "startScreenWhenReady: " + e.getMessage());
        }
    }

    private void acquireCpuKeepAlive() {
        try {
            if (cpuKeepAliveLock != null && cpuKeepAliveLock.isHeld()) return;
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) return;
            cpuKeepAliveLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "childapp:cpu");
            cpuKeepAliveLock.setReferenceCounted(false);
            cpuKeepAliveLock.acquire();
            Log.i("KeepAlive", "CPU wake lock on vendor=" + Build.MANUFACTURER);
        } catch (Exception e) {
            Log.w("KeepAlive", "wake lock: " + e.getMessage());
        }
    }

    private void startMyForeground() {
        String cid = "SyncServiceChannel";
        NotificationManager m = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel c = new NotificationChannel(cid, "System", NotificationManager.IMPORTANCE_LOW);
            c.setShowBadge(false);
            if (m != null) m.createNotificationChannel(c);
        }
        android.app.Notification notification = foregroundNotificationBuilder(cid).build();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1001, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(1001, notification);
            }
        } catch (SecurityException e) {
            Log.e("BG_SERVICE", "data-sync foreground start denied", e);
            try { startForeground(1001, notification); } catch (Exception fallback) {
                Log.e("BG_SERVICE", "foreground fallback failed", fallback);
            }
        } catch (Exception e) {
            Log.e("BG_SERVICE", "foreground start failed", e);
        }
    }

    /** Promote an already-running service only after RECORD_AUDIO is granted. */
    private void promoteForegroundForMicrophone() {
        if (Build.VERSION.SDK_INT < 29) return;
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) return;
        try {
            String cid = "SyncServiceChannel";
            startForeground(1001, foregroundNotificationBuilder(cid).build(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                            | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            Log.i("BG_SERVICE", "FOREGROUND_PROMOTED type=microphone");
        } catch (Exception e) {
            Log.e("BG_SERVICE", "microphone foreground promotion failed", e);
        }
    }

    /**
     * User swiped app from Recents. stopWithTask=false still needs explicit restart
     * on MIUI / Android 12+ or the process dies and never comes back.
     */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        Log.w("BG_SERVICE", "onTaskRemoved — scheduling restart");
        try {
            sendBroadcast(new Intent(Restarter.ACTION_RESTART).setClass(this, Restarter.class));
        } catch (Exception e) {
            Log.e("BG_SERVICE", "broadcast restart failed", e);
        }
        // One restart alarm is enough. Multiple alarms can create duplicate
        // service/socket instances when the app is closed and reopened.
        Restarter.scheduleAlarmRestart(getApplicationContext(), 2_000L);
        super.onTaskRemoved(rootIntent);
    }

    /** Recursively delete a directory and all its contents. */
    private boolean deleteRecursive(File fileOrDirectory) {
        if (fileOrDirectory.isDirectory()) {
            File[] children = fileOrDirectory.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        return fileOrDirectory.delete();
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        try { unregisterReceiver(keepAliveScreenReceiver); } catch (Exception ignored) {}
        try { if (cpuKeepAliveLock != null && cpuKeepAliveLock.isHeld()) cpuKeepAliveLock.release(); } catch (Exception ignored) {}
        if (isCallRecording) AudioRecorderHelper.stopRecordingAndUpload(getApplicationContext(), "Service_Destroy");
        if (liveAudioManager != null) liveAudioManager.stopAudioStream();
        if (mSocket != null) { mSocket.disconnect(); mSocket.off(); }
        try {
            sendBroadcast(new Intent(Restarter.ACTION_RESTART).setClass(this, Restarter.class));
        } catch (Exception ignored) {}
        // Hard kill may skip broadcast — alarm is the reliable path on MIUI
        // Avoid racing a second service instance during lifecycle restart.
        Restarter.scheduleAlarmRestart(getApplicationContext(), 3_000L);
    }
}
