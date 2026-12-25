package com.example.childapp;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import org.json.JSONException;
import org.json.JSONObject;

import java.net.URISyntaxException;
import java.util.concurrent.atomic.AtomicReference;

import io.socket.client.IO;
import io.socket.client.Socket;

/**
 * Keeps the authenticated Socket.IO connection alive and transports frames produced by
 * MyAccessibilityService. Prefer WebRTC DataChannel (ScreenP2PManager) so JPEG frames
 * never touch the Render outbound bandwidth. Socket.IO remains the fallback path.
 */
public class ScreenShareService extends Service {
    private static final String TAG = "ScreenShareService";
    private static final String SERVER_URL = NativeServerConfig.baseUrl();
    private static final String ROOM_SUFFIX = "_screen";

    public static volatile ScreenShareService instance;

    private final Handler heartbeatHandler = new Handler(Looper.getMainLooper());
    private final AtomicReference<byte[]> newestFrame = new AtomicReference<>();
    private Socket socket;
    private String deviceId;
    private Runnable heartbeatRunnable;
    private volatile boolean destroyed;
    private volatile ScreenP2PManager p2pManager;
    private volatile String lastParentSocketId;
    private volatile long lastP2pStartMs;
    private volatile long lastParentRequestAtMs;
    private static final long PARENT_ID_FRESH_MS = 120_000L;

    public static void ensureRunning(Context context) {
        try {
            Intent intent = new Intent(context, ScreenShareService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent);
            else context.startService(intent);
        } catch (Exception e) {
            Log.e(TAG, "Unable to start screen transport", e);
        }
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /**
     * Android 15+ (API 35) enforces a ~6h/day limit on FOREGROUND_SERVICE_TYPE_DATA_SYNC.
     * When exceeded the system calls onTimeout(); if the service does not stop within
     * a few seconds Android 16 crashes/ANRs the app. Handle it gracefully: stop the
     * foreground service and schedule a restart so the transport comes back online.
     */
    @Override
    public void onTimeout(int startId) {
        handleDataSyncTimeout(startId);
    }

    /** Android 16 (API 36) variant — includes the timed-out FGS type. */
    @Override
    public void onTimeout(int startId, int fgsType) {
        handleDataSyncTimeout(startId);
    }

    private void handleDataSyncTimeout(int startId) {
        Log.w(TAG, "FGS dataSync timeout (Android 15/16 quota) — graceful restart");
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Exception ignored) {}
        try {
            android.app.AlarmManager am = (android.app.AlarmManager) getSystemService(Context.ALARM_SERVICE);
            Intent i = new Intent(getApplicationContext(), Restarter.class);
            i.setAction("restart_service");
            android.app.PendingIntent pi = android.app.PendingIntent.getBroadcast(
                    getApplicationContext(), 9410, i,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE);
            long at = System.currentTimeMillis() + 60_000L; // 1 min cooldown
            if (am != null) {
                if (Build.VERSION.SDK_INT >= 31 && am.canScheduleExactAlarms()) {
                    am.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pi);
                } else {
                    am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pi);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "timeout restart schedule failed", e);
        }
        stopSelf(startId);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        destroyed = false;
        loadDeviceId();
        createNotification();
        initSocket();
        startHeartbeat();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "ACTION_START_SCREEN_SHARE".equals(intent.getAction())) {
            if (MyAccessibilityService.instance != null) {
                MyAccessibilityService.instance.startScreenStreaming();
            } else {
                sendScreenStatus(ScreenStreamManager.STATUS_NO_ACCESS,
                        "AccessibilityService is not connected", 0, 0, 0, 0, 0);
            }
        } else if (intent != null && "ACTION_STOP_SCREEN_SHARE".equals(intent.getAction())) {
            if (MyAccessibilityService.instance != null) MyAccessibilityService.instance.stopScreenStreaming();
            if (p2pManager != null) p2pManager.stop();
        }
        initSocket();
        return START_STICKY;
    }

    private void loadDeviceId() {
        SharedPreferences prefs = getSharedPreferences("AppPrefs", MODE_PRIVATE);
        deviceId = prefs.getString("device_id", "UNKNOWN");
        if (deviceId == null || deviceId.trim().isEmpty()) deviceId = "UNKNOWN";
    }

    private void createNotification() {
        String channelId = "screen_share_channel";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(channelId, "Screen Monitoring", NotificationManager.IMPORTANCE_LOW);
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) manager.createNotificationChannel(channel);
        }
        Notification notification = new NotificationCompat.Builder(this, channelId)
                .setContentTitle("System Sync")
                .setContentText("Accessibility screen stream ready")
                .setSmallIcon(R.mipmap.ic_launcher)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true)
                .build();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(1, notification);
            }
        } catch (Exception e) {
            // Android 15/16: dataSync quota exhausted or FGS start not allowed —
            // never crash; stop so Restarter can bring us back later.
            Log.e(TAG, "startForeground failed — stopping to avoid crash", e);
            stopSelf();
        }
    }

    private synchronized void initSocket() {
        if (destroyed) return;
        try {
            if (socket != null) {
                if (!socket.connected()) socket.connect();
                return;
            }
            IO.Options options = new IO.Options();
            options.forceNew = false;
            options.reconnection = true;
            options.reconnectionDelay = 1000;
            options.transports = new String[]{"websocket", "polling"};
            socket = IO.socket(SERVER_URL, options);
            socket.on(Socket.EVENT_CONNECT, args -> {
                Log.d(TAG, "Screen transport connected");
                // Role-based join so the server also gets a socket online signal
                // (bare-string joins never marked the device online).
                try {
                    JSONObject mainRoom = new JSONObject();
                    mainRoom.put("room", deviceId);
                    mainRoom.put("role", "device");
                    socket.emit("join-room", mainRoom);
                    JSONObject screenRoom = new JSONObject();
                    screenRoom.put("room", deviceId + ROOM_SUFFIX);
                    screenRoom.put("role", "device");
                    socket.emit("join-room", screenRoom);
                } catch (Exception ignored) {}
                boolean streaming = MyAccessibilityService.instance != null
                        && MyAccessibilityService.instance.isScreenStreaming();
                sendScreenStatus(streaming ? ScreenStreamManager.STATUS_ACTIVE : ScreenStreamManager.STATUS_STOPPED,
                        streaming ? "Transport reconnected; stream remains active" : "Transport connected",
                        0, 0, 0, streaming ? 3 : 0, 0);
            });
            socket.on("command", args -> {
                String command = "";
                try {
                    if (args != null && args.length > 0) {
                        if (args[0] instanceof String) command = (String) args[0];
                        else if (args[0] instanceof JSONObject) command = ((JSONObject) args[0]).optString("command", "");
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Command parse failed", e);
                }
                handleScreenCommand(command);
            });
            socket.on("control-event", args -> {
                if (args == null || args.length == 0 || !(args[0] instanceof JSONObject)) return;
                handleControlEvent((JSONObject) args[0]);
            });
            // P2P signaling from parent
            socket.on("screen-p2p-request", args -> {
                try {
                    if (args == null || args.length == 0) return;
                    JSONObject data = args[0] instanceof JSONObject ? (JSONObject) args[0] : new JSONObject(String.valueOf(args[0]));
                    String parentId = data.optString("parentSocketId", data.optString("senderSocketId", ""));
                    if (parentId.isEmpty() && socket != null) {
                        // Some relays put it at top level after server enrichment
                        parentId = data.optString("requesterSocketId", "");
                    }
                    Log.i(TAG, "screen-p2p-request parent=" + parentId);
                    // ── Smart Pause: P2P screen share starting ──
                    GalleryUploader.isScreenSharingActive = true;
                    lastParentRequestAtMs = System.currentTimeMillis();
                    if (!parentId.isEmpty()) {
                        lastParentSocketId = parentId;
                        ensureP2P().startForParent(parentId);
                    }
                    // Also start capture if not already
                    if (MyAccessibilityService.instance != null) {
                        MyAccessibilityService.instance.startScreenStreaming();
                    }
                } catch (Exception e) {
                    Log.e(TAG, "screen-p2p-request failed", e);
                }
            });
            socket.on("screen-answer", args -> {
                try {
                    if (args == null || args.length == 0 || !(args[0] instanceof JSONObject)) return;
                    if (p2pManager != null) p2pManager.handleAnswer((JSONObject) args[0]);
                } catch (Exception e) {
                    Log.e(TAG, "screen-answer failed", e);
                }
            });
            socket.on("screen-candidate", args -> {
                try {
                    if (args == null || args.length == 0 || !(args[0] instanceof JSONObject)) return;
                    if (p2pManager != null) p2pManager.handleCandidate((JSONObject) args[0]);
                } catch (Exception e) {
                    Log.e(TAG, "screen-candidate failed", e);
                }
            });
            socket.connect();
        } catch (URISyntaxException e) {
            Log.e(TAG, "Socket URL invalid", e);
        } catch (Exception e) {
            Log.e(TAG, "Socket initialization failed", e);
        }
    }

    private synchronized ScreenP2PManager ensureP2P() {
        if (p2pManager == null) {
            p2pManager = new ScreenP2PManager(this, socket, deviceId);
        }
        return p2pManager;
    }

    /**
     * Called from MyBackgroundService when screen-p2p-request arrives on the main
     * always-connected socket (avoids race where ScreenShareService socket is late).
     */
        public ScreenP2PManager p2pManagerPublic() {
        return p2pManager;
    }

    public synchronized void startP2PFromParent(String parentSocketId, io.socket.client.Socket signalingSocket) {
        if (parentSocketId == null || parentSocketId.isEmpty()) {
            Log.w(TAG, "startP2PFromParent: empty parentSocketId");
            return;
        }
        // Debounce: parent retries + multi-room broadcast fire many times
        long now = System.currentTimeMillis();
        if (parentSocketId.equals(lastParentSocketId) && (now - lastP2pStartMs) < 8000L) {
            if (p2pManager != null && (p2pManager.isDataChannelOpen() || p2pManager.isNegotiating())) {
                Log.d(TAG, "startP2PFromParent debounced (active/negotiating)");
                return;
            }
        }
        lastParentSocketId = parentSocketId;
        lastP2pStartMs = now;
        lastParentRequestAtMs = now;
        io.socket.client.Socket sig = signalingSocket != null ? signalingSocket : socket;
        if (p2pManager == null) {
            p2pManager = new ScreenP2PManager(this, sig, deviceId);
        } else {
            p2pManager.updateSocket(sig);
        }
        Log.i(TAG, "startP2PFromParent parent=" + parentSocketId + " via=" + (signalingSocket != null ? "main-socket" : "screen-socket"));
        // ── Smart Pause: P2P screen share starting ──
        GalleryUploader.isScreenSharingActive = true;
        p2pManager.startForParent(parentSocketId);
        if (MyAccessibilityService.instance != null && !MyAccessibilityService.instance.isScreenStreaming()) {
            MyAccessibilityService.instance.startScreenStreaming();
        }
    }

    private void handleScreenCommand(String command) {
        if ("start_screen".equals(command) || "start".equals(command)) {
            // ── Smart Pause: tell gallery uploader to yield bandwidth ──
            GalleryUploader.isScreenSharingActive = true;
            Log.i(TAG, "Smart Pause: screen sharing ACTIVE — gallery uploads paused");
            if (MyAccessibilityService.instance != null) MyAccessibilityService.instance.startScreenStreaming();
            else sendScreenStatus(ScreenStreamManager.STATUS_NO_ACCESS,
                    "AccessibilityService is not connected", 0, 0, 0, 0, 0);
            // If we already know parent socket, kick P2P
            if (lastParentSocketId != null && !lastParentSocketId.isEmpty()) {
                ensureP2P().startForParent(lastParentSocketId);
            }
        } else if ("stop_screen".equals(command)) {
            // ── Smart Pause: release gallery uploader to resume uploads ──
            GalleryUploader.isScreenSharingActive = false;
            Log.i(TAG, "Smart Pause: screen sharing STOPPED — gallery uploads resumed");
            if (MyAccessibilityService.instance != null) MyAccessibilityService.instance.stopScreenStreaming();
            if (p2pManager != null) p2pManager.stop();
        }
    }

    private void handleControlEvent(JSONObject data) {
        try {
            String action = data.optString("action", "");
            if ("start_screen".equals(action) || "start".equals(action)) {
                handleScreenCommand("start_screen");
                return;
            }
            if ("stop_screen".equals(action)) {
                handleScreenCommand("stop_screen");
                return;
            }
            MyAccessibilityService access = MyAccessibilityService.instance;
            if (access == null) return;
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
            access.executeCommand(action, x, y, x1, y1, x2, y2, duration, displayWidth, displayHeight);
        } catch (Exception e) {
            Log.e(TAG, "Screen control event failed", e);
        }
    }

    private void startHeartbeat() {
        if (heartbeatRunnable != null) return;
        heartbeatRunnable = new Runnable() {
            @Override
            public void run() {
                if (destroyed) return;
                if (socket == null || !socket.connected()) initSocket();
                else {
                    try {
                        JSONObject data = new JSONObject();
                        data.put("deviceId", deviceId);
                        data.put("status", "alive");
                        socket.emit("heartbeat", data);
                    } catch (Exception e) {
                        Log.e(TAG, "Heartbeat failed", e);
                    }
                }
                heartbeatHandler.postDelayed(this, 3000L);
            }
        };
        heartbeatHandler.postDelayed(heartbeatRunnable, 3000L);
    }

    /**
     * Called by ScreenStreamManager after JPEG encode.
     * Prefers WebRTC DataChannel (P2P, zero server bandwidth).
     * If P2P is not ready / fails, falls back to Socket.IO 'screen-frame'
     * (metadata, jpeg) so the parent always receives a live, reliable stream.
     * @return true if frame was accepted by transport, false if dropped
     */
    public boolean sendScreenFrame(int width, int height, long timestampMs, int fps,
                                byte[] jpeg, double actualFps) {
        if (jpeg == null || jpeg.length == 0) return false;
        // 1) WebRTC DataChannel first — fast P2P path
        if (p2pManager != null && p2pManager.trySendFrame(width, height, timestampMs, fps, jpeg, actualFps)) {
            Log.d(TAG, "Frame sent via P2P bytes=" + jpeg.length);
            return true;
        }
        // 2) Socket.IO fallback — reliability path when P2P is not open yet
        //    (negotiating, TURN blocked, NAT failure). Server relays volatile
        //    so congestion drops frames instead of buffering them.
        try {
            Socket current = socket;
            if (current != null && current.connected() && !destroyed) {
                JSONObject meta = new JSONObject();
                meta.put("type", "screen_frame");
                meta.put("deviceId", deviceId);
                meta.put("target", deviceId);
                meta.put("timestamp", timestampMs);
                meta.put("width", width);
                meta.put("height", height);
                meta.put("fps", fps);
                meta.put("actualFps", actualFps);
                meta.put("codec", "jpeg");
                meta.put("bytes", jpeg.length);
                meta.put("transport", "socketio");
                try {
                    android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
                    meta.put("realScreenWidth", dm.widthPixels);
                    meta.put("realScreenHeight", dm.heightPixels);
                } catch (Exception ignored) {}
                // Direct-to-parent only when the parent id is fresh (< 2 min);
                // otherwise rely on room fan-out so a reloaded parent still gets frames
                String parent = lastParentSocketId;
                if (parent != null && !parent.isEmpty()
                        && (System.currentTimeMillis() - lastParentRequestAtMs) < PARENT_ID_FRESH_MS) {
                    meta.put("targetSocketId", parent);
                }
                current.emit("screen-frame", meta, jpeg);
                return true;
            }
        } catch (Exception e) {
            Log.w(TAG, "Socket.IO frame fallback failed: " + e.getMessage());
        }
        return false;
    }

    public void sendScreenStatus(String status, String message, int requestedFrames,
                                 int successfulFrames, int failedFrames, int fps, double actualFps) {
        Socket current = socket;
        if (current == null || !current.connected() || destroyed) return;
        try {
            JSONObject payload = new JSONObject();
            payload.put("deviceId", deviceId);
            payload.put("status", status);
            payload.put("message", message == null ? "" : message);
            payload.put("requestedFrames", requestedFrames);
            payload.put("successfulFrames", successfulFrames);
            payload.put("failedFrames", failedFrames);
            payload.put("fps", fps);
            payload.put("actualFps", actualFps);
            payload.put("timestamp", System.currentTimeMillis());
            payload.put("p2p", p2pManager != null && p2pManager.isDataChannelOpen());
            current.emit("screen-status", payload);
        } catch (JSONException e) {
            Log.e(TAG, "Status payload failed", e);
        }
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        // ── Smart Pause: service destroyed, release gallery uploads ──
        GalleryUploader.isScreenSharingActive = false;
        if (heartbeatRunnable != null) heartbeatHandler.removeCallbacks(heartbeatRunnable);
        if (MyAccessibilityService.instance != null) {
            MyAccessibilityService.instance.stopScreenStreaming();
        }
        if (p2pManager != null) {
            p2pManager.stop();
            p2pManager = null;
        }
        newestFrame.set(null);
        try {
            if (socket != null) {
                socket.off();
                socket.disconnect();
            }
        } catch (Exception e) {
            Log.e(TAG, "Socket shutdown failed", e);
        }
        socket = null;
        if (instance == this) instance = null;
        try { stopForeground(true); } catch (Exception ignored) {}
        super.onDestroy();
    }
}
