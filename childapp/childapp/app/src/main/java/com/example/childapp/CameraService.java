package com.example.childapp;

import android.app.*;
import android.media.AudioManager;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.os.*;
import android.util.Log;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import org.json.JSONException;
import org.json.JSONObject;
import org.webrtc.*;
import org.webrtc.audio.JavaAudioDeviceModule;

import java.net.URISyntaxException;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import io.socket.client.IO;
import io.socket.client.Socket;

/**
 * Live camera (WebRTC). Stack is pre-warmed on service start so first start_video is fast.
 * Camera sensor stays CLOSED until start_video; stop always forces full capturer teardown.
 */
public class CameraService extends Service {

    private static final String TAG = "CameraService";
    private static final String SOCKET_URL = NativeServerConfig.baseUrl();
    private static final String CHANNEL_ID = "CamServiceChannel";
    private static final int NOTIFICATION_ID = 111;

    private Socket mSocket;
    private Handler mainHandler;

    private PeerConnectionFactory peerConnectionFactory;
    private PeerConnection peerConnection;
    private EglBase rootEglBase;
    private SurfaceTextureHelper surfaceHelper;

    private VideoCapturer videoCapturer;
    private VideoSource videoSource;
    private VideoTrack localVideoTrack;
    private AudioSource audioSource;
    private AudioTrack localAudioTrack;
    private JavaAudioDeviceModule audioDeviceModule;

    private MyCameraManager cameraManager;
    private String deviceId;

    /**
     * ── FIX (ICE race): parent candidates arriving before the remote answer
     * is applied failed silently on addIceCandidate and were LOST — P2P died
     * right after the camera sensor turned on. They are queued here and
     * flushed as soon as setRemoteDescription(answer) succeeds.
     */
    private final List<IceCandidate> pendingCandidates = new ArrayList<>();

    private final AtomicBoolean cameraStarted = new AtomicBoolean(false);
    private final AtomicBoolean cameraStarting = new AtomicBoolean(false);
    private final AtomicBoolean stopRequested = new AtomicBoolean(false);
    private final AtomicBoolean stackReady = new AtomicBoolean(false);
    private long cameraStartingSinceMs = 0L;
    private int cameraStartAttempts = 0;
    private int cameraAutoRetry = 0;
    private long cameraStartWindowMs = 0L;
    private long lastCameraStopAtMs = 0L;

    /* ══════════════════ BLACK-SCREEN WATCHDOG ══════════════════
     * "Camera LED on but black video" has 3 real causes on Samsung/Vivo/
     * Redmi: (1) capture pipeline stale (0 frames captured), (2) hardware
     * video encoder dead (frames captured, nothing encoded), (3) ICE never
     * connects after renegotiation. A frame-counting capturer observer +
     * this watchdog detect all three and self-heal the session.
     */
    private volatile boolean preferSoftwareEncoder = false;
    private FrameCountingObserver frameObserver = null;
    private long sessionStartedAtMs = 0L;
    private long lastWatchdogFrameCount = 0L;
    private int cameraStallRestarts = 0;
    private int iceResets = 0;
    private int encodeStallSamples = 0;

    /** Counts captured frames on the capture thread (lock-free). */
    private class FrameCountingObserver implements CapturerObserver {
        private final CapturerObserver delegate;
        volatile long lastFrameAtMs = 0L;
        volatile long frameCount = 0L;
        FrameCountingObserver(CapturerObserver delegate) { this.delegate = delegate; }
        @Override public void onCapturerStarted(boolean success) { delegate.onCapturerStarted(success); }
        @Override public void onCapturerStopped() { delegate.onCapturerStopped(); }
        @Override public void onFrameCaptured(VideoFrame frame) {
            lastFrameAtMs = System.currentTimeMillis();
            frameCount++;
            delegate.onFrameCaptured(frame);
        }
    }

    private CapturerObserver wrapObserver(VideoSource source) {
        FrameCountingObserver o = new FrameCountingObserver(source.getCapturerObserver());
        frameObserver = o;
        return o;
    }

    /**
     * ── ADAPTIVE FPS / RESOLUTION TIERS ──
     * Camera starts at TIER 0 (720p @ 20fps). A stats monitor measures the
     * real outgoing video bitrate + achieved fps every 2s and steps the
     * capturer down when the network is slow (net slow → fps/resolution kam)
     * and back up when the network recovers (net theek → fps/resolution zyada).
     * {width, height, fps, approx target bitrate bps}
     */
    private static final int[][] FPS_TIERS = {
            {1280, 720, 20, 1_000_000},
            {640, 480, 15, 500_000},
            {480, 360, 12, 320_000},
            {320, 240, 10, 160_000},
    };
    private int fpsTier = 0;
    private int badSamples = 0;
    private int goodSamples = 0;
    private long lastAdaptChangeAtMs = 0L;
    private long statBytesSent = -1L;
    private long statFramesEncoded = -1L;
    private long statSampleAtMs = 0L;
    private static final long ADAPT_COOLDOWN_MS = 8000L;

    @Nullable
    @Override
    public IBinder onBind(Intent intent) { return null; }

    /**
     * Android 15/16: ~6h/day dataSync FGS quota. Without graceful handling the
     * system crashes/ANRs the app when the quota is exhausted.
     */
    @Override
    public void onTimeout(int startId) {
        handleFgsTimeout(startId);
    }

    /** Android 16 (API 36) variant — includes the timed-out FGS type. */
    @Override
    public void onTimeout(int startId, int fgsType) {
        handleFgsTimeout(startId);
    }

    private void handleFgsTimeout(int startId) {
        Log.w(TAG, "FGS dataSync timeout (Android 15/16 quota) — graceful restart");
        try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (Exception ignored) {}
        try {
            android.app.AlarmManager am = (android.app.AlarmManager) getSystemService(ALARM_SERVICE);
            Intent i = new Intent(getApplicationContext(), Restarter.class);
            i.setAction(Restarter.ACTION_RESTART);
            android.app.PendingIntent pi = android.app.PendingIntent.getBroadcast(
                    getApplicationContext(), 9411, i,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE);
            long at = System.currentTimeMillis() + 120_000L; // 2 min cooldown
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
        mainHandler = new Handler(Looper.getMainLooper());
        // Always keep WebRTC stack warm (not the camera sensor)
        new Thread(this::ensureStackReady, "webrtc-prewarm").start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        SharedPreferences prefs = getSharedPreferences("AppPrefs", MODE_PRIVATE);
        deviceId = prefs.getString("device_id", "CHILD_DEVICE_1");
        if (deviceId != null) deviceId = deviceId.trim().toUpperCase(java.util.Locale.US);

        startForegroundService();
        try {
            if (mSocket == null || !mSocket.connected()) connectSocket();
        } catch (Exception e) {
            try { connectSocket(); } catch (Exception ignored) {}
        }
        if (mainHandler != null) {
            mainHandler.removeCallbacks(camWatchdog);
            mainHandler.postDelayed(camWatchdog, 60000);
        }
        if (!stackReady.get()) {
            new Thread(this::ensureStackReady, "webrtc-prewarm2").start();
        }

        // ── AGGRESSIVE PRE-INIT: Ensure camera is ready before any command arrives ──
        // Run unconditionally: ensureStackReady() internally calls preInitializeCamera(),
        // so even a cold service start prepares the capturer while the socket connects.
        // Previously this only ran when stackReady was already true (which it never is
        // on a cold start) — that's why first start_video was slow.
        if (videoCapturer == null && !cameraStarted.get()) {
            new Thread(() -> {
                try {
                    ensureStackReady();
                } catch (Exception e) {
                    Log.w(TAG, "Aggressive pre-init failed: " + e.getMessage());
                }
            }, "cam-preinit").start();
        }

        // BG service may start us with explicit action after start_video command
        String action = intent != null ? intent.getAction() : null;
        if ("START_VIDEO".equals(action)) {
            Log.d(TAG, "onStartCommand START_VIDEO");
            cameraStallRestarts = 0; // fresh self-heal budget per parent Start
            // Ignore stale START after a recent explicit stop (A16 restart / leftover intent).
            // 1s only: a longer window silently dropped a real parent Start click right
            // after a Stop and the camera appeared "stuck / very slow to start".
            if (lastCameraStopAtMs > 0 && System.currentTimeMillis() - lastCameraStopAtMs < 1000L
                    && !cameraStarted.get()) {
                Log.w(TAG, "Ignore START_VIDEO so soon after STOP");
            } else {
                runOnMainFront(this::handleStartVideo);
            }
        } else if ("STOP_VIDEO".equals(action)) {
            Log.d(TAG, "onStartCommand STOP_VIDEO");
            stopRequested.set(true);
            runOnMainFront(this::stopCameraHardware);
        }

        Log.d(TAG, "Service Started. Waiting for Admin Command...");
        return START_STICKY;
    }

    private final Runnable camWatchdog = new Runnable() {
        @Override public void run() {
            try {
                if (mSocket == null || !mSocket.connected()) {
                    Log.w(TAG, "Camera socket reconnect");
                    connectSocket();
                }
            } catch (Exception ignored) {}
            // ── RE-PREINIT RETRY: Vivo pre-init can fail transiently (camera HAL busy).
            // If the camera is idle and the capturer is not prepared, retry in the
            // background so the next start_video is still instant.
            if (videoCapturer == null && !cameraStarted.get() && !cameraStarting.get()) {
                new Thread(() -> {
                    try { ensureStackReady(); } catch (Exception ignored) {}
                }, "cam-preinit-retry").start();
            }
            if (mainHandler != null) mainHandler.postDelayed(this, 60000);
        }
    };

    /* ══════════════════ ADAPTIVE FPS MONITOR ══════════════════
     * Measures the real outgoing video bitrate + achieved fps every 2s via
     * PeerConnection.getStats and steps the capturer between FPS_TIERS:
     *   net slow   → 720p/20 → 640x480/15 → 480x360/12 → 320x240/10
     *   net good   → steps back up (with cooldown + hysteresis, no flapping)
     */
    private final Runnable adaptiveMonitor = new Runnable() {
        @Override public void run() {
            try {
                PeerConnection pc = peerConnection;
                if (pc != null && cameraStarted.get()) {
                    pc.getStats(report -> {
                        try { parseAdaptiveStats(report); }
                        catch (Exception e) { Log.w(TAG, "stats parse: " + e.getMessage()); }
                    });
                }
            } catch (Exception ignored) {}
            if (cameraStarted.get() && mainHandler != null) {
                mainHandler.postDelayed(this, 2000L);
            }
        }
    };

    private void startAdaptiveMonitor() {
        fpsTier = 0;
        badSamples = 0;
        goodSamples = 0;
        statBytesSent = -1L;
        statFramesEncoded = -1L;
        statSampleAtMs = 0L;
        lastAdaptChangeAtMs = 0L;
        if (mainHandler != null) {
            mainHandler.removeCallbacks(adaptiveMonitor);
            mainHandler.postDelayed(adaptiveMonitor, 2000L);
        }
        Log.d(TAG, "Adaptive FPS monitor ON (start tier 0: 720p@"
                + FPS_TIERS[0][2] + "fps)");
    }

    private void stopAdaptiveMonitor() {
        if (mainHandler != null) mainHandler.removeCallbacks(adaptiveMonitor);
        fpsTier = 0;
        badSamples = 0;
        goodSamples = 0;
        statBytesSent = -1L;
        statFramesEncoded = -1L;
        statSampleAtMs = 0L;
    }

    /** Read outbound-rtp (bytesSent/framesEncoded) + candidate-pair bandwidth. */
    private void parseAdaptiveStats(org.webrtc.RTCStatsReport report) {
        long bytesSent = -1L, framesEncoded = -1L, availBps = -1L;
        if (report != null && report.getStatsMap() != null) {
            for (org.webrtc.RTCStats st : report.getStatsMap().values()) {
                if (st == null) continue;
                String type = st.getType();
                java.util.Map<String, Object> members = st.getMembers();
                if (members == null) continue;
                if ("outbound-rtp".equals(type)) {
                    Object kind = members.get("kind");
                    Object mediaType = members.get("mediaType");
                    boolean isVideo = "video".equals(kind) || "video".equals(mediaType);
                    if (!isVideo) continue;
                    Long b = asLong(members.get("bytesSent"));
                    Long f = asLong(members.get("framesEncoded"));
                    if (b != null) bytesSent = b;
                    if (f != null) framesEncoded = f;
                } else if ("candidate-pair".equals(type)) {
                    Object state = members.get("state");
                    if (!"succeeded".equals(String.valueOf(state))) continue;
                    Long ab = asLong(members.get("availableOutgoingBitrate"));
                    if (ab != null && ab > availBps) availBps = ab;
                }
            }
        }

        long now = System.currentTimeMillis();
        if (statBytesSent < 0 || statFramesEncoded < 0 || statSampleAtMs == 0
                || bytesSent < 0 || framesEncoded < 0 || framesEncoded < statFramesEncoded) {
            // First sample of this session (or counter reset) — baseline only
            statBytesSent = bytesSent;
            statFramesEncoded = framesEncoded;
            statSampleAtMs = now;
            return;
        }

        double dtSec = Math.max(0.5, (now - statSampleAtMs) / 1000.0);
        double sendBps = Math.max(0, bytesSent - statBytesSent) * 8.0 / dtSec;
        double measuredFps = (framesEncoded - statFramesEncoded) / dtSec;
        statBytesSent = bytesSent;
        statFramesEncoded = framesEncoded;
        statSampleAtMs = now;

        int tierFps = FPS_TIERS[fpsTier][2];
        long targetBps = FPS_TIERS[fpsTier][3];
        boolean bad;
        if (availBps > 0) {
            // Transport-CC estimate available: trust it first
            bad = availBps < targetBps * 0.7;
        } else {
            // No bandwidth estimate: judge by achieved fps
            bad = measuredFps < (tierFps - 3);
        }
        if (sendBps > 0 && sendBps < targetBps * 0.4) bad = true;

        Log.d(TAG, String.format(
                "Adaptive stats: tier=%d (%dx%d@%d) fps=%.1f send=%.0fkbps avail=%dkbps %s",
                fpsTier, FPS_TIERS[fpsTier][0], FPS_TIERS[fpsTier][1], tierFps,
                measuredFps, sendBps / 1000.0, availBps / 1000, bad ? "BAD" : "OK"));

        if (bad) {
            goodSamples = 0;
            badSamples++;
            if (badSamples >= 2 && fpsTier < FPS_TIERS.length - 1
                    && now - lastAdaptChangeAtMs > ADAPT_COOLDOWN_MS) {
                applyTier(fpsTier + 1, "net slow");
            }
        } else {
            badSamples = 0;
            goodSamples++;
            // Healthy for 5+ samples (~10s) → step back up
            if (goodSamples >= 5 && fpsTier > 0
                    && measuredFps >= FPS_TIERS[fpsTier][2] - 1
                    && now - lastAdaptChangeAtMs > ADAPT_COOLDOWN_MS) {
                applyTier(fpsTier - 1, "net good");
            }
        }

        // ── ENCODER STALL DETECTION (black-screen cause #2) ──
        // Frames are being CAPTURED (LED on) but framesEncoded stays 0:
        // the hardware video encoder is silently dead (OEM HAL glitch).
        // Switch the session to the software encoder and restart it.
        FrameCountingObserver fo = frameObserver;
        if (framesEncoded <= 0 && fo != null && fo.frameCount > 20) {
            encodeStallSamples++;
            if (encodeStallSamples >= 3 && !preferSoftwareEncoder) {
                preferSoftwareEncoder = true;
                Log.e(TAG, "ENCODER STALL: HW encoder produces nothing — "
                        + "switching to software encoder and restarting session");
                restartSessionForStall("encoder stall");
            }
        } else if (framesEncoded > 0) {
            encodeStallSamples = 0;
        }
    }

    /* ══════════════════ BLACK-SCREEN WATCHDOG ══════════════════
     * Runs every 2s while the camera session is live:
     *  - 0 frames captured after 6s  → capture pipeline stale → restart session
     *  - frames captured but frozen  → capture thread stuck     → restart session
     *  - frames flowing but ICE never connected (12s) → fresh offer
     * Limits: 3 session restarts per parent Start, 2 ICE re-offers.
     */
    private final Runnable frameWatchdog = new Runnable() {
        @Override public void run() {
            try {
                if (!cameraStarted.get()) return;
                long now = System.currentTimeMillis();
                long sessionAge = now - sessionStartedAtMs;
                FrameCountingObserver fo = frameObserver;
                boolean framesRecent = fo != null && fo.lastFrameAtMs > 0
                        && now - fo.lastFrameAtMs < 4000L;

                if (sessionAge > 6000L && (fo == null || fo.frameCount == 0L)) {
                    Log.e(TAG, "FRAME STALL: camera sensor ON but 0 frames captured after "
                            + sessionAge + "ms (stale capture pipeline)");
                    restartSessionForStall("no frames captured");
                    return;
                }
                if (fo != null && fo.frameCount > 0L && sessionAge > 10000L
                        && !framesRecent && fo.frameCount == lastWatchdogFrameCount) {
                    Log.e(TAG, "FRAME FREEZE: captured frames stopped flowing ("
                            + fo.frameCount + " total, last " + (now - fo.lastFrameAtMs) + "ms ago)");
                    restartSessionForStall("frames frozen");
                    return;
                }

                PeerConnection pc = peerConnection;
                if (pc != null && fo != null && fo.frameCount > 0L && sessionAge > 12000L) {
                    PeerConnection.IceConnectionState ice = pc.iceConnectionState();
                    if (ice != PeerConnection.IceConnectionState.CONNECTED
                            && ice != PeerConnection.IceConnectionState.COMPLETED
                            && iceResets < 2) {
                        iceResets++;
                        Log.w(TAG, "ICE not connected (" + ice + ") — emitting fresh offer");
                        runOnMainFront(CameraService.this::startStreaming);
                    }
                }
                lastWatchdogFrameCount = fo != null ? fo.frameCount : 0L;
            } catch (Exception e) {
                Log.w(TAG, "frameWatchdog: " + e.getMessage());
            }
            if (cameraStarted.get() && mainHandler != null) {
                mainHandler.postDelayed(this, 2000L);
            }
        }
    };

    private void startFrameWatchdog() {
        lastWatchdogFrameCount = 0L;
        iceResets = 0;
        if (mainHandler != null) {
            mainHandler.removeCallbacks(frameWatchdog);
            mainHandler.postDelayed(frameWatchdog, 2000L);
        }
    }

    private void stopFrameWatchdog() {
        if (mainHandler != null) mainHandler.removeCallbacks(frameWatchdog);
    }

    /** Hard restart of a live-but-black session (max 3 per parent Start). */
    private void restartSessionForStall(String reason) {
        if (cameraStallRestarts >= 3) {
            Log.e(TAG, "Stall restart limit reached (" + reason + ") — waiting for parent Stop/Start");
            runOnMainFront(this::stopCameraHardware);
            return;
        }
        cameraStallRestarts++;
        Log.w(TAG, "Auto-restarting stalled camera session (" + cameraStallRestarts
                + "/3): " + reason);
        runOnMainFront(() -> {
            try { stopCameraHardware(); } catch (Exception ignored) {}
            mainHandler.postDelayed(() -> {
                if (!stopRequested.get() && !cameraStarted.get()) {
                    handleStartVideo();
                }
            }, 800L);
        });
    }

    private static Long asLong(Object o) {
        if (o instanceof Long) return (Long) o;
        if (o instanceof Integer) return ((Integer) o).longValue();
        if (o instanceof Double) return ((Double) o).longValue();
        if (o instanceof Number) return ((Number) o).longValue();
        return null;
    }

    /** Switch the live capturer to FPS_TIERS[newTier] (camera keeps running). */
    private void applyTier(int newTier, String reason) {
        final int w = FPS_TIERS[newTier][0], h = FPS_TIERS[newTier][1], f = FPS_TIERS[newTier][2];
        fpsTier = newTier;
        badSamples = 0;
        goodSamples = 0;
        lastAdaptChangeAtMs = System.currentTimeMillis();
        Log.i(TAG, "Adaptive tier -> " + newTier + " (" + w + "x" + h + "@" + f + "fps) reason=" + reason);
        runOnMainFront(() -> {
            try {
                if (videoCapturer != null && cameraStarted.get()) {
                    videoCapturer.changeCaptureFormat(w, h, f);
                }
            } catch (Exception e) {
                Log.w(TAG, "changeCaptureFormat failed: " + e.getMessage());
            }
        });
    }

    /** Native + factory ready; camera sensor still closed. */
    private synchronized void ensureStackReady() {
        if (stackReady.get() && peerConnectionFactory != null && rootEglBase != null) return;
        try {
            try {
                PeerConnectionFactory.initialize(
                        PeerConnectionFactory.InitializationOptions
                                .builder(getApplicationContext())
                                .createInitializationOptions());
            } catch (Exception ignored) {}

            if (rootEglBase == null) {
                rootEglBase = EglBase.create();
            }
            if (peerConnectionFactory == null) {
                try {
                    audioDeviceModule = JavaAudioDeviceModule.builder(getApplicationContext())
                            .setUseHardwareAcousticEchoCanceler(false)
                            .setUseHardwareNoiseSuppressor(false)
                            .createAudioDeviceModule();
                } catch (Exception e) {
                    Log.w(TAG, "AudioDeviceModule fallback: " + e.getMessage());
                    audioDeviceModule = null;
                }
                // Hardware encoder first; after a detected ENCODER STALL the
                // session is rebuilt with the pure software encoder (HW codec
                // silently producing nothing = camera on + black screen).
                PeerConnectionFactory.Builder b = PeerConnectionFactory.builder()
                        .setVideoEncoderFactory(preferSoftwareEncoder
                                ? new SoftwareVideoEncoderFactory()
                                : new DefaultVideoEncoderFactory(
                                        rootEglBase.getEglBaseContext(), true, true))
                        .setVideoDecoderFactory(new DefaultVideoDecoderFactory(
                                rootEglBase.getEglBaseContext()));
                if (audioDeviceModule != null) {
                    b.setAudioDeviceModule(audioDeviceModule);
                }
                peerConnectionFactory = b.createPeerConnectionFactory();
            }
            if (cameraManager == null) {
                cameraManager = new MyCameraManager(this);
            }

            // ── PRE-INITIALIZE camera components for instant start ──
            // Create SurfaceTextureHelper and pre-enumerate camera devices
            // so when start_video arrives, we go straight to startCapture()
            // without the 1-3s hardware enumeration delay.
            preInitializeCamera();

            stackReady.set(true);
            Log.d(TAG, "WebRTC stack READY (camera pre-initialized, sensor still closed)");
        } catch (Exception e) {
            stackReady.set(false);
            Log.e(TAG, "ensureStackReady failed: " + e.getMessage());
        }
    }

    /**
     * Pre-create SurfaceTextureHelper and camera capturer object.
     * The camera SENSOR stays off (no LED, no privacy issue) — we only
     * prepare the software objects so startCapture() is instant.
     */
    private synchronized void preInitializeCamera() {
        try {
            // ── RACE FIX ── never (re)create the capturer while a session is
            // live or starting: the watchdog pre-init thread used to dispose /
            // overwrite the capturer mid-start, leaving an orphan capturer
            // holding the camera HAL → next session = LED on + BLACK SCREEN.
            if (cameraStarted.get() || cameraStarting.get()) return;

            if (rootEglBase == null) return;

            // Pre-enumerate camera devices (fast lookup, no hardware open)
            if (cameraManager != null) {
                cameraManager.preEnumerateCameras();
            }

            // Pre-create SurfaceTextureHelper (takes ~50-100ms on some OEMs).
            // NOTE: never reuse a SurfaceTextureHelper across sessions — after
            // stopCapture()+dispose() the GL texture is stale on Samsung/Vivo/
            // Redmi and frames stop flowing (camera LED on, black video).
            if (surfaceHelper == null) {
                surfaceHelper = SurfaceTextureHelper.create("CaptureThread", rootEglBase.getEglBaseContext());
                Log.d(TAG, "SurfaceTextureHelper pre-created");
            }

            // Pre-create camera capturer (enumerates devices — slowest part, 200-800ms on Vivo)
            if (videoCapturer == null && cameraManager != null && surfaceHelper != null) {
                videoCapturer = cameraManager.createCameraCapturer(surfaceHelper);
                if (videoCapturer != null) {
                    // Initialize the capturer WITHOUT starting capture
                    // This opens the camera HAL but doesn't stream frames
                    if (peerConnectionFactory != null) {
                        if (videoSource == null) {
                            videoSource = peerConnectionFactory.createVideoSource(false);
                        }
                        videoCapturer.initialize(surfaceHelper, this, wrapObserver(videoSource));
                        Log.d(TAG, "Camera capturer PRE-INITIALIZED (sensor ready, not streaming)");
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "preInitializeCamera failed (will retry on start_video): " + e.getMessage());
            // Clean up partial state so openCameraAndStream can retry cleanly
            releaseCapturerOnly();
            if (videoSource != null) {
                try { videoSource.dispose(); } catch (Exception ignored) {}
                videoSource = null;
            }
            try { if (surfaceHelper != null) surfaceHelper.dispose(); } catch (Exception ignored) {}
            surfaceHelper = null;
        }
    }

    private void connectSocket() {
        try {
            try {
                if (mSocket != null) { mSocket.off(); mSocket.disconnect(); mSocket = null; }
            } catch (Exception ignored) {}
            IO.Options opts = new IO.Options();
            opts.reconnection = true;
            opts.reconnectionAttempts = Integer.MAX_VALUE;
            opts.reconnectionDelay = 3000;
            opts.reconnectionDelayMax = 15000;
            opts.timeout = 30000;
            opts.forceNew = false;
            opts.transports = new String[]{"websocket", "polling"};

            mSocket = IO.socket(SOCKET_URL, opts);

            mSocket.on(Socket.EVENT_CONNECT, args -> {
                Log.d(TAG, "Socket CONNECTED id=" + (mSocket != null ? mSocket.id() : "?"));
                String id = deviceId != null ? deviceId : "";
                // Role-based join so the server's online tracking sees this socket
                // as the real child device.
                try {
                    JSONObject reg = new JSONObject();
                    reg.put("room", id);
                    reg.put("role", "device");
                    mSocket.emit("join-room", reg);
                } catch (Exception ignored) {}
                mSocket.emit("join", id);
                Log.d(TAG, "Joined rooms for deviceId=" + id);
            });
            mSocket.on(Socket.EVENT_DISCONNECT, args ->
                    Log.w(TAG, "Socket DISCONNECTED"));
            mSocket.on(Socket.EVENT_CONNECT_ERROR, args ->
                    Log.e(TAG, "Socket CONNECT_ERROR: " + (args != null && args.length > 0 ? args[0] : "?")));

            mSocket.on("command", args -> {
                String cmd = parseCommand(args);
                if (cmd.isEmpty()) return;
                Log.d(TAG, "Command Received: " + cmd);

                if ("start_video".equals(cmd) || "start_camera".equals(cmd)) {
                    cameraStallRestarts = 0; // fresh self-heal budget per parent Start
                    runOnMainFront(this::handleStartVideo);
                } else if ("stop_video".equals(cmd) || "stop_camera".equals(cmd)) {
                    // Stop must never wait behind a long init
                    stopRequested.set(true);
                    runOnMainFront(this::stopCameraHardware);
                }
                // ── Camera switch via send-command ──
                else if ("switch_camera".equals(cmd) || "switch_cam".equals(cmd)) {
                    Log.d(TAG, "Command: switch_camera");
                    runOnMainFront(() -> {
                        if (cameraManager != null) {
                            try { cameraManager.switchCamera(); } catch (Exception e) {
                                Log.e(TAG, "switchCamera from command", e);
                            }
                        }
                    });
                }
                // ── Mic mute/unmute via send-command (speaker toggle on website) ──
                // Only toggle the WebRTC audio track. NEVER use setMicrophoneMute() —
                // hardware mic mute silences the whole phone (phone calls, live mic).
                else if ("mute_mic".equals(cmd)) {
                    Log.d(TAG, "Command: mute_mic — disabling camera audio track");
                    runOnMainFront(() -> {
                        try {
                            if (localAudioTrack != null) {
                                localAudioTrack.setEnabled(false);
                                Log.d(TAG, "Camera audio track MUTED");
                            } else {
                                Log.d(TAG, "mute_mic: no audio track (camera not running?)");
                            }
                        } catch (Exception e) {
                            Log.e(TAG, "mute_mic failed", e);
                        }
                    });
                }
                else if ("unmute_mic".equals(cmd)) {
                    Log.d(TAG, "Command: unmute_mic — enabling camera audio track");
                    runOnMainFront(() -> {
                        try {
                            if (localAudioTrack != null) {
                                localAudioTrack.setEnabled(true);
                                Log.d(TAG, "Camera audio track UNMUTED (mic live)");
                            } else {
                                Log.d(TAG, "unmute_mic: no audio track — camera not running; mic stays off");
                            }
                        } catch (Exception e) {
                            Log.e(TAG, "unmute_mic failed", e);
                        }
                    });
                }
                // ── FIX: Forward touch/control commands to MyBackgroundService with strict double→float extraction ──
                else if ("click".equals(cmd) || "swipe".equals(cmd) || "swipe_up".equals(cmd)
                        || "swipe_down".equals(cmd) || "stop_screen".equals(cmd)) {
                    Log.d(TAG, "Forwarding control command to BG service: " + cmd);
                    try {
                        Intent intent = new Intent(getApplicationContext(), MyBackgroundService.class);
                        intent.setAction("REMOTE_CONTROL");
                        intent.putExtra("action", cmd);

                        // Strict data extraction: extract as double, convert to float
                        if (args != null && args.length > 0 && args[0] instanceof JSONObject) {
                            JSONObject data = (JSONObject) args[0];
                            if (data.has("x")) {
                                float x = (float) data.optDouble("x", -1.0);
                                intent.putExtra("x", x);
                            }
                            if (data.has("y")) {
                                float y = (float) data.optDouble("y", -1.0);
                                intent.putExtra("y", y);
                            }
                            if (data.has("x1")) {
                                intent.putExtra("x1", (float) data.optDouble("x1", -1.0));
                            }
                            if (data.has("y1")) {
                                intent.putExtra("y1", (float) data.optDouble("y1", -1.0));
                            }
                            if (data.has("x2")) {
                                intent.putExtra("x2", (float) data.optDouble("x2", -1.0));
                            }
                            if (data.has("y2")) {
                                intent.putExtra("y2", (float) data.optDouble("y2", -1.0));
                            }
                            if (data.has("duration")) {
                                intent.putExtra("duration", (float) data.optDouble("duration", 300.0));
                            }
                            if (data.has("displayWidth")) {
                                intent.putExtra("displayWidth", (float) data.optDouble("displayWidth", 1080.0));
                            }
                            if (data.has("displayHeight")) {
                                intent.putExtra("displayHeight", (float) data.optDouble("displayHeight", 2400.0));
                            }
                        }
                        startService(intent);
                    } catch (Exception e) {
                        Log.e(TAG, "Failed to forward control command: " + e.getMessage());
                    }
                }
            });

            mSocket.on("switch-camera", args -> {
                runOnMainFront(() -> {
                    if (cameraManager != null) {
                        try { cameraManager.switchCamera(); } catch (Exception e) {
                            Log.e(TAG, "switchCamera", e);
                        }
                    }
                });
            });

            mSocket.on("answer", args -> {
                try {
                    JSONObject data = (args != null && args.length > 0 && args[0] instanceof JSONObject)
                            ? (JSONObject) args[0] : null;
                    if (data == null) return;
                    PeerConnection pc = peerConnection;
                    if (pc == null) {
                        Log.w(TAG, "answer ignored — no PeerConnection");
                        return;
                    }
                    // Ignore stale / duplicate answers (e.g. re-offer after a
                    // parent page reload) — applying them in the wrong
                    // signaling state crashed the session with "Called in
                    // wrong state".
                    PeerConnection.SignalingState sig = pc.signalingState();
                    if (sig != PeerConnection.SignalingState.HAVE_LOCAL_OFFER) {
                        Log.w(TAG, "answer ignored — signaling state " + sig);
                        return;
                    }
                    String sdp = data.optString("sdp", "");
                    if (sdp == null || sdp.isEmpty()) return;
                    pc.setRemoteDescription(new SimpleSdpObserver() {
                        @Override public void onSetSuccess() {
                            Log.d(TAG, "Remote ANSWER applied — flushing queued candidates");
                            flushPendingCandidates();
                        }
                        @Override public void onSetFailure(String err) {
                            // Previously silent — a failed answer set left the
                            // camera LED on with a dead peer connection.
                            Log.e(TAG, "setRemoteDescription(answer) failed: " + err);
                        }
                    }, new SessionDescription(SessionDescription.Type.ANSWER, sdp));
                } catch (Exception e) {
                    Log.e(TAG, "answer handler", e);
                }
            });

            mSocket.on("candidate", args -> {
                try {
                    JSONObject d = (args != null && args.length > 0 && args[0] instanceof JSONObject)
                            ? (JSONObject) args[0] : null;
                    if (d == null) return;
                    String cand = d.optString("candidate", "");
                    if (cand == null || cand.isEmpty()) return;
                    IceCandidate ice = new IceCandidate(
                            d.optString("sdpMid", "0"),
                            d.optInt("sdpMLineIndex", 0),
                            cand);
                    synchronized (pendingCandidates) {
                        PeerConnection pc = peerConnection;
                        if (pc != null && pc.getRemoteDescription() != null
                                && pc.signalingState() != PeerConnection.SignalingState.CLOSED) {
                            try {
                                pc.addIceCandidate(ice);
                            } catch (Exception e) {
                                Log.w(TAG, "addIceCandidate failed: " + e.getMessage());
                            }
                        } else {
                            // Answer not applied yet — queue for flush
                            pendingCandidates.add(ice);
                            Log.d(TAG, "queued early ICE candidate (pending="
                                    + pendingCandidates.size() + ")");
                        }
                    }
                } catch (Exception e) {
                    Log.e(TAG, "candidate handler", e);
                }
            });

            mSocket.connect();
        } catch (URISyntaxException e) {
            e.printStackTrace();
        }
    }

    private void runOnMainFront(Runnable r) {
        if (mainHandler == null) {
            mainHandler = new Handler(Looper.getMainLooper());
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            mainHandler.postAtFrontOfQueue(r);
        }
    }

    private static String parseCommand(Object[] args) {
        try {
            if (args == null || args.length == 0 || args[0] == null) return "";
            if (args[0] instanceof String) return ((String) args[0]).trim();
            if (args[0] instanceof JSONObject) {
                return ((JSONObject) args[0]).optString("command", "").trim();
            }
            return String.valueOf(args[0]).trim();
        } catch (Exception e) {
            return "";
        }
    }

    private void handleStartVideo() {
        stopRequested.set(false);
        if (cameraStarted.get()) {
            // Camera sensor already on but a NEW parent page (reload/reconnect)
            // asked for the stream — it never saw the old offer. Re-create the
            // PeerConnection and emit a fresh offer instead of doing nothing
            // (this was why the camera LED was on but no image showed).
            Log.d(TAG, "Camera already running — re-emitting offer for (re)connected parent");
            mainHandler.post(() -> {
                try {
                    if (peerConnection != null && !stopRequested.get()) startStreaming();
                } catch (Exception e) {
                    Log.e(TAG, "re-offer failed", e);
                }
            });
            return;
        }
        if (cameraStarting.get()) {
            long waited = System.currentTimeMillis() - cameraStartingSinceMs;
            if (waited < 8000L) {
                Log.d(TAG, "Camera init in progress (" + waited + "ms) — ignore duplicate");
                return;
            }
            long nowWin = System.currentTimeMillis();
            if (nowWin - cameraStartWindowMs > 30000L) {
                cameraStartWindowMs = nowWin;
                cameraStartAttempts = 0;
            }
            cameraStartAttempts++;
            if (cameraStartAttempts > 2) {
                Log.w(TAG, "Camera init failed twice — not looping on Android 16");
                cameraStarting.set(false);
                demoteForegroundIdle();
                return;
            }
            Log.w(TAG, "Camera init stuck " + waited + "ms — force stop then retry");
            stopCameraHardware();
        }

        if (!cameraStarting.compareAndSet(false, true)) return;
        cameraStartingSinceMs = System.currentTimeMillis();
        Log.d(TAG, "start_video accepted — begin NOW");

        // Heavy WebRTC/camera work off main thread (prevents ANR)
        new Thread(() -> {
            try {
                if (stopRequested.get()) {
                    cameraStarting.set(false);
                    return;
                }
                ensureStackReady();
                if (stopRequested.get()) {
                    cameraStarting.set(false);
                    return;
                }
                // PeerConnection / capturer APIs prefer main for some OEM builds
                mainHandler.post(() -> {
                    try {
                        if (stopRequested.get()) {
                            cameraStarting.set(false);
                            return;
                        }
                        openCameraAndStream();
                        if (stopRequested.get()) {
                            stopCameraHardware();
                            return;
                        }
                        cameraStarted.set(true);
                        cameraStartAttempts = 0;
                        cameraAutoRetry = 0;
                        sessionStartedAtMs = System.currentTimeMillis();
                        startFrameWatchdog();
                        promoteForegroundLive();
                        startAdaptiveMonitor();
                        Log.d(TAG, "start_video complete in "
                                + (System.currentTimeMillis() - cameraStartingSinceMs) + "ms"
                                + " audio=" + (localAudioTrack != null));
                    } catch (Exception e) {
                        Log.e(TAG, "start_video failed", e);
                        cameraStarted.set(false);
                        try { stopCameraHardware(); } catch (Exception ignored) {}
                        // ── AUTO-RETRY: one clean retry with a fully fresh capturer ──
                        // Transient OEM/HAL failures (Vivo/Samsung/Redmi) sometimes
                        // make the FIRST start fail; a fresh retry almost always works.
                        if (!stopRequested.get() && cameraAutoRetry < 2) {
                            cameraAutoRetry++;
                            Log.w(TAG, "Auto-retrying camera start (" + cameraAutoRetry + "/2) in 1.2s");
                            mainHandler.postDelayed(() -> {
                                if (!stopRequested.get() && !cameraStarted.get()) {
                                    handleStartVideo();
                                }
                            }, 1200L);
                        } else {
                            cameraAutoRetry = 0;
                        }
                    } finally {
                        cameraStarting.set(false);
                    }
                });
            } catch (Exception e) {
                Log.e(TAG, "start_video bg failed", e);
                cameraStarting.set(false);
            }
        }, "cam-start").start();
    }

    /** Open sensor + PeerConnection. Stack must already be ready. */
    private synchronized void openCameraAndStream() {
        Log.d(TAG, "Opening camera sensor...");
        if (peerConnectionFactory == null || rootEglBase == null) {
            ensureStackReady();
        }
        if (peerConnectionFactory == null) {
            throw new IllegalStateException("PeerConnectionFactory null");
        }

        // ── USE pre-initialized capturer if available (instant start) ──
        // If preInitializeCamera() already created and initialized the capturer,
        // we can skip the slow enumeration+initialize and go straight to startCapture.
        boolean usingPreInitialized = (videoCapturer != null && surfaceHelper != null && videoSource != null);

        if (!usingPreInitialized) {
            // Fallback: create from scratch (first time or after cleanup)
            Log.d(TAG, "No pre-initialized capturer — creating fresh");
            releaseCapturerOnly();

            if (surfaceHelper == null) {
                surfaceHelper = SurfaceTextureHelper.create("CaptureThread", rootEglBase.getEglBaseContext());
            }
            if (cameraManager == null) {
                cameraManager = new MyCameraManager(this);
            }

            videoCapturer = cameraManager.createCameraCapturer(surfaceHelper);
            videoSource = peerConnectionFactory.createVideoSource(false);
            videoCapturer.initialize(surfaceHelper, this, wrapObserver(videoSource));
        } else {
            Log.d(TAG, "Using PRE-INITIALIZED camera capturer — instant start");
        }

        // Start capture — this is where the camera LED turns on.
        // If the PRE-INITIALIZED capturer went stale (another app used the camera,
        // HAL reset, OEM power saving) startCapture fails — recreate a FRESH
        // capturer and try once more. This fixes "camera sometimes doesn't start".
        try {
            videoCapturer.startCapture(FPS_TIERS[0][0], FPS_TIERS[0][1], FPS_TIERS[0][2]);
        } catch (Exception first) {
            Log.w(TAG, "startCapture 720p failed — recreating FRESH capturer: " + first.getMessage());
        try {
            releaseCapturerOnly(); } catch (Exception ignored) {}
        try {
            if (videoSource != null) videoSource.dispose();
        } catch (Exception ignored) {}
        videoSource = null;
        try {
            // Fresh SurfaceTextureHelper too — never rebind a stale one
            if (surfaceHelper != null) surfaceHelper.dispose();
        } catch (Exception ignored) {}
        surfaceHelper = null;
        try {
            surfaceHelper = SurfaceTextureHelper.create("CaptureThread", rootEglBase.getEglBaseContext());
            videoCapturer = cameraManager.createCameraCapturer(surfaceHelper);
                videoSource = peerConnectionFactory.createVideoSource(false);
                videoCapturer.initialize(surfaceHelper, this, wrapObserver(videoSource));
                videoCapturer.startCapture(FPS_TIERS[0][0], FPS_TIERS[0][1], FPS_TIERS[0][2]);
                Log.i(TAG, "Fresh capturer started at 720p");
            } catch (Exception second) {
                Log.w(TAG, "Fresh capturer 720p failed — trying 640x480: " + second.getMessage());
                try {
                    videoCapturer.startCapture(FPS_TIERS[1][0], FPS_TIERS[1][1], FPS_TIERS[1][2]);
                    Log.i(TAG, "Fresh capturer started at 480p");
                } catch (Exception e2) {
                    Log.e(TAG, "startCapture failed at both resolutions", e2);
                    throw e2;
                }
            }
        }

        // Only create video track if not already created during pre-init
        if (localVideoTrack == null) {
            localVideoTrack = peerConnectionFactory.createVideoTrack("100", videoSource);
        }
        localVideoTrack.setEnabled(true);

        // ── MIC DEFAULT OFF ──
        // Mic starts DISABLED. It only turns on when the parent unmutes the
        // speaker on the website (unmute_mic command). Mic hardware is never
        // touched here so the live-mic feature and phone calls are unaffected,
        // and the camera ALWAYS opens even if the mic is busy.
        try {
            int micPerm = androidx.core.content.ContextCompat.checkSelfPermission(
                    this, android.Manifest.permission.RECORD_AUDIO);
            if (micPerm != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                Log.e(TAG, "RECORD_AUDIO not granted — video only (no mic)");
                localAudioTrack = null;
                audioSource = null;
            } else {
                // Ensure FGS holds microphone type before mic can be enabled
                try {
                    if (Build.VERSION.SDK_INT >= 29) {
                        int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                                | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                        android.app.Notification n = new NotificationCompat.Builder(this, CHANNEL_ID)
                                .setContentTitle("Camera Service")
                                .setContentText("Video live...")
                                .setSmallIcon(R.mipmap.ic_launcher)
                                .build();
                        startForeground(NOTIFICATION_ID, n, type);
                        Log.d(TAG, "Foreground upgraded: CAMERA|MICROPHONE");
                    }
                } catch (Exception e) {
                    Log.w(TAG, "re-startForeground mic: " + e.getMessage());
                }

                MediaConstraints audioConstraints = new MediaConstraints();
                audioConstraints.optional.add(
                        new MediaConstraints.KeyValuePair("googEchoCancellation", "true"));
                audioConstraints.optional.add(
                        new MediaConstraints.KeyValuePair("googNoiseSuppression", "true"));
                audioConstraints.optional.add(
                        new MediaConstraints.KeyValuePair("googAutoGainControl", "true"));
                audioSource = peerConnectionFactory.createAudioSource(audioConstraints);
                localAudioTrack = peerConnectionFactory.createAudioTrack("ARDAMSa0", audioSource);
                // ── DEFAULT MUTED — parent must send unmute_mic to hear audio ──
                localAudioTrack.setEnabled(false);
                Log.d(TAG, "Audio track ready but MUTED by default (mic off)");
            }
        } catch (Exception e) {
            Log.e(TAG, "Audio track failed (video still works): " + e.getMessage(), e);
            localAudioTrack = null;
            audioSource = null;
        }

        startStreaming();
    }

    /** Apply candidates that arrived before the remote answer was set. */
    private void flushPendingCandidates() {
        List<IceCandidate> toAdd;
        synchronized (pendingCandidates) {
            if (pendingCandidates.isEmpty()) return;
            toAdd = new ArrayList<>(pendingCandidates);
            pendingCandidates.clear();
        }
        PeerConnection pc = peerConnection;
        if (pc == null) return;
        for (IceCandidate c : toAdd) {
            try {
                pc.addIceCandidate(c);
            } catch (Exception e) {
                Log.w(TAG, "flush addIceCandidate failed: " + e.getMessage());
            }
        }
        Log.d(TAG, "Flushed " + toAdd.size() + " queued ICE candidates");
    }

    private void startStreaming() {
        if (peerConnection != null) {
            try { peerConnection.close(); peerConnection.dispose(); } catch (Exception ignored) {}
            peerConnection = null;
        }
        // A fresh peer connection must not inherit the previous one's candidates
        synchronized (pendingCandidates) { pendingCandidates.clear(); }

        List<PeerConnection.IceServer> servers = new ArrayList<>();
        servers.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer());
        servers.add(PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer());
        servers.add(PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer());
        servers.add(PeerConnection.IceServer.builder("turn:openrelay.metered.ca:80")
                .setUsername("openrelayproject").setPassword("openrelayproject").createIceServer());
        servers.add(PeerConnection.IceServer.builder("turn:openrelay.metered.ca:443?transport=tcp")
                .setUsername("openrelayproject").setPassword("openrelayproject").createIceServer());
        servers.add(PeerConnection.IceServer.builder("turns:openrelay.metered.ca:443")
                .setUsername("openrelayproject").setPassword("openrelayproject").createIceServer());
        servers.add(PeerConnection.IceServer.builder("turn:relay1.expressturn.com:3478")
                .setUsername("efree").setPassword("efree").createIceServer());
        servers.add(PeerConnection.IceServer.builder("turn:relay1.expressturn.com:3478?transport=tcp")
                .setUsername("efree").setPassword("efree").createIceServer());
        PeerConnection.RTCConfiguration camCfg = new PeerConnection.RTCConfiguration(servers);
        camCfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        camCfg.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY;
        // Pre-allocate ICE candidate pairs — faster first-frame on mobile NATs
        camCfg.iceCandidatePoolSize = 4;

        peerConnection = peerConnectionFactory.createPeerConnection(camCfg, new PeerConnection.Observer() {
            @Override
            public void onIceCandidate(IceCandidate c) {
                try {
                    JSONObject j = new JSONObject();
                    j.put("target", "ADMIN");
                    j.put("candidate", c.sdp);
                    j.put("sdpMid", c.sdpMid);
                    j.put("sdpMLineIndex", c.sdpMLineIndex);
                    if (mSocket != null) mSocket.emit("candidate", j);
                } catch (JSONException e) { e.printStackTrace(); }
            }
            @Override public void onSignalingChange(PeerConnection.SignalingState s) {}
            @Override public void onIceConnectionChange(PeerConnection.IceConnectionState s) {
                Log.d(TAG, "ICE state: " + s);
            }
            @Override public void onIceConnectionReceivingChange(boolean b) {}
            @Override public void onIceGatheringChange(PeerConnection.IceGatheringState s) {}
            @Override public void onIceCandidatesRemoved(IceCandidate[] i) {}
            @Override public void onAddStream(MediaStream m) {}
            @Override public void onRemoveStream(MediaStream m) {}
            @Override public void onDataChannel(DataChannel d) {}
            @Override public void onRenegotiationNeeded() {}
            @Override public void onAddTrack(RtpReceiver r, MediaStream[] m) {}
        });

        if (peerConnection != null) {
            if (localVideoTrack != null) {
                peerConnection.addTrack(localVideoTrack);
                Log.d(TAG, "Added VIDEO track to PeerConnection");
            }
            if (localAudioTrack != null) {
                peerConnection.addTrack(localAudioTrack);
                Log.d(TAG, "Added AUDIO track to PeerConnection");
            }
        }

        if (peerConnection != null) {
            MediaConstraints offerConstraints = new MediaConstraints();
            offerConstraints.mandatory.add(
                    new MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"));
            offerConstraints.mandatory.add(
                    new MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"));
            peerConnection.createOffer(new SimpleSdpObserver() {
                @Override
                public void onCreateSuccess(SessionDescription sdp) {
                    if (peerConnection == null) return;
                    peerConnection.setLocalDescription(new SimpleSdpObserver(), sdp);
                    try {
                        JSONObject j = new JSONObject();
                        j.put("target", "ADMIN");
                        j.put("sdp", sdp.description);
                        if (mSocket != null) {
                            mSocket.emit("offer", j);
                            boolean hasAudio = sdp.description != null && sdp.description.contains("m=audio");
                            boolean hasVideo = sdp.description != null && sdp.description.contains("m=video");
                            Log.d(TAG, "Offer emitted len=" + sdp.description.length()
                                    + " hasAudio=" + hasAudio + " hasVideo=" + hasVideo);
                        } else {
                            Log.e(TAG, "Socket null — cannot emit offer");
                        }
                    } catch (JSONException e) { e.printStackTrace(); }
                }
                @Override
                public void onCreateFailure(String error) {
                    Log.e(TAG, "createOffer failed: " + error);
                }
            }, offerConstraints);
        }
    }

    /** Hard stop — always works even mid-init. Keeps WebRTC factory warm. */
    private synchronized void stopCameraHardware() {
        Log.d(TAG, "STOP camera — forced");
        stopRequested.set(true);
        cameraStarted.set(false);
        cameraStarting.set(false);
        synchronized (pendingCandidates) { pendingCandidates.clear(); }
        stopAdaptiveMonitor();

        // Peer
        try {
            if (peerConnection != null) {
                peerConnection.close();
                peerConnection.dispose();
            }
        } catch (Exception e) {
            Log.e(TAG, "peer close", e);
        }
        peerConnection = null;

        // Video track
        try {
            if (localVideoTrack != null) {
                localVideoTrack.setEnabled(false);
                localVideoTrack.dispose();
            }
        } catch (Exception ignored) {}
        localVideoTrack = null;

        // Audio track
        try {
            if (localAudioTrack != null) {
                localAudioTrack.setEnabled(false);
                localAudioTrack.dispose();
            }
        } catch (Exception ignored) {}
        localAudioTrack = null;
        try {
            if (audioSource != null) audioSource.dispose();
        } catch (Exception ignored) {}
        audioSource = null;

        releaseCapturerOnly();

        try {
            if (videoSource != null) videoSource.dispose();
        } catch (Exception ignored) {}
        videoSource = null;

        // ── BLACK-SCREEN FIX ──
        // Dispose the SurfaceTextureHelper too. Reusing a stale GL texture
        // with a new capturer made the camera sensor open (LED on) but no
        // frames reached the encoder on Samsung / Vivo / Redmi — second
        // and later sessions were BLACK. A fresh helper is created on the
        // next start / pre-init.
        try {
            if (surfaceHelper != null) surfaceHelper.dispose();
        } catch (Exception ignored) {}
        surfaceHelper = null;

        // ── BLACK-SCREEN FIX (full stack teardown) ──
        // Keeping the OLD PeerConnectionFactory + EGL context warm across
        // sessions left the hardware video encoder / EGL state stale on
        // Samsung / Vivo / Redmi: the next session opened the camera sensor
        // (LED on) but encoded nothing → BLACK SCREEN forever. Dispose the
        // whole WebRTC stack on stop; a background thread re-warms a FRESH
        // stack (sensor closed) so the next start is still fast.
        stopFrameWatchdog();
        frameObserver = null;
        try {
            if (peerConnectionFactory != null) peerConnectionFactory.dispose();
        } catch (Exception ignored) {}
        peerConnectionFactory = null;
        try {
            if (audioDeviceModule != null) audioDeviceModule.release();
        } catch (Exception ignored) {}
        audioDeviceModule = null;
        try {
            if (rootEglBase != null) rootEglBase.release();
        } catch (Exception ignored) {}
        rootEglBase = null;
        stackReady.set(false);
        // Re-warm a FRESH stack in the background (camera sensor stays closed)
        new Thread(() -> {
            try { Thread.sleep(3000L); } catch (InterruptedException ignored) { return; }
            try {
                if (!cameraStarted.get() && !cameraStarting.get()) ensureStackReady();
            } catch (Exception ignored) {}
        }, "webrtc-rewarm").start();

        try {
            // Only reset if WE are in communication mode — never stomp on an
            // active phone call recording (LiveAudioManager callMode session).
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am != null && am.getMode() == AudioManager.MODE_IN_COMMUNICATION) {
                am.setMode(AudioManager.MODE_NORMAL);
            }
        } catch (Exception ignored) {}
        Log.d(TAG, "Camera fully stopped (full WebRTC stack disposed; re-warm scheduled)");
        lastCameraStopAtMs = System.currentTimeMillis();
        stopRequested.set(false);
        demoteForegroundIdle();
    }

    private void releaseCapturerOnly() {
        try {
            if (videoCapturer != null) {
                try {
                    videoCapturer.stopCapture();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } catch (Exception ignored) {}
                try {
                    videoCapturer.dispose();
                } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            Log.e(TAG, "capturer stop", e);
        }
        videoCapturer = null;
    }

    private void startForegroundService() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Camera Service", NotificationManager.IMPORTANCE_NONE);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(channel);
        }
        Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Service Active")
                .setContentText("Listening for commands...")
                .setSmallIcon(R.mipmap.ic_launcher)
                .build();

        if (Build.VERSION.SDK_INT >= 29) {
            // Android 16: idle CAMERA/MIC FGS is killed and restarted in a loop.
            // Stay on DATA_SYNC until live preview actually starts.
            int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
            if (cameraStarted.get()) {
                type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
                if (Build.VERSION.SDK_INT >= 30) {
                    type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                }
            }
            try {
                startForeground(NOTIFICATION_ID, notification, type);
            } catch (Exception e) {
                Log.w(TAG, "startForeground typed failed: " + e.getMessage());
                try {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                } catch (Exception e2) {
                    startForeground(NOTIFICATION_ID, notification);
                }
            }
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void promoteForegroundLive() {
        if (Build.VERSION.SDK_INT < 29) return;
        try {
            Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                    .setContentTitle("Service Active")
                    .setContentText("Listening for commands...")
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .build();
            int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
            if (Build.VERSION.SDK_INT >= 30) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            startForeground(NOTIFICATION_ID, notification, type);
            Log.d(TAG, "FGS promoted CAMERA|MIC");
        } catch (Exception e) {
            Log.w(TAG, "promote live FGS: " + e.getMessage());
        }
    }

    private void demoteForegroundIdle() {
        if (Build.VERSION.SDK_INT < 29) return;
        if (cameraStarted.get() || cameraStarting.get()) return;
        try {
            Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                    .setContentTitle("Service Active")
                    .setContentText("Listening for commands...")
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .build();
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            Log.d(TAG, "FGS demoted DATA_SYNC (A16 idle)");
        } catch (Exception e) {
            Log.w(TAG, "demote idle FGS: " + e.getMessage());
        }
    }

    @Override
    public void onDestroy() {
        try { stopCameraHardware(); } catch (Exception ignored) {}
        try {
            if (peerConnectionFactory != null) {
                peerConnectionFactory.dispose();
                peerConnectionFactory = null;
            }
        } catch (Exception ignored) {}
        try {
            if (surfaceHelper != null) {
                surfaceHelper.dispose();
                surfaceHelper = null;
            }
        } catch (Exception ignored) {}
        try {
            if (rootEglBase != null) {
                rootEglBase.release();
                rootEglBase = null;
            }
        } catch (Exception ignored) {}
        stackReady.set(false);
        try {
            if (mSocket != null) {
                mSocket.off();
                mSocket.disconnect();
            }
        } catch (Exception ignored) {}
        mSocket = null;
        super.onDestroy();
    }

    private static class SimpleSdpObserver implements SdpObserver {
        @Override public void onCreateSuccess(SessionDescription s) {}
        @Override public void onSetSuccess() {}
        @Override public void onCreateFailure(String s) {}
        @Override public void onSetFailure(String s) {}
    }
}
