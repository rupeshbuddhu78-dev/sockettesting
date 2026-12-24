package com.example.childapp;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public class MyAccessibilityService extends AccessibilityService {

    public static MyAccessibilityService instance;
    private String deviceId;
    private int screenWidth;
    private int screenHeight;
    private long lastScreenDimUpdateMs = 0L;
    private static final String TAG = "ShadowAccess";
    private ScreenStreamManager screenStreamManager;

    // ── Background processing thread ──
    // Offloads all network I/O (uploadChatLog, uploadLiveActivity, uploadData,
    // uploadWhatsAppLog, uploadChatMessage) and JSON building from the main
    // thread.  AccessibilityNodeInfo traversal stays on the main thread because
    // these objects are Binder proxies that must be read before the system
    // recycles them at the end of the onAccessibilityEvent callback.
    private volatile HandlerThread bgThread;
    private volatile Handler bgHandler;
    private final AtomicInteger bgQueueSize = new AtomicInteger(0);
    private static final int MAX_BG_QUEUE = 64;

    private volatile String currentTypedText = "";
    private volatile String lastUploadedOutgoing = "";
    private volatile String lastUploadedIncoming = "";
    private long lastWhatsAppIncomingScanAt = 0L;
    // Higher throttle: typing events fire many times; rescanning every 1.5s caused
    // duplicate IN uploads and mis-attributed right-side bubbles. 3.2s is enough
    // to catch new incoming without flooding.
    private static final long WHATSAPP_INCOMING_SCAN_THROTTLE_MS = 900L;
    /** Left/IN scan only while typing (or briefly after). Never continuous idle scan. */
    private long whatsappCaptureArmedUntil = 0L;
    private static final long WHATSAPP_CAPTURE_ARM_MS = 5000L;
    private volatile String currentChatName = "Unknown";
    private volatile String currentInstagramName = "";
    /** Last non-empty Instagram conversation name we successfully resolved. */
    private volatile String lastGoodInstagramContact = "";
    private volatile String currentSnapchatName = "";

    private volatile String lastTypedMessage = "";
    private volatile Set<String> blockedApps = new HashSet<>();

    private static final float ADMIN_WIDTH_ESTIMATE = 350f;
    private static final float ADMIN_HEIGHT_ESTIMATE = 750f;

    private volatile String lastUrl = "";
    private volatile long lastUrlTime = 0;
    private static final long URL_DEBOUNCE_MS = 5000;
    private volatile Set<String> blockedWebsites = new HashSet<>();
    private volatile Set<String> whitelistedWebsites = new HashSet<>();
    private static final Set<String> BROWSER_PACKAGES = new HashSet<>(Arrays.asList(
            "com.android.chrome",
            "com.sec.android.app.sbrowser",
            "org.mozilla.firefox",
            "com.microsoft.emergency",
            "com.brave.browser",
            "com.opera.browser"
    ));

    private long lastInstagramCaptureTime = 0;
    private long lastInstagramCriticalEventAt = 0;
    private long lastInstagramChatEventAt = 0L;
    private String lastInstagramComposerText = "";
    private String lastInstagramComposerContact = "";
    private long lastInstagramComposerAt = 0L;
    private boolean instagramCallModeActive = false;
    private String instagramCallParticipantName = "";
    private long lastInstagramCallIconScanAt = 0L;
    private Runnable instagramCallIconScanRunnable;
    private boolean whatsappCallModeActive = false;
    private String whatsappCallParticipantName = "";
    private Runnable instagramCaptureScanRunnable;
    private long instagramCaptureArmedUntil = 0;
    private long lastLockForceAt = 0L;
    // Vivo crash guard: timestamp of the last processed passive (CONTENT_CHANGED/SCROLLED) event
    private volatile long lastPassiveEventAt = 0L;
    private String instagramCaptureArmedContact = "";
    private static final long INSTAGRAM_DEBOUNCE_MS = 450;
    private static final long INSTAGRAM_CAPTURE_ARM_MS = 30000L;
    // Keep Instagram capture responsive, but avoid starving the accessibility
    // main looper with repeated full-tree reads on OEM devices.
    private static final long INSTAGRAM_CAPTURE_POLL_MS = 1800L;
    private long igWorkDeadlineMs = 0L;
    private long lastSnapchatCaptureTime = 0;
    private static final long SNAPCHAT_DEBOUNCE_MS = 900;
    private long lastSensitiveTypingScreenshot = 0;
    // One approved Instagram sensitive-phrase screenshot per draft, not once per key/event.
    private String lastSensitiveInstagramDraftId = "";
    /** Draft while user types — only commit to DB when message is sent (field clears / Send). */
    private String composerDraftText = "";
    /** Recent OUT texts we already uploaded — screen-read must not re-upload as IN.
     * Window is long so reopening a chat / typing-triggered full scan cannot promote
     * the child's own older right-side bubbles into IN rows. */
    private final java.util.Map<String, Long> recentOutgoingTexts = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long OUTGOING_DEDUP_MS = 15L * 60L * 1000L; // 15 minutes
    /** Recent full chat bodies (any direction) — drop shorter prefixes of the same line. */
    private final java.util.Map<String, Long> recentChatBodies = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long CHAT_BODY_DEDUP_MS = 120000L;

    private String composerDraftApp = "";
    private String composerDraftContact = "";
    private String composerDraftEventId = "";
    private long composerDraftAt = 0;
    private String lastInstagramLiveKey = "";
    private long lastInstagramLiveAt = 0;
    private long lastInstagramCaptureArmAt = 0L;
    private final Handler instagramHandler = new Handler(Looper.getMainLooper());
    private Runnable instagramTypingLiveRunnable;
    private String pendingInstagramTypingApplication = "";
    private String pendingInstagramTypingContact = "";
    private String pendingInstagramTypingText = "";
    private String pendingInstagramTypingMessage = "";
    private String pendingInstagramTypingEventId = "";
    private long instagramTypingLiveGeneration = 0L;
    private PendingInstagramSend pendingInstagramSend;
    private Runnable pendingInstagramSendRunnable;
    private Runnable pendingSnapchatSendRunnable;
    private String pendingSnapchatDraft = "";
    private String pendingSnapchatContact = "";
    private long pendingSnapchatDraftAt = 0L;
    private static final long SNAPCHAT_SEND_COMMIT_MS = 2200L;
    // Keep live typing visually immediate while allowing one OEM event burst to coalesce.
    private static final long INSTAGRAM_TYPING_LIVE_COALESCE_MS = 40L;

    private static final class PendingInstagramSend {
        final String draftText;
        final String contact;
        final String draftEventId;
        final long timestamp;
        PendingInstagramSend(String draftText, String contact, String draftEventId, long timestamp) {
            this.draftText = draftText;
            this.contact = contact;
            this.draftEventId = draftEventId;
            this.timestamp = timestamp;
        }
    }

    private final Set<String> recentContentHashes = new HashSet<>();
    private final Map<String, Long> recentInstagramUploadAttempts = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long INSTAGRAM_UPLOAD_RETRY_WINDOW_MS = 5000L;
    private static final int MAX_HASH_SIZE = 200;

    @Override
    public void onCreate() {
        super.onCreate();
        screenStreamManager = new ScreenStreamManager(this);
        new Handler(Looper.getMainLooper());
        // ── Start background processing thread ──
        // All network uploads (HTTP POST) and JSON building are posted here
        // so the main thread is never blocked by I/O during accessibility callbacks.
        bgThread = new HandlerThread("ShadowAccess-BG");
        bgThread.start();
        bgHandler = new Handler(bgThread.getLooper());
        Log.i(TAG, "Background processing thread started");
        Log.i(TAG, "Accessibility service CREATED — OEM=" + OemPermissionHelper.getManufacturerLabel()
                + " Android=" + Build.VERSION.SDK_INT);
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;

        try {
            SharedPreferences prefs = getSharedPreferences("AppPrefs", MODE_PRIVATE);
            deviceId = prefs.getString("device_id", "UNKNOWN");

            updateScreenDimensions();

            Log.d(TAG, "🔥🔥 ACCESSIBILITY FULL MODE STARTED 🔥🔥");
            Log.i(TAG, "ACCESSIBILITY_SERVICE_CONNECTED chat_capture_ready device=" + ensureDeviceId());

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                String CHANNEL_ID = "ChildSecurityChannel";
                NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "System Service", NotificationManager.IMPORTANCE_LOW);
                channel.setShowBadge(false);
                getSystemService(NotificationManager.class).createNotificationChannel(channel);

                Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                        .setContentTitle("System Service")
                        .setContentText("Active protection...")
                        .setSmallIcon(R.mipmap.ic_launcher)
                        .setOngoing(true)
                        .setPriority(NotificationCompat.PRIORITY_MIN)
                        .build();

                if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(1002, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                } else {
                    startForeground(1002, notification);
                }
            }

            AccessibilityServiceInfo info = getServiceInfo();
            if (info == null) info = new AccessibilityServiceInfo();
            info.eventTypes = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED |
                    AccessibilityEvent.TYPE_VIEW_CLICKED |
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED |
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED |
                    AccessibilityEvent.TYPE_VIEW_SCROLLED;
            info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
            // ── STABILITY FIX: Reduced notificationTimeout from 100ms to 50ms ──
            // Lower timeout = faster event delivery = less click delay.
            // 50ms still batches rapid events to prevent flooding.
            info.notificationTimeout = 50;
            info.flags = info.flags |
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS |
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            // canTakeScreenshot is declared in accessibility_config.xml; retain that capability.
            setServiceInfo(info);

            Log.d(TAG, "Screenshot capability=" +
                    ((getServiceInfo() != null && (getServiceInfo().getCapabilities()
                            & AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT) != 0) ? "available" : "unavailable"));
            // Motorola/A12+ can unbind+rebind after hours while Settings still shows ON.
            // Resume capture if parent left streaming enabled or a start_screen was pending.
            try {
                boolean pending = prefs.getBoolean("screen_stream_pending", false);
                boolean enabled = prefs.getBoolean("screen_stream_enabled", false);
                if ((pending || enabled) && screenStreamManager != null) {
                    Log.i(TAG, "ACCESSIBILITY_REBOUND resume_screen pending=" + pending + " enabled=" + enabled);
                    prefs.edit().putBoolean("screen_stream_pending", false).apply();
                    screenStreamManager.startScreenStreaming();
                }
            } catch (Exception ignored) {}

        } catch (Exception e) {
            Log.e(TAG, "Service Connect Error: " + e.getMessage());
        }
    }

    @Override
    public void onRebind(android.content.Intent intent) {
        super.onRebind(intent);
        instance = this;
        Log.i(TAG, "ACCESSIBILITY_SERVICE_REBOUND");
        try {
            SharedPreferences prefs = getSharedPreferences("AppPrefs", MODE_PRIVATE);
            if (prefs.getBoolean("screen_stream_enabled", false) || prefs.getBoolean("screen_stream_pending", false)) {
                if (screenStreamManager != null) screenStreamManager.startScreenStreaming();
                prefs.edit().putBoolean("screen_stream_pending", false).apply();
            }
        } catch (Exception ignored) {}
    }

    // NOTE: onUnbind / onDestroy are defined once near the end of this file
    // (with full pending-stream and call-recording cleanup). They were previously
    // duplicated here, which broke compilation ("method onDestroy already defined",
    // "cannot find symbol Intent" — this file has no android.content.Intent import).

        private void updateScreenDimensions() {
        try {
            android.view.WindowManager wm = (android.view.WindowManager) getSystemService(WINDOW_SERVICE);
            if (wm != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                android.view.WindowMetrics metrics = wm.getCurrentWindowMetrics();
                android.graphics.Rect b = metrics.getBounds();
                screenWidth = Math.max(1, b.width());
                screenHeight = Math.max(1, b.height());
            } else if (wm != null) {
                android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
                // noinspection deprecation
                wm.getDefaultDisplay().getRealMetrics(dm);
                screenWidth = Math.max(1, dm.widthPixels);
                screenHeight = Math.max(1, dm.heightPixels);
            } else {
                android.util.DisplayMetrics dm = Resources.getSystem().getDisplayMetrics();
                screenWidth = Math.max(1, dm.widthPixels);
                screenHeight = Math.max(1, dm.heightPixels);
            }
        } catch (Exception e) {
            try {
                android.util.DisplayMetrics dm = Resources.getSystem().getDisplayMetrics();
                screenWidth = Math.max(1, dm.widthPixels);
                screenHeight = Math.max(1, dm.heightPixels);
            } catch (Exception e2) {
                screenWidth = 1080;
                screenHeight = 2400;
            }
        }
    }


    /**
     * Post a task to the background processing thread.
     * All network uploads (HTTP POST) and JSON building are routed here so the
     * main thread is never blocked by I/O during accessibility callbacks.
     * If the queue is full (slow network), the task is dropped to protect the
     * main thread from memory pressure.
     */
    private void postToBackground(Runnable task) {
        if (bgHandler == null) {
            // Background thread not ready — run synchronously as last resort
            try { task.run(); } catch (Exception e) { Log.e(TAG, "BG sync fallback: " + e.getMessage()); }
            return;
        }
        int currentQueue = bgQueueSize.get();
        if (currentQueue >= MAX_BG_QUEUE) {
            Log.w(TAG, "BG queue full (" + currentQueue + "), dropping task to protect main thread");
            return;
        }
        bgQueueSize.incrementAndGet();
        try {
            bgHandler.post(() -> {
                try {
                    task.run();
                } catch (Exception e) {
                    Log.e(TAG, "BG task failed: " + e.getMessage());
                } finally {
                    bgQueueSize.decrementAndGet();
                }
            });
        } catch (Exception e) {
            bgQueueSize.decrementAndGet();
            Log.e(TAG, "BG post failed: " + e.getMessage());
        }
    }


    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        try {
            if (event == null) return;

            if (event.getPackageName() == null) return;

            // ── VIVO CRASH GUARD: global CONTENT_CHANGED rate limit ──
            // Under heavy use (games with chat overlays, Reels, fast scrolling) Vivo's
            // accessibility binder pipe floods. Every event that passes the gates below
            // triggers getRootInActiveWindow() (a binder IPC + full tree copy) on the
            // MAIN thread. Too many of these per second → TransactionTooLargeException /
            // binder exhaustion → the process crashes → Android turns the accessibility
            // toggle OFF. Drop rapid passive CONTENT_CHANGED/SCROLLED bursts early.
            int guardType = event.getEventType();
            if (guardType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                    || guardType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
                long guardNow = SystemClock.elapsedRealtime();
                if (guardNow - lastPassiveEventAt < 80L) {
                    // Too soon after the previous passive event — drop this one.
                    return;
                }
                lastPassiveEventAt = guardNow;
            }
            String packageName = event.getPackageName().toString().toLowerCase();
            // ============================================================
            // 🔒 PARENT LOCK ENFORCEMENT (Must be first - blocks ALL bypasses)
            // No LockTaskMode → no "App is pinned" hang. Accessibility re-locks.
            // ============================================================
            if (isParentLocked()) {
                String myPackage = getPackageName().toLowerCase();
                String className = event.getClassName() != null ? event.getClassName().toString() : "";
                int type = event.getEventType();

                // Allow lock UI + keyboard (PIN typing). IME packages must not
                // trigger BACK or the keypad blinks on Redmi.
                boolean isOurLock = packageName.equals(myPackage) && className.contains("ParentLockActivity");
                boolean isIme = packageName.contains("inputmethod") || packageName.contains("keyboard")
                        || packageName.contains("latin") || packageName.contains("swiftkey")
                        || packageName.contains("samsungsime") || packageName.contains("gboard")
                        || packageName.contains("honeyboard");
                if (isOurLock || isIme) {
                    // Stay on lock UI / PIN keyboard
                } else if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                        || type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                        || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
                    // Any other window (launcher, recents, apps, settings) → force lock back
                    boolean isLauncherOrSystem = className.contains("Launcher")
                            || className.contains("HomeActivity")
                            || className.contains("Recent")
                            || className.contains("Recents")
                            || className.contains("TaskSwitcher")
                            || packageName.contains("launcher")
                            || packageName.equals("com.android.systemui")
                            || packageName.contains("com.miui.home")
                            || packageName.contains("com.vivo.launcher")
                            || packageName.contains("com.sec.android.app.launcher")
                            || packageName.contains("com.huawei.android.launcher")
                            || packageName.contains("com.oppo.launcher")
                            || packageName.contains("com.nothing.launcher")
                            || !packageName.equals(myPackage);

                    if (isLauncherOrSystem || !packageName.equals(myPackage)) {
                        long nowLock = System.currentTimeMillis();
                        if (nowLock - lastLockForceAt < 1600L) return;
                        lastLockForceAt = nowLock;
                        try {
                            performGlobalAction(GLOBAL_ACTION_BACK);
                        } catch (Exception ignored) {}
                        ParentLockActivity.show(this);
                        ParentLockActivity.showAccessibilityOverlay(this);
                        ParentLockActivity.postFullScreenLock(this);
                        return;
                    }
                }
            }

            // Ignore this known keyboard/launcher label only after parent-lock handling;
            // it must never bypass the existing lock enforcement path.
            if (packageName.contains("instagram") && isInstagramSearchUiEvent(event)) {
                Log.d(TAG, "INSTAGRAM_UI_EVENT_IGNORED value=Search for apps");
                return;
            }

            // ── CRITICAL: Filter out high-frequency Instagram Reels SeekBar events ──
            // Instagram Reels fires hundreds of TYPE_WINDOW_CONTENT_CHANGED events per second
            // from its SeekBar (progress bar) with ItemCount: 66872+. Each event triggers
            // getRootInActiveWindow() + full tree traversal on main thread → ANR.
            // These events carry NO useful chat/call data, so we drop them early.
            if (packageName.equals("com.instagram.android")) {
                int igType = event.getEventType();
                CharSequence igDesc = event.getContentDescription();
                if (igDesc != null) {
                    String d = igDesc.toString().toLowerCase(Locale.US);
                    if (d.contains("like number") || d.contains("view likes")
                            || d.contains("view comments") || d.contains("comment number")
                            || d.contains("reposted") || d.contains("save number")
                            || d.contains("view replies")) {
                        return;
                    }
                }
                String igClass = event.getClassName() != null ? event.getClassName().toString() : "";
                if (igType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                        && (igClass.contains("SeekBar") || igClass.contains("ViewGroup"))) {
                    boolean armed = System.currentTimeMillis() < instagramCaptureArmedUntil;
                    if (!armed && !isInstagramComposerSource(event.getSource())) {
                        return;
                    }
                }
            }

            // ── Instagram event throttle: prevent main thread flooding ──
            long nowMs = System.currentTimeMillis();
            if (packageName.equals("com.instagram.android") && !isInstagramComposerSource(event.getSource())) {
                boolean isCriticalInstagramEvent =
                        event.getEventType() == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                        || event.getEventType() == AccessibilityEvent.TYPE_VIEW_CLICKED
                        || isInstagramSendClickEvent(event);
                if (!isCriticalInstagramEvent && (nowMs - lastInstagramCriticalEventAt) < 1200L) {
                    return;
                }
                if (isCriticalInstagramEvent) {
                    lastInstagramCriticalEventAt = nowMs;
                }
            }

            // Games / YouTube / random apps flood CONTENT_CHANGED. Root walk on
            // those events ANR-crashes Android 10–16. Chat/browser only.
            boolean chatOrBrowser = packageName.contains("whatsapp")
                    || packageName.contains("instagram")
                    || packageName.contains("snapchat")
                    || packageName.contains("telegram")
                    || packageName.contains("messenger")
                    || packageName.contains("orca")
                    || BROWSER_PACKAGES.contains(packageName)
                    || packageName.equals(getPackageName().toLowerCase());
            if (!chatOrBrowser) {
                if (blockedApps.contains(packageName)) {
                    try { performGlobalAction(GLOBAL_ACTION_HOME); } catch (Exception ignored) {}
                }
                return;
            }

            AccessibilityNodeInfo rootNode = getRootInActiveWindow();
            // Text-entry callbacks arrive at high frequency. Do not perform a second
            // full-tree call-screen scan for each editable text event; call detection
            // still runs for window/click transitions and the dedicated call-icon path.
            boolean instagramTextEntryEvent = packageName.equals("com.instagram.android")
                    && event.getEventType() == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED;
            boolean instagramCallUi = packageName.equals("com.instagram.android")
                    && rootNode != null && !instagramTextEntryEvent && isInstagramCallUi(rootNode);
            boolean instagramCallIconClick = packageName.equals("com.instagram.android")
                    && !instagramCallUi
                    && isInstagramCallIconClickEvent(event, rootNode);
            boolean whatsappCallUi = packageName.contains("whatsapp")
                    && rootNode != null && isWhatsAppCallUi(rootNode);
            boolean instagramComposerSourceEarly = packageName.equals("com.instagram.android")
                    && isInstagramComposerSource(event.getSource());
            boolean instagramSendEventEarly = packageName.equals("com.instagram.android")
                    && isInstagramSendClickEvent(event);
            boolean instagramRecentComposerEarly = packageName.equals("com.instagram.android")
                    && !lastInstagramComposerText.isEmpty()
                    && System.currentTimeMillis() - lastInstagramComposerAt < 500L;
            boolean instagramTextEventEarly = packageName.equals("com.instagram.android")
                    && event.getEventType() == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                    && ((event.getText() != null && !event.getText().isEmpty())
                    || event.getBeforeText() != null);
            boolean systemDialogPkg = packageName.contains("systemui")
                    || packageName.contains("permissioncontroller")
                    || packageName.contains("packageinstaller")
                    || packageName.equals("android");
            if (rootNode == null && !systemDialogPkg) {
                return;
            }

            // ============================================================
            // 🔥 1. WHATSAPP LOGIC
            // ============================================================
            // Cross-app contact isolation.
            // Keyboard / IME events fire while the child is still in Instagram —
            // never clear the IG arm window on those, or typing scan dies.
            if (!packageName.contains("instagram") && !isKeyboardOrSystemOverlay(packageName)) {
                if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                    instagramCaptureArmedUntil = 0;
                    instagramCaptureArmedContact = "";
                    lastInstagramComposerText = "";
                    lastInstagramComposerContact = "";
                    lastInstagramComposerAt = 0L;
                    cancelInstagramCaptureScan();
                }
            }
            if (packageName.contains("whatsapp")) {
                currentInstagramName = "";
                currentSnapchatName = "";
            } else if (packageName.contains("instagram")) {
                currentChatName = "";
                currentSnapchatName = "";
            } else if (packageName.contains("snapchat")) {
                currentChatName = "";
                currentInstagramName = "";
            }

            if (packageName.contains("whatsapp")) {
                if (whatsappCallUi) {
                    handleWhatsAppCallUi(rootNode);
                    return;
                }
                if (whatsappCallModeActive) {
                    whatsappCallModeActive = false;
                    whatsappCallParticipantName = "";
                    try {
                        if (MyBackgroundService.instance != null) {
                            MyBackgroundService.instance.stopDirectRecording("WhatsApp_Call");
                        }
                    } catch (Exception ignored) {}
                    Log.i(TAG, "WHATSAPP_CALL_MODE_EXITED");
                }

                // 1. Chat Name
                String detectedName = getWhatsAppChatName(rootNode);
                if (!detectedName.equals("Unknown_Chat") && !detectedName.equals("WhatsApp")) {
                    currentChatName = detectedName;
                }

                // Typing-only left/IN scan (user request): never idle full-tree scan.
                // Live draft goes to live activity only; FINAL_OUT saves sent messages.
                int waType = event.getEventType();
                long nowScan = System.currentTimeMillis();
                if (waType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
                    if (isInsideWhatsAppConversation(rootNode)) {
                        captureWhatsAppTyping(rootNode, event);
                        whatsappCaptureArmedUntil = nowScan + WHATSAPP_CAPTURE_ARM_MS;
                        if (nowScan - lastWhatsAppIncomingScanAt >= WHATSAPP_INCOMING_SCAN_THROTTLE_MS) {
                            lastWhatsAppIncomingScanAt = nowScan;
                            readIncomingMessages(rootNode);
                        }
                        captureWhatsAppQuotedContext(rootNode);
                    } else {
                        captureWhatsAppTyping(rootNode, event);
                    }
                } else if (waType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                        && isInsideWhatsAppConversation(rootNode)
                        && nowScan < whatsappCaptureArmedUntil) {
                    // Only while recently typing — catch delayed bubble paint of long IN text
                    if (nowScan - lastWhatsAppIncomingScanAt >= WHATSAPP_INCOMING_SCAN_THROTTLE_MS) {
                        lastWhatsAppIncomingScanAt = nowScan;
                        readIncomingMessages(rootNode);
                    }
                } else if (waType == AccessibilityEvent.TYPE_VIEW_CLICKED
                        && isInsideWhatsAppConversation(rootNode)
                        && nowScan < whatsappCaptureArmedUntil) {
                    // Send / UI click while armed: one more left scan (long messages)
                    if (nowScan - lastWhatsAppIncomingScanAt >= 400L) {
                        lastWhatsAppIncomingScanAt = nowScan;
                        readIncomingMessages(rootNode);
                    }
                }
            }

            // Screen recording requires the Android system's visible consent dialog.
            // Never auto-approve a permission or bypass that user-facing warning.

            // Do not hijack the Android package installer. This keeps legitimate
            // APK installs (including an APK shared through WhatsApp) working.
            // Device-admin protection, when explicitly enabled, handles uninstall
            // policy separately.

            // ============================================================
            // 🔥 4. BLOCKED APPS
            // ============================================================
            if (blockedApps.contains(packageName)) {
                performGlobalAction(GLOBAL_ACTION_HOME);
                return;
            }

            // Live typing buffer: draft while typing; FINAL save only when message is sent
            // (composer becomes empty after having text, or Send is pressed).
            if (!instagramCallUi && !whatsappCallUi
                    && (event.getEventType() == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                    || event.getEventType() == AccessibilityEvent.TYPE_VIEW_CLICKED
                    || event.getEventType() == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)) {
                try {
                    boolean isChatApp = packageName != null && (
                            packageName.contains("whatsapp")
                                    || packageName.contains("instagram")
                                    || packageName.contains("snapchat")
                                    || packageName.contains("telegram")
                                    || packageName.contains("messenger")
                                    || packageName.contains("orca"));
                    boolean instagramWindowEvent = packageName != null
                            && packageName.contains("instagram")
                            && event.getEventType() == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED;
                    long instagramNow = System.currentTimeMillis();
                    // Passive Instagram window redraws are common on Reels/feed and while
                    // an open chat is idle. They must not enter the chat parser. A window
                    // event is allowed here only when it belongs to the composer, a real
                    // Send signal, or the immediately-following composer update.
                    boolean instagramWindowRelevant = instagramComposerSourceEarly
                            || instagramSendEventEarly || instagramRecentComposerEarly;
                    boolean skipInstagramWindowEvent = instagramWindowEvent && !instagramWindowRelevant;
                    if (instagramWindowEvent && instagramWindowRelevant) {
                        lastInstagramChatEventAt = instagramNow;
                    }
                    if (isChatApp && !skipInstagramWindowEvent) {
                        String typed = "";
                        CharSequence text = null;
                        if (event.getText() != null && !event.getText().isEmpty()) {
                            text = event.getText().get(0);
                        }
                        if (text == null) text = event.getBeforeText();
                        if (text != null) typed = text.toString().trim();

                        // Also read WhatsApp entry field (more reliable on Oppo / MIUI)
                        if (packageName.contains("whatsapp") && rootNode != null) {
                            try {
                                java.util.List<AccessibilityNodeInfo> entry =
                                        rootNode.findAccessibilityNodeInfosByViewId("com.whatsapp:id/entry");
                                if (entry == null || entry.isEmpty()) {
                                    entry = rootNode.findAccessibilityNodeInfosByViewId("com.whatsapp.w4b:id/entry");
                                }
                                if (entry != null && !entry.isEmpty() && entry.get(0).getText() != null) {
                                    typed = entry.get(0).getText().toString().trim();
                                }
                            } catch (Exception ignored) {}
                        } else if (packageName.contains("instagram") && rootNode != null) {
                            // Instagram's composer IDs vary by app version. Prefer the
                            // focused editable/composer node, then known Direct selectors;
                            // event text remains the final fallback for OEM accessibility trees.
                            String igComposer = readInstagramComposerText(rootNode);
                            if (!igComposer.isEmpty() && !isInstagramControlLabel(igComposer)) {
                                typed = igComposer;
                            } else if (isInstagramControlLabel(igComposer)) {
                                // The root-tree fallback can see the Camera button before
                                // the focused EditText. Never let that control label become
                                // the draft, even when the button is inside the composer row.
                                Log.d(TAG, "INSTAGRAM_CONTROL_TEXT_IGNORED value=" + summarizeForLog(igComposer));
                                AccessibilityNodeInfo source = event.getSource();
                                if (isInstagramComposerSource(source)) {
                                    String sourceText = textOfNode(source);
                                    typed = isInstagramControlLabel(sourceText) ? "" : sourceText;
                                } else {
                                    typed = "";
                                }
                            } else if (isInstagramComposerPresent(rootNode)
                                    && !isInstagramComposerEvent(event)) {
                                // WINDOW_CONTENT_CHANGED can carry a clicked control label.
                                typed = "";
                            }
                            if (isInstagramControlLabel(typed)) {
                                Log.d(TAG, "INSTAGRAM_CONTROL_TEXT_IGNORED value=" + summarizeForLog(typed));
                                typed = "";
                            }
                            // On a real Instagram send, TYPE_VIEW_TEXT_CHANGED can expose
                            // the old draft only through beforeText while the composer has
                            // already become empty. Treat the current composer value as the
                            // source of truth; otherwise the clear event is misclassified as
                            // another typing event and OUT is never finalized.
                            if (packageName.contains("instagram")
                                    && event.getEventType() == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                                    && isInstagramComposerSource(event.getSource())
                                    && (event.getText() == null || event.getText().isEmpty())) {
                                String currentComposer = readInstagramComposerText(rootNode);
                                typed = (currentComposer == null || currentComposer.trim().isEmpty())
                                        ? "" : currentComposer.trim();
                                Log.d(TAG, "INSTAGRAM_COMPOSER_CURRENT_AFTER_TEXT_EVENT value="
                                        + summarizeForLog(typed));
                            }
                        }

                        String appLabel = getAppLabelForLive(packageName);
                        String contact = "";
                        if (packageName.contains("whatsapp")) {
                            contact = (currentChatName != null && !currentChatName.isEmpty())
                                    ? currentChatName : getWhatsAppChatName(rootNode);
                        } else if (packageName.contains("instagram")) {
                            // For chat events, use only the currently visible Instagram
                            // conversation header. Never fall back to a cached contact from
                            // another thread; a missing header is safer than a mixed contact.
                            String igTop = getVisibleInstagramConversationName(rootNode);
                            if (igTop != null && !igTop.isEmpty()) {
                                String norm = normalizeInstagramContactName(igTop);
                                if (isUsableInstagramContact(norm)) {
                                    currentInstagramName = norm;
                                    lastGoodInstagramContact = norm;
                                }
                            }
                            // During a confirmed send the header can briefly disappear. The
                            // draft's contact is safe because it was captured in this thread.
                            if (igTop != null && !igTop.isEmpty() && !isBadContactName(igTop)) {
                                contact = igTop;
                            } else if (composerDraftApp.equals(appLabel)
                                    && composerDraftContact != null
                                    && !isBadContactName(composerDraftContact)) {
                                contact = composerDraftContact;
                            } else if (currentInstagramName != null
                                    && !isBadContactName(currentInstagramName)) {
                                contact = currentInstagramName;
                            } else {
                                contact = "";
                            }
                        } else if (packageName.contains("snapchat")) {
                            String sn = getSnapchatTopName(rootNode);
                            if (sn != null && !sn.isEmpty()) currentSnapchatName = sn;
                            contact = (currentSnapchatName != null && !currentSnapchatName.isEmpty())
                                    ? currentSnapchatName : sn;
                        }
                        String safeContact = (contact == null) ? "" : contact.trim();
                        boolean instagramComposerTextValidated = packageName.contains("instagram")
                                && !safeContact.isEmpty()
                                && isLikelyInstagramComposerText(typed, rootNode, event);
                        if (instagramComposerTextValidated) {
                            lastInstagramComposerText = typed;
                            lastInstagramComposerContact = safeContact;
                            lastInstagramComposerAt = System.currentTimeMillis();
                            Log.i(TAG, "INSTAGRAM_COMPOSER_SIGNAL contact="
                                    + summarizeForLog(safeContact) + " text=" + summarizeForLog(typed));
                        }

                        // Detect Send before entering the typing branch. Many chat apps keep
                        // the composer text in the click event, so checking typed first loses OUT.
                        boolean sendClick = packageName.contains("instagram")
                                ? isInstagramSendClickEvent(event) : isSendClickEvent(event);
                        // Reading the composer from the whole tree is useful for OEM
                        // compatibility, but an unrelated window event must never publish
                        // that same text as a fresh live message. Instagram typing is valid
                        // when the event itself belongs to the bottom editable composer. A
                        // validated full composer value is also accepted for OEM builds that
                        // deliver rapid text changes with a null/non-composer source.
                        boolean recentInstagramTextSignal = packageName.contains("instagram")
                                && !lastInstagramComposerText.isEmpty()
                                && (System.currentTimeMillis() - lastInstagramComposerAt) < 500L
                                && lastInstagramComposerContact.equals(safeContact);
                        boolean instagramTypingEvent = !packageName.contains("instagram")
                                || (isInstagramComposerSource(event.getSource())
                                && isInstagramBottomComposerNode(event.getSource())
                                && (event.getEventType() == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                                || event.getEventType() == AccessibilityEvent.TYPE_VIEW_CLICKED))
                                // Some Vivo/Instagram trees send a valid text-change event
                                // with a null or non-editable source. The composer signal
                                // above is already validated against the visible thread.
                                || (packageName.contains("instagram")
                                && event.getEventType() == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                                && (recentInstagramTextSignal || instagramComposerTextValidated));
                        boolean hasDraft = composerDraftText != null && !composerDraftText.trim().isEmpty();
                        long draftAge = composerDraftAt > 0 ? System.currentTimeMillis() - composerDraftAt : Long.MAX_VALUE;
                        if (packageName.contains("instagram") && hasDraft && draftAge >= 120000L) {
                            Log.i(TAG, "INSTAGRAM_DRAFT_TIMEOUT eventId=" + composerDraftEventId);
                            clearComposerDraft();
                            hasDraft = false;
                        }
                        boolean draftFresh = hasDraft && draftAge < 120000L;
                        // A draft belongs to one app and one Instagram conversation only.
                        // Drop it on app/thread changes instead of attributing it to the next
                        // screen (especially important for Back, app switching, and thread switching).
                        boolean draftAppChanged = hasDraft && !composerDraftApp.isEmpty()
                                && !composerDraftApp.equals(appLabel);
                        boolean instagramThreadChanged = hasDraft && "Instagram".equals(appLabel)
                                && !composerDraftContact.isEmpty() && !safeContact.isEmpty()
                                && !composerDraftContact.equals(safeContact);
                        if (draftAppChanged || instagramThreadChanged) {
                            Log.i(TAG, "DISCARD_DRAFT_CONTEXT_CHANGE oldApp=" + composerDraftApp
                                    + " oldContact=" + summarizeForLog(composerDraftContact)
                                    + " newApp=" + appLabel + " newContact=" + summarizeForLog(safeContact));
                            if (packageName.contains("instagram")) cancelPendingInstagramSend();
                            clearComposerDraft();
                            hasDraft = false;
                            draftFresh = false;
                        }
                        if (packageName.contains("instagram") && !sendClick && hasDraft && draftFresh
                                && event.getEventType() == AccessibilityEvent.TYPE_VIEW_CLICKED) {
                            sendClick = findInstagramSendControlNearComposer(rootNode, event.getSource());
                        }

                        Log.d(TAG, "CHAT_EVENT app=" + packageName + " event=" + event.getEventType()
                                + " sendClick=" + sendClick + " typed=" + summarizeForLog(typed)
                                + " draft=" + summarizeForLog(composerDraftText)
                                + " contact=" + summarizeForLog(safeContact));

                        // Some Instagram builds report the button click after the
                        // composer-clear event. Finish the already-pending draft exactly once.
                        if (packageName.contains("instagram") && sendClick && pendingInstagramSend != null) {
                            PendingInstagramSend pending = pendingInstagramSend;
                            boolean newerDraftPresent = hasDraft
                                    && !composerDraftText.trim().equals(pending.draftText.trim());
                            cancelPendingInstagramSend();
                            Log.i(TAG, "INSTAGRAM_SEND_PENDING_FLUSH reason=next_send eventId="
                                    + pending.draftEventId);
                            commitInstagramFinal(pending);
                            if (!newerDraftPresent) {
                                Log.i(TAG, "INSTAGRAM_SEND_CONFIRMED source=delayed_click eventId="
                                        + pending.draftEventId);
                                clearComposerDraft();
                                return;
                            }
                            // Keep the newer draft intact so the current Send event
                            // commits it through the normal final OUT path below.
                        }

                        boolean composerPlaceholder = packageName.contains("instagram")
                                ? isInstagramComposerPlaceholder(typed) : isGenericChatPlaceholder(typed);
                        boolean instagramRecentDraft = packageName.contains("instagram")
                                && !lastInstagramComposerContact.isEmpty()
                                && lastInstagramComposerContact.equals(safeContact)
                                && System.currentTimeMillis() - lastInstagramComposerAt < 2500L;
                        boolean instagramComposerClearedAfterDraft = packageName.contains("instagram")
                                && (typed.isEmpty() || composerPlaceholder) && hasDraft && draftFresh
                                && (isInstagramComposerClearEvent(event, rootNode)
                                || (instagramRecentDraft
                                && (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                                || event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
                                && !isInstagramComposerEvent(event)));
                        if (!sendClick && typed.length() > 0 && typed.length() <= 2000 && !composerPlaceholder
                                && instagramTypingEvent) {
                            // Still typing → keep draft; server buffers (does not finalize until stable/send)
                            boolean newInstagramDraft = packageName.contains("instagram")
                                    && (!appLabel.equals(composerDraftApp)
                                    || !safeContact.equals(composerDraftContact)
                                    || composerDraftEventId.isEmpty());
                            long draftNow = System.currentTimeMillis();
                            if (packageName.contains("snapchat") && typed != null
                                    && !typed.trim().isEmpty()) {
                                cancelPendingSnapchatSend();
                            }
                            if (packageName.contains("instagram")
                                    && (safeContact == null || safeContact.trim().isEmpty()
                                    || !isUsableInstagramContact(safeContact))) {
                                safeContact = resolveInstagramContact(safeContact, rootNode);
                            }
                            composerDraftText = typed;
                            composerDraftApp = appLabel;
                            composerDraftContact = safeContact != null ? safeContact : "";
                            composerDraftAt = draftNow;
                            if (newInstagramDraft) {
                                composerDraftEventId = ChatMessageDedupStore.fingerprint(
                                        packageName, safeContact, "DRAFT", "live", String.valueOf(draftNow));
                            }
                            String liveMsg;
                            if (!safeContact.isEmpty() && !safeContact.equals("Unknown")
                                    && !safeContact.equals("Unknown_Chat") && !safeContact.equals("WhatsApp")) {
                                liveMsg = appLabel + " → " + safeContact + " : " + typed;
                            } else {
                                liveMsg = appLabel + " typing: " + typed;
                            }
                            if (packageName.contains("instagram")) {
                                String liveKey = safeContact + "\u0000" + typed;
                                long liveNow = System.currentTimeMillis();
                                boolean duplicateInstagramLive = liveKey.equals(lastInstagramLiveKey)
                                        && liveNow - lastInstagramLiveAt < 400L;
                                if (!duplicateInstagramLive) {
                                    lastInstagramLiveKey = liveKey;
                                    lastInstagramLiveAt = liveNow;
                                    Log.i(TAG, "INSTAGRAM_TYPING_LIVE_ALLOWED contact="
                                            + summarizeForLog(safeContact) + " text=" + summarizeForLog(typed));
                                    queueInstagramTypingLive(appLabel, safeContact, typed, liveMsg,
                                            composerDraftEventId);
                                } else {
                                    Log.d(TAG, "INSTAGRAM_TYPING_LIVE_DUPLICATE_SUPPRESSED contact="
                                            + summarizeForLog(safeContact));
                                }
                            } else {
                                uploadLiveActivity(packageName, appLabel, safeContact, "typing", typed, liveMsg);
                            }

                            if (shouldScreenshotOnTyping(typed)) {
                                long nowTs = System.currentTimeMillis();
                                if (packageName.contains("instagram")) {
                                    // Instagram: retain the requested sensitive phrases, but
                                    // never repeat a screenshot for every text/accessibility
                                    // event while the same draft remains in the composer.
                                    String draftId = composerDraftEventId == null ? "" : composerDraftEventId;
                                    if (!draftId.isEmpty() && !draftId.equals(lastSensitiveInstagramDraftId)) {
                                        lastSensitiveInstagramDraftId = draftId;
                                        lastSensitiveTypingScreenshot = nowTs;
                                        takeHiddenScreenshot("instagramscreenshot");
                                        Log.i(TAG, "INSTAGRAM_SENSITIVE_SCREENSHOT_ONCE draftEventId=" + draftId);
                                    }
                                } else if (nowTs - lastSensitiveTypingScreenshot > 4000) {
                                    // Preserve the existing WhatsApp/Snapchat behavior.
                                    lastSensitiveTypingScreenshot = nowTs;
                                    String folder = "screenshot";
                                    if (packageName.contains("whatsapp")) folder = "whatsappscreenshot";
                                    else if (packageName.contains("snapchat")) folder = "snapscreenshot";
                                    takeHiddenScreenshot(folder);
                                }
                            }
                        } else                         if (packageName.contains("instagram") && !sendClick
                                && (typed.isEmpty() || composerPlaceholder) && hasDraft && draftFresh
                                && instagramComposerClearedAfterDraft) {
                            // After Send, some Instagram builds briefly expose an empty or
                            // placeholder window event instead of a semantic composer clear.
                            // Without this recent-draft fallback, the old Hello draft remains
                            // active and the next typed character (the log showed L) overwrites it.
                            // Keep the preserved full draft for visual/fallback confirmation.
                            Log.i(TAG, "INSTAGRAM_COMPOSER_CLEAR_CONFIRMED draftEventId="
                                    + composerDraftEventId + " source=" + event.getEventType()
                                    + " reason=recent_composer_disappeared");

                            beginPendingInstagramSend();
                        } else if (packageName.contains("snapchat") && hasDraft && draftFresh
                                && composerDraftText != null && composerDraftText.trim().length() >= 3
                                && (typed.isEmpty() || composerPlaceholder) && !sendClick
                                && (System.currentTimeMillis() - composerDraftAt) >= 600L) {
                            // Snapchat rarely reports sendClick. Schedule delayed FINAL only when
                            // draft has been stable ≥600ms (avoids mid-keystroke empty flashes).
                            scheduleSnapchatFinal(composerDraftText.trim(), safeContact);
                        } else if (packageName.contains("snapchat") && sendClick && hasDraft && draftFresh
                                && composerDraftText != null && composerDraftText.trim().length() >= 2) {
                            cancelPendingSnapchatSend();
                            Log.i(TAG, "FINAL_EVENT_TRIGGER app=snapchat sendClick=true draft="
                                    + summarizeForLog(composerDraftText));
                            // fall through by reusing the standard FINAL body via a flag
                            // — handled below by forcing the common path
                            // (use sendClick path by not returning; structure keeps single block)
                            // Actually invoke shared finalize:
                            // We jump into the common FINAL by setting a local and continuing
                            // in the next else-if. Simpler: call a helper.
                            commitSnapchatFinal(composerDraftText.trim(), safeContact);
                            clearComposerDraft();
                        } else if (sendClick
                                || ((!packageName.contains("instagram") && !packageName.contains("snapchat"))
                                && (typed.isEmpty() || composerPlaceholder) && draftFresh
                                && composerDraftText != null && composerDraftText.trim().length() >= 2)) {
                            // Message sent: composer cleared or Send pressed → FINAL save to Mongo.
                            Log.i(TAG, "FINAL_EVENT_TRIGGER app=" + packageName + " sendClick=" + sendClick
                                    + " draftEventId=" + composerDraftEventId
                                    + " draft=" + summarizeForLog(composerDraftText)
                                    + " typed=" + summarizeForLog(typed));
                            String finalText;
                            if (packageName.contains("instagram")) {
                                // Instagram click events often expose the clicked control
                                // label (Camera/Send) as event text. The draft is the only
                                // authoritative outgoing body for Instagram.
                                boolean sourceIsComposer = isInstagramComposerSource(event.getSource());
                                finalText = hasDraft ? composerDraftText.trim()
                                        : (sourceIsComposer && typed != null && !typed.trim().isEmpty()
                                        && !isInstagramControlLabel(typed) ? typed.trim() : "");
                            } else {
                                String typedClean = (typed != null && !isGenericChatPlaceholder(typed)
                                        && !isSendControlText(typed)) ? typed.trim() : "";
                                finalText = (sendClick && !typedClean.isEmpty()) ? typedClean
                                        : (hasDraft ? composerDraftText.trim() : typedClean);
                                if (isGenericChatPlaceholder(finalText)) finalText = "";
                            }
                            String finalApp = composerDraftApp != null && !composerDraftApp.isEmpty()
                                    ? composerDraftApp : appLabel;
                            String finalContact = (composerDraftContact != null && !composerDraftContact.trim().isEmpty())
                                    ? composerDraftContact : safeContact;
                            if (finalText != null && !finalText.isEmpty() && !isSendControlText(finalText)
                                    && !isGenericChatPlaceholder(finalText)) {
                                // Fill contact from app-specific last-seen title if draft contact empty
                                if (finalContact == null || finalContact.trim().isEmpty()) {
                                    // Instagram has no cached-contact fallback here. If its
                                    // current header was unavailable, do not risk cross-thread
                                    // attribution; the message will remain uncommitted.
                                    if (packageName != null && packageName.contains("snapchat")
                                            && currentSnapchatName != null && !currentSnapchatName.isEmpty()) {
                                        finalContact = currentSnapchatName;
                                    } else if (packageName != null && packageName.contains("whatsapp")
                                            && currentChatName != null && !currentChatName.isEmpty()) {
                                        finalContact = currentChatName;
                                    }
                                }
                                String liveMsg;
                                if (finalContact != null && !finalContact.isEmpty()) {
                                    liveMsg = finalApp + " → " + finalContact + " : " + finalText;
                                } else {
                                    liveMsg = finalApp + " sent: " + finalText;
                                }
                                // WA / IG / Snap → ONLY chat pages (instagram.html etc). Never live-activity history.
                                if (packageName != null && (packageName.contains("whatsapp")
                                        || packageName.contains("instagram")
                                        || packageName.contains("snapchat"))) {
                                    // Same draft that live typing uses → FINAL OUT to Mongo/chat pages
                                    String contactOut = finalContact;
                                    if (contactOut == null || contactOut.trim().isEmpty()
                                            || contactOut.equalsIgnoreCase("You")
                                            || contactOut.equalsIgnoreCase("WhatsApp")
                                            || contactOut.equalsIgnoreCase("Instagram")
                                            || contactOut.equalsIgnoreCase("Snapchat")) {
                                        // Only use the cache belonging to the same app. In
                                        // particular, never use currentChatName for Instagram.
                                        if (packageName.contains("snapchat")
                                                && currentSnapchatName != null && !currentSnapchatName.isEmpty()) {
                                            contactOut = currentSnapchatName;
                                        } else if (packageName.contains("whatsapp")
                                                && currentChatName != null && !currentChatName.isEmpty()
                                                && !currentChatName.equalsIgnoreCase("Unknown_Chat")) {
                                            contactOut = currentChatName;
                                        }
                                    }
                                    if (contactOut != null && !contactOut.isEmpty()
                                            && !contactOut.equalsIgnoreCase("You")
                                            && !contactOut.equalsIgnoreCase("WhatsApp")
                                            && !contactOut.equalsIgnoreCase("Instagram")
                                            && !contactOut.equalsIgnoreCase("Snapchat")) {
                                        String outText = normalizeMediaLabel(packageName, finalText);
                                        String sendToken = String.valueOf(composerDraftAt > 0 ? composerDraftAt : System.currentTimeMillis());
                                        Log.i(TAG, "FINAL_OUT_UPLOAD app=" + packageName + " child=" + ensureDeviceId()
                                                + " contact=" + summarizeForLog(contactOut) + " text=" + summarizeForLog(outText)
                                                + " direction=OUT token=" + sendToken);
                                        uploadChatLog(packageName, contactOut, outText, "OUT", sendToken);
                                        rememberOutgoing(outText);
                                        Log.d(TAG, "FINAL chat_logs OUT → " + contactOut + " : " + outText);
                                        // Same API live uses — so sent always visible + same reliability
                                        String finalEventId = ChatMessageDedupStore.fingerprint(
                                                packageName, contactOut, "OUT", outText, sendToken);
                                        if (packageName.contains("instagram")) {
                                            Log.i(TAG, "INSTAGRAM_FINAL_OUT contact=" + summarizeForLog(contactOut)
                                                    + " text=" + summarizeForLog(outText) + " eventId=" + finalEventId);
                                        }
                                        uploadLiveActivity(packageName, finalApp, contactOut, "sent", outText,
                                                finalApp + " → " + contactOut + " : " + outText, finalEventId);
                                    } else {
                                        Log.w(TAG, "FINAL chat skip: no contact for " + packageName);
                                    }
                                } else {
                                    uploadLiveActivity(packageName, finalApp, finalContact, "sent", finalText, liveMsg);
                                }
                                Log.d(TAG, "FINAL message routed: " + liveMsg);
                            }
                            clearComposerDraft();
                        }
                    }
                } catch (Exception ignored) {}
            }

            // ============================================================
            // 🔥 6. WEBSITE URL MONITORING & BLOCKING
            // ============================================================
            if ((event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                    event.getEventType() == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
                    && isBrowserApp(packageName)) {
                try {
                    String extractedUrl = extractUrlFromBrowser(rootNode, packageName);
                    long now = System.currentTimeMillis();
                    if (extractedUrl != null && !extractedUrl.isEmpty()) {
                        if (!extractedUrl.equals(lastUrl) || (now - lastUrlTime) > URL_DEBOUNCE_MS) {
                            lastUrl = extractedUrl;
                            lastUrlTime = now;

                            JSONObject jsonUrl = new JSONObject();
                            jsonUrl.put("browser", getBrowserName(packageName));
                            jsonUrl.put("url", extractedUrl);
                            jsonUrl.put("timestamp", System.currentTimeMillis()); // Changed to milliseconds

                            // ── Upload on background thread ──
                            final String urlData = jsonUrl.toString();
                            postToBackground(() -> {
                                try {
                                    if (MyBackgroundService.instance != null) {
                                        MyBackgroundService.instance.uploadData("websites", urlData);
                                    }
                                } catch (Exception e) {
                                    Log.e(TAG, "Website upload failed: " + e.getMessage());
                                }
                            });

                            // Check if domain is blocked (whitelist has higher priority)
                            if (!isDomainWhitelisted(extractedUrl) && isDomainBlocked(extractedUrl)) {
                                Log.d(TAG, "Blocked website detected: " + extractedUrl);
                                // Navigate back silently. The parent dashboard remains the
                                // source of the block record; do not interrupt the child with
                                // an extra toast/notification for every blocked URL.
                                performGlobalAction(GLOBAL_ACTION_BACK);
                            }
                        }
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Website monitor error: " + e.getMessage());
                }
            }

            // ============================================================
            // 🔥 7. INSTAGRAM CHAT CAPTURE
            // When child starts typing → top name + left(IN)/right(OUT)
            // ============================================================
            if (packageName.equals("com.instagram.android")) {
                // Instagram emits a continuous stream of passive content-change events
                // while the chat is idle. They do not help typing/Send capture and can
                // starve the main looper on OEM devices. Keep call detection alive, and
                // otherwise process only events relevant to the composer or an already
                // armed bounded scan.
                boolean igComposerEvent = instagramComposerSourceEarly
                        && (event.getEventType() == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                        || event.getEventType() == AccessibilityEvent.TYPE_VIEW_CLICKED);
                boolean igRecentComposerEvent = instagramRecentComposerEarly
                        && event.getEventType() == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED;
                boolean igComposerOrSendClick = event.getEventType() == AccessibilityEvent.TYPE_VIEW_CLICKED
                        && (instagramComposerSourceEarly || instagramSendEventEarly);
                boolean igArmedScroll = event.getEventType() == AccessibilityEvent.TYPE_VIEW_SCROLLED
                        && System.currentTimeMillis() < instagramCaptureArmedUntil;
                // Do not process every Instagram accessibility callback. Reels/feed clicks,
                // idle redraws, and unarmed scroll events are ignored. Direct-chat typing,
                // Send/composer clicks, a bounded armed chat scroll, and the separate call
                // UI path remain available. WhatsApp is outside this gate.
                boolean igRelevantEvent = instagramCallUi || instagramCallIconClick
                        || igComposerEvent || igRecentComposerEvent || instagramTextEventEarly
                        || igComposerOrSendClick || igArmedScroll;
                if (!igRelevantEvent) return;
                if (event.getEventType() == AccessibilityEvent.TYPE_VIEW_CLICKED) {
                    logInstagramClickDebug(event);
                }
                long now = System.currentTimeMillis();
                // Call screen (Contacting... / Ringing...) — name is large in center, not action bar
                boolean onIgCall = instagramCallUi;
                if (instagramCallIconClick) requestInstagramCallNameScan();
                try {
                    if (onIgCall) {
                        if (!instagramCallModeActive) {
                            try { CallNameManager.reset(getApplicationContext()); } catch (Exception ignored) {}
                        }
                        String callName = instagramCallParticipantName;
                        // Do not scan the call tree on every accessibility callback. The
                        // one-shot scan is requested only by the top audio/video icon tap.
                        if ((callName == null || callName.trim().isEmpty())
                                && instagramCallIconClick) {
                            callName = getInstagramCallDisplayName(rootNode);
                        }
                        if (callName != null && !callName.trim().isEmpty()) {
                            callName = callName.trim();
                            instagramCallParticipantName = callName;
                            currentInstagramName = callName;
                            try { CallNameManager.updateName(getApplicationContext(), callName, packageName); } catch (Exception ignored) {}
                        }
                        cancelInstagramCaptureScan();
                        instagramCaptureArmedUntil = 0L;
                        instagramCaptureArmedContact = "";
                        lastInstagramComposerText = "";
                        lastInstagramComposerContact = "";
                        lastInstagramComposerAt = 0L;
                        if (!instagramCallModeActive) {
                            instagramCallModeActive = true;
                            try {
                                if (MyBackgroundService.instance != null
                                        && (composerDraftText == null || composerDraftText.trim().isEmpty())) {
                                    MyBackgroundService.instance.startDirectRecording("Instagram_Call");
                                }
                            } catch (Exception ignored) {}
                            if (callName != null && !callName.trim().isEmpty()) {
                                uploadLiveActivity("com.instagram.android", "Instagram", callName,
                                        "call", "Call in progress",
                                        "Instagram call → " + callName, "ig-call-" + System.currentTimeMillis());
                            }
                            Log.i(TAG, "INSTAGRAM_CALL_MODE_ENTERED name=" + summarizeForLog(callName));
                        }
                        return;
                    }
                    if (instagramCallModeActive) {
                        instagramCallModeActive = false;
                        instagramCallParticipantName = "";
                        try {
                            if (MyBackgroundService.instance != null) {
                                MyBackgroundService.instance.stopDirectRecording("Instagram_Call");
                            }
                        } catch (Exception ignored) {}
                        Log.i(TAG, "INSTAGRAM_CALL_MODE_EXITED");
                    }
                } catch (Exception ignored) {}
                // Chat only: refresh top name (do NOT overwrite call display name)
                if (!onIgCall) {
                    String igName = getVisibleInstagramConversationName(rootNode);
                    if (igName != null && !igName.isEmpty()) {
                        currentInstagramName = igName;
                    }
                }
                // Instagram targeted mode: do not scan every accessibility update. First
                // require a visible Direct conversation and composer, then arm a short
                // window only when the child types, taps the composer, or triggers Send.
                int igEventType = event.getEventType();
                boolean activeInstagramConversation;
                if (instagramTextEntryEvent || instagramComposerSourceEarly || instagramRecentComposerEarly) {
                    // The composer/contact were already validated in the chat branch
                    // above. Reuse that result instead of traversing the full tree again
                    // on every fast keystroke.
                    activeInstagramConversation = currentInstagramName != null
                            && !currentInstagramName.trim().isEmpty()
                            && !isBadContactName(currentInstagramName);
                } else {
                    activeInstagramConversation = isActiveInstagramDirectConversation(rootNode);
                }
                // Do not arm from passive chat-list/window events. A real composer
                // signal starts the bounded scan; once armed, the timer can read both
                // sides of the open conversation even after the keyboard closes.
                boolean composerSourceEvent = isInstagramComposerSource(event.getSource());
                boolean sendSignal = isInstagramSendClickEvent(event);
                boolean recentComposerSignal = !lastInstagramComposerText.isEmpty()
                        && now - lastInstagramComposerAt < 1500L
                        && lastInstagramComposerContact.equals(currentInstagramName);
                boolean armCooldown = false;
                // Do not treat every Instagram text-change event as a new arm request.
                // The previous condition re-armed/cancelled the timer repeatedly while
                // typing, flooded the accessibility main looper, and contributed to the
                // PHONE_STATE ANR/reopen behavior seen in the device log. A genuine
                // composer event, Send signal, or already-confirmed recent composer text
                // is sufficient; the existing timer then performs the bounded scan.
                // `typed` belongs to the chat-event scope above; do not reference it
                // here. Composer/source and recent validated signals already arm the
                // bounded scan without adding another tree read or scope dependency.
                boolean typingTextEvent = igEventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                        || instagramTextEventEarly || instagramTextEntryEvent;
                boolean armSignal = composerSourceEvent || sendSignal || recentComposerSignal || typingTextEvent;
                if ((activeInstagramConversation || recentComposerSignal || typingTextEvent) && armSignal && !armCooldown) {
                    String armedName = getVisibleInstagramConversationName(rootNode);
                    if ((armedName == null || armedName.isEmpty()) && isUsableInstagramContact(lastGoodInstagramContact)) {
                        armedName = lastGoodInstagramContact;
                    }
                    if ((armedName == null || armedName.isEmpty()) && isUsableInstagramContact(currentInstagramName)) {
                        armedName = currentInstagramName;
                    }
                    if (armedName != null && !armedName.isEmpty()) {
                        boolean sameArmedContact = armedName.equals(instagramCaptureArmedContact);
                        boolean timerActive = sameArmedContact && instagramCaptureScanRunnable != null
                                && now < instagramCaptureArmedUntil;
                        instagramCaptureArmedContact = armedName;
                        instagramCaptureArmedUntil = now + INSTAGRAM_CAPTURE_ARM_MS;
                        if (!timerActive) {
                            lastInstagramCaptureArmAt = now;
                            scheduleInstagramCaptureScan(armedName);
                            Log.d(TAG, "INSTAGRAM_CAPTURE_ARMED contact=" + summarizeForLog(armedName)
                                    + " until=" + instagramCaptureArmedUntil + " event=" + igEventType);
                        }
                    }
                }
                boolean composerTypingNow = (composerDraftText != null && !composerDraftText.trim().isEmpty()
                        && "Instagram".equals(composerDraftApp))
                        || (lastInstagramComposerText != null && !lastInstagramComposerText.isEmpty()
                        && now - lastInstagramComposerAt < 8000L);
                if (composerTypingNow && (instagramCaptureArmedUntil < now + 2000L)) {
                    instagramCaptureArmedUntil = now + INSTAGRAM_CAPTURE_ARM_MS;
                    if (instagramCaptureArmedContact == null || instagramCaptureArmedContact.isEmpty()) {
                        instagramCaptureArmedContact = currentInstagramName == null ? "" : currentInstagramName;
                    }
                }
                boolean armedForContact = now < instagramCaptureArmedUntil
                        && (instagramCaptureArmedContact.isEmpty()
                        || instagramCaptureArmedContact.equals(currentInstagramName)
                        || currentInstagramName == null || currentInstagramName.isEmpty()
                        || composerTypingNow);
                boolean scanAfterArm = (igEventType == AccessibilityEvent.TYPE_VIEW_CLICKED
                        && (composerSourceEvent || sendSignal))
                        || typingTextEvent
                        || sendSignal
                        || composerTypingNow;
                if (scanAfterArm && armedForContact && now - lastInstagramCaptureTime > INSTAGRAM_DEBOUNCE_MS) {
                    lastInstagramCaptureTime = now;
                    captureInstagramChat(rootNode, igEventType);
                } else if (scanAfterArm && activeInstagramConversation && !armedForContact) {
                    Log.d(TAG, "INSTAGRAM_SCAN_SKIPPED reason=not_armed event=" + igEventType
                            + " contact=" + summarizeForLog(currentInstagramName));
                }
            }

            // ============================================================
            // 🔥 8. SNAPCHAT HANDLING
            // When child starts typing → screenshot + top name + left(IN)/right(OUT)
            // ============================================================
            if (packageName.equals("com.snapchat.android")) {
                long nowSnap = System.currentTimeMillis();
                try {
                    // Always try to read top name in Snapchat
                    String snapName = getSnapchatTopName(rootNode);
                    if (snapName != null && !snapName.isEmpty()) {
                        currentSnapchatName = snapName;
                    }
                    boolean isChatScreen = false;
                    if (rootNode != null) {
                        List<AccessibilityNodeInfo> chatIndicators = rootNode.findAccessibilityNodeInfosByViewId("com.snapchat.android:id/chat_input");
                        if (chatIndicators.isEmpty()) {
                            chatIndicators = rootNode.findAccessibilityNodeInfosByViewId("com.snapchat.android:id/chat_conversation");
                        }
                        if (chatIndicators.isEmpty()) {
                            chatIndicators = rootNode.findAccessibilityNodeInfosByViewId("com.snapchat.android:id/chat_message_text");
                        }
                        // Also treat as chat if we already have a friend name
                        isChatScreen = !chatIndicators.isEmpty()
                                || (currentSnapchatName != null && !currentSnapchatName.isEmpty());
                    }

                    // NEW RULE: No screenshot on typing. No full scan on open/scroll.
                    // Only when typing in chat: read top name + left (blue/sender) text.
                    // Child (ME) messages come from composer/send path only, not screen dump.
                    if (event.getEventType() == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED && isChatScreen) {
                        if (nowSnap - lastSnapchatCaptureTime > SNAPCHAT_DEBOUNCE_MS) {
                            lastSnapchatCaptureTime = nowSnap;
                            // NO takeHiddenScreenshot — text capture only
                            captureSnapchatChat(rootNode);
                        }
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Snapchat detect error: " + e.getMessage());
                }
            }

        } catch (Throwable t) {
            // ── CRASH GUARD: catch Throwable, not just Exception ──
            // Errors (OutOfMemoryError, StackOverflowError from deep node trees) also
            // escape 'catch (Exception)'. An uncaught Error here kills the whole process,
            // Android then DISABLES the accessibility service and on Vivo the settings
            // toggle flips OFF. Log and survive so the service keeps running.
            Log.e(TAG, "Error in Accessibility Event (survived): "
                    + (t != null ? t.getClass().getSimpleName() + ": " + t.getMessage() : "null"));
        }
    }

    private boolean isSendClickEvent(AccessibilityEvent event) {
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_VIEW_CLICKED) return false;
        StringBuilder values = new StringBuilder();
        try {
            if (event.getText() != null) for (CharSequence value : event.getText()) values.append(' ').append(value);
            if (event.getContentDescription() != null) values.append(' ').append(event.getContentDescription());
            if (event.getClassName() != null) values.append(' ').append(event.getClassName());
            AccessibilityNodeInfo source = event.getSource();
            if (source != null) {
                if (source.getText() != null) values.append(' ').append(source.getText());
                if (source.getContentDescription() != null) values.append(' ').append(source.getContentDescription());
                if (source.getViewIdResourceName() != null) values.append(' ').append(source.getViewIdResourceName());
                AccessibilityNodeInfo parent = source.getParent();
                if (parent != null) {
                    if (parent.getText() != null) values.append(' ').append(parent.getText());
                    if (parent.getContentDescription() != null) values.append(' ').append(parent.getContentDescription());
                    if (parent.getViewIdResourceName() != null) values.append(' ').append(parent.getViewIdResourceName());
                }
            }
        } catch (Exception ignored) {}
        String signal = values.toString().toLowerCase(java.util.Locale.US);
        boolean result = signal.contains("send") || signal.contains("send_message")
                || signal.contains("sendmessage") || signal.contains("send_chat")
                || signal.contains("bhej") || signal.contains("भेज")
                || signal.contains("paper_plane") || signal.contains("paper-plane")
                || signal.contains("message_send") || signal.contains("send_button");
        if (result) Log.i(TAG, "SEND_CLICK_DETECTED signal=" + summarizeForLog(signal));
        return result;
    }

    private void logInstagramClickDebug(AccessibilityEvent event) {
        try {
            AccessibilityNodeInfo source = event == null ? null : event.getSource();
            AccessibilityNodeInfo parent = source == null ? null : source.getParent();
            AccessibilityNodeInfo grandparent = parent == null ? null : parent.getParent();
            Log.d(TAG, "INSTAGRAM_CLICK_DEBUG eventType=" + (event == null ? -1 : event.getEventType())
                    + " source=" + formatNodeDebug(source)
                    + " parent=" + formatNodeDebug(parent)
                    + " grandparent=" + formatNodeDebug(grandparent));
        } catch (Exception e) {
            Log.d(TAG, "INSTAGRAM_CLICK_DEBUG error=" + e.getMessage());
        }
    }

    private String formatNodeDebug(AccessibilityNodeInfo node) {
        if (node == null) return "<null>";
        try {
            Rect bounds = new Rect();
            node.getBoundsInScreen(bounds);
            return "{class=" + safeNodeValue(node.getClassName())
                    + ",id=" + safeNodeValue(node.getViewIdResourceName())
                    + ",text=" + summarizeForLog(textOfNode(node))
                    + ",contentDescription=" + safeNodeValue(node.getContentDescription())
                    + ",hint=" + safeNodeValue(node.getHintText())
                    + ",tooltip=" + safeNodeValue(node.getTooltipText())
                    + ",stateDescription=" + safeNodeValue(node.getStateDescription())
                    + ",clickable=" + node.isClickable() + ",editable=" + node.isEditable()
                    + ",bounds=" + bounds.left + "," + bounds.top + "," + bounds.right + "," + bounds.bottom + "}";
        } catch (Exception e) {
            return "{error=" + e.getMessage() + "}";
        }
    }

    private boolean isInstagramCallIconClickEvent(AccessibilityEvent event, AccessibilityNodeInfo root) {
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_VIEW_CLICKED) return false;
        AccessibilityNodeInfo source = event.getSource();
        if (source == null) return false;
        try {
            StringBuilder values = new StringBuilder();
            if (event.getText() != null) for (CharSequence v : event.getText()) values.append(' ').append(v);
            if (event.getContentDescription() != null) values.append(' ').append(event.getContentDescription());
            if (source.getText() != null) values.append(' ').append(source.getText());
            if (source.getContentDescription() != null) values.append(' ').append(source.getContentDescription());
            String id = source.getViewIdResourceName() == null ? ""
                    : source.getViewIdResourceName().toLowerCase(Locale.US);
            String signal = values.toString().toLowerCase(Locale.US);
            if (signal.contains("send") || signal.contains("message") || signal.contains("composer")) return false;
            Rect r = new Rect();
            source.getBoundsInScreen(r);
            int h = screenHeight > 0 ? screenHeight : Math.max(r.bottom, 1);
            int w = screenWidth > 0 ? screenWidth : Math.max(r.right, 1);
            boolean topToolbar = r.top >= 0 && r.top < h * 0.28f && r.centerX() > w * 0.45f;
            if (!topToolbar) return false;
            boolean explicitCall = signal.contains("audio call") || signal.contains("voice call")
                    || signal.contains("video call") || signal.contains("start call")
                    || id.contains("call") || id.contains("video") || id.contains("voice");
            String className = source.getClassName() == null ? ""
                    : source.getClassName().toString().toLowerCase(Locale.US);
            boolean buttonLike = source.isClickable()
                    && (className.contains("button") || className.contains("image"));
            return explicitCall || buttonLike;
        } catch (Exception ignored) {}
        return false;
    }

    private void requestInstagramCallNameScan() {
        long now = System.currentTimeMillis();
        if (now - lastInstagramCallIconScanAt < 1200L) return;
        lastInstagramCallIconScanAt = now;
        if (instagramCallIconScanRunnable != null) instagramHandler.removeCallbacks(instagramCallIconScanRunnable);
        instagramCallIconScanRunnable = new Runnable() {
            @Override public void run() {
                instagramCallIconScanRunnable = null;
                try {
                    AccessibilityNodeInfo callRoot = getRootInActiveWindow();
                    if (callRoot == null || !isInstagramCallUi(callRoot)) return;
                    String name = getInstagramCallDisplayName(callRoot);
                    if (name == null || name.trim().isEmpty()) return;
                    instagramCallParticipantName = name.trim();
                    currentInstagramName = instagramCallParticipantName;
                    try { CallNameManager.updateName(getApplicationContext(), instagramCallParticipantName, "com.instagram.android"); } catch (Exception ignored) {}
                    if (!instagramCallModeActive) {
                        instagramCallModeActive = true;
                        try {
                            if (MyBackgroundService.instance != null) {
                                MyBackgroundService.instance.startDirectRecording("Instagram_Call");
                            }
                        } catch (Exception ignored) {}
                        uploadLiveActivity("com.instagram.android", "Instagram", instagramCallParticipantName,
                                "call", "Call in progress", "Instagram call → " + instagramCallParticipantName,
                                "ig-call-" + System.currentTimeMillis());
                        Log.i(TAG, "INSTAGRAM_CALL_MODE_ENTERED_FROM_ICON name="
                                + summarizeForLog(instagramCallParticipantName));
                    }
                    Log.i(TAG, "INSTAGRAM_CALL_ICON_NAME_SCAN name=" + summarizeForLog(instagramCallParticipantName));
                } catch (Exception e) {
                    Log.d(TAG, "INSTAGRAM_CALL_ICON_NAME_SCAN_FAILED error=" + e.getMessage());
                }
            }
        };
        // Wait briefly for Instagram to finish opening the active call surface.
        instagramHandler.postDelayed(instagramCallIconScanRunnable, 350L);
        Log.d(TAG, "INSTAGRAM_CALL_ICON_SCAN_REQUESTED");
    }

    private boolean isInstagramSearchUiEvent(AccessibilityEvent event) {
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return false;
        try {
            StringBuilder values = new StringBuilder();
            if (event.getText() != null) {
                for (CharSequence value : event.getText()) {
                    if (value != null) values.append(' ').append(value);
                }
            }
            if (event.getBeforeText() != null) values.append(' ').append(event.getBeforeText());
            String value = values.toString().trim().toLowerCase(Locale.US);
            return value.equals("search for apps") || value.startsWith("search for apps ");
        } catch (Exception ignored) {}
        return false;
    }

    private String safeNodeValue(CharSequence value) {
        return value == null ? "" : summarizeForLog(value.toString());
    }

    private boolean isInstagramComposerClearEvent(AccessibilityEvent event, AccessibilityNodeInfo root) {
        if (event == null) return false;
        if (event.getEventType() == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) return true;
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                || event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return isInstagramComposerPresent(root) && !isInstagramComposerEvent(event);
        }
        if (event.getEventType() != AccessibilityEvent.TYPE_VIEW_CLICKED) return false;
        AccessibilityNodeInfo source = event.getSource();
        if (source == null) return false;
        try {
            String id = source.getViewIdResourceName();
            String lowerId = id == null ? "" : id.toLowerCase(Locale.US);
            String className = source.getClassName() == null ? ""
                    : source.getClassName().toString().toLowerCase(Locale.US);
            return source.isEditable() || className.contains("edittext")
                    || lowerId.contains("composer") || lowerId.contains("message_input")
                    || (root != null && getInstagramComposerBounds(root) != null
                    && source.getParent() != null && source.getParent().isEditable());
        } catch (Exception ignored) {}
        return false;
    }

    private boolean isInstagramComposerEvent(AccessibilityEvent event) {
        return event != null && isInstagramComposerSource(event.getSource());
    }

    private boolean isInstagramComposerSource(AccessibilityNodeInfo node) {
        return isLikelyInstagramComposerNode(node);
    }

    private boolean isLikelyInstagramComposerNode(AccessibilityNodeInfo node) {
        if (node == null) return false;
        try {
            String id = node.getViewIdResourceName();
            String lowerId = id == null ? "" : id.toLowerCase(Locale.US);
            String className = node.getClassName() == null ? ""
                    : node.getClassName().toString().toLowerCase(Locale.US);
            return node.isEditable() || className.contains("edittext") || className.contains("textinput")
                    || lowerId.contains("composer") || lowerId.contains("message_input");
        } catch (Exception ignored) {}
        return false;
    }

    private boolean isInstagramBottomComposerNode(AccessibilityNodeInfo node) {
        if (node == null) return false;
        try {
            Rect bounds = new Rect();
            node.getBoundsInScreen(bounds);
            return bounds.width() > 0 && bounds.height() > 0
                    && (screenHeight <= 0 || bounds.bottom > screenHeight * 0.55f);
        } catch (Exception ignored) {}
        return false;
    }

    private boolean isInstagramComposerPresent(AccessibilityNodeInfo root) {
        if (root == null) return false;
        try {
            AccessibilityNodeInfo focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (isLikelyInstagramComposerNode(focused) && isInstagramBottomComposerNode(focused)) return true;
            String[] ids = {
                    "com.instagram.android:id/row_thread_composer_edit_text",
                    "com.instagram.android:id/direct_composer_edit_text",
                    "com.instagram.android:id/message_input",
                    "com.instagram.android:id/compose_edit_text",
                    "com.instagram.android:id/edit_text",
                    "com.instagram.android:id/igds_edit_text"
            };
            for (String id : ids) {
                List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
                if (nodes != null) {
                    for (AccessibilityNodeInfo node : nodes) {
                        if (isInstagramBottomComposerNode(node)) return true;
                    }
                }
            }
            return findInstagramComposerNode(root, 0);
        } catch (Exception ignored) {}
        return false;
    }

    private boolean findInstagramComposerNode(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 24) return false;
        if (isLikelyInstagramComposerNode(node) && isInstagramBottomComposerNode(node)) return true;
        try {
            for (int i = 0; i < node.getChildCount(); i++) {
                if (findInstagramComposerNode(node.getChild(i), depth + 1)) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private boolean isInstagramSendClickEvent(AccessibilityEvent event) {
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_VIEW_CLICKED) return false;
        StringBuilder values = new StringBuilder();
        try {
            if (event.getText() != null) for (CharSequence value : event.getText()) values.append(' ').append(value);
            if (event.getContentDescription() != null) values.append(' ').append(event.getContentDescription());
            if (event.getClassName() != null) values.append(' ').append(event.getClassName());
            AccessibilityNodeInfo source = event.getSource();
            if (source != null) {
                // A click on the editable composer is not a Send confirmation, even if
                // the draft text happens to contain the word "send".
                if (source.isEditable()) return false;
                if (source.getContentDescription() != null) values.append(' ').append(source.getContentDescription());
                if (source.getHintText() != null) values.append(' ').append(source.getHintText());
                if (source.getTooltipText() != null) values.append(' ').append(source.getTooltipText());
                if (source.getStateDescription() != null) values.append(' ').append(source.getStateDescription());
                if (source.getViewIdResourceName() != null) values.append(' ').append(source.getViewIdResourceName());
                AccessibilityNodeInfo parent = source.getParent();
                if (parent != null) {
                    if (parent.getContentDescription() != null) values.append(' ').append(parent.getContentDescription());
                    if (parent.getViewIdResourceName() != null) values.append(' ').append(parent.getViewIdResourceName());
                }
            }
        } catch (Exception ignored) {}
        String signal = values.toString().toLowerCase(Locale.US);
        boolean result = signal.contains("send_message") || signal.contains("sendmessage")
                || signal.contains("message_send") || signal.contains("send_button")
                || signal.contains("paper_plane") || signal.contains("paper-plane")
                || signal.matches(".*\\bsend\\b.*");
        if (result) {
            Log.i(TAG, "INSTAGRAM_SEND_CLICK_DETECTED signal=" + summarizeForLog(signal));
            Log.i(TAG, "INSTAGRAM_SEND_CONFIRMED source=explicit_accessibility_click");
        }
        return result;
    }

    private boolean findInstagramSendControlNearComposer(AccessibilityNodeInfo root, AccessibilityNodeInfo clicked) {
        if (root == null || clicked == null) return false;
        Rect composer = getInstagramComposerBounds(root);
        if (composer == null || composer.width() <= 0 || composer.height() <= 0) {
            Log.d(TAG, "INSTAGRAM_SEND_CANDIDATE candidateId=<none> reason=composer_bounds_unavailable");
            return false;
        }
        ArrayList<AccessibilityNodeInfo> candidates = new ArrayList<>();
        candidates.add(clicked);
        try {
            // Instagram versions differ in whether the click is reported on the
            // paper-plane ImageView, its clickable wrapper, or a higher composer row.
            // Walk a few ancestors so the real Send control is not missed.
            AccessibilityNodeInfo ancestor = clicked;
            for (int depth = 0; depth < 5 && ancestor != null; depth++) {
                if (!candidates.contains(ancestor)) candidates.add(ancestor);
                try {
                    for (int i = 0; i < ancestor.getChildCount(); i++) {
                        AccessibilityNodeInfo child = ancestor.getChild(i);
                        if (child != null) candidates.add(child);
                    }
                } catch (Exception ignored) {}
                try { ancestor = ancestor.getParent(); } catch (Exception e) { ancestor = null; }
            }
        } catch (Exception ignored) {}

        String lastId = "";
        for (AccessibilityNodeInfo candidate : candidates) {
            if (candidate == null) continue;
            String id = candidate.getViewIdResourceName();
            String className = candidate.getClassName() == null ? ""
                    : candidate.getClassName().toString().toLowerCase(Locale.US);
            Rect bounds = new Rect();
            try { candidate.getBoundsInScreen(bounds); } catch (Exception ignored) {}
            String candidateId = id == null || id.isEmpty() ? className : id;
            if (candidateId.equals(lastId)) continue;
            lastId = candidateId;
            String lower = (candidateId + " " + safeNodeValue(candidate.getContentDescription())
                    + " " + safeNodeValue(candidate.getText())).toLowerCase(Locale.US);
            String reason = "not_send_control";
            boolean rejectedInput = candidate.isEditable() || className.contains("edittext")
                    || className.contains("textinput") || lower.contains("composer")
                    || lower.contains("message_input");
            boolean rejectedAccessory = lower.contains("camera") || lower.contains("attach")
                    || lower.contains("gallery") || lower.contains("gif") || lower.contains("emoji")
                    || lower.contains("sticker") || lower.contains("keyboard");
            boolean verticalNear = bounds.bottom >= composer.top - composer.height()
                    && bounds.top <= composer.bottom + composer.height();
            boolean horizontalNear = bounds.right >= composer.left - composer.width()
                    && bounds.left <= screenWidth;
            boolean rightOfComposer = bounds.centerX() >= composer.centerX();
            boolean clickable = candidate.isClickable();
            boolean semantic = lower.contains("send") || lower.contains("paper_plane")
                    || lower.contains("paper-plane") || lower.contains("message_send");
            Log.d(TAG, "INSTAGRAM_SEND_CANDIDATE candidateId=" + candidateId
                    + " bounds=" + bounds.left + "," + bounds.top + "," + bounds.right + "," + bounds.bottom
                    + " reason=" + reason + " clickable=" + clickable + " editable=" + candidate.isEditable());
            if (!rejectedInput && !rejectedAccessory && clickable && verticalNear
                    && horizontalNear && rightOfComposer && (semantic || bounds.width() < composer.height() * 1.8f)) {
                Log.i(TAG, "INSTAGRAM_SEND_CONFIRMED candidateId=" + candidateId
                        + " bounds=" + bounds.left + "," + bounds.top + "," + bounds.right + "," + bounds.bottom);
                return true;
            }
        }
        return false;
    }

    private Rect getInstagramComposerBounds(AccessibilityNodeInfo root) {
        try {
            AccessibilityNodeInfo focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            Rect focusedBounds = new Rect();
            if (isLikelyInstagramComposerNode(focused)) {
                focused.getBoundsInScreen(focusedBounds);
                if (focusedBounds.width() > 0 && focusedBounds.height() > 0) return focusedBounds;
            }
            String[] ids = {
                    "com.instagram.android:id/row_thread_composer_edit_text",
                    "com.instagram.android:id/direct_composer_edit_text",
                    "com.instagram.android:id/message_input",
                    "com.instagram.android:id/compose_edit_text",
                    "com.instagram.android:id/edit_text",
                    "com.instagram.android:id/igds_edit_text"
            };
            for (String id : ids) {
                List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
                if (nodes != null) for (AccessibilityNodeInfo node : nodes) {
                    Rect r = new Rect(); node.getBoundsInScreen(r);
                    if (r.width() > 0 && r.height() > 0) return r;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private boolean hasVisibleInstagramOutgoingBubble(AccessibilityNodeInfo root, String draft) {
        if (root == null || draft == null || draft.trim().isEmpty()) return false;
        try {
            String wanted = draft.trim().replaceAll("\\s+", " ");
            List<AccessibilityNodeInfo> nodes = collectMessageContainers(root,
                    new String[]{
                            "com.instagram.android:id/row_thread_composer_message",
                            "com.instagram.android:id/message_text",
                            "com.instagram.android:id/row_message_text",
                            "com.instagram.android:id/thread_message_text",
                            "com.instagram.android:id/direct_message_text"
                    });
            nodes.addAll(collectGenericInstagramMessageCandidates(root));
            for (AccessibilityNodeInfo node : nodes) {
                String text = extractTextFromNode(node);
                if (text == null || text.trim().isEmpty()) continue;
                if (!wanted.equals(text.trim().replaceAll("\\s+", " "))) continue;
                Rect bubble = getBubbleBounds(node);
                if (isAggregateMessageCandidate(node, text, bubble)) continue;
                if ("OUT".equals(classifyBubbleDirection(bubble))) {
                    Log.d(TAG, "INSTAGRAM_SEND_VISUAL_CONFIRM bounds=" + bubble.left + ","
                            + bubble.top + "," + bubble.right + "," + bubble.bottom);
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private void scheduleInstagramShortDraftConfirmation(final PendingInstagramSend candidate) {
        if (candidate == null || candidate.draftText == null || candidate.draftText.trim().isEmpty()) return;
        instagramHandler.postDelayed(() -> {
            try {
                AccessibilityNodeInfo root = getRootInActiveWindow();
                String recovered = findVisibleInstagramOutgoingPrefix(root, candidate.draftText.trim());
                if (recovered != null && !recovered.isEmpty()) {
                    PendingInstagramSend upgraded = new PendingInstagramSend(
                            recovered, candidate.contact, candidate.draftEventId, candidate.timestamp);
                    Log.i(TAG, "INSTAGRAM_SHORT_DRAFT_RECOVERED prefix="
                            + summarizeForLog(candidate.draftText) + " text=" + summarizeForLog(recovered));
                    commitInstagramFinal(upgraded);
                } else {
                    Log.i(TAG, "INSTAGRAM_SHORT_DRAFT_CONFIRMED text="
                            + summarizeForLog(candidate.draftText));
                    commitInstagramFinal(candidate);
                }
            } catch (Exception e) {
                Log.w(TAG, "INSTAGRAM_SHORT_DRAFT_SETTLE_ERROR " + e.getMessage());
                commitInstagramFinal(candidate);
            }
        }, 900L);
    }

    private String findVisibleInstagramOutgoingPrefix(AccessibilityNodeInfo root, String prefix) {
        if (root == null || prefix == null || prefix.trim().isEmpty()) return "";
        String wanted = prefix.trim().replaceAll("\\s+", " ");
        String best = "";
        int bestBottom = Integer.MIN_VALUE;
        try {
            List<AccessibilityNodeInfo> nodes = collectMessageContainers(root,
                    new String[]{
                            "com.instagram.android:id/row_thread_composer_message",
                            "com.instagram.android:id/message_text",
                            "com.instagram.android:id/row_message_text",
                            "com.instagram.android:id/thread_message_text",
                            "com.instagram.android:id/direct_message_text"
                    });
            nodes.addAll(collectGenericInstagramMessageCandidates(root));
            for (AccessibilityNodeInfo node : nodes) {
                String text = extractTextFromNode(node);
                if (text == null || text.trim().isEmpty()) continue;
                String normalized = text.trim().replaceAll("\\s+", " ");
                if (normalized.length() <= wanted.length() || !normalized.startsWith(wanted)) continue;
                Rect bubble = getBubbleBounds(node);
                if (isAggregateMessageCandidate(node, normalized, bubble)) continue;
                if (!"OUT".equals(classifyBubbleDirection(bubble))) continue;
                if (bubble.bottom >= bestBottom) {
                    bestBottom = bubble.bottom;
                    best = normalized;
                }
            }
        } catch (Exception ignored) {}
        return best;
    }

    private void cancelPendingInstagramSend() {
        if (pendingInstagramSendRunnable != null) {
            instagramHandler.removeCallbacks(pendingInstagramSendRunnable);
            pendingInstagramSendRunnable = null;
        }
        pendingInstagramSend = null;
    }

    private void beginPendingInstagramSend() {
        if (pendingInstagramSend != null) {
            PendingInstagramSend previous = pendingInstagramSend;
            cancelPendingInstagramSend();
            Log.i(TAG, "INSTAGRAM_SEND_PENDING_FLUSH reason=next_clear eventId="
                    + previous.draftEventId);
            // A second composer clear can arrive before the first 250 ms visual
            // confirmation window finishes. Preserve the older draft separately before
            // replacing it, so separate rapid messages are never collapsed. Very short
            // drafts get a brief settle window to recover delayed text such as H → Ho.
            if (previous.draftText.length() <= 2) {
                Log.w(TAG, "INSTAGRAM_SHORT_DRAFT_SETTLE_WAIT reason=next_clear eventId="
                        + previous.draftEventId);
                scheduleInstagramShortDraftConfirmation(previous);
            } else {
                commitInstagramFinal(previous);
            }
        }
        if (composerDraftText == null || composerDraftText.trim().isEmpty()) return;
        String resolvedContact = resolveInstagramContact(composerDraftContact, getRootInActiveWindow());
        if (resolvedContact.isEmpty()) {
            Log.w(TAG, "INSTAGRAM_PENDING_SKIP no contact draft="
                    + summarizeForLog(composerDraftText));
            return;
        }
        composerDraftContact = resolvedContact;
        final PendingInstagramSend pending = new PendingInstagramSend(
                composerDraftText.trim(), resolvedContact, composerDraftEventId,
                composerDraftAt > 0 ? composerDraftAt : System.currentTimeMillis());
        pendingInstagramSend = pending;
        if (pendingInstagramSendRunnable != null) instagramHandler.removeCallbacks(pendingInstagramSendRunnable);
        Log.i(TAG, "INSTAGRAM_COMPOSER_CLEARED draftEventId=" + pending.draftEventId
                + " contact=" + summarizeForLog(pending.contact)
                + " text=" + summarizeForLog(pending.draftText));
        Log.i(TAG, "INSTAGRAM_SEND_CONFIRMATION_PENDING draftEventId=" + pending.draftEventId);
        // Clear local draft so repeated empty/focus events cannot queue or commit twice.
        clearComposerDraft();
        pendingInstagramSendRunnable = () -> {
            if (pendingInstagramSend != pending) return;
            AccessibilityNodeInfo latestRoot = getRootInActiveWindow();
            captureInstagramChat(latestRoot, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
            boolean visualMatch = hasVisibleInstagramOutgoingBubble(latestRoot, pending.draftText);
            if (visualMatch) {
                Log.i(TAG, "INSTAGRAM_SEND_VISUAL_MATCH draftEventId=" + pending.draftEventId);
                Log.i(TAG, "INSTAGRAM_SEND_CONFIRMED source=visual_outgoing_match eventId=" + pending.draftEventId);
                commitInstagramFinal(pending);
            } else {
                // Instagram may emit the composer-clear event without exposing a
                // semantic Send click or an outgoing bubble in the same accessibility
                // snapshot. The cleared, non-empty composer is the remaining reliable
                // send signal; commit the preserved draft instead of losing it.
                if (pending.draftText.length() <= 2) {
                    Log.w(TAG, "INSTAGRAM_SHORT_DRAFT_SETTLE_WAIT draftEventId="
                            + pending.draftEventId + " text=" + summarizeForLog(pending.draftText));
                    scheduleInstagramShortDraftConfirmation(pending);
                } else {
                    Log.w(TAG, "INSTAGRAM_SEND_VISUAL_MISS_FALLBACK draftEventId=" + pending.draftEventId);
                    Log.i(TAG, "INSTAGRAM_SEND_CONFIRMED source=clear_fallback eventId=" + pending.draftEventId);
                    commitInstagramFinal(pending);
                }
            }
            pendingInstagramSend = null;
            pendingInstagramSendRunnable = null;
        };
        // The composer-clear event is the reliable Send signal on this Instagram build.
        // Keep only a short UI-settle window so the parent sees OUT quickly.
        instagramHandler.postDelayed(pendingInstagramSendRunnable, 250L);
    }

    private void commitInstagramFinal(PendingInstagramSend pending) {
        if (pending == null || pending.draftText.isEmpty()) return;
        String contact = pending.contact;
        if (contact == null || contact.trim().isEmpty() || !isUsableInstagramContact(contact)) {
            contact = resolveInstagramContact(contact, getRootInActiveWindow());
        } else {
            contact = normalizeInstagramContactName(contact);
        }
        if (contact == null || contact.isEmpty()) {
            Log.w(TAG, "INSTAGRAM_FINAL skip: no contact text=" + summarizeForLog(pending.draftText));
            return;
        }
        String outText = normalizeMediaLabel("com.instagram.android", pending.draftText);
        // Reuse the draft identity for both visual-bubble recovery and final Send.
        // This makes either path idempotent without collapsing distinct drafts.
        String token = pending.draftEventId == null || pending.draftEventId.trim().isEmpty()
                ? String.valueOf(pending.timestamp) : pending.draftEventId;
        String eventId = ChatMessageDedupStore.fingerprint(
                "com.instagram.android", contact, "OUT", outText, token);
        Log.i(TAG, "INSTAGRAM_FINAL_OUT contact=" + summarizeForLog(contact)
                + " text=" + summarizeForLog(outText) + " eventId=" + eventId);
        uploadChatLog("com.instagram.android", contact, outText, "OUT", token);
        rememberOutgoing(outText);
        lastGoodInstagramContact = contact;
        currentInstagramName = contact;
        uploadLiveActivity("com.instagram.android", "Instagram", contact, "sent", outText,
                "Instagram → " + contact + " : " + outText, eventId);
    }

    private String readInstagramComposerText(AccessibilityNodeInfo root) {
        if (root == null) return "";
        try {
            AccessibilityNodeInfo focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            String focusedText = textOfNode(focused);
            if (isLikelyInstagramComposerNode(focused)
                    && isInstagramBottomComposerNode(focused)
                    && isUsableInstagramComposerText(focusedText)) return focusedText;

            String[] ids = {
                    "com.instagram.android:id/row_thread_composer_edit_text",
                    "com.instagram.android:id/direct_composer_edit_text",
                    "com.instagram.android:id/message_input",
                    "com.instagram.android:id/compose_edit_text",
                    "com.instagram.android:id/edit_text",
                    "com.instagram.android:id/igds_edit_text"
            };
            for (String id : ids) {
                List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
                if (nodes == null) continue;
                for (AccessibilityNodeInfo node : nodes) {
                    String value = textOfNode(node);
                    if (isInstagramBottomComposerNode(node)
                            && isUsableInstagramComposerText(value)) return value;
                }
            }
            return findInstagramComposerText(root, 0);
        } catch (Exception ignored) {}
        return "";
    }

    private String findInstagramComposerText(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 24) return "";
        try {
            String id = node.getViewIdResourceName();
            String lowerId = id == null ? "" : id.toLowerCase(Locale.US);
            String className = node.getClassName() == null ? ""
                    : node.getClassName().toString().toLowerCase(Locale.US);
            Rect bounds = new Rect();
            node.getBoundsInScreen(bounds);
            boolean likelyComposer = node.isEditable() || className.contains("edittext")
                    || lowerId.contains("composer") || lowerId.contains("message_input");
            if (likelyComposer && (screenHeight <= 0 || bounds.bottom > screenHeight * 0.55f)) {
                String value = textOfNode(node);
                if (isUsableInstagramComposerText(value)) return value;
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                String value = findInstagramComposerText(node.getChild(i), depth + 1);
                if (!value.isEmpty()) return value;
            }
        } catch (Exception ignored) {}
        return "";
    }

    private boolean isInstagramControlLabel(String value) {
        if (value == null) return false;
        String l = value.trim().toLowerCase(Locale.US);
        return l.equals("camera") || l.equals("photo") || l.equals("video") || l.equals("gallery")
                || l.equals("attach") || l.equals("gif") || l.equals("emoji") || l.equals("sticker")
                || l.equals("audio") || l.equals("record video") || l.equals("take photo")
                || l.equals("story") || l.equals("your story") || l.equals("your note")
                || l.equals("note") || l.equals("reel") || l.equals("reels")
                || l.startsWith("message sending") || l.endsWith("%")
                || isKnownSystemOrAppLabel(l) || isGarbageChatText(value);
    }

    private boolean isInstagramComposerPlaceholder(String value) {
        if (value == null) return true;
        String l = value.trim().toLowerCase(Locale.US).replace('…', '.');
        l = l.replaceAll("\\.+$", "...");
        return l.isEmpty() || l.equals("message") || l.equals("message...")
                || l.equals("type a message") || l.equals("type a message...")
                || l.equals("send message") || l.equals("start a chat")
                || l.equals("search for apps") || l.startsWith("search for apps ");
    }

    private boolean isUsableInstagramComposerText(String value) {
        return value != null && !value.trim().isEmpty()
                && value.trim().length() < 2000 && !isInstagramComposerPlaceholder(value);
    }

    private boolean isSendControlText(String text) {
        if (text == null) return false;
        String s = text.trim().toLowerCase(java.util.Locale.US);
        return s.equals("send") || s.equals("send message") || s.equals("send chat")
                || s.equals("bhej") || s.equals("भेज") || s.equals("paper plane");
    }

    private void queueInstagramTypingLive(final String application, final String contact,
                                          final String text, final String activityText,
                                          final String eventId) {
        if (text == null || text.trim().isEmpty() || contact == null || contact.trim().isEmpty()) return;
        pendingInstagramTypingApplication = application == null ? "Instagram" : application;
        pendingInstagramTypingContact = contact.trim();
        pendingInstagramTypingText = text;
        pendingInstagramTypingMessage = activityText == null ? text : activityText;
        pendingInstagramTypingEventId = eventId == null ? "" : eventId;
        final long generation = ++instagramTypingLiveGeneration;
        if (instagramTypingLiveRunnable != null) return;
        instagramTypingLiveRunnable = () -> {
            instagramTypingLiveRunnable = null;
            String sendApplication = pendingInstagramTypingApplication;
            String sendContact = pendingInstagramTypingContact;
            String sendText = pendingInstagramTypingText;
            String sendMessage = pendingInstagramTypingMessage;
            String sendEventId = pendingInstagramTypingEventId;
            long sentGeneration = generation;
            if (!sendText.isEmpty() && !sendContact.isEmpty()) {
                Log.d(TAG, "INSTAGRAM_TYPING_LIVE_FLUSH text=" + summarizeForLog(sendText));
                uploadLiveActivity("com.instagram.android", sendApplication, sendContact, "typing",
                        sendText, sendMessage, sendEventId);
            }
            if (instagramTypingLiveGeneration != sentGeneration && instagramTypingLiveRunnable == null) {
                instagramTypingLiveRunnable = () -> {
                    instagramTypingLiveRunnable = null;
                    String latestApplication = pendingInstagramTypingApplication;
                    String latestContact = pendingInstagramTypingContact;
                    String latestText = pendingInstagramTypingText;
                    String latestMessage = pendingInstagramTypingMessage;
                    String latestEventId = pendingInstagramTypingEventId;
                    if (!latestText.isEmpty() && !latestContact.isEmpty()) {
                        Log.d(TAG, "INSTAGRAM_TYPING_LIVE_FLUSH text=" + summarizeForLog(latestText));
                        uploadLiveActivity("com.instagram.android", latestApplication, latestContact, "typing",
                                latestText, latestMessage, latestEventId);
                    }
                };
                instagramHandler.postDelayed(instagramTypingLiveRunnable, INSTAGRAM_TYPING_LIVE_COALESCE_MS);
            }
        };
        // Keep the live card near-immediate while allowing a very short burst of OEM
        // text events to collapse into the newest complete composer value.
        instagramHandler.postDelayed(instagramTypingLiveRunnable, INSTAGRAM_TYPING_LIVE_COALESCE_MS);
    }

    private void cancelQueuedInstagramTypingLive() {
        if (instagramTypingLiveRunnable != null) {
            instagramHandler.removeCallbacks(instagramTypingLiveRunnable);
            instagramTypingLiveRunnable = null;
        }
        instagramTypingLiveGeneration++;
        pendingInstagramTypingApplication = "";
        pendingInstagramTypingContact = "";
        pendingInstagramTypingText = "";
        pendingInstagramTypingMessage = "";
        pendingInstagramTypingEventId = "";
    }

    private void clearComposerDraft() {
        cancelQueuedInstagramTypingLive();
        // The next Instagram draft may independently trigger one approved phrase shot.
        lastSensitiveInstagramDraftId = "";
        composerDraftText = "";
        composerDraftApp = "";
        composerDraftContact = "";
        composerDraftEventId = "";
        composerDraftAt = 0;
        lastInstagramLiveKey = "";
        lastInstagramLiveAt = 0;
        lastInstagramCaptureArmAt = 0L;
    }

    private String summarizeForLog(String value) {
        if (value == null) return "<null>";
        String s = value.replaceAll("\\s+", " ").trim();
        if (s.length() > 80) s = s.substring(0, 80) + "…";
        return s.replace("\\n", " ");
    }

    // =========================================================
    // 🕵️ WHATSAPP HELPER METHODS (SAFE MODE)
    // =========================================================


    /** True only when user is inside a chat thread (not home list). */
    private boolean isInsideWhatsAppConversation(AccessibilityNodeInfo root) {
        if (root == null) return false;
        try {
            String[] ids = {
                "com.whatsapp:id/conversation_contact_name",
                "com.whatsapp.w4b:id/conversation_contact_name"
            };
            for (String id : ids) {
                List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
                if (!nodes.isEmpty() && nodes.get(0).getText() != null) {
                    String n = nodes.get(0).getText().toString().trim();
                    if (n.length() >= 1 && !n.equalsIgnoreCase("WhatsApp") && !n.equalsIgnoreCase("You")) {
                        return true;
                    }
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private boolean isGarbageChatText(String text) {
        if (text == null) return true;
        String s = text.trim();
        if (s.isEmpty() || s.length() > 2000) return true;
        String l = s.toLowerCase(java.util.Locale.US);
        l = l.replace('\u2026', '.').replace("...", ".");
        // UI chrome / not real chat body
        if (l.equals("archived") || l.equals("you") || l.equals("whatsapp")
                || l.equals("instagram") || l.equals("snapchat")
                || l.equals("message") || l.equals("messages") || l.equals("type a message")
                || l.equals("type a message.") || l.equals("message.")
                || l.equals("online") || l.equals("typing.") || l.equals("typing")
                || l.equals("tap for more") || l.equals("today") || l.equals("yesterday")
                || l.startsWith("online updates")
                || l.equals("this message was deleted")
                || l.equals("search") || l.equals("chats") || l.equals("status")
                || l.equals("calls") || l.equals("your story") || l.equals("new chat")
                || l.equals("story") || l.equals("stories") || l.equals("reel") || l.equals("reels")
                || l.equals("note") || l.equals("your note") || l.equals("add note")
                || l.equals("seen") || l.equals("delivered") || l.equals("sent")
                || l.startsWith("message sending") || l.contains("message sending")
                || l.equals("sending") || l.equals("uploading") || l.equals("processing")) {
            return true;
        }
        if (l.contains("new messages") || l.contains("messages from")) return true;
        // Presence / time chrome: "Active 55m ago", "Sent 2h ago"
        if (l.startsWith("active ") || l.startsWith("sent ") || l.startsWith("last seen")
                || l.startsWith("seen ") || l.contains(" ago") && l.length() < 28) {
            return true;
        }
        // Progress percent alone
        if (l.endsWith("%") && l.length() <= 5) return true;
        if (l.length() <= 4 && l.matches("\\d{1,3}%?")) return true;
        // System / launcher / app-drawer labels
        if (isKnownSystemOrAppLabel(l)) return true;
        if (l.contains("uninstall") || l.contains("will remove all app")
                || l.contains("allow access")) {
            return true;
        }
        return false;
    }

    /** App drawer / launcher / system labels that must never become chat text */
    private boolean isKnownSystemOrAppLabel(String l) {
        if (l == null || l.isEmpty()) return true;
        String compact = l.replace('\n', ' ').replaceAll("\\s+", " ").trim();
        String[] apps = {
                "folder", "clock", "play store", "google play", "gmail", "google",
                "youtube", "maps", "chrome", "settings", "camera", "gallery",
                "photos", "files", "downloads", "calculator", "calendar", "contacts",
                "phone", "drive", "docs", "sheets", "slides",
                "spotify", "netflix", "telegram", "facebook", "messenger",
                "twitter", "linkedin", "truecaller", "paytm", "phonepe", "gpay",
                "google pay", "amazon", "flipkart", "hotstar", "mx player", "vlc",
                "zarchiver", "mobipdf", "capcut", "vidmate", "inshot", "snapseed", "canva",
                "battlegrounds india", "pubg", "free fire", "bgmi",
                "naukri", "indeed", "internshala",
                "irctc", "irctc rail connect", "uber", "ola", "rapido", "gharbike",
                "volume booster", "volume booster - ez booster", "app ops",
                "vodafoneidea", "vodafone idea",
                "super.money", "supermoney", "ms defence academy",
                "insdown", "file manager", "my files", "recent apps",
                "bluetooth", "wifi", "hotspot", "flashlight", "torch",
                "screenshot", "screen record", "job hai", "hai job"
        };
        for (String a : apps) {
            if (compact.equals(a)) return true;
        }
        // "Volume Booster - EZ Booster" style
        if (compact.contains("volume booster") || compact.contains("ez booster")) return true;
        if (compact.contains("rail connect") || compact.contains("defence academy")) return true;
        if (compact.contains("battlegrounds")) return true;
        return false;
    }

    /** Normalize media captions for WA / IG / Snap display */
    private String normalizeMediaLabel(String packageName, String text, AccessibilityNodeInfo node) {
        String raw = text == null ? "" : text.trim();
        String l = raw.toLowerCase(java.util.Locale.US);
        String pkg = packageName == null ? "" : packageName.toLowerCase(java.util.Locale.US);
        // Content-description often has media type
        String desc = "";
        try {
            if (node != null && node.getContentDescription() != null) {
                desc = node.getContentDescription().toString().toLowerCase(java.util.Locale.US);
            }
        } catch (Exception ignored) {}
        String blob = (l + " " + desc).trim();

        if (pkg.contains("whatsapp")) {
            if (blob.contains("video") || l.equals("video") || l.equals("gif")) return "Video";
            if (blob.contains("photo") || blob.contains("image") || l.equals("photo")
                    || l.equals("image") || l.equals("sticker") || l.equals("document")) return "Img";
            if (blob.contains("audio") || blob.contains("voice") || l.equals("ptt") || l.equals("audio")) return "Voice";
            return raw;
        }
        if (pkg.contains("instagram")) {
            if (blob.contains("reel") || l.equals("reels") || l.equals("reel")) return "Reels";
            if (blob.contains("video") || l.equals("video")) return "Video";
            if (blob.contains("photo") || blob.contains("image") || l.equals("photo") || l.equals("post")) return "Img";
            if (blob.contains("story")) return "Story";
            return raw;
        }
        if (pkg.contains("snap")) {
            if (blob.contains("video") || l.equals("video")) return "Video";
            if (blob.contains("snap") || l.equals("snap")) return "Snap";
            if (blob.contains("photo") || blob.contains("image") || l.equals("photo") || l.equals("image")) return "Photo";
            return raw;
        }
        return raw;
    }

    private String normalizeMediaLabel(String packageName, String text) {
        return normalizeMediaLabel(packageName, text, null);
    }

    private void readIncomingMessages(AccessibilityNodeInfo root) {
        try {
            if (root == null) return;
            // Prefer body text only. quoted_message_text is the reply preview inside a
            // bubble and must not be uploaded as a standalone chat row (causes duplicates).
            List<AccessibilityNodeInfo> messageNodes = collectMessageContainers(root,
                    new String[]{
                            "com.whatsapp:id/message_text",
                            "com.whatsapp.w4b:id/message_text"
                    });

            // Fallback to visible conversation rows when WhatsApp exposes no stable text ID.
            if (messageNodes.isEmpty()) {
                List<AccessibilityNodeInfo> lists = root.findAccessibilityNodeInfosByViewId("android:id/list");
                if (!lists.isEmpty()) {
                    AccessibilityNodeInfo list = lists.get(0);
                    for (int i = 0; i < list.getChildCount(); i++) {
                        AccessibilityNodeInfo child = list.getChild(i);
                        if (child != null) messageNodes.add(findMessageContainer(child));
                    }
                }
            }
            if (messageNodes.isEmpty()) return;

            String chat = (currentChatName == null || currentChatName.isEmpty()) ? "" : currentChatName.trim();
            if (chat.isEmpty() || chat.equalsIgnoreCase("Unknown_Chat")
                    || chat.equalsIgnoreCase("WhatsApp") || chat.equalsIgnoreCase("You")) return;

            int h = screenHeight > 0 ? screenHeight : 2000;

            // Pass 1: classify every visible bubble and collect right-side (OUT) bodies.
            // If a left candidate matches any visible right body, it is the child's own
            // message mis-read as IN — never upload it.
            java.util.Set<String> visibleOutgoingBodies = new java.util.HashSet<>();
            java.util.List<Object[]> inCandidates = new java.util.ArrayList<>();

            for (AccessibilityNodeInfo node : messageNodes) {
                if (node == null) continue;
                String messageText = extractTextFromNode(node);
                if (isGarbageChatText(messageText)) continue;
                messageText = normalizeMediaLabel("com.whatsapp", messageText, node);
                // Keep long WhatsApp messages (up to 2000); do not cut mid-line at 500
                if (messageText != null && messageText.length() > 2000) {
                    messageText = messageText.substring(0, 2000);
                }
                if (messageText == null || messageText.trim().isEmpty()) continue;

                Rect bubble = getBubbleBounds(node);
                if (bubble.top < h * 0.06f || bubble.bottom > h * 0.97f) {
                    logBubbleCandidate("whatsapp", node, bubble, messageText, null, "outside_visible_chat_bounds");
                    continue;
                }
                if (isAggregateMessageCandidate(node, messageText, bubble)) {
                    logBubbleCandidate("whatsapp", node, bubble, messageText, null, "aggregate_or_conversation_container");
                    continue;
                }

                String direction = classifyBubbleDirection(bubble);
                if (direction == null) {
                    logBubbleCandidate("whatsapp", node, bubble, messageText, null, "ambiguous_horizontal_anchor");
                    continue;
                }

                String normBody = messageText.trim().toLowerCase(Locale.US).replaceAll("\\s+", " ");
                if ("OUT".equals(direction)) {
                    visibleOutgoingBodies.add(normBody);
                    // Keep long-lived memory so later rescans (typing / content-change)
                    // cannot promote this same body to IN after the bubble scrolls away.
                    rememberOutgoing(messageText);
                    logBubbleCandidate("whatsapp", node, bubble, messageText, direction, "right_side_outgoing_ignored");
                    continue;
                }

                // Only left-side candidates go to pass 2
                logBubbleCandidate("whatsapp", node, bubble, messageText, direction, "candidate_left_incoming");
                inCandidates.add(new Object[]{ node, messageText, bubble, normBody });
            }

            // Pass 2: accept only true IN (left) that does not match any visible OUT
            // and was not recently sent by the child.
            for (Object[] row : inCandidates) {
                AccessibilityNodeInfo node = (AccessibilityNodeInfo) row[0];
                String messageText = (String) row[1];
                Rect bubble = (Rect) row[2];
                String normBody = (String) row[3];

                messageText = newestWhatsAppIncomingLine(messageText);
                normBody = messageText.trim().toLowerCase(Locale.US).replaceAll("\\s+", " ");
                if (lastUploadedIncoming != null && !lastUploadedIncoming.trim().isEmpty()) {
                    String prev = lastUploadedIncoming.trim();
                    String cur = messageText.trim();
                    if (cur.contains(prev) && cur.length() > prev.length() + 6) {
                        int at = cur.lastIndexOf(prev);
                        String rest = cur.substring(at + prev.length()).trim();
                        if (rest.isEmpty()) {
                            logBubbleCandidate("whatsapp", node, bubble, messageText, "IN", "stacked_history_ignored");
                            continue;
                        }
                        messageText = newestWhatsAppIncomingLine(rest);
                        normBody = messageText.trim().toLowerCase(Locale.US).replaceAll("\\s+", " ");
                    }
                }
                if (visibleOutgoingBodies.contains(normBody)) {
                    logBubbleCandidate("whatsapp", node, bubble, messageText, "IN", "skip_left_matches_visible_right");
                    rememberOutgoing(messageText);
                    continue;
                }
                if (wasRecentlyOutgoing(messageText)) {
                    logBubbleCandidate("whatsapp", node, bubble, messageText, "IN", "skip_recent_outgoing");
                    continue;
                }

                String sourceTime = extractMessageTimeToken(node);
                // Content-stable key WITHOUT sourceTime — time tokens can flicker on
                // rescan and were causing the same bubble to upload repeatedly.
                String hashKey = "whatsapp|" + chat + "|IN|" + normBody;
                if (isDuplicateContent(hashKey)) {
                    logBubbleCandidate("whatsapp", node, bubble, messageText, "IN", "duplicate_rescan_ignored");
                    continue;
                }

                logBubbleCandidate("whatsapp", node, bubble, messageText, "IN", "accepted_left_incoming");
                uploadWhatsAppLog(messageText, chat, getCurrentTime(), "IN", sourceTime);
                lastUploadedIncoming = messageText;
            }
        } catch (Exception e) { Log.e(TAG, "Msg Read Error: " + e.getMessage()); }
    }

    /**
     * Groups text nodes belonging to the same visible message row/container. This lets a
     * split WhatsApp message be uploaded once as one message rather than once per TextView.
     */
    private List<AccessibilityNodeInfo> collectMessageContainers(AccessibilityNodeInfo root, String[] ids) {
        LinkedHashMap<String, AccessibilityNodeInfo> unique = new LinkedHashMap<>();
        try {
            for (String id : ids) {
                List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
                if (nodes == null) continue;
                for (AccessibilityNodeInfo node : nodes) {
                    if (node == null) continue;
                    AccessibilityNodeInfo container = findMessageContainer(node);
                    Rect bounds = getBubbleBounds(container);
                    String text = extractTextFromNode(container);
                    // Do not include the selector ID: the same bubble can expose
                    // multiple text selectors simultaneously.
                    String key = bounds.left + ":" + bounds.top + ":"
                            + bounds.right + ":" + bounds.bottom + "|" + text;
                    unique.put(key, container);
                }
            }
        } catch (Exception ignored) {}
        return new ArrayList<>(unique.values());
    }

    /**
     * Select the nearest explicit message-row/bubble ancestor only. Generic compact
     * ancestors are intentionally never selected because they may be the conversation
     * list and would concatenate unrelated messages.
     */
    private AccessibilityNodeInfo findMessageContainer(AccessibilityNodeInfo node) {
        if (node == null) return null;
        AccessibilityNodeInfo current = node;
        try {
            for (int depth = 0; depth < 6 && current != null; depth++) {
                AccessibilityNodeInfo parent = current.getParent();
                if (parent == null) break;
                String id = parent.getViewIdResourceName();
                String lowerId = id == null ? "" : id.toLowerCase(Locale.US);
                String className = parent.getClassName() == null ? ""
                        : parent.getClassName().toString().toLowerCase(Locale.US);
                if (isIndividualMessageContainerId(lowerId)) return parent;
                if (isConversationContainer(lowerId, className)) break;
                current = parent;
            }
        } catch (Exception ignored) {}
        // A text node is still a valid single-message candidate when no explicit
        // bubble ID is exposed. Do not replace it with an unnamed ancestor.
        return node;
    }

    private boolean isIndividualMessageContainerId(String lowerId) {
        if (lowerId == null || lowerId.isEmpty()) return false;
        return lowerId.contains("message_text") || lowerId.contains("message_body")
                || isBubbleContainerId(lowerId);
    }

    private boolean isBubbleContainerId(String lowerId) {
        if (lowerId == null || lowerId.isEmpty()) return false;
        return lowerId.contains("bubble") || lowerId.contains("row_message")
                || lowerId.contains("row_thread_composer_message")
                || lowerId.contains("message_container") || lowerId.contains("message_item");
    }

    private boolean isConversationContainer(String lowerId, String lowerClassName) {
        return (lowerId != null && (lowerId.contains("recycler") || lowerId.contains("conversation_list")
                || lowerId.contains("thread_list") || lowerId.equals("android:id/list")
                || lowerId.contains("chat_container") || lowerId.contains("conversation_root")))
                || (lowerClassName != null && (lowerClassName.contains("recyclerview")
                || lowerClassName.contains("listview") || lowerClassName.contains("scrollview")));
    }

    private Rect getBubbleBounds(AccessibilityNodeInfo node) {
        Rect best = new Rect();
        if (node == null) return best;
        try {
            node.getBoundsInScreen(best);
            AccessibilityNodeInfo current = node;
            for (int depth = 0; depth < 3 && current != null; depth++) {
                AccessibilityNodeInfo parent = current.getParent();
                if (parent == null) break;
                String id = parent.getViewIdResourceName();
                String lowerId = id == null ? "" : id.toLowerCase(Locale.US);
                Rect candidate = new Rect();
                parent.getBoundsInScreen(candidate);
                boolean explicitBubble = isIndividualMessageContainerId(lowerId);
                boolean notFullWidth = candidate.width() > 0
                        && candidate.width() < Math.max(screenWidth * 0.98f, 1f)
                        && candidate.height() < Math.max(screenHeight * 0.60f, 1f);
                if (explicitBubble && notFullWidth) best.set(candidate);
                if (isConversationContainer(lowerId, parent.getClassName() == null ? ""
                        : parent.getClassName().toString().toLowerCase(Locale.US))) break;
                current = parent;
            }
        } catch (Exception ignored) {}
        return best;
    }

    private boolean isAggregateMessageCandidate(AccessibilityNodeInfo node, String text, Rect bounds) {
        if (node == null) return true;
        try {
            // Multiple visible time tokens inside one candidate usually mean that the
            // conversation list/root was selected instead of one visual message bubble.
            java.util.regex.Matcher times = java.util.regex.Pattern
                    .compile("\\b\\d{1,2}:\\d{2}(?:\\s?[AaPp][Mm])?\\b")
                    .matcher(text == null ? "" : text);
            int timeCount = 0;
            while (times.find() && ++timeCount < 3) {}
            if (timeCount >= 2) return true;

            String className = node.getClassName() == null ? ""
                    : node.getClassName().toString().toLowerCase(Locale.US);
            String id = node.getViewIdResourceName();
            String lowerId = id == null ? "" : id.toLowerCase(Locale.US);
            if (isConversationContainer(lowerId, className)) return true;
            boolean fullScreenAggregate = screenWidth > 0 && screenHeight > 0
                    && bounds != null && bounds.width() >= screenWidth * 0.95f
                    && bounds.height() >= screenHeight * 0.70f
                    && node.getChildCount() > 1
                    && hasMultipleVisualTextRows(node, bounds, 0);
            return fullScreenAggregate || countIndependentMessageDescendants(node, bounds, 0) > 1;
        } catch (Exception ignored) {
            return false;
        }
    }

    private int countIndependentMessageDescendants(AccessibilityNodeInfo node, Rect parentBounds, int depth) {
        if (node == null || depth > 8) return 0;
        int count = 0;
        try {
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child == null) continue;
                String id = child.getViewIdResourceName();
                String lowerId = id == null ? "" : id.toLowerCase(Locale.US);
                Rect childBounds = new Rect();
                child.getBoundsInScreen(childBounds);
                if (isBubbleContainerId(lowerId)
                        && childBounds.width() > 0 && childBounds.height() > 0
                        && !childBounds.equals(parentBounds)) {
                    count++;
                }
                count += countIndependentMessageDescendants(child, parentBounds, depth + 1);
                if (count > 1) return count;
            }
        } catch (Exception ignored) {}
        return count;
    }

    private void logBubbleCandidate(String app, AccessibilityNodeInfo node, Rect bounds,
                                    String text, String classification, String reason) {
        try {
            String className = node != null && node.getClassName() != null
                    ? node.getClassName().toString() : "";
            String resourceId = node == null ? "" : safeNodeValue(node.getViewIdResourceName());
            AccessibilityNodeInfo parent = node == null ? null : node.getParent();
            String parentClass = parent == null ? "" : safeNodeValue(parent.getClassName());
            String parentId = parent == null ? "" : safeNodeValue(parent.getViewIdResourceName());
            int childCount = node == null ? 0 : node.getChildCount();
            int parentDepth = getParentDepth(node);
            float left = screenWidth > 0 ? bounds.left / (float) screenWidth : 0f;
            float right = screenWidth > 0 ? bounds.right / (float) screenWidth : 0f;
            String result = classification == null ? "REJECT" : classification;
            Log.d(TAG, "CHAT_CANDIDATE app=" + app + " class=" + className
                    + " bounds=" + bounds.left + "," + bounds.top + "," + bounds.right + "," + bounds.bottom
                    + " textLen=" + (text == null ? 0 : text.length())
                    + " childCount=" + childCount + " parentDepth=" + parentDepth
                    + " left=" + left + " right=" + right
                    + " classification=" + result + " reason=" + reason);
            if ("instagram".equals(app)) {
                Log.d(TAG, "INSTAGRAM_MESSAGE_CANDIDATE text=" + summarizeForLog(text)
                        + " class=" + className + " resourceId=" + resourceId
                        + " bounds=" + bounds.left + "," + bounds.top + "," + bounds.right + "," + bounds.bottom
                        + " leftRatio=" + left + " rightRatio=" + right
                        + " parentClass=" + parentClass + " parentId=" + parentId
                        + " childCount=" + childCount + " classification=" + result
                        + " reason=" + reason);
                if (classification != null && "IN".equals(classification)
                        && "accepted_left_incoming".equals(reason)) {
                    Log.i(TAG, "INSTAGRAM_MESSAGE_ACCEPTED_IN eventId="
                            + ChatMessageDedupStore.fingerprint("com.instagram.android", currentInstagramName,
                            classification, text == null ? "" : text, String.valueOf(bounds.top)));
                } else {
                    Log.d(TAG, "INSTAGRAM_MESSAGE_REJECTED reason=" + reason);
                }
            }
        } catch (Exception ignored) {}
    }

    private int getParentDepth(AccessibilityNodeInfo node) {
        int depth = 0;
        try {
            AccessibilityNodeInfo current = node;
            while (current != null && depth < 20) {
                current = current.getParent();
                if (current != null) depth++;
            }
        } catch (Exception ignored) {}
        return depth;
    }

    /**
     * Returns IN, OUT, or null.
     * Incoming grey bubbles are pinned to the left gutter (~52px / 0.05w) and
     * grow right when the text wraps — right can be 0.85+. That is still IN.
     * Outgoing green bubbles leave a left margin (left typically >= 0.15).
     */
    private String classifyBubbleDirection(Rect bounds) {
        if (bounds == null || bounds.width() <= 0 || screenWidth <= 0) return null;
        float left = bounds.left / (float) screenWidth;
        float right = bounds.right / (float) screenWidth;
        float cx = (bounds.left + bounds.right) / 2f / (float) screenWidth;
        // Left gutter = other person, even if the wrapped line reaches far right.
        if (left <= 0.11f) return "IN";
        // Not in the gutter and sits in the outgoing column.
        if (left >= 0.12f && right >= 0.68f) return "OUT";
        if (cx >= 0.52f) return "OUT";
        if (left <= 0.22f && cx < 0.48f) return "IN";
        return null;
    }


    private boolean checkIfTextBoxCleared(AccessibilityNodeInfo root) {
        if (root == null) return false;
        List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/entry");
        if (nodes.isEmpty()) nodes = root.findAccessibilityNodeInfosByViewId("com.whatsapp.w4b:id/entry");

        if (!nodes.isEmpty()) {
            AccessibilityNodeInfo editNode = nodes.get(0);
            if(editNode.getText() == null) return false;
            String text = editNode.getText().toString();
            return text.isEmpty() || text.equals("Type a message") || text.equals("Message");
        }
        return false;
    }

    private String extractMessageTimeToken(AccessibilityNodeInfo node) {
        if (node == null) return "";
        try {
            StringBuilder all = new StringBuilder();
            collectTimeText(node, all, 0);
            java.util.regex.Matcher matcher = java.util.regex.Pattern
                    .compile("\\b\\d{1,2}:\\d{2}(?:\\s?[AaPp][Mm])?\\b")
                    .matcher(all.toString());
            return matcher.find() ? matcher.group() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private void collectTimeText(AccessibilityNodeInfo node, StringBuilder all, int depth) {
        if (node == null || depth > 8) return;
        try {
            if (node.getText() != null) all.append(' ').append(node.getText());
            if (node.getContentDescription() != null) all.append(' ').append(node.getContentDescription());
            for (int i = 0; i < node.getChildCount(); i++) collectTimeText(node.getChild(i), all, depth + 1);
        } catch (Exception ignored) {}
    }

    private String extractTextFromNode(AccessibilityNodeInfo node) {
        if (node == null) return "";
        try {
            if (node.getText() != null && node.getText().length() > 0) {
                String txt = node.getText().toString();
                return txt.replace("Today", "").trim();
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < node.getChildCount(); i++) {
                String s = extractTextFromNode(node.getChild(i));
                if (!s.isEmpty() && !s.matches("(?i)\\d{1,2}:\\d{2}\\s?[AP]M")
                        && !s.matches("(?i)today|yesterday")) {
                    sb.append(s).append(" ");
                }
            }
            return sb.toString().trim();
        } catch (Exception e) { return ""; }
    }

    private boolean isWhatsAppCallUi(AccessibilityNodeInfo root) {
        if (root == null) return false;
        try {
            String[] markers = { "Incoming call", "Incoming video call", "Incoming voice call",
                    "Calling", "Ringing", "End call", "Return to call" };
            for (String marker : markers) {
                List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(marker);
                if (nodes != null && !nodes.isEmpty()) return true;
            }
            String[] ids = {
                    "com.whatsapp:id/call_screen",
                    "com.whatsapp:id/call_ui",
                    "com.whatsapp:id/call_participant_name",
                    "com.whatsapp:id/video_call",
                    "com.whatsapp:id/voice_call",
                    "com.whatsapp.w4b:id/call_screen",
                    "com.whatsapp.w4b:id/call_ui"
            };
            for (String id : ids) {
                List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
                if (nodes != null && !nodes.isEmpty()) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private void handleWhatsAppCallUi(AccessibilityNodeInfo root) {
        if (!whatsappCallModeActive) {
            try { CallNameManager.reset(getApplicationContext()); } catch (Exception ignored) {}
        }
        String callName = whatsappCallParticipantName;
        if (callName == null || callName.trim().isEmpty()) callName = getWhatsAppCallDisplayName(root);
        if ((callName == null || callName.trim().isEmpty()) && currentChatName != null
                && !currentChatName.isEmpty() && !currentChatName.equalsIgnoreCase("Unknown")
                && !currentChatName.equalsIgnoreCase("WhatsApp")) {
            callName = currentChatName;
        }
        if (callName != null && !callName.trim().isEmpty()) {
            callName = callName.trim();
            whatsappCallParticipantName = callName;
            currentChatName = callName;
            try { CallNameManager.updateName(getApplicationContext(), callName, "com.whatsapp"); } catch (Exception ignored) {}
        }
        // Do not run WhatsApp chat parsing, typing parsing, or Instagram work on a call UI.
        if (!whatsappCallModeActive) {
            whatsappCallModeActive = true;
            try {
                if (MyBackgroundService.instance != null) {
                    MyBackgroundService.instance.startDirectRecording("WhatsApp_Call");
                }
            } catch (Exception ignored) {}
            if (callName != null && !callName.trim().isEmpty()) {
                uploadLiveActivity("com.whatsapp", "WhatsApp", callName, "call",
                        "Call in progress", "WhatsApp call → " + callName,
                        "wa-call-" + System.currentTimeMillis());
            }
            Log.i(TAG, "WHATSAPP_CALL_MODE_ENTERED name=" + summarizeForLog(callName));
        }
    }

    private String getWhatsAppCallDisplayName(AccessibilityNodeInfo root) {
        if (root == null) return "";
        try {
            String[] ids = {
                    "com.whatsapp:id/call_participant_name",
                    "com.whatsapp:id/call_contact_name",
                    "com.whatsapp:id/call_screen_name",
                    "com.whatsapp:id/participant_name",
                    "com.whatsapp:id/peer_name",
                    "com.whatsapp:id/name",
                    "com.whatsapp:id/contact_name",
                    "com.whatsapp:id/conversation_contact_name",
                    "com.whatsapp:id/toolbar_title",
                    "com.whatsapp:id/action_bar_title",
                    "com.whatsapp.w4b:id/call_participant_name",
                    "com.whatsapp.w4b:id/call_contact_name",
                    "com.whatsapp.w4b:id/participant_name",
                    "com.whatsapp.w4b:id/peer_name",
                    "com.whatsapp.w4b:id/conversation_contact_name",
                    "com.whatsapp.w4b:id/contact_name"
            };
            for (String id : ids) {
                List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
                if (nodes == null) continue;
                for (AccessibilityNodeInfo node : nodes) {
                    String value = textOfNode(node);
                    if (isUsableInstagramCallParticipant(value)) return value;
                }
            }
            // Prefer the participant text in the active call's center region. Do not
            // use the conversation header or arbitrary upper-screen chat text.
            ArrayList<String> candidates = new ArrayList<>();
            collectCenterCallTexts(root, candidates, 0);
            collectCallScopedTexts(root, candidates, 0, false);
            for (String value : candidates) {
                if (isUsableInstagramCallParticipant(value)) return value;
            }
        } catch (Exception ignored) {}
        return "";
    }

    private String getWhatsAppChatName(AccessibilityNodeInfo root) {
        try {
            if (root == null) return "Unknown_Chat";
            List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/conversation_contact_name");
            if (nodes.isEmpty()) nodes = root.findAccessibilityNodeInfosByViewId("com.whatsapp.w4b:id/conversation_contact_name");

            if (!nodes.isEmpty() && nodes.get(0).getText() != null) {
                return nodes.get(0).getText().toString();
            }
        } catch (Exception e) {}
        return "Unknown_Chat";
    }

    // Live typing from WhatsApp composer
    private long lastTypingUpload = 0;
    private void captureWhatsAppTyping(AccessibilityNodeInfo root, AccessibilityEvent event) {
        try {
            String typed = null;
            // Prefer the entry field
            List<AccessibilityNodeInfo> entry = root != null
                    ? root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/entry") : null;
            if (entry == null || entry.isEmpty()) {
                entry = root != null ? root.findAccessibilityNodeInfosByViewId("com.whatsapp.w4b:id/entry") : null;
            }
            if (entry != null && !entry.isEmpty() && entry.get(0).getText() != null) {
                typed = entry.get(0).getText().toString();
            } else if (event.getText() != null && !event.getText().isEmpty()) {
                typed = event.getText().get(0).toString();
            }
            if (typed != null && typed.trim().length() > 0 && !isGenericChatPlaceholder(typed)) {
                long now = System.currentTimeMillis();
                if (now - lastTypingUpload > 800) { // throttle
                    lastTypingUpload = now;
                    String chat = (currentChatName != null && !currentChatName.isEmpty()) ? currentChatName : "";
                    String typedText = typed.trim();
                    uploadLiveActivity("com.whatsapp", "WhatsApp", chat, "typing", typedText,
                            chat.isEmpty() ? "WhatsApp typing: " + typedText : "WhatsApp → " + chat + " : " + typedText);
                }
            }
        } catch (Exception ignored) {}
    }

    // When user is replying to a message, surface the quoted/reply preview into live activity
    private long lastQuotedUpload = 0;
    private void captureWhatsAppQuotedContext(AccessibilityNodeInfo root) {
        try {
            if (root == null) return;
            String[] quoteIds = {
                    "com.whatsapp:id/quoted_message_text",
                    "com.whatsapp.w4b:id/quoted_message_text",
                    "com.whatsapp:id/quoted_text",
                    "com.whatsapp.w4b:id/quoted_text",
                    "com.whatsapp:id/quoted_message",
                    "com.whatsapp.w4b:id/quoted_message"
            };
            String quoted = null;
            Rect bestBounds = null;
            for (String id : quoteIds) {
                List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
                if (nodes == null || nodes.isEmpty()) continue;
                for (AccessibilityNodeInfo n : nodes) {
                    if (n == null) continue;
                    CharSequence t = n.getText();
                    if (t == null || t.length() == 0) {
                        // Some quote containers only expose contentDescription or children
                        CharSequence cd = n.getContentDescription();
                        if (cd != null && cd.length() > 0) t = cd;
                    }
                    if (t == null || t.length() == 0) continue;
                    String s = t.toString().trim();
                    if (s.isEmpty() || isGarbageChatText(s) || isGenericChatPlaceholder(s)) continue;
                    Rect b = new Rect();
                    n.getBoundsInScreen(b);
                    int h = screenHeight > 0 ? screenHeight : 2000;
                    // Prefer quote bar near the composer (lower half of screen)
                    if (b.top > h * 0.50f) {
                        quoted = s;
                        bestBounds = b;
                        break;
                    }
                    if (quoted == null) {
                        quoted = s;
                        bestBounds = b;
                    }
                }
                if (quoted != null && bestBounds != null && bestBounds.top > (screenHeight > 0 ? screenHeight : 2000) * 0.50f) {
                    break;
                }
            }
            if (quoted == null || quoted.isEmpty()) return;
            // Cap length
            if (quoted.length() > 300) quoted = quoted.substring(0, 300) + "…";
            long now = System.currentTimeMillis();
            if (now - lastQuotedUpload < 1500) return; // throttle
            lastQuotedUpload = now;
            String chat = (currentChatName != null && !currentChatName.isEmpty()) ? currentChatName : "";
            String liveMsg = chat.isEmpty()
                    ? "WhatsApp quoting: " + quoted
                    : "WhatsApp → " + chat + " (replying to): " + quoted;
            uploadLiveActivity("com.whatsapp", "WhatsApp", chat, "replying", quoted, liveMsg);
        } catch (Exception ignored) {}
    }


    /** Persist one chat message for whatsapp.html / instagram.html / snap.html */

    private void rememberOutgoing(String text) {
        if (text == null) return;
        String key = text.trim().toLowerCase(java.util.Locale.US)
                .replaceAll("\\s+", " ");
        if (key.isEmpty()) return;
        long now = System.currentTimeMillis();
        recentOutgoingTexts.put(key, now);
        // also store raw trim form
        String raw = text.trim().toLowerCase(java.util.Locale.US);
        if (!raw.equals(key)) recentOutgoingTexts.put(raw, now);
        // prune
        try {
            java.util.Iterator<java.util.Map.Entry<String, Long>> it = recentOutgoingTexts.entrySet().iterator();
            while (it.hasNext()) {
                java.util.Map.Entry<String, Long> e = it.next();
                if (now - e.getValue() > OUTGOING_DEDUP_MS * 3) it.remove();
            }
        } catch (Exception ignored) {}
    }

    private boolean wasRecentlyOutgoing(String text) {
        if (text == null) return false;
        String key = text.trim().toLowerCase(java.util.Locale.US)
                .replaceAll("\\s+", " ");
        Long ts = recentOutgoingTexts.get(key);
        if (ts != null && (System.currentTimeMillis() - ts) < OUTGOING_DEDUP_MS) return true;
        // Also try exact key without extra normalize (backward compatible)
        String raw = text.trim().toLowerCase(java.util.Locale.US);
        if (!raw.equals(key)) {
            ts = recentOutgoingTexts.get(raw);
            if (ts != null && (System.currentTimeMillis() - ts) < OUTGOING_DEDUP_MS) return true;
        }
        return false;
    }

    private void rememberChatBody(String conversation, String direction, String text) {
        if (text == null || conversation == null) return;
        String body = text.trim().toLowerCase(Locale.US).replaceAll("\\s+", " ");
        if (body.isEmpty()) return;
        String key = conversation.trim().toLowerCase(Locale.US) + "|"
                + (direction == null ? "" : direction.trim().toUpperCase(Locale.US)) + "|" + body;
        long now = System.currentTimeMillis();
        recentChatBodies.put(key, now);
        // prune
        try {
            java.util.Iterator<java.util.Map.Entry<String, Long>> it = recentChatBodies.entrySet().iterator();
            while (it.hasNext()) {
                java.util.Map.Entry<String, Long> e = it.next();
                if (now - e.getValue() > CHAT_BODY_DEDUP_MS * 2) it.remove();
            }
        } catch (Exception ignored) {}
    }

    /**
     * True when this body is a shorter prefix of a recently uploaded longer message
     * for the same conversation+direction (blocks H / Ha / Ha sab / Ha sab acha hai spam).
     */
    private boolean isPrefixOfRecentChatBody(String conversation, String direction, String text) {
        if (text == null || conversation == null) return false;
        String body = text.trim().toLowerCase(Locale.US).replaceAll("\\s+", " ");
        if (body.length() < 2) return true;
        String conv = conversation.trim().toLowerCase(Locale.US);
        String dir = direction == null ? "" : direction.trim().toUpperCase(Locale.US);
        String prefix = conv + "|" + dir + "|";
        long now = System.currentTimeMillis();
        for (java.util.Map.Entry<String, Long> e : recentChatBodies.entrySet()) {
            if (now - e.getValue() > CHAT_BODY_DEDUP_MS) continue;
            String k = e.getKey();
            if (k == null || !k.startsWith(prefix)) continue;
            String prev = k.substring(prefix.length());
            if (prev.equals(body)) return true; // exact already stored
            if (prev.length() > body.length() && prev.startsWith(body)) return true;
            // also block when new text is only a tiny extension that will keep growing
            if (body.length() > prev.length() && body.startsWith(prev)
                    && body.length() - prev.length() <= 3 && body.length() < 24) {
                return true; // still typing short growth
            }
        }
        return false;
    }

    private boolean isGenericChatPlaceholder(String text) {
        if (text == null) return true;
        // Normalize ellipsis / unicode dots from WhatsApp "Message…" placeholder
        String l = text.trim().toLowerCase(java.util.Locale.US)
                .replace('…', '.')
                .replace("...", ".")
                .replaceAll("\\.+", ".")
                .trim();
        if (l.isEmpty() || l.length() > 2000) return true;
        if (l.equals("message") || l.equals("messages") || l.equals("new message")
                || l.equals("message.") || l.equals("type a message") || l.equals("type a message.")
                || l.equals("send a message") || l.equals("write a message")
                || l.equals("typing.") || l.equals("typing") || l.equals("tap to load")
                || l.startsWith("tap and hold")
                || l.equals("new chat") || l.equals("new.") || l.equals("chat")
                || l.equals("api") || l.equals("online") || l.equals("active now")
                || l.equals("send a chat") || l.equals("send chat") || l.equals("send message")
                || l.equals("photo") || l.equals("video") || l.equals("camera")
                || l.equals("gif") || l.equals("sticker") || l.equals("document")) {
            return true;
        }
        return false;
    }

    private boolean isBadContactName(String name) {
        if (name == null) return true;
        String n = name.trim();
        if (n.isEmpty() || n.length() > 80) return true;
        String l = n.toLowerCase(java.util.Locale.US);
        if (isSocialCallStatusLabel(l)) return true;
        if (l.equals("you") || l.equals("whatsapp") || l.equals("instagram") || l.equals("snapchat")
                || l.equals("unknown") || l.equals("messages") || l.equals("new chat")
                || l.equals("api") || l.contains("tap to") || l.contains("tap and hold")
                || l.equals("your story") || l.equals("message") || l.equals("message...")
                || l.equals("type a message") || l.equals("send a chat") || l.equals("send chat")
                || l.startsWith("message sending") || l.equals("sending") || l.equals("story")
                || l.equals("reel") || l.equals("reels") || l.equals("your note")
                || l.equals("notes") || l.equals("folder") || l.equals("clock")
                || l.equals("play store") || l.equals("gmail") || l.equals("google")
                || isKnownSystemOrAppLabel(l)) {
            return true;
        }
        // Carrier / status-bar noise misread as Instagram contact
        if (l.contains("jio") || l.contains("airtel") || l.contains("vodafone") || l.contains("vi ")
                || l.contains("vil") || l.contains("4g") || l.contains("5g") || l.contains("lte")
                || l.contains("wifi") || l.contains("battery") || l.matches(".*\\d+(%|\\s*am|\\s*pm).*")
                || l.contains("|")) {
            return true;
        }
        // Header status like "Active 17m ago" / "Active now"
        if (l.startsWith("active ") || l.equals("active") || l.contains(" ago")
                || l.equals("online") || l.equals("typing") || l.startsWith("last seen")) {
            return true;
        }
        // Pure emoji display names (e.g. 🖤) ARE valid Instagram names — allow them
        if (n.length() < 1) return true;
        return false;
    }

    private boolean isSocialCallStatusLabel(String value) {
        if (value == null) return false;
        String l = value.trim().toLowerCase(java.util.Locale.US)
                .replace('…', '.').replaceAll("\\.+$", "...");
        return l.equals("audio call") || l.equals("video call")
                || l.equals("audio call started") || l.equals("audio call ended")
                || l.equals("video call started") || l.equals("video call ended")
                || l.equals("call started") || l.equals("call ended")
                || l.equals("call in progress") || l.equals("return to call")
                || l.equals("tap to return to call") || l.equals("minimize call")
                || l.equals("hang up") || l.equals("end call") || l.equals("ringing")
                || l.equals("calling") || l.equals("contacting")
                || l.equals("missed call");
    }

    private void uploadChatLog(String packageName, String contact, String text, String direction) {
        uploadChatLog(packageName, contact, text, direction, "");
    }

    private void uploadChatLog(String packageName, String contact, String text, String direction, String sourceToken) {
        if (text == null || text.trim().isEmpty()) return;
        final String pkg = packageName != null ? packageName : "";
        if (contact == null || isBadContactName(contact)
                || (pkg.contains("instagram") && isSocialCallStatusLabel(contact))
                || (pkg.contains("whatsapp") && isSocialCallStatusLabel(contact))
                || contact.equalsIgnoreCase("Unknown")
                || contact.equalsIgnoreCase("Instagram")
                || contact.equalsIgnoreCase("Snapchat")
                || contact.equalsIgnoreCase("WhatsApp")
                || contact.equalsIgnoreCase("You")
                || contact.equalsIgnoreCase("Messages")
                || contact.equalsIgnoreCase("Your story")) {
            Log.w(TAG, "uploadChatLog skip bad contact=" + contact);
            return;
        }
        final String conv = contact.trim();
        final String body = text.trim();
        // Force IN/OUT only — OUT = child's sent message (right side on web)
        String d = direction != null ? direction.trim().toUpperCase(java.util.Locale.US) : "OUT";
        if (!d.equals("OUT") && !d.equals("IN")) d = "OUT";
        if (isGarbageChatText(body) || isKnownSystemOrAppLabel(body.trim().toLowerCase(java.util.Locale.US))) {
            Log.w(TAG, "uploadChatLog skip garbage/app-label text=" + body);
            return;
        }
        if (isGenericChatPlaceholder(body)) {
            Log.w(TAG, "uploadChatLog skip placeholder text=" + body);
            return;
        }
        // Never persist the contact/header name as a chat body (e.g. "Anjli")
        if (body.equalsIgnoreCase(conv) || body.equalsIgnoreCase("Message")
                || body.equalsIgnoreCase("Messages") || body.equalsIgnoreCase("Send")) {
            Log.w(TAG, "uploadChatLog skip contact-or-chrome body=" + body);
            return;
        }
        // Screen-read often flips OUT→IN; never save IN if we just sent this text
        if ("IN".equals(d) && wasRecentlyOutgoing(body)) {
            Log.d(TAG, "uploadChatLog skip IN (recent OUT): " + body);
            return;
        }
        if ("OUT".equals(d)) rememberOutgoing(body);
        final String dir = d;
        String uploadDeviceId = ensureDeviceId();
        if (uploadDeviceId == null || uploadDeviceId.isEmpty()
                || "UNKNOWN".equalsIgnoreCase(uploadDeviceId)
                || "UNKNOWN_ID".equalsIgnoreCase(uploadDeviceId)) return;
        if (pkg.toLowerCase(java.util.Locale.US).contains("instagram")) {
            if (!allowInstagramUploadAttempt(conv, dir, body, sourceToken)) return;
        } else if (!ChatMessageDedupStore.shouldAccept(this, pkg, conv, dir, body, sourceToken)) {
            Log.d(TAG, "uploadChatLog skip persistent duplicate: " + conv + " / " + body);
            return;
        }
        final String eventId = ChatMessageDedupStore.fingerprint(pkg, conv, dir, body, sourceToken);
        // ── Use shared background thread instead of spawning a new Thread per upload ──
        // This eliminates thread creation overhead and keeps network I/O off the main thread.
        postToBackground(() -> {
            try {
                String id = ensureDeviceId();
                if (id == null || id.isEmpty()) return;
                JSONObject message = new JSONObject();
                message.put("packageName", pkg.contains("instagram") ? "com.instagram.android"
                        : pkg.contains("snap") ? "com.snapchat.android" : "com.whatsapp");
                message.put("conversation", conv);
                message.put("conversationId", conv);
                message.put("contactName", conv);
                message.put("sender", "OUT".equals(dir) ? "You" : conv);
                message.put("text", body);
                message.put("message", body);
                message.put("timestamp", System.currentTimeMillis());
                message.put("clientTimestamp", System.currentTimeMillis());
                message.put("eventId", eventId);
                message.put("direction", dir);
                message.put("isOutgoing", "OUT".equals(dir));
                message.put("messageType", "TEXT");
                message.put("source", "accessibility");
                message.put("app", pkg.contains("instagram") ? "Instagram"
                        : pkg.contains("snap") ? "Snapchat" : "WhatsApp");

                JSONArray messages = new JSONArray();
                messages.put(message);
                JSONObject chatBatch = new JSONObject();
                chatBatch.put("messages", messages);

                if (MyBackgroundService.instance != null) {
                    MyBackgroundService.instance.uploadData("chat_logs", chatBatch.toString());
                    // Compatibility for older whatsapp.html deployments
                    if (pkg.toLowerCase(java.util.Locale.US).contains("whatsapp")) {
                        MyBackgroundService.instance.uploadData("whatsapp_chat", message.toString());
                    }
                    Log.d(TAG, "chat_logs via BG " + dir + " → " + conv + " pkg=" + pkg);
                    // Instagram: only form-urlencoded BG path (same as WhatsApp).
                    // Direct JSON HTTP fallback was returning HTTP 400 because the server
                    // expects @Field form body, not application/json — OUT never landed in Mongo.
                    return;
                }

                // No BG service — form-urlencoded direct POST (matches ApiService.uploadData)
                String form = "device_id=" + java.net.URLEncoder.encode(id, "UTF-8")
                        + "&type=" + java.net.URLEncoder.encode("chat_logs", "UTF-8")
                        + "&data=" + java.net.URLEncoder.encode(chatBatch.toString(), "UTF-8");
                URL url = new URL(NativeServerConfig.url("/api/upload_data"));
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(20000);
                conn.setDoOutput(true);
                conn.getOutputStream().write(form.getBytes(StandardCharsets.UTF_8));
                int code = conn.getResponseCode();
                Log.d(TAG, "chat_logs HTTP " + code + " " + dir + " " + conv);
                conn.disconnect();
            } catch (Exception e) {
                Log.e(TAG, "uploadChatLog: " + e.getMessage());
            }
        });
    }

    private void uploadLiveActivity(String activityText) {
        uploadLiveActivity("", "", "", "activity", activityText, activityText, "");
    }

    private void uploadLiveActivity(final String packageName, final String application,
                                    final String actorName, final String action,
                                    final String message, final String activityText) {
        uploadLiveActivity(packageName, application, actorName, action, message, activityText, "");
    }

    private void uploadLiveActivity(final String packageName, final String application,
                                    final String actorName, final String action,
                                    final String message, final String activityText,
                                    final String eventId) {
        // Never surface WhatsApp/IG composer chrome ("Message", "Message…")
        if (isGenericChatPlaceholder(message) || isGenericChatPlaceholder(activityText)) {
            Log.d(TAG, "live_status skip placeholder action=" + action
                    + " msg=" + summarizeForLog(message));
            return;
        }
        if (activityText != null) {
            String lower = activityText.toLowerCase(java.util.Locale.US).trim();
            // Plain string checks only (Java 8 safe — no regex escapes)
            if (lower.endsWith(": message") || lower.endsWith(": message...")
                    || lower.endsWith(": message.") || lower.contains(": message")
                    || lower.endsWith(" typing: message") || lower.contains(" -> message")
                    || lower.endsWith(" message")) {
                // Only skip if the whole activity is essentially the placeholder word
                String tail = lower;
                int colon = lower.lastIndexOf(':');
                if (colon >= 0) tail = lower.substring(colon + 1).trim();
                if (isGenericChatPlaceholder(tail) || tail.equals("message")
                        || tail.equals("message.") || tail.equals("message...")) {
                    Log.d(TAG, "live_status skip placeholder activity=" + summarizeForLog(activityText));
                    return;
                }
            }
        }
        // ── Run entire upload on shared background thread ──
        // Keeps network I/O (Retrofit queue + direct HTTP) off the main thread.
        postToBackground(() -> {
            // Keep WhatsApp on its existing reliable Retrofit queue. Instagram live
            // updates use that queue as well, but intentionally continue to the direct
            // HTTP request below so typing/Send is not held behind queued uploads.
            boolean instagramFastPath = packageName != null
                    && packageName.toLowerCase(Locale.US).contains("instagram");
            try {
                if (MyBackgroundService.instance != null) {
                    JSONObject data = new JSONObject();
                    data.put("text", activityText == null ? "" : activityText);
                    data.put("application", application == null ? "" : application);
                    data.put("packageName", packageName == null ? "" : packageName);
                    data.put("actorName", actorName == null ? "" : actorName);
                    data.put("action", action == null ? "activity" : action);
                    data.put("message", message == null ? "" : message);
                    data.put("timestamp", System.currentTimeMillis());
                    if (eventId != null && !eventId.isEmpty()) data.put("eventId", eventId);
                    MyBackgroundService.instance.uploadData("live_status", data.toString());
                    if (!instagramFastPath) return;
                    Log.i(TAG, "INSTAGRAM_LIVE_DIRECT_FAST_PATH action=" + action
                            + " text=" + summarizeForLog(activityText));
                }
            } catch (Exception ignored) {}

            try {
                String id = ensureDeviceId();
                if (id == null || id.isEmpty() || "UNKNOWN".equalsIgnoreCase(id) || "UNKNOWN_ID".equalsIgnoreCase(id)) {
                    Log.w(TAG, "Live activity skip: no deviceId");
                    return;
                }

                JSONObject data = new JSONObject();
                data.put("text", activityText == null ? "" : activityText);
                data.put("application", application == null ? "" : application);
                data.put("packageName", packageName == null ? "" : packageName);
                data.put("actorName", actorName == null ? "" : actorName);
                data.put("action", action == null ? "activity" : action);
                data.put("message", message == null ? "" : message);
                data.put("timestamp", System.currentTimeMillis());
                if (eventId != null && !eventId.isEmpty()) data.put("eventId", eventId);

                JSONObject payload = new JSONObject();
                payload.put("device_id", id);
                payload.put("type", "live_status");
                payload.put("data", data.toString());

                URL url = new URL(NativeServerConfig.url("/api/upload_data"));
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(10000);
                conn.setDoOutput(true);
                conn.getOutputStream().write(payload.toString().getBytes("UTF-8"));
                int code = conn.getResponseCode();
                Log.d(TAG, "Live activity upload HTTP " + code + " → " + activityText);
                conn.disconnect();
            } catch (Exception e) {
                Log.e(TAG, "Live activity upload error: " + e.getMessage());
            }
        });
    }

    // Detect phrases like "i love you" → trigger screenshot to server

    private String getAppLabelForLive(String pkg) {
        if (pkg == null) return "App";
        String p = pkg.toLowerCase();
        if (p.contains("whatsapp")) return "WhatsApp";
        if (p.contains("instagram")) return "Instagram";
        if (p.contains("snapchat")) return "Snapchat";
        if (p.contains("telegram")) return "Telegram";
        if (p.contains("messenger") || p.contains("orca")) return "Messenger";
        if (p.contains("sms") || p.contains("messaging")) return "SMS";
        return "Keyboard";
    }


    private boolean isLikelyInstagramComposerText(String typed, AccessibilityNodeInfo root,
                                                    AccessibilityEvent event) {
        if (typed == null) return false;
        String value = typed.trim();
        if (value.isEmpty() || value.length() > 2000
                || isInstagramControlLabel(value)
                || isInstagramComposerPlaceholder(value)) return false;
        try {
            if (isInstagramComposerSource(event == null ? null : event.getSource())) return true;
            if (event != null && event.getEventType() == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
                return true;
            }
            String composer = readInstagramComposerText(root);
            return !composer.isEmpty() && composer.equals(value)
                    && !isInstagramControlLabel(composer);
        } catch (Exception ignored) {}
        return false;
    }

    private void scheduleInstagramCaptureScan(final String contact) {
        cancelInstagramCaptureScan();
        instagramCaptureScanRunnable = new Runnable() {
            @Override public void run() {
                try {
                    long now = System.currentTimeMillis();
                    if (now >= instagramCaptureArmedUntil) {
                        instagramCaptureScanRunnable = null;
                        return;
                    }
                    AccessibilityNodeInfo root = getRootInActiveWindow();
                    try {
                    String visible = getVisibleInstagramConversationName(root);
                    boolean sameThread = contact == null || contact.isEmpty()
                            || visible == null || visible.isEmpty()
                            || contact.equals(visible);
                    if (sameThread && !isInstagramCallUi(root)) {
                        // Some Instagram builds never expose a semantic Send click.
                        // If a non-empty draft was captured for this same contact and
                        // the composer is now empty, use that transition as the send
                        // signal and let the existing visual/fallback finalizer commit it.
                        if (composerDraftText != null && !composerDraftText.trim().isEmpty()
                                && composerDraftContact != null && contact.equals(composerDraftContact)
                                && readInstagramComposerText(root).trim().isEmpty()) {
                            Log.i(TAG, "INSTAGRAM_COMPOSER_EMPTY_TIMER_SEND contact="
                                    + summarizeForLog(contact) + " text=" + summarizeForLog(composerDraftText));
                            beginPendingInstagramSend();
                            instagramCaptureScanRunnable = null;
                            return;
                        }
                        captureInstagramChat(root, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
                        instagramHandler.postDelayed(this, INSTAGRAM_CAPTURE_POLL_MS);
                    } else {
                        instagramCaptureScanRunnable = null;
                    }
                    } finally {
                        try { if (root != null) root.recycle(); } catch (Exception ignored) {}
                    }
                } catch (Exception e) {
                    Log.d(TAG, "INSTAGRAM_CAPTURE_TIMER_STOPPED error=" + e.getMessage());
                    instagramCaptureScanRunnable = null;
                }
            }
        };
        instagramHandler.postDelayed(instagramCaptureScanRunnable, 900L);
    }

    private void cancelInstagramCaptureScan() {
        if (instagramCaptureScanRunnable != null) {
            instagramHandler.removeCallbacks(instagramCaptureScanRunnable);
            instagramCaptureScanRunnable = null;
        }
    }

    private boolean isActiveInstagramDirectConversation(AccessibilityNodeInfo root) {
        if (root == null || isInstagramCallUi(root)) return false;
        try {
            String contact = getVisibleInstagramConversationName(root);
            return contact != null && !contact.trim().isEmpty()
                    && !isBadContactName(contact)
                    && isInstagramComposerPresent(root);
        } catch (Exception ignored) {}
        return false;
    }

    private boolean isInstagramCallUi(AccessibilityNodeInfo root) {
        if (root == null) return false;
        try {
            // Chat thread always has a header Audio/Video "Call" button.
            // That is NOT an active call. If composer/draft is visible, stay in chat.
            if (isInstagramComposerPresent(root)) return false;
            if (composerDraftText != null && !composerDraftText.trim().isEmpty()
                    && "Instagram".equals(composerDraftApp)
                    && System.currentTimeMillis() - composerDraftAt < 8000L) {
                return false;
            }
            if (lastInstagramComposerText != null && !lastInstagramComposerText.isEmpty()
                    && System.currentTimeMillis() - lastInstagramComposerAt < 4000L) {
                return false;
            }

            // Strong in-call phrases only. Do NOT search "Call" / "Calling" —
            // those match the chat header "Video call" button and flip mic every key.
            String[] markers = {
                    "Contacting…", "Contacting...", "Contacting",
                    "Ringing…", "Ringing...", "Ringing",
                    "Return to call", "Tap to return to call",
                    "You're in a call", "You are in a call",
                    "Call in progress"
            };
            for (String m : markers) {
                java.util.List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(m);
                if (nodes != null && !nodes.isEmpty()) return true;
            }
            String[] ids = {
                    "com.instagram.android:id/call_participant_name",
                    "com.instagram.android:id/call_contact_name",
                    "com.instagram.android:id/call_peer_name",
                    "com.instagram.android:id/ig_call_root"
            };
            for (String id : ids) {
                java.util.List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
                if (nodes != null && !nodes.isEmpty()) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private String getInstagramCallDisplayName(AccessibilityNodeInfo root) {
        try {
            if (root == null) return "";
            String[] ids = {
                "com.instagram.android:id/call_participant_name",
                "com.instagram.android:id/call_contact_name",
                "com.instagram.android:id/call_peer_name",
                "com.instagram.android:id/call_user_name",
                "com.instagram.android:id/participant_name",
                "com.instagram.android:id/peer_name"
            };
            for (String id : ids) {
                java.util.List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
                if (nodes == null) continue;
                for (AccessibilityNodeInfo n : nodes) {
                    String s = normalizeInstagramCallParticipant(textOfNode(n));
                    if (isUsableInstagramCallParticipant(s)) return s;
                }
            }
            // Prefer the participant text in the active call's center region. The
            // chat header and message bubbles must never become a call participant.
            java.util.ArrayList<String> candidates = new java.util.ArrayList<>();
            collectCenterCallTexts(root, candidates, 0);
            collectCallScopedTexts(root, candidates, 0, false);
            for (String raw : candidates) {
                String s = normalizeInstagramCallParticipant(raw);
                if (isUsableInstagramCallParticipant(s)) return s;
            }
        } catch (Exception ignored) {}
        // Never fall back to the previous chat header: that can attribute the call
        // to the wrong person. A later call accessibility event can fill the name.
        return "";
    }

    private String normalizeInstagramCallParticipant(String value) {
        if (value == null) return "";
        String s = value.trim();
        // Instagram may expose the center participant and controls as one node,
        // for example: "Quietkind 90 Camera Off". Keep only the participant text.
        s = s.replaceAll("(?i)\\b(camera\\s+(?:off|on)|mic(?:rophone)?\\s+(?:off|on)|"
                + "mute|unmute|speaker|switch\\s+camera|add\\s+people(?:\\s+to\\s+this\\s+call)?|"
                + "hang\\s+up|end\\s+call|return\\s+to\\s+call|tap\\s+to\\s+return\\s+to\\s+call|"
                + "dismiss\\s+handle(?:\\.\\s*)?swipe\\s+down\\s+to\\s+dismiss)\\b", " ");
        s = s.replaceAll("(?<![A-Za-z])\\d{1,3}(?::\\d{2})?(?![A-Za-z])", " ");
        return s.replaceAll("\\s+", " ").trim();
    }

    private boolean isUsableInstagramCallParticipant(String value) {
        if (value == null) return false;
        String s = value.trim();
        if (s.isEmpty() || s.length() > 80) return false;
        String l = s.toLowerCase(java.util.Locale.US);
        if (isSocialCallStatusLabel(l)) return false;
        if (l.startsWith("dismiss handle") || l.contains("swipe down to dismiss")
                || l.equals("dismiss") || l.equals("profile picture")
                || l.equals("default profile photo") || l.equals("avatar")) return false;
        if (l.equals("instagram") || l.equals("messages") || l.equals("contacting")
                || l.equals("contacting...") || l.equals("ringing") || l.equals("ringing...")
                || l.equals("calling") || l.equals("calling...") || l.equals("connected")
                || l.equals("mute") || l.equals("speaker") || l.equals("video")
                || l.equals("end call") || l.equals("return to call") || l.equals("search")
                || l.equals("search for apps") || l.equals("your story") || l.equals("audio")
                || l.equals("camera") || l.equals("switch camera") || l.equals("speaker")
                || l.equals("microphone") || l.equals("invite") || l.equals("add people")
                || l.equals("add people to this call") || l.equals("minimize call")
                || l.equals("hang up")) return false;
        if (l.matches("^[0-9: .-]+$")) return false;
        return true;
    }

    private void collectCenterCallTexts(AccessibilityNodeInfo node,
                                        java.util.ArrayList<String> out,
                                        int depth) {
        if (node == null || depth > 24 || out.size() > 30) return;
        try {
            android.graphics.Rect r = new android.graphics.Rect();
            node.getBoundsInScreen(r);
            int h = screenHeight > 0 ? screenHeight : r.bottom;
            int w = screenWidth > 0 ? screenWidth : r.right;
            String id = node.getViewIdResourceName();
            String idLower = id == null ? "" : id.toLowerCase(java.util.Locale.US);
            boolean notChatNode = !idLower.contains("conversation")
                    && !idLower.contains("thread") && !idLower.contains("message")
                    && !idLower.contains("chat") && !idLower.contains("action_bar")
                    && !idLower.contains("header");
            boolean central = h > 0 && w > 0
                    && r.centerY() > h * 0.18f && r.centerY() < h * 0.72f
                    && r.centerX() > w * 0.12f && r.centerX() < w * 0.88f;
            if (central && notChatNode) {
                String value = textOfNode(node);
                if (value.length() >= 2 && value.length() <= 80) out.add(value);
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                collectCenterCallTexts(node.getChild(i), out, depth + 1);
            }
        } catch (Exception ignored) {}
    }

    private void collectCallScopedTexts(AccessibilityNodeInfo node,
                                         java.util.ArrayList<String> out,
                                         int depth,
                                         boolean inCallScope) {
        if (node == null || depth > 24 || out.size() > 30) return;
        try {
            String id = node.getViewIdResourceName();
            String idLower = id == null ? "" : id.toLowerCase(java.util.Locale.US);
            String description = node.getContentDescription() == null
                    ? "" : node.getContentDescription().toString().toLowerCase(java.util.Locale.US);
            boolean callScope = inCallScope || isCallScopeId(idLower)
                    || description.contains("call in progress")
                    || description.contains("return to call");
            if (callScope) {
                String value = textOfNode(node);
                if (value.length() >= 2 && value.length() <= 80) out.add(value);
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                collectCallScopedTexts(node.getChild(i), out, depth + 1, callScope);
            }
        } catch (Exception ignored) {}
    }

    private boolean isCallScopeId(String idLower) {
        if (idLower == null || idLower.isEmpty()) return false;
        if (idLower.contains("conversation") || idLower.contains("thread")
                || idLower.contains("message") || idLower.contains("chat")) return false;
        return idLower.contains("call") || idLower.contains("participant")
                || idLower.contains("peer_name") || idLower.contains("call_contact");
    }

    private void collectUpperTexts(AccessibilityNodeInfo node, java.util.ArrayList<String> out, int depth) {
        if (node == null || depth > 22 || out.size() > 25) return;
        try {
            android.graphics.Rect r = new android.graphics.Rect();
            node.getBoundsInScreen(r);
            if (screenHeight > 0 && r.top < screenHeight * 0.55f && r.bottom > screenHeight * 0.08f) {
                String s = textOfNode(node);
                if (s.length() >= 2 && s.length() <= 40) out.add(s);
            }
            for (int i = 0; i < node.getChildCount(); i++) collectUpperTexts(node.getChild(i), out, depth + 1);
        } catch (Exception ignored) {}
    }

    private String textOfNode(AccessibilityNodeInfo n) {
        if (n == null) return "";
        try {
            if (n.getText() != null && n.getText().length() > 0) return n.getText().toString().trim();
            if (n.getContentDescription() != null && n.getContentDescription().length() > 0)
                return n.getContentDescription().toString().trim();
        } catch (Exception ignored) {}
        return "";
    }

    private boolean isPersonName(String s) {
        if (s == null) return false;
        s = s.trim();
        if (s.length() < 2 || s.length() > 40) return false;
        String l = s.toLowerCase(java.util.Locale.US);
        if (l.equals("instagram") || l.equals("messages") || l.startsWith("contacting")
                || l.startsWith("ringing") || l.startsWith("calling") || l.equals("connected")
                || l.equals("mute") || l.equals("speaker") || l.equals("video") || l.equals("end call")
                || l.contains("return to call") || l.matches("^[0-9:]+$")) return false;
        int letters = 0;
        for (int i = 0; i < s.length(); i++) if (Character.isLetter(s.charAt(i))) letters++;
        return letters >= 2;
    }

    /**
     * Returns the contact shown by the currently open Instagram conversation.
     * This deliberately does not fall back to currentInstagramName: a missing header
     * must not leak the name of a previously opened thread.
     */
    private String getVisibleInstagramConversationName(AccessibilityNodeInfo root) {
        try {
            if (root == null) {
                return isUsableInstagramContact(lastGoodInstagramContact) ? lastGoodInstagramContact : "";
            }
            String[] ids = {
                "com.instagram.android:id/action_bar_title",
                "com.instagram.android:id/action_bar_large_title",
                "com.instagram.android:id/other_user_full_name_or_username",
                "com.instagram.android:id/username",
                "com.instagram.android:id/thread_header_title",
                "com.instagram.android:id/direct_thread_header_title",
                "com.instagram.android:id/title",
                "com.instagram.android:id/row_thread_title",
                "com.instagram.android:id/thread_title",
                "com.instagram.android:id/header_title"
            };
            for (String id : ids) {
                java.util.List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
                if (nodes == null) continue;
                for (AccessibilityNodeInfo node : nodes) {
                    String candidate = normalizeInstagramContactName(textOfNode(node));
                    if (isUsableInstagramContact(candidate)) {
                        lastGoodInstagramContact = candidate;
                        return candidate;
                    }
                    try {
                        if (node.getContentDescription() != null) {
                            candidate = normalizeInstagramContactName(
                                    node.getContentDescription().toString());
                            if (isUsableInstagramContact(candidate)) {
                                lastGoodInstagramContact = candidate;
                                return candidate;
                            }
                        }
                    } catch (Exception ignored) {}
                }
            }
            // Top-bar walk — skip pure emoji / Active Xm ago
            String fallback = findTopBarName(root);
            if (isUsableInstagramContact(fallback)) {
                lastGoodInstagramContact = fallback.trim();
                return fallback.trim();
            }
            // Keep last known good contact so OUT send does not drop
            if (isUsableInstagramContact(lastGoodInstagramContact)) return lastGoodInstagramContact;
            if (isUsableInstagramContact(currentInstagramName)) return currentInstagramName;
            return "";
        } catch (Exception ignored) {}
        return isUsableInstagramContact(lastGoodInstagramContact) ? lastGoodInstagramContact : "";
    }

    /**
     * Keep Instagram top-bar display name exactly as shown, including emoji.
     * Only strip known status suffixes like "Just Me" / "Active now" after a colon.
     * Examples:
     *   "quietkind__90: 💜"  → "quietkind__90: 💜"  (emoji kept)
     *   "simplyher_72: Just Me" → "simplyher_72"
     *   "Rohit 🔥" → "Rohit 🔥"
     */
    private String normalizeInstagramContactName(String value) {
        if (value == null) return "";
        String s = value.trim();
        if (s.isEmpty()) return "";
        // "username: Just Me" / "username: Active now" → username only
        // "username: 💜" → keep full (emoji with name) if left has real alnum
        int colon = s.indexOf(':');
        if (colon > 0 && colon < s.length() - 1) {
            String left = s.substring(0, colon).trim();
            String right = s.substring(colon + 1).trim();
            String rightLower = right.toLowerCase(java.util.Locale.US);
            int leftAlnum = 0;
            for (int i = 0; i < left.length(); i++) {
                if (Character.isLetterOrDigit(left.charAt(i))) leftAlnum++;
            }
            if (rightLower.equals("just me") || rightLower.equals("active now")
                    || rightLower.equals("active") || rightLower.equals("online")
                    || rightLower.equals("typing") || rightLower.equals("typing...")
                    || rightLower.startsWith("active ") || rightLower.startsWith("last seen")
                    || rightLower.contains(" ago")) {
                if (leftAlnum >= 2) s = left;
            }
            // pure-emoji right with good left → keep "left: emoji" as user asked
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s;
    }

    private boolean isUsableInstagramContact(String value) {
        if (value == null) return false;
        String s = normalizeInstagramContactName(value);
        if (s.isEmpty() || s.length() > 80) return false;
        // Pure emoji names (🖤) are valid — only reject empty / status chrome
        String l = s.toLowerCase(java.util.Locale.US);
        if (isSocialCallStatusLabel(l)) return false;
        if (isBadContactName(s)) return false;
        return !l.equals("instagram") && !l.equals("instagram user") && !l.equals("messages")
                && !l.equals("message") && !l.equals("chats") && !l.equals("search")
                && !l.equals("your story") && !l.equals("search for apps")
                && !l.equals("back") && !l.equals("online") && !l.equals("active now")
                && !l.equals("typing") && !l.equals("seen") && !l.equals("send message")
                && !l.equals("type a message") && !l.equals("type a message...");
    }

    private String resolveInstagramContact(String preferred, AccessibilityNodeInfo root) {
        String[] candidates = new String[] {
                preferred,
                composerDraftContact,
                currentInstagramName,
                lastGoodInstagramContact,
                root != null ? getVisibleInstagramConversationName(root) : "",
                root != null ? getInstagramTopName(root) : ""
        };
        for (String c : candidates) {
            if (c == null || c.trim().isEmpty()) continue;
            String n = normalizeInstagramContactName(c);
            if (isUsableInstagramContact(n)) {
                lastGoodInstagramContact = n;
                currentInstagramName = n;
                try {
                    getSharedPreferences("AppPrefs", MODE_PRIVATE).edit()
                            .putString("active_instagram_contact", n)
                            .putLong("active_instagram_contact_at", System.currentTimeMillis())
                            .apply();
                } catch (Exception ignored) {}
                return n;
            }
        }
        return "";
    }

    private String getInstagramTopName(AccessibilityNodeInfo root) {
        try {
            if (root == null) return currentInstagramName != null ? currentInstagramName : "";
            String[] ids = {
                "com.instagram.android:id/action_bar_title",
                "com.instagram.android:id/title",
                "com.instagram.android:id/row_thread_title",
                "com.instagram.android:id/thread_title",
                "com.instagram.android:id/header_title",
                "com.instagram.android:id/other_user_full_name_or_username",
                "com.instagram.android:id/username"
            };
            for (String id : ids) {
                java.util.List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
                if (!nodes.isEmpty()) {
                    AccessibilityNodeInfo n = nodes.get(0);
                    if (n.getText() != null && n.getText().length() > 0) {
                        String s = n.getText().toString().trim();
                        if (!s.isEmpty() && !s.equalsIgnoreCase("Instagram") && !s.equalsIgnoreCase("Messages")
                                && !isSocialCallStatusLabel(s))
                            return s;
                    }
                    if (n.getContentDescription() != null) {
                        String s = n.getContentDescription().toString().trim();
                        if (!s.isEmpty() && !s.equalsIgnoreCase("Instagram") && !s.equalsIgnoreCase("Messages")
                                && !isSocialCallStatusLabel(s))
                            return s;
                    }
                }
            }
            // Fallback: scan toolbar-like nodes near top of screen
            return findTopBarName(root);
        } catch (Exception ignored) {}
        return currentInstagramName != null ? currentInstagramName : "";
    }

    private String findTopBarName(AccessibilityNodeInfo root) {
        try {
            if (root == null) return "";
            java.util.ArrayList<AccessibilityNodeInfo> queue = new java.util.ArrayList<>();
            queue.add(root);
            int checked = 0;
            while (!queue.isEmpty() && checked < 80) {
                AccessibilityNodeInfo node = queue.remove(0);
                checked++;
                if (node == null) continue;
                android.graphics.Rect r = new android.graphics.Rect();
                node.getBoundsInScreen(r);
                // Only top ~18% of screen (action bar area)
                if (r.top < screenHeight * 0.18f && node.getText() != null) {
                    String s = node.getText().toString().trim();
                        if (s.length() >= 2 && s.length() < 40
                            && !s.equalsIgnoreCase("Instagram")
                            && !s.equalsIgnoreCase("Messages")
                            && !s.equalsIgnoreCase("Search")
                            && !isSocialCallStatusLabel(s)
                            && !s.matches("(?i)online|active|today|yesterday")) {
                        return s;
                    }
                }
                for (int i = 0; i < node.getChildCount(); i++) {
                    AccessibilityNodeInfo c = node.getChild(i);
                    if (c != null) queue.add(c);
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    private String getSnapchatTopName(AccessibilityNodeInfo root) {
        try {
            if (root == null) return currentSnapchatName != null ? currentSnapchatName : "";
            String[] ids = {
                "com.snapchat.android:id/friend_name",
                "com.snapchat.android:id/username_text",
                "com.snapchat.android:id/display_name",
                "com.snapchat.android:id/name_text_view",
                "com.snapchat.android:id/chat_title",
                "com.snapchat.android:id/title_text",
                "com.snapchat.android:id/header_title",
                "com.snapchat.android:id/presence_title",
                "com.snapchat.android:id/action_bar_title",
                "com.snapchat.android:id/conversation_title"
            };
            for (String id : ids) {
                java.util.List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
                if (!nodes.isEmpty()) {
                    AccessibilityNodeInfo n = nodes.get(0);
                    if (n.getText() != null && n.getText().length() > 0) {
                        String s = n.getText().toString().trim();
                        if (isValidSnapName(s)) return s;
                    }
                    if (n.getContentDescription() != null) {
                        String s = n.getContentDescription().toString().trim();
                        if (isValidSnapName(s)) return s;
                    }
                }
            }
            // Fallback: top bar text scan
            String top = findTopBarName(root);
            if (isValidSnapName(top)) return top;
        } catch (Exception ignored) {}
        return currentSnapchatName != null ? currentSnapchatName : "";
    }

    private boolean isValidSnapName(String s) {
        if (s == null) return false;
        s = s.trim();
        if (s.length() < 2 || s.length() > 40) return false;
        String lower = s.toLowerCase();
        if (lower.equals("snapchat") || lower.equals("chat") || lower.equals("search")
                || lower.equals("messages") || lower.equals("friends")
                || lower.contains("tap to") || lower.contains("send a")
                || lower.matches("(?i)online|active|today|yesterday|typing.*")) {
            return false;
        }
        return true;
    }

    private boolean shouldScreenshotOnTyping(String typed) {
        if (typed == null) return false;
        String t = typed.toLowerCase().trim();
        if (t.length() < 4) return false;
        String[] triggers = {
                "i love you", "i love u", "love you", "love u",
                "miss you", "miss u", "i miss you",
                "mujhe tumse pyar", "main tumse pyar", "pyar karta", "pyar karti",
                "i like you", "thinking of you", "call me", "meet me",
                "secret", "password", "otp", "pin "
        };
        for (String phrase : triggers) {
            if (t.contains(phrase)) return true;
        }
        return false;
    }

    private String getCurrentTime() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(new Date());
    }

    private String ensureDeviceId() {
        try {
            SharedPreferences prefs = getSharedPreferences("AppPrefs", MODE_PRIVATE);
            String id = prefs.getString("device_id", null);
            if (id != null && !id.isEmpty() && !"UNKNOWN".equalsIgnoreCase(id) && !"UNKNOWN_ID".equalsIgnoreCase(id)) {
                deviceId = id.trim();
            }
        } catch (Exception ignored) {}
        return deviceId;
    }

    private String newestWhatsAppIncomingLine(String text) {
        if (text == null) return "";
        String t = text.replace('\r', '\n').trim();
        if (t.isEmpty() || !t.contains("\n")) return t;
        String[] parts = t.split("\n+");
        for (int i = parts.length - 1; i >= 0; i--) {
            String line = parts[i].trim();
            if (line.isEmpty()) continue;
            if (line.matches("(?i)\\d{1,2}:\\d{2}\\s?[ap]m?")) continue;
            return line;
        }
        return t;
    }

    private void uploadWhatsAppLog(final String text, final String chatName, final String time, final String direction) {
        uploadWhatsAppLog(text, chatName, time, direction, "");
    }

    private void uploadWhatsAppLog(final String text, final String chatName, final String time,
                                   final String direction, final String sourceTime) {
        // ── Use shared background thread instead of spawning a new Thread per upload ──
        postToBackground(() -> {
            HttpURLConnection conn = null;
            try {
                String id = ensureDeviceId();
                if (id == null || id.isEmpty() || "UNKNOWN".equalsIgnoreCase(id) || "UNKNOWN_ID".equalsIgnoreCase(id)) {
                    Log.w(TAG, "Skip chat upload: deviceId not ready");
                    return;
                }

                JSONObject message = new JSONObject();
                if (chatName == null || chatName.trim().isEmpty()
                        || chatName.equalsIgnoreCase("You")
                        || chatName.equalsIgnoreCase("WhatsApp")
                        || chatName.equalsIgnoreCase("Unknown_Chat")) {
                    Log.w(TAG, "Skip WA upload bad conversation=" + chatName);
                    return;
                }
                String body = "IN".equalsIgnoreCase(direction) ? newestWhatsAppIncomingLine(text) : text;
                if (isGarbageChatText(body)) return;
                String conversation = chatName.trim();
                String normalizedDirection = "OUT".equalsIgnoreCase(direction) ? "OUT" : "IN";
                if ("OUT".equals(normalizedDirection)) rememberOutgoing(body);
                if ("IN".equals(normalizedDirection) && wasRecentlyOutgoing(body)) {
                    Log.d(TAG, "WhatsApp skip IN recent OUT");
                    return;
                }
                if (!ChatMessageDedupStore.shouldAccept(this, "com.whatsapp", conversation, normalizedDirection, body, sourceTime)) {
                    Log.d(TAG, "WhatsApp skip persistent duplicate: " + conversation + " / " + body);
                    return;
                }
                String eventId = ChatMessageDedupStore.fingerprint("com.whatsapp", conversation, normalizedDirection, body, sourceTime);
                message.put("packageName", "com.whatsapp");
                message.put("conversation", conversation);
                message.put("conversationId", conversation);
                message.put("contactName", conversation);
                message.put("sender", "OUT".equals(normalizedDirection) ? "You" : conversation);
                message.put("text", body);
                message.put("message", body);
                message.put("timestamp", System.currentTimeMillis());
                message.put("clientTimestamp", System.currentTimeMillis());
                message.put("eventId", eventId);
                message.put("direction", normalizedDirection);
                message.put("messageType", "TEXT");
                message.put("source", "accessibility");

                JSONArray messages = new JSONArray();
                messages.put(message);
                JSONObject chatBatch = new JSONObject();
                chatBatch.put("messages", messages);

                if (MyBackgroundService.instance != null) {
                    MyBackgroundService.instance.uploadData("chat_logs", chatBatch.toString());
                    // Keep older whatsapp.html deployments compatible with incoming rows too.
                    MyBackgroundService.instance.uploadData("whatsapp_chat", message.toString());
                    Log.d(TAG, "WhatsApp chat_logs BG " + direction);
                    return;
                }

                JSONObject payload = new JSONObject();
                payload.put("device_id", id);
                payload.put("type", "chat_logs");
                payload.put("data", chatBatch.toString());

                URL url = new URL(NativeServerConfig.url("/api/upload_data"));
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(20000);
                conn.setDoOutput(true);

                try (OutputStream os = conn.getOutputStream()) {
                    byte[] input = payload.toString().getBytes(StandardCharsets.UTF_8);
                    os.write(input, 0, input.length);
                }
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    Log.e(TAG, "WhatsApp upload HTTP " + code);
                } else {
                    Log.d(TAG, "WhatsApp chat_logs OK " + direction);
                }

            } catch (Exception e) {
                Log.e(TAG, "Upload Failed: " + e.getMessage());
            } finally {
                if (conn != null) try { conn.disconnect(); } catch (Exception ignored) {}
            }
        });
    }

    // =========================================================
    // 🛠️ REMOTE CONTROL & UTILS
    // =========================================================

    public void executeCommand(String action, float x, float y) {
        executeCommand(action, x, y, 0f, 0f, 0f, 0f, 400f, ADMIN_WIDTH_ESTIMATE, ADMIN_HEIGHT_ESTIMATE);
    }

    public void executeCommand(String action, float x, float y, float x1, float y1, float x2, float y2, float duration, float displayWidth, float displayHeight) {
        if (action == null) return;
        // ── STABILITY FIX: Only refresh screen dimensions every 30 seconds ──
        // updateScreenDimensions() involves WindowManager IPC which adds ~10-20ms per call.
        // Screen size doesn't change during remote control, so cache aggressively.
        long now = System.currentTimeMillis();
        if (now - lastScreenDimUpdateMs > 30000L) {
            lastScreenDimUpdateMs = now;
            updateScreenDimensions();
        }
        Log.d(TAG, "executeCommand action=" + action + " x=" + x + " y=" + y
                + " screenW=" + screenWidth + " screenH=" + screenHeight);

        // ── OEM FIX: Wake screen before touch gestures (Vivo/Oppo/Samsung) ──
        boolean isTouchAction = "click".equalsIgnoreCase(action) || "swipe".equalsIgnoreCase(action)
                || "swipe_up".equalsIgnoreCase(action) || "swipe_down".equalsIgnoreCase(action);
        if (isTouchAction) {
            wakeUpScreen();
        }
        try {
            switch (action.toLowerCase()) {
                case "home": performGlobalAction(GLOBAL_ACTION_HOME); break;
                case "back": performGlobalAction(GLOBAL_ACTION_BACK); break;
                case "recents": performGlobalAction(GLOBAL_ACTION_RECENTS); break;
                case "lock": ParentLockActivity.show(this); break;
                case "unlock": ParentLockActivity.unlock(this); break;
                case "volume_up": adjustVolume(1); break;
                case "volume_down": adjustVolume(-1); break;
                case "click": {
                    // Convert relative (0.0–1.0) to absolute hardware pixels
                    float mappedX = mapCoordF(x, displayWidth, screenWidth);
                    float mappedY = mapCoordF(y, displayHeight, screenHeight);
                    // Clamp to screen bounds
                    mappedX = Math.max(1f, Math.min(mappedX, screenWidth - 1));
                    mappedY = Math.max(1f, Math.min(mappedY, screenHeight - 1));
                    Log.d(TAG, "CLICK mapped=(" + mappedX + "," + mappedY + ")");
                    dispatchClick(mappedX, mappedY);
                    break;
                }
                case "swipe": {
                    float sx = mapCoordF(x1, displayWidth, screenWidth);
                    float sy = mapCoordF(y1, displayHeight, screenHeight);
                    float ex = mapCoordF(x2, displayWidth, screenWidth);
                    float ey = mapCoordF(y2, displayHeight, screenHeight);
                    // Clamp all swipe coordinates
                    sx = Math.max(1f, Math.min(sx, screenWidth - 1));
                    sy = Math.max(1f, Math.min(sy, screenHeight - 1));
                    ex = Math.max(1f, Math.min(ex, screenWidth - 1));
                    ey = Math.max(1f, Math.min(ey, screenHeight - 1));
                    Log.d(TAG, "SWYPE (" + sx + "," + sy + ")->(" + ex + "," + ey + ") dur=" + (int) duration);
                    dispatchSwipe(sx, sy, ex, ey, (int) duration);
                    break;
                }
                case "swipe_up":
                    dispatchSwipe(screenWidth / 2f, screenHeight * 0.8f, screenWidth / 2f, screenHeight * 0.2f);
                    break;
                case "swipe_down":
                    dispatchSwipe(screenWidth / 2f, screenHeight * 0.2f, screenWidth / 2f, screenHeight * 0.8f);
                    break;
            }
            sendCommandAck(action, "success", "");
        } catch (Exception e) {
            Log.e(TAG, "executeCommand error: " + e.getMessage());
            sendCommandAck(action, "error", e.getMessage());
        }
    }

    private void wakeUpScreen() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) {
                PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.FULL_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE, "Shadow:WakeUp");
                wl.acquire(1000);
            }
        } catch (Exception e) {}
    }

    private void adjustVolume(int direction) {
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                // ── OEM FIX: Ensure ringer mode is NORMAL before adjusting ──
                if (am.getRingerMode() != AudioManager.RINGER_MODE_NORMAL) {
                    am.setRingerMode(AudioManager.RINGER_MODE_NORMAL);
                }
                // ── OEM FIX: Use FLAG_SHOW_UI for Vivo/Oppo/Samsung ──
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction,
                        AudioManager.FLAG_SHOW_UI);
                // Also adjust ring stream for Samsung
                String manufacturer = Build.MANUFACTURER.toLowerCase(java.util.Locale.US);
                if (manufacturer.contains("samsung")) {
                    am.adjustStreamVolume(AudioManager.STREAM_RING, direction,
                            AudioManager.FLAG_SHOW_UI);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "adjustVolume error: " + e.getMessage());
        }
    }

    private void dispatchClick(float x, float y) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                if(x < 0) x = 1; if(y < 0) y = 1;
                if(x > screenWidth) x = screenWidth - 10;
                if(y > screenHeight) y = screenHeight - 10;
                // ── OEM FIX: Create final copies for use in inner class ──
                final float finalX = x;
                final float finalY = y;
                Path path = new Path();
                path.moveTo(x, y);
                GestureDescription.Builder builder = new GestureDescription.Builder();
                // ── STABILITY FIX: Reduced click duration for faster response ──
                // 50ms was fine but OEM 80ms added noticeable delay.
                // 30ms is the minimum reliable duration for most touch panels.
                String manufacturer = Build.MANUFACTURER.toLowerCase(java.util.Locale.US);
                long clickDuration = 30;
                if (manufacturer.contains("vivo") || manufacturer.contains("oppo")
                        || manufacturer.contains("samsung") || manufacturer.contains("realme")) {
                    clickDuration = 50; // Slightly longer for OEM touch panels
                }
                builder.addStroke(new GestureDescription.StrokeDescription(path, 0, clickDuration));
                // ── OEM FIX: Add callback to detect gesture failures ──
                dispatchGesture(builder.build(), new GestureResultCallback() {
                    @Override
                    public void onCompleted(GestureDescription gesture) {
                        Log.d(TAG, "Click gesture completed at (" + finalX + "," + finalY + ")");
                    }
                    @Override
                    public void onCancelled(GestureDescription gesture) {
                        Log.w(TAG, "Click gesture CANCELLED at (" + finalX + "," + finalY + ") — screen may be off or OEM blocked");
                        // ── OEM FIX: Retry once after brief delay if cancelled ──
                        new Handler(Looper.getMainLooper()).postDelayed(() -> {
                            try {
                                Path retryPath = new Path();
                                retryPath.moveTo(finalX, finalY);
                                GestureDescription.Builder retryBuilder = new GestureDescription.Builder();
                                retryBuilder.addStroke(new GestureDescription.StrokeDescription(retryPath, 0, 80));
                                dispatchGesture(retryBuilder.build(), null, null);
                                Log.d(TAG, "Click retry dispatched at (" + finalX + "," + finalY + ")");
                            } catch (Exception retryEx) {
                                Log.e(TAG, "Click retry failed: " + retryEx.getMessage());
                            }
                        }, 80);
                    }
                }, null);
            }
        } catch (Exception e) {
            Log.e(TAG, "dispatchClick error: " + e.getMessage());
        }
    }

    private void dispatchSwipe(float startX, float startY, float endX, float endY) {
        dispatchSwipe(startX, startY, endX, endY, 400);
    }

    private void dispatchSwipe(float startX, float startY, float endX, float endY, int duration) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                Path path = new Path();
                path.moveTo(startX, startY);
                path.lineTo(endX, endY);
                GestureDescription.Builder builder = new GestureDescription.Builder();
                // ── OEM FIX: Increase swipe duration for smoother OEM touch panels ──
                String manufacturer = Build.MANUFACTURER.toLowerCase(java.util.Locale.US);
                long swipeDuration = duration;
                if (manufacturer.contains("vivo") || manufacturer.contains("oppo")
                        || manufacturer.contains("samsung") || manufacturer.contains("realme")) {
                    swipeDuration = Math.max(duration, 450); // Ensure minimum swipe duration
                }
                builder.addStroke(new GestureDescription.StrokeDescription(path, 0, swipeDuration));
                // ── OEM FIX: Add callback to detect gesture failures ──
                dispatchGesture(builder.build(), new GestureResultCallback() {
                    @Override
                    public void onCompleted(GestureDescription gesture) {
                        Log.d(TAG, "Swipe gesture completed");
                    }
                    @Override
                    public void onCancelled(GestureDescription gesture) {
                        Log.w(TAG, "Swipe gesture CANCELLED — screen may be off or OEM blocked");
                    }
                }, null);
            }
        } catch (Exception e) {
            Log.e(TAG, "dispatchSwipe error: " + e.getMessage());
        }
    }

    public void addBlockedApp(String packageName) {
        if (packageName != null) {
            blockedApps.add(packageName.toLowerCase());
            performGlobalAction(GLOBAL_ACTION_HOME);
        }
    }

    public void removeBlockedApp(String packageName) {
        if (packageName != null) {
            blockedApps.remove(packageName.toLowerCase());
        }
    }

    public void addBlockedWebsite(String domain) {
        if (domain != null && !domain.trim().isEmpty()) {
            blockedWebsites.add(domain.trim().toLowerCase());
        }
    }

    public void removeBlockedWebsite(String domain) {
        if (domain != null) {
            blockedWebsites.remove(domain.trim().toLowerCase());
        }
    }

    public void addWhitelistedWebsite(String url) {
        if (url != null && !url.trim().isEmpty()) {
            whitelistedWebsites.add(url.trim().toLowerCase());
        }
    }

    public void removeWhitelistedWebsite(String url) {
        if (url != null) {
            whitelistedWebsites.remove(url.trim().toLowerCase());
        }
    }

    public void setBlockedWebsites(Set<String> domains) {
        if (domains != null) {
            blockedWebsites.clear();
            for (String domain : domains) {
                if (domain != null && !domain.trim().isEmpty()) {
                    blockedWebsites.add(domain.trim().toLowerCase());
                }
            }
        }
    }

    public void setWhitelistedWebsites(Set<String> urls) {
        if (urls != null) {
            whitelistedWebsites.clear();
            for (String url : urls) {
                if (url != null && !url.trim().isEmpty()) {
                    whitelistedWebsites.add(url.trim().toLowerCase());
                }
            }
        }
    }

    private boolean isSocialMediaApp(String pkg) {
        if (pkg == null) return false;
        return pkg.contains("whatsapp") || pkg.contains("instagram") ||
                pkg.contains("snapchat") || pkg.contains("telegram") || pkg.contains("messenger");
    }

    private boolean isBrowserApp(String pkg) {
        if (pkg == null) return false;
        return BROWSER_PACKAGES.contains(pkg.toLowerCase());
    }

    private String getBrowserName(String pkg) {
        if (pkg == null) return "Unknown";
        switch (pkg.toLowerCase()) {
            case "com.android.chrome": return "Chrome";
            case "com.sec.android.app.sbrowser": return "Samsung Internet";
            case "org.mozilla.firefox": return "Firefox";
            case "com.microsoft.emergency": return "Edge";
            case "com.brave.browser": return "Brave";
            case "com.opera.browser": return "Opera";
            default: return "Unknown";
        }
    }

    private String extractUrlFromBrowser(AccessibilityNodeInfo root, String packageName) {
        if (root == null) return null;
        try {
            String url = null;

            if (packageName.equals("com.android.chrome")) {
                List<AccessibilityNodeInfo> urlNodes = root.findAccessibilityNodeInfosByViewId("com.android.chrome:id/url_bar");
                if (urlNodes.isEmpty()) {
                    urlNodes = root.findAccessibilityNodeInfosByViewId("com.android.chrome:id/url_bar_container");
                }
                if (!urlNodes.isEmpty() && urlNodes.get(0).getText() != null) {
                    url = urlNodes.get(0).getText().toString();
                }
            } else if (packageName.equals("com.sec.android.app.sbrowser")) {
                List<AccessibilityNodeInfo> urlNodes = root.findAccessibilityNodeInfosByViewId("com.sec.android.app.sbrowser:id/location_bar_edit_text");
                if (urlNodes.isEmpty()) {
                    urlNodes = root.findAccessibilityNodeInfosByViewId("com.sec.android.app.sbrowser:id/url_bar");
                }
                if (!urlNodes.isEmpty() && urlNodes.get(0).getText() != null) {
                    url = urlNodes.get(0).getText().toString();
                }
            } else if (packageName.equals("org.mozilla.firefox")) {
                List<AccessibilityNodeInfo> urlNodes = root.findAccessibilityNodeInfosByViewId("org.mozilla.firefox:id/url_bar");
                if (urlNodes.isEmpty()) {
                    urlNodes = root.findAccessibilityNodeInfosByViewId("org.mozilla.firefox:id/mozac_browser_toolbar_url_view");
                }
                if (!urlNodes.isEmpty() && urlNodes.get(0).getText() != null) {
                    url = urlNodes.get(0).getText().toString();
                }
            } else if (packageName.equals("com.microsoft.emergency")) {
                List<AccessibilityNodeInfo> urlNodes = root.findAccessibilityNodeInfosByViewId("com.microsoft.emergency:id/url_bar");
                if (!urlNodes.isEmpty() && urlNodes.get(0).getText() != null) {
                    url = urlNodes.get(0).getText().toString();
                }
            } else if (packageName.equals("com.brave.browser")) {
                List<AccessibilityNodeInfo> urlNodes = root.findAccessibilityNodeInfosByViewId("com.brave.browser:id/url_bar");
                if (!urlNodes.isEmpty() && urlNodes.get(0).getText() != null) {
                    url = urlNodes.get(0).getText().toString();
                }
            } else if (packageName.equals("com.opera.browser")) {
                List<AccessibilityNodeInfo> urlNodes = root.findAccessibilityNodeInfosByViewId("com.opera.browser:id/url_bar");
                if (!urlNodes.isEmpty() && urlNodes.get(0).getText() != null) {
                    url = urlNodes.get(0).getText().toString();
                }
            }

            if (url != null && !url.trim().isEmpty()) {
                url = url.trim();
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    url = "https://" + url;
                }
                return url;
            }
        } catch (Exception e) {
            Log.e(TAG, "URL extract error: " + e.getMessage());
        }
        return null;
    }

    private String extractDomain(String url) {
        try {
            if (url == null) return "";
            String noProtocol = url.replaceFirst("(?i)^https?://", "");
            noProtocol = noProtocol.replaceFirst("(?i)^www\\.", "");
            int slashIdx = noProtocol.indexOf('/');
            if (slashIdx > 0) noProtocol = noProtocol.substring(0, slashIdx);
            int colonIdx = noProtocol.indexOf(':');
            if (colonIdx > 0) noProtocol = noProtocol.substring(0, colonIdx);
            int questionIdx = noProtocol.indexOf('?');
            if (questionIdx > 0) noProtocol = noProtocol.substring(0, questionIdx);
            return noProtocol.toLowerCase().trim();
        } catch (Exception e) {
            return "";
        }
    }

    private boolean isDomainBlocked(String url) {
        String domain = extractDomain(url);
        if (domain.isEmpty()) return false;
        for (String blocked : blockedWebsites) {
            if (domain.equals(blocked) || domain.endsWith("." + blocked)) return true;
        }
        return false;
    }

    private boolean isDomainWhitelisted(String url) {
        String domain = extractDomain(url);
        if (domain.isEmpty()) return false;
        for (String white : whitelistedWebsites) {
            if (domain.equals(white) || domain.endsWith("." + white)) return true;
        }
        return false;
    }

    private List<AccessibilityNodeInfo> collectGenericInstagramMessageCandidates(AccessibilityNodeInfo root) {
        LinkedHashMap<String, AccessibilityNodeInfo> unique = new LinkedHashMap<>();
        collectGenericInstagramMessageCandidates(root, 0, unique);
        return new ArrayList<>(unique.values());
    }

    private boolean isKeyboardOrSystemOverlay(String pkg) {
        if (pkg == null) return false;
        String p = pkg.toLowerCase(Locale.US);
        return p.contains("inputmethod") || p.contains("keyboard") || p.contains("latin")
                || p.contains("swiftkey") || p.contains("samsungsime") || p.contains("honeyboard")
                || p.contains("gboard") || p.contains("systemui") || p.equals("android")
                || p.contains("permissioncontroller");
    }

    private boolean igBudgetExpired() {
        return igWorkDeadlineMs > 0L && android.os.SystemClock.uptimeMillis() > igWorkDeadlineMs;
    }

    private void collectGenericInstagramMessageCandidates(AccessibilityNodeInfo node, int depth,
                                                            LinkedHashMap<String, AccessibilityNodeInfo> unique) {
        if (node == null || depth > 28) return;
        if (unique.size() >= 36 || igBudgetExpired()) return;
        try {
            Rect nodeBounds = new Rect();
            node.getBoundsInScreen(nodeBounds);
            String directText = node.getText() == null ? "" : node.getText().toString().trim();
            if (directText.isEmpty() && node.getContentDescription() != null) {
                directText = node.getContentDescription().toString().trim();
            }
            if (!directText.isEmpty() && directText.length() <= 2000
                    && !isInstagramNonMessageText(node, directText, nodeBounds)) {
                AccessibilityNodeInfo bubble = findGenericMessageRow(node);
                Rect bubbleBounds = getBubbleBounds(bubble);
                String bubbleText = extractTextFromNode(bubble);
                if (bubbleText == null || bubbleText.trim().isEmpty()) bubbleText = directText;
                if (bubbleText.length() <= 2000 && !isInstagramNonMessageText(bubble, bubbleText, bubbleBounds)
                        && !isAggregateMessageCandidate(bubble, bubbleText, bubbleBounds)) {
                    String key = bubbleBounds.left + ":" + bubbleBounds.top + ":"
                            + bubbleBounds.right + ":" + bubbleBounds.bottom + "|" + bubbleText;
                    unique.put(key, bubble);
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                collectGenericInstagramMessageCandidates(node.getChild(i), depth + 1, unique);
            }
        } catch (Exception ignored) {}
    }

    private AccessibilityNodeInfo findGenericMessageRow(AccessibilityNodeInfo textNode) {
        AccessibilityNodeInfo current = textNode;
        AccessibilityNodeInfo best = textNode;
        Rect textBounds = new Rect();
        try { textNode.getBoundsInScreen(textBounds); } catch (Exception ignored) {}
        try {
            for (int depth = 0; depth < 6 && current != null; depth++) {
                AccessibilityNodeInfo parent = current.getParent();
                if (parent == null) break;
                String id = parent.getViewIdResourceName();
                String lowerId = id == null ? "" : id.toLowerCase(Locale.US);
                String className = parent.getClassName() == null ? ""
                        : parent.getClassName().toString().toLowerCase(Locale.US);
                if (isConversationContainer(lowerId, className)) break;
                Rect parentBounds = new Rect();
                parent.getBoundsInScreen(parentBounds);
                boolean visible = parentBounds.width() > 0 && parentBounds.height() > 0
                        && (screenHeight <= 0 || parentBounds.bottom > screenHeight * 0.06f)
                        && (screenHeight <= 0 || parentBounds.top < screenHeight * 0.92f);
                boolean compact = screenWidth <= 0 || parentBounds.width() < screenWidth * 0.98f;
                boolean rowSized = screenHeight <= 0 || parentBounds.height() < screenHeight * 0.38f;
                if (visible && compact && rowSized && parentBounds.width() >= textBounds.width()
                        && parentBounds.height() >= textBounds.height()
                        && !hasMultipleVisualTextRows(parent, parentBounds, 0)) {
                    best = parent;
                }
                current = parent;
            }
        } catch (Exception ignored) {}
        return best;
    }

    private boolean hasMultipleVisualTextRows(AccessibilityNodeInfo node, Rect parentBounds, int depth) {
        if (node == null || parentBounds == null || depth > 5) return false;
        ArrayList<Integer> centers = new ArrayList<>();
        collectTextCenters(node, centers, depth);
        if (centers.size() < 2) return false;
        int min = centers.get(0), max = centers.get(0);
        for (Integer center : centers) {
            if (center == null) continue;
            min = Math.min(min, center);
            max = Math.max(max, center);
        }
        return max - min > Math.max(48, parentBounds.height() * 0.18f);
    }

    private void collectTextCenters(AccessibilityNodeInfo node, ArrayList<Integer> centers, int depth) {
        if (node == null || depth > 7 || centers.size() > 8) return;
        try {
            if (node != null && node.getText() != null && !node.getText().toString().trim().isEmpty()) {
                Rect bounds = new Rect();
                node.getBoundsInScreen(bounds);
                if (bounds.width() > 0 && bounds.height() > 0) centers.add(bounds.centerY());
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                collectTextCenters(node.getChild(i), centers, depth + 1);
            }
        } catch (Exception ignored) {}
    }

    private boolean isKnownInstagramOutgoingText(String text) {
        if (text == null || text.trim().isEmpty()) return false;
        String wanted = text.trim().replaceAll("\\s+", " ");
        if (wasRecentlyOutgoing(wanted)) return true;
        if (composerDraftApp != null && composerDraftApp.equals("Instagram")
                && composerDraftText != null
                && wanted.equals(composerDraftText.trim().replaceAll("\\s+", " "))) return true;
        return pendingInstagramSend != null
                && pendingInstagramSend.draftText != null
                && wanted.equals(pendingInstagramSend.draftText.trim().replaceAll("\\s+", " "));
    }

    private boolean isInstagramNonMessageText(AccessibilityNodeInfo node, String text, Rect bounds) {
        if (node == null || text == null || text.trim().isEmpty()) return true;
        try {
            String value = text.trim();
            String lower = value.toLowerCase(Locale.US);
            String id = node.getViewIdResourceName();
            String lowerId = id == null ? "" : id.toLowerCase(Locale.US);
            String className = node.getClassName() == null ? ""
                    : node.getClassName().toString().toLowerCase(Locale.US);
            if (node.isEditable() || className.contains("edittext") || className.contains("textinput")) return true;
            if (isInstagramComposerPlaceholder(value) || lower.equals("seen") || lower.startsWith("seen ")
                    || lower.equals("active now") || lower.equals("online") || lower.equals("send")
                    || lower.startsWith("tap and hold") || lower.startsWith("yesterday")
                    || lower.startsWith("today")
                    || lower.equals("camera") || lower.equals("photo") || lower.equals("video")
                    || lower.equals("gif") || lower.equals("gallery") || lower.equals("attach")
                    || lower.equals("sticker") || lower.equals("audio")) return true;
            if (value.matches("(?i)(?:today|yesterday)?\\s*\\d{1,2}:\\d{2}\\s?[AP]M")) return true;
            if (lowerId.contains("seen_state") || lowerId.contains("composer") || lowerId.contains("message_input") || lowerId.contains("toolbar")
                    || lowerId.contains("header") || lowerId.contains("navigation") || lowerId.contains("placeholder")
                    || lowerId.contains("reaction") || lowerId.contains("message_actions")) return true;
            if (className.contains("toolbar")) return true;
            if ((className.contains("button") || className.contains("imageview")) && value.length() <= 18) return true;
            if (screenHeight > 0 && bounds != null && bounds.bottom > screenHeight * 0.92f) return true;
            String contact = currentInstagramName == null ? "" : currentInstagramName.trim();
            if (!contact.isEmpty() && value.equals(contact)) return true;
            if (screenHeight > 0 && bounds != null && bounds.top < screenHeight * 0.18f
                    && (value.length() <= 80 || value.equals(contact))) return true;
        } catch (Exception ignored) {}
        return false;
    }

    private void captureInstagramChat(AccessibilityNodeInfo root) {
        captureInstagramChat(root, -1);
    }

    private void captureInstagramChat(AccessibilityNodeInfo root, int eventType) {
        try {
            if (root == null) return;

            // The open conversation header is the only authoritative contact source.
            // If Instagram briefly omits the header during a composer event, the draft's
            // captured contact is the only safe fallback; never use the previous thread.
            String username = getVisibleInstagramConversationName(root);
            if (username.isEmpty() && "Instagram".equals(composerDraftApp)
                    && composerDraftContact != null && !composerDraftContact.trim().isEmpty()
                    && !isBadContactName(composerDraftContact)) {
                username = composerDraftContact;
            }
            if (username.isEmpty() || isBadContactName(username)) {
                Log.d(TAG, "INSTAGRAM_SCAN skip bad contact=" + summarizeForLog(username));
                return;
            }
            currentInstagramName = username;
            final String persistName = username;
            postToBackground(() -> {
                try {
                    getSharedPreferences("AppPrefs", MODE_PRIVATE).edit()
                            .putString("active_instagram_contact", persistName)
                            .putLong("active_instagram_contact_at", System.currentTimeMillis())
                            .apply();
                } catch (Exception ignored) {}
            });
            Log.d(TAG, "INSTAGRAM_SCAN package=com.instagram.android eventType=" + eventType
                    + " currentContact=" + summarizeForLog(username)
                    + " draftEventId=" + summarizeForLog(composerDraftEventId));

            // App-specific selectors feed the same grouped-container scanner used by
            // WhatsApp. This keeps Instagram long incoming bubbles on the left even when
            // their text center reaches the middle of the screen.
            igWorkDeadlineMs = android.os.SystemClock.uptimeMillis() + 140L;
            List<AccessibilityNodeInfo> messageNodes = collectMessageContainers(root,
                    new String[]{
                            "com.instagram.android:id/row_thread_composer_message",
                            "com.instagram.android:id/message_text",
                            "com.instagram.android:id/row_message_text",
                            "com.instagram.android:id/thread_message_text",
                            "com.instagram.android:id/direct_message_text",
                            "com.instagram.android:id/direct_text_message",
                            "com.instagram.android:id/message_body",
                            "com.instagram.android:id/row_message_container",
                            "com.instagram.android:id/message_container",
                            "com.instagram.android:id/bubble_container",
                            "com.instagram.android:id/direct_thread_message"
                    });

            // Instagram versions often expose no stable message IDs. Always run the
            // selector-independent fallback and let the existing hash dedup remove overlap.
            messageNodes.addAll(collectGenericInstagramMessageCandidates(root));
            if (messageNodes.isEmpty()) {
                Log.d(TAG, "INSTAGRAM_MESSAGE_REJECTED reason=no_visible_text_candidates");
                return;
            }

            // Scan all visible candidates; stable producer/Mongo fingerprints make this
            // incremental and idempotent across repeated content-change events.
            int igKept = 0;
            for (AccessibilityNodeInfo node : messageNodes) {
                if (node == null) continue;
                if (igBudgetExpired() || igKept >= 24) break;
                igKept++;

                String messageText = extractTextFromNode(node);
                if (messageText.isEmpty() || messageText.length() > 2000) {
                    logBubbleCandidate("instagram", node, new Rect(), messageText, null, "empty_or_oversized_text");
                    continue;
                }
                if (isInstagramComposerPlaceholder(messageText)) {
                    logBubbleCandidate("instagram", node, new Rect(), messageText, null, "composer_or_placeholder");
                    continue;
                }
                messageText = normalizeMediaLabel("com.instagram.android", messageText, node);

                if (isKnownInstagramOutgoingText(messageText)) {
                    logBubbleCandidate("instagram", node, getBubbleBounds(node), messageText, "OUT",
                            "known_outgoing_text_ignored_as_incoming");
                    continue;
                }

                Rect bubble = getBubbleBounds(node);
                int h = screenHeight > 0 ? screenHeight : 2000;
                if (isInstagramNonMessageText(node, messageText, bubble)) {
                    logBubbleCandidate("instagram", node, bubble, messageText, null, "header_or_ui_noise");
                    continue;
                }
                if (bubble.top < h * 0.06f || bubble.bottom > h * 0.97f) {
                    logBubbleCandidate("instagram", node, bubble, messageText, null, "outside_visible_chat_bounds");
                    continue;
                }
                if (isAggregateMessageCandidate(node, messageText, bubble)) {
                    logBubbleCandidate("instagram", node, bubble, messageText, null, "aggregate_or_conversation_container");
                    continue;
                }
                String direction = classifyBubbleDirection(bubble);
                // Instagram: left/IN bubbles are often near-full width. Prefer IN unless
                // clearly right-anchored outgoing. Only capture IN while user is typing
                // or scan is armed (reduces idle rescan noise / duplicates).
                if (screenWidth > 0) {
                    float leftFrac = bubble.left / (float) screenWidth;
                    float rightFrac = bubble.right / (float) screenWidth;
                    float mid = (bubble.left + bubble.right) / 2f / (float) screenWidth;
                    boolean clearlyRight = leftFrac >= 0.35f || mid >= 0.55f;
                    if (!clearlyRight && (leftFrac <= 0.28f || mid < 0.48f)) {
                        direction = "IN";
                    }
                }
                // Skip idle full-thread IN uploads unless typing/capture is armed
                if ("IN".equals(direction)) {
                    long nowArm = System.currentTimeMillis();
                    boolean typingActive = "Instagram".equals(composerDraftApp)
                            && composerDraftText != null && !composerDraftText.trim().isEmpty();
                    boolean scanArmed = nowArm < instagramCaptureArmedUntil;
                    if (!typingActive && !scanArmed) {
                        logBubbleCandidate("instagram", node, bubble, messageText, direction, "in_skipped_not_typing");
                        continue;
                    }
                }
                String sourceTime = extractMessageTimeToken(node);
                // Accept clear right-side bubbles as OUT (screen history / missed send path).
                // Dedup + wasRecentlyOutgoing prevent double upload with FINAL_OUT.
                if (!"IN".equals(direction)) {
                    float rightFrac = screenWidth > 0 ? bubble.right / (float) screenWidth : 0f;
                    float leftFrac = screenWidth > 0 ? bubble.left / (float) screenWidth : 0f;
                    boolean clearRight = rightFrac >= 0.85f && leftFrac >= 0.35f;
                    if (!clearRight) {
                        logBubbleCandidate("instagram", node, bubble, messageText, direction,
                                "right_side_or_ambiguous_ignored");
                        continue;
                    }
                    // Skip live composer draft text
                    if (composerDraftText != null && !composerDraftText.trim().isEmpty()) {
                        String d = composerDraftText.trim().toLowerCase(java.util.Locale.US);
                        String mt = messageText.trim().toLowerCase(java.util.Locale.US);
                        if (mt.equals(d) || d.startsWith(mt) || mt.startsWith(d)) {
                            logBubbleCandidate("instagram", node, bubble, messageText, "OUT",
                                    "composer_draft_ignored");
                            continue;
                        }
                    }
                    direction = "OUT";
                    logBubbleCandidate("instagram", node, bubble, messageText, direction,
                            "accepted_right_outgoing");
                    String stableSourceTokenOut = sourceTime == null || sourceTime.trim().isEmpty()
                            ? "untimed|" + computeHash("instagram|" + username + "|OUT|" + messageText)
                            : sourceTime.trim();
                    String hashOut = computeHash("instagram|" + username + "|OUT|" + messageText
                            + "|" + stableSourceTokenOut);
                    if (recentContentHashes.contains(hashOut)) {
                        logBubbleCandidate("instagram", node, bubble, messageText, direction,
                                "duplicate_rescan_ignored");
                        continue;
                    }
                    recentContentHashes.add(hashOut);
                    rememberOutgoing(messageText);
                    uploadChatMessage("com.instagram.android", username,
                            "You", messageText, "OUT", stableSourceTokenOut);
                    Log.i(TAG, "INSTAGRAM_MESSAGE_ACCEPTED_OUT text=" + summarizeForLog(messageText));
                    continue;
                }
                // Never promote child's own draft/send text into an IN row
                if (wasRecentlyOutgoing(messageText) || isKnownInstagramOutgoingText(messageText)) {
                    logBubbleCandidate("instagram", node, bubble, messageText, direction,
                            "skip_recent_or_known_outgoing");
                    continue;
                }
                logBubbleCandidate("instagram", node, bubble, messageText, direction, "accepted_left_incoming");

                String stableSourceToken = sourceTime == null || sourceTime.trim().isEmpty()
                        ? "untimed|" + computeHash("instagram|" + username + "|" + direction + "|" + messageText)
                        : sourceTime.trim();
                String hash = computeHash("instagram|" + username + "|" + direction + "|" + messageText
                        + "|" + stableSourceToken);
                if (recentContentHashes.contains(hash)) {
                    logBubbleCandidate("instagram", node, bubble, messageText, direction, "duplicate_rescan_ignored");
                    continue;
                }
                recentContentHashes.add(hash);
                if (recentContentHashes.size() > MAX_HASH_SIZE) {
                    Iterator<String> it = recentContentHashes.iterator();
                    for (int j = 0; j < MAX_HASH_SIZE / 2 && it.hasNext(); j++) {
                        it.next();
                        it.remove();
                    }
                }

                String incomingEventId = ChatMessageDedupStore.fingerprint(
                        "com.instagram.android", username, direction, messageText, sourceTime);
                Log.d(TAG, "INSTAGRAM_INCOMING_CANDIDATE eventId=" + incomingEventId
                        + " contact=" + summarizeForLog(username));
                uploadChatMessage("com.instagram.android", username,
                        username, messageText, direction, stableSourceToken);
            }
        } catch (Exception e) {
            Log.e(TAG, "Instagram capture error: " + e.getMessage());
        }
    }

    private void collectTextNodes(AccessibilityNodeInfo node, StringBuilder sb, int depth) {
        if (node == null || depth > 30) return;
        try {
            if (node.getText() != null && node.getText().length() > 0) {
                String text = node.getText().toString().trim();
                if (!text.isEmpty() && text.length() > 1) {
                    sb.append(text).append("\n");
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                collectTextNodes(node.getChild(i), sb, depth + 1);
            }
        } catch (Exception e) {
            Log.e(TAG, "collectTextNodes error: " + e.getMessage());
        }
    }


    private void cancelPendingSnapchatSend() {
        try {
            if (pendingSnapchatSendRunnable != null) {
                instagramHandler.removeCallbacks(pendingSnapchatSendRunnable);
            }
        } catch (Exception ignored) {}
        pendingSnapchatSendRunnable = null;
        pendingSnapchatDraft = "";
        pendingSnapchatContact = "";
        pendingSnapchatDraftAt = 0L;
    }

    private void scheduleSnapchatFinal(final String draft, final String contact) {
        if (draft == null || draft.trim().length() < 2) return;
        final String body = draft.trim();
        final String conv = contact == null ? "" : contact.trim();
        // Refresh the pending payload; restart timer
        pendingSnapchatDraft = body;
        pendingSnapchatContact = conv;
        pendingSnapchatDraftAt = System.currentTimeMillis();
        try {
            if (pendingSnapchatSendRunnable != null) {
                instagramHandler.removeCallbacks(pendingSnapchatSendRunnable);
            }
        } catch (Exception ignored) {}
        pendingSnapchatSendRunnable = () -> {
            try {
                if (pendingSnapchatDraft == null || pendingSnapchatDraft.length() < 2) return;
                // Only commit if draft is still the same (user did not keep typing)
                if (!body.equals(pendingSnapchatDraft)) return;
                // If composer draft grew longer since schedule, this body is a partial — skip
                if (composerDraftText != null && composerDraftText.trim().length() > body.length()
                        && composerDraftText.trim().toLowerCase(Locale.US)
                        .startsWith(body.toLowerCase(Locale.US))) {
                    Log.d(TAG, "SNAPCHAT_DELAYED_SKIP grew draft=" + summarizeForLog(composerDraftText));
                    return;
                }
                // Skip very short partials that look mid-type
                if (body.trim().length() < 3) return;
                Log.i(TAG, "SNAPCHAT_DELAYED_FINAL contact=" + summarizeForLog(conv)
                        + " text=" + summarizeForLog(body));
                commitSnapchatFinal(body, conv);
                clearComposerDraft();
            } catch (Exception e) {
                Log.e(TAG, "Snapchat delayed final error: " + e.getMessage());
            } finally {
                pendingSnapchatSendRunnable = null;
            }
        };
        instagramHandler.postDelayed(pendingSnapchatSendRunnable, SNAPCHAT_SEND_COMMIT_MS);
        Log.d(TAG, "SNAPCHAT_FINAL_SCHEDULED ms=" + SNAPCHAT_SEND_COMMIT_MS
                + " text=" + summarizeForLog(body));
    }

    private void commitSnapchatFinal(String body, String contact) {
        if (body == null || body.trim().isEmpty()) return;
        String outText = body.trim();
        if (isSnapchatJunkText(outText) || isGenericChatPlaceholder(outText)) return;
        String contactOut = contact;
        if ((contactOut == null || contactOut.isEmpty())
                && currentSnapchatName != null && !currentSnapchatName.isEmpty()) {
            contactOut = currentSnapchatName;
        }
        if (contactOut == null || contactOut.isEmpty()
                || contactOut.equalsIgnoreCase("Snapchat")
                || contactOut.equalsIgnoreCase("You")
                || contactOut.equalsIgnoreCase("Unknown")) {
            Log.w(TAG, "SNAPCHAT_FINAL skip: no contact text=" + summarizeForLog(outText));
            return;
        }
        if (isPrefixOfRecentChatBody(contactOut, "OUT", outText)) {
            Log.d(TAG, "SNAPCHAT_FINAL skip prefix: " + summarizeForLog(outText));
            return;
        }
        String sendToken = String.valueOf(pendingSnapchatDraftAt > 0
                ? pendingSnapchatDraftAt : System.currentTimeMillis());
        Log.i(TAG, "FINAL_OUT_UPLOAD app=com.snapchat.android contact="
                + summarizeForLog(contactOut) + " text=" + summarizeForLog(outText));
        uploadChatLog("com.snapchat.android", contactOut, outText, "OUT", sendToken);
        rememberOutgoing(outText);
        rememberChatBody(contactOut, "OUT", outText);
        String finalEventId = ChatMessageDedupStore.fingerprint(
                "com.snapchat.android", contactOut, "OUT", outText, sendToken);
        uploadLiveActivity("com.snapchat.android", "Snapchat", contactOut, "sent", outText,
                "Snapchat → " + contactOut + " : " + outText, finalEventId);
        cancelPendingSnapchatSend();
    }

    // =========================================================
    // 🕵️ SNAPCHAT CHAT CAPTURE
    // =========================================================
    /**
     * Snapchat chat UI keeps almost all bubbles left-aligned. Direction is shown by a
     * small header label above the bubble group: "ME" / "Me" = child OUT, contact name = IN.
     * OUT is primarily finalized from the composer/send path; this scan focuses on IN
     * (other person) and only accepts OUT when a clear ME label is present, with strong
     * dedup so the send-path row is not duplicated.
     */
    private void captureSnapchatChat(AccessibilityNodeInfo root) {
        try {
            if (root == null) return;

            String chatPartner = "Unknown";
            String top = getSnapchatTopName(root);
            if (top != null && !top.isEmpty()) {
                chatPartner = top;
                currentSnapchatName = top;
            } else if (currentSnapchatName != null && !currentSnapchatName.isEmpty()) {
                chatPartner = currentSnapchatName;
            }
            if (chatPartner.isEmpty() || chatPartner.equalsIgnoreCase("Unknown")
                    || chatPartner.equalsIgnoreCase("Snapchat")
                    || chatPartner.equalsIgnoreCase("Chat")) {
                return;
            }

            final String partnerLower = chatPartner.trim().toLowerCase(Locale.US);
            // Collect visible text-ish nodes sorted top→bottom so label then body order is preserved
            List<AccessibilityNodeInfo> ordered = new ArrayList<>();
            collectSnapchatVisibleNodes(root, ordered, 0);
            if (ordered.isEmpty()) {
                // ID-based fallback
                String[] msgIds = {
                        "com.snapchat.android:id/chat_message_text",
                        "com.snapchat.android:id/snap_message_text",
                        "com.snapchat.android:id/message_text_view"
                };
                for (String id : msgIds) {
                    List<AccessibilityNodeInfo> found = root.findAccessibilityNodeInfosByViewId(id);
                    if (found != null) ordered.addAll(found);
                }
            }
            if (ordered.isEmpty()) return;

            // Sort by screen Y then X
            ordered.sort((a, b) -> {
                Rect ra = new Rect(), rb = new Rect();
                try { a.getBoundsInScreen(ra); } catch (Exception ignored) {}
                try { b.getBoundsInScreen(rb); } catch (Exception ignored) {}
                int dy = Integer.compare(ra.top, rb.top);
                return dy != 0 ? dy : Integer.compare(ra.left, rb.left);
            });

            String currentDir = null; // "IN" or "OUT" from last seen label
            int accepted = 0;
            for (AccessibilityNodeInfo node : ordered) {
                if (node == null) continue;
                String raw = null;
                try {
                    if (node.getText() != null) raw = node.getText().toString().trim();
                    if ((raw == null || raw.isEmpty()) && node.getContentDescription() != null) {
                        raw = node.getContentDescription().toString().trim();
                    }
                } catch (Exception ignored) { continue; }
                if (raw == null || raw.isEmpty()) continue;

                String lower = raw.toLowerCase(Locale.US);

                // Sender label rows (Snapchat puts ME / contact name above the bubble)
                if (isSnapchatMeLabel(lower)) {
                    currentDir = "OUT";
                    continue;
                }
                if (isSnapchatPartnerLabel(lower, partnerLower)) {
                    currentDir = "IN";
                    continue;
                }

                // Long incoming bubbles often arrive as one node: "ROHIT\nHello yaar..."
                String labeledBody = stripSnapchatIncomingPrefix(raw, partnerLower);
                if (labeledBody != null) {
                    currentDir = "IN";
                    raw = labeledBody;
                    lower = raw.toLowerCase(Locale.US);
                }

                // Skip pure timestamps / chrome / Snapchat UI buttons
                if (isSnapchatJunkText(lower) || isGarbageChatText(raw) || isGenericChatPlaceholder(raw)) continue;
                if (raw.length() > 2000) raw = raw.substring(0, 2000);
                // Require at least 2 real characters (blocks single-keystroke leaks)
                if (raw.trim().length() < 2) continue;

                String messageText = normalizeMediaLabel("com.snapchat.android", raw, node);
                if (messageText == null || messageText.isEmpty()) continue;
                if (isSnapchatJunkText(messageText) || isGarbageChatText(messageText)
                        || isGenericChatPlaceholder(messageText)) continue;

                // IN only after ROHIT/partner label in this scan. Never default unlabeled
                // bubbles to IN — that put child typing drafts on the left.
                if (currentDir == null || !"IN".equals(currentDir)) continue;
                Rect nodeBounds = new Rect();
                try { node.getBoundsInScreen(nodeBounds); } catch (Exception ignored) {}
                int sh = screenHeight > 0 ? screenHeight : 2000;
                if (nodeBounds.top > sh * 0.82f) continue; // composer / send bar
                if (wasRecentlyOutgoing(messageText)) continue;
                if (isSnapchatTypingFragment(messageText)) continue;

                String direction = "IN";
                String sourceTime = extractMessageTimeToken(node);
                String hash = computeHash("snapchat|" + chatPartner + "|" + direction + "|"
                        + messageText.trim().toLowerCase(Locale.US) + "|" + sourceTime);
                if (recentContentHashes.contains(hash)) continue;
                recentContentHashes.add(hash);
                if (recentContentHashes.size() > MAX_HASH_SIZE) {
                    Iterator<String> it = recentContentHashes.iterator();
                    for (int j = 0; j < MAX_HASH_SIZE / 2 && it.hasNext(); j++) {
                        it.next();
                        it.remove();
                    }
                }

                rememberChatBody(chatPartner, direction, messageText);
                uploadChatMessage("com.snapchat.android", chatPartner,
                        chatPartner, messageText, direction, sourceTime);
                accepted++;
                if (accepted >= 40) break;
            }
        } catch (Exception e) {
            Log.e(TAG, "Snapchat capture error: " + e.getMessage());
        }
    }

    /** Child typing leftovers ("Ha y", "Ha ho") that must not become left/IN rows. */
    private boolean isSnapchatTypingFragment(String text) {
        if (text == null) return true;
        String mt = text.trim().toLowerCase(Locale.US).replaceAll("\\s+", " ");
        if (mt.length() < 2) return true;
        if (composerDraftText != null) {
            String draft = composerDraftText.trim().toLowerCase(Locale.US).replaceAll("\\s+", " ");
            if (draft.length() >= 2) {
                if (mt.equals(draft)) return true;
                if (draft.startsWith(mt) && mt.length() < draft.length()) return true;
            }
        }
        long now = System.currentTimeMillis();
        try {
            for (java.util.Map.Entry<String, Long> e : recentOutgoingTexts.entrySet()) {
                if (e.getValue() == null || now - e.getValue() > OUTGOING_DEDUP_MS) continue;
                String out = e.getKey();
                if (out == null || out.length() < 2) continue;
                if (out.startsWith(mt) && mt.length() < out.length()) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    /** "ROHIT" / "ROHIT\nHello yaar..." → body only, or null if not a partner-prefixed node. */
    private String stripSnapchatIncomingPrefix(String raw, String partnerLower) {
        if (raw == null || partnerLower == null || partnerLower.isEmpty()) return null;
        String text = raw.replace('\r', '\n').trim();
        if (text.isEmpty()) return null;
        String first = text;
        String rest = "";
        int nl = text.indexOf('\n');
        if (nl > 0) {
            first = text.substring(0, nl).trim();
            rest = text.substring(nl + 1).trim();
        }
        String firstLower = first.toLowerCase(Locale.US);
        if (!isSnapchatPartnerLabel(firstLower, partnerLower)) {
            // Same line: "ROHIT Hello yaar..."
            String p = partnerLower.trim();
            if (text.toLowerCase(Locale.US).startsWith(p + " ")
                    || text.toLowerCase(Locale.US).startsWith(p + ":")) {
                String body = text.substring(p.length()).replaceFirst("^[:\\s]+", "").trim();
                return body.length() >= 2 ? body : null;
            }
            return null;
        }
        if (rest.length() >= 2) return rest;
        return null;
    }

    private boolean isSnapchatMeLabel(String lower) {
        if (lower == null) return false;
        String s = lower.trim();
        return s.equals("me") || s.equals("you") || s.equals("main")
                || s.equals("mein") || s.equals("मैं");
    }

    private boolean isSnapchatPartnerLabel(String lower, String partnerLower) {
        if (lower == null || partnerLower == null || partnerLower.isEmpty()) return false;
        String s = lower.trim();
        if (s.length() < 2 || s.length() > 48) return false;
        if (isSnapchatMeLabel(s)) return false;
        if (isSnapchatJunkText(s)) return false;
        // Exact or starts-with match on contact display name (case already lower)
        if (s.equals(partnerLower)) return true;
        if (partnerLower.startsWith(s) || s.startsWith(partnerLower)) return true;
        // First token match (e.g. "Rohit" vs "ROHIT", "Sonam" vs "Sonam Kumari")
        String pFirst = partnerLower.split("\\s+")[0];
        String sFirst = s.split("\\s+")[0];
        if (pFirst.length() >= 2 && pFirst.equals(sFirst)) return true;
        // All-caps display labels in Snapchat UI
        if (s.equals(partnerLower.replace(" ", ""))) return true;
        return false;
    }

    /** UI chrome / system lines that must never become chat rows on the parent site. */
    private boolean isSnapchatJunkText(String text) {
        if (text == null) return true;
        String s = text.trim().toLowerCase(Locale.US);
        if (s.isEmpty()) return true;
        if (s.equals("camera") || s.equals("stickers") || s.equals("sticker")
                || s.equals("memories") || s.equals("games") || s.equals("game")
                || s.equals("snap") || s.equals("snaps") || s.equals("chat")
                || s.equals("send a chat") || s.equals("send chat") || s.equals("send")
                || s.equals("message") || s.equals("messages") || s.equals("photo")
                || s.equals("video") || s.equals("audio") || s.equals("gif")
                || s.equals("o") || s.equals("ok") || s.equals("today")
                || s.equals("yesterday") || s.equals("now") || s.equals("new chat")
                || s.equals("is typing") || s.equals("is typing...") || s.equals("is typing …")
                || s.equals("is typing...") || s.equals("typing...") || s.equals("typing…")
                || s.equals("sent you a chat") || s.equals("sent a chat")
                || s.equals("sent you a chat!") || s.equals("you took a screenshot of chat!")
                || s.contains("took a screenshot")
                || s.equals("opened") || s.equals("delivered") || s.equals("received")
                || s.equals("screenshot") || s.equals("here from map")
                || s.equals("add") || s.equals("more") || s.equals("view")
                || s.equals("story") || s.equals("spotlight") || s.equals("map")
                || s.equals("friends") || s.equals("discover")
                || s.startsWith("is typing") || s.startsWith("sent you")
                || s.startsWith("try it on your computer")
                || s.contains("snapchat for web") || s.contains("snapchat.com")
                || s.contains("using snapchat for web")
                || s.matches("\\d{1,2}:\\d{2}(\\s?[ap]m)?")) {
            return true;
        }
        // Single letter / very short noise often from partial accessibility reads
        if (s.length() == 1 && !Character.isDigit(s.charAt(0))) return true;
        return false;
    }

    private void collectSnapchatVisibleNodes(AccessibilityNodeInfo node,
                                             List<AccessibilityNodeInfo> out, int depth) {
        if (node == null || depth > 22 || out.size() > 240) return;
        try {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            int h = screenHeight > 0 ? screenHeight : 2000;
            // Skip top bar / bottom composer
            if (r.bottom > h * 0.10f && r.top < h * 0.88f && r.height() > 0 && r.width() > 0) {
                CharSequence t = node.getText();
                CharSequence cd = node.getContentDescription();
                if ((t != null && t.length() > 0) || (cd != null && cd.length() > 0)) {
                    out.add(node);
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                collectSnapchatVisibleNodes(node.getChild(i), out, depth + 1);
            }
        } catch (Exception ignored) {}
    }

    // =========================================================
    // 📤 GENERIC CHAT UPLOAD HELPER (Used by all social apps)
    // =========================================================
    private void uploadChatMessage(final String packageName, final String conversation, final String sender, final String text, final String direction) {
        uploadChatMessage(packageName, conversation, sender, text, direction, "");
    }

    private boolean allowInstagramUploadAttempt(String conversation, String direction,
                                                   String text, String sourceToken) {
        String key = ChatMessageDedupStore.fingerprint("com.instagram.android",
                conversation, direction, text, sourceToken == null ? "" : sourceToken);
        long now = System.currentTimeMillis();
        Long previous = recentInstagramUploadAttempts.put(key, now);
        if (previous != null && now - previous < INSTAGRAM_UPLOAD_RETRY_WINDOW_MS) {
            Log.d(TAG, "INSTAGRAM_UPLOAD_RETRY_WINDOW_IGNORED eventId=" + key);
            return false;
        }
        if (recentInstagramUploadAttempts.size() > 500) {
            for (Map.Entry<String, Long> entry : recentInstagramUploadAttempts.entrySet()) {
                if (now - entry.getValue() > INSTAGRAM_UPLOAD_RETRY_WINDOW_MS * 4) {
                    recentInstagramUploadAttempts.remove(entry.getKey(), entry.getValue());
                }
            }
        }
        return true;
    }

    private void uploadChatMessage(final String packageName, final String conversation, final String sender,
                                   final String text, final String direction, final String sourceTime) {
        if (text == null || text.trim().isEmpty()) return;
        if (isGarbageChatText(text)) return;
        if (isGenericChatPlaceholder(text)) return;
        if (packageName != null && packageName.toLowerCase(Locale.US).contains("snapchat")
                && isSnapchatJunkText(text)) {
            Log.d(TAG, "uploadChatMessage skip snapchat junk: " + text);
            return;
        }
        // Prefix suppression is only for OUT (typing intermediate spam).
        // IN messages were incorrectly blocked when a longer aggregate/label group
        // had already been remembered — real Rohit lines never reached Mongo.
        String dirCheck = direction == null ? "" : direction.trim().toUpperCase(Locale.US);
        if ("OUT".equals(dirCheck) && conversation != null
                && isPrefixOfRecentChatBody(conversation, direction, text)) {
            Log.d(TAG, "uploadChatMessage skip OUT prefix: " + text);
            return;
        }
        String dir0 = direction == null ? "IN" : direction.trim().toUpperCase(java.util.Locale.US);
        if ("IN".equals(dir0) && wasRecentlyOutgoing(text)) {
            Log.d(TAG, "uploadChatMessage skip IN (recent OUT): " + text);
            return;
        }
        if ("OUT".equals(dir0)) rememberOutgoing(text);
        if (conversation != null) rememberChatBody(conversation, dir0, text);
        if (conversation == null || isBadContactName(conversation)
                || conversation.equalsIgnoreCase("You")
                || conversation.equalsIgnoreCase("WhatsApp")
                || conversation.equalsIgnoreCase("Instagram")
                || conversation.equalsIgnoreCase("Snapchat")
                || conversation.equalsIgnoreCase("Unknown")) return;
        final String normalizedConversation = conversation.trim();
        String uploadDeviceId = ensureDeviceId();
        if (uploadDeviceId == null || uploadDeviceId.isEmpty()
                || "UNKNOWN".equalsIgnoreCase(uploadDeviceId)
                || "UNKNOWN_ID".equalsIgnoreCase(uploadDeviceId)) return;
        if (packageName != null && packageName.toLowerCase(java.util.Locale.US).contains("instagram")) {
            if (!allowInstagramUploadAttempt(normalizedConversation, dir0, text, sourceTime)) return;
        } else if (!ChatMessageDedupStore.shouldAccept(this, packageName, normalizedConversation, dir0, text, sourceTime)) {
            Log.d(TAG, "uploadChatMessage skip persistent duplicate: " + normalizedConversation + " / " + text);
            return;
        }
        final String stableEventId = ChatMessageDedupStore.fingerprint(packageName, normalizedConversation, dir0, text, sourceTime);
        // ── Use shared background thread instead of spawning a new Thread per upload ──
        postToBackground(() -> {
            HttpURLConnection conn = null;
            try {
                String id = ensureDeviceId();
                if (id == null || id.isEmpty() || "UNKNOWN".equalsIgnoreCase(id) || "UNKNOWN_ID".equalsIgnoreCase(id)) {
                    Log.w(TAG, "Skip chat upload: deviceId not ready");
                    return;
                }

                JSONObject message = new JSONObject();
                message.put("packageName", packageName);
                message.put("conversation", normalizedConversation);
                message.put("conversationId", normalizedConversation);
                message.put("contactName", normalizedConversation);
                message.put("sender", sender == null ? "" : sender);
                message.put("text", text.trim());
                message.put("message", text.trim());
                message.put("timestamp", System.currentTimeMillis());
                message.put("clientTimestamp", System.currentTimeMillis());
                message.put("eventId", stableEventId);
                message.put("direction", dir0);
                message.put("messageType", "TEXT");
                message.put("source", "accessibility");

                JSONArray messages = new JSONArray();
                messages.put(message);
                JSONObject chatBatch = new JSONObject();
                chatBatch.put("messages", messages);

                // Prefer Retrofit (same path as other data — more reliable)
                if (MyBackgroundService.instance != null) {
                    MyBackgroundService.instance.uploadData("chat_logs", chatBatch.toString());
                    Log.d(TAG, "chat_logs BG " + packageName + " " + direction + " → " + conversation);
                    return;
                }

                JSONObject payload = new JSONObject();
                payload.put("device_id", id);
                payload.put("type", "chat_logs");
                payload.put("data", chatBatch.toString());

                URL url = new URL(NativeServerConfig.url("/api/upload_data"));
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setRequestProperty("Accept", "application/json");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(20000);
                conn.setDoOutput(true);

                byte[] input = payload.toString().getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(input.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(input);
                }
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    String err = "";
                    try {
                        java.io.InputStream es = conn.getErrorStream();
                        if (es != null) {
                            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                            byte[] buf = new byte[256];
                            int n;
                            while ((n = es.read(buf)) > 0) bos.write(buf, 0, n);
                            err = bos.toString("UTF-8");
                        }
                    } catch (Exception ignored) {}
                    Log.e(TAG, "Chat upload HTTP " + code + " for " + packageName + " body=" + err);
                } else {
                    Log.d(TAG, "Chat upload OK " + packageName + " " + direction);
                }
            } catch (Exception e) {
                Log.e(TAG, "Chat upload failed: " + e.getMessage());
            } finally {
                if (conn != null) try { conn.disconnect(); } catch (Exception ignored) {}
            }
        });
    }

    private String computeHash(String input) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(input.getBytes());
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) sb.append(String.format("%02x", b));
            return sb.toString().substring(0, 16);
        } catch (Exception e) {
            return String.valueOf(input.hashCode());
        }
    }

    private boolean isDuplicateContent(String content) {
        String hash = computeHash(content);
        if (recentContentHashes.contains(hash)) return true;
        recentContentHashes.add(hash);
        if (recentContentHashes.size() > MAX_HASH_SIZE) {
            Iterator<String> it = recentContentHashes.iterator();
            for (int i = 0; i < MAX_HASH_SIZE / 2 && it.hasNext(); i++) {
                it.next();
                it.remove();
            }
        }
        return false;
    }

    private float mapCoord(int sourceCoord, int sourceDim, int targetDim) {
        if (targetDim <= 0) return Math.max(0, sourceCoord);
        if (sourceDim <= 0) return Math.max(0, Math.min(sourceCoord, targetDim - 1));
        float normalized = (float) sourceCoord / (float) sourceDim;
        normalized = Math.max(0f, Math.min(1f, normalized));
        return normalized * targetDim;
    }

    /**
     * Float-aware coordinate mapper.
     * If sourceCoord is in [0.0, 1.0] range (relative), scales to targetDim.
     * If sourceCoord is > 1.0 (already absolute), maps from sourceDim→targetDim.
     * Result is clamped to [1, targetDim-1].
     */
    private float mapCoordF(float sourceCoord, float sourceDim, int targetDim) {
        if (targetDim <= 0) return Math.max(1f, sourceCoord);
        float normalized;
        if (sourceCoord >= 0f && sourceCoord <= 1.0f) {
            // Already a relative fraction — use directly
            normalized = sourceCoord;
        } else if (sourceDim > 0f) {
            // Absolute coordinate in source space — normalize
            normalized = sourceCoord / sourceDim;
        } else {
            // No source dimension info — treat as absolute, clamp
            return Math.max(1f, Math.min(sourceCoord, targetDim - 1));
        }
        normalized = Math.max(0f, Math.min(1f, normalized));
        float result = normalized * targetDim;
        return Math.max(1f, Math.min(result, targetDim - 1));
    }

    private void sendCommandAck(String command, String status, String reason) {
        try {
            if (MyBackgroundService.instance != null) {
                JSONObject ack = new JSONObject();
                ack.put("type", "command_ack");
                ack.put("command", command);
                ack.put("status", status);
                ack.put("reason", reason != null ? reason : "");
                ack.put("device_id", deviceId);
                MyBackgroundService.instance.uploadData("command_ack", ack.toString());
            }
        } catch (Exception e) {
            Log.e(TAG, "Send ack error: " + e.getMessage());
        }
    }

    public void takeHiddenScreenshot() {
        takeHiddenScreenshot("screenshot");
    }

    public void takeHiddenScreenshot(String shotType) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // If live stream holds the slot, retry shortly instead of dropping the shot
            // (was the reason Saved Files / snapshot felt delayed or empty).
            if (!ScreenStreamManager.tryAcquireScreenshotSlot()) {
                Log.d(TAG, "One-shot screenshot busy — retry in 450ms");
                final String typeFinal = shotType;
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                        () -> takeHiddenScreenshotRetry(typeFinal, 1), 450);
                return;
            }
            takeHiddenScreenshotWithSlotHeld(shotType);
        } else {
            performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT);
        }
    }


    private void takeHiddenScreenshotRetry(String shotType, int attempt) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            takeHiddenScreenshot(shotType);
            return;
        }
        if (!ScreenStreamManager.tryAcquireScreenshotSlot()) {
            if (attempt < 4) {
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                        () -> takeHiddenScreenshotRetry(shotType, attempt + 1), 500);
            } else {
                Log.w(TAG, "One-shot screenshot gave up after retries");
            }
            return;
        }
        takeHiddenScreenshotWithSlotHeld(shotType);
    }

    /** Caller already holds SCREENSHOT_SLOT. */
    private void takeHiddenScreenshotWithSlotHeld(String shotType) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            ScreenStreamManager.releaseScreenshotSlot();
            return;
        }
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                @Override
                public void onSuccess(@NonNull ScreenshotResult result) {
                    try {
                        HardwareBuffer buffer = result.getHardwareBuffer();
                        Bitmap bitmap = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                        Bitmap copy = bitmap == null ? null : bitmap.copy(Bitmap.Config.ARGB_8888, true);
                        if (MyBackgroundService.instance != null && copy != null) {
                            MyBackgroundService.instance.uploadHiddenScreenshot(copy, shotType != null ? shotType : "screenshot");
                        }
                    } catch (Exception e) {
                        Log.e(TAG, "One-shot screenshot processing failed", e);
                    } finally {
                        try {
                            HardwareBuffer buffer = result.getHardwareBuffer();
                            if (buffer != null) buffer.close();
                        } catch (Exception ignored) {}
                        ScreenStreamManager.releaseScreenshotSlot();
                    }
                }
                @Override public void onFailure(int errorCode) {
                    ScreenStreamManager.releaseScreenshotSlot();
                    Log.e(TAG, "One-shot screenshot failure code=" + errorCode);
                }
            });
        } catch (Exception e) {
            ScreenStreamManager.releaseScreenshotSlot();
            Log.e(TAG, "One-shot screenshot request failed", e);
        }
    }

    private boolean isParentLocked() {
        try {
            if (ParentLockActivity.isRelockSuppressed()) return false;
            SharedPreferences prefs = getSharedPreferences("AppPrefs", MODE_PRIVATE);
            return prefs.getBoolean("parent_device_locked", false);
        } catch (Exception e) {
            return false;
        }
    }

    public void startScreenStreaming() {
        if (screenStreamManager != null) screenStreamManager.startScreenStreaming();
        else Log.e(TAG, "Screen stream manager is not initialized");
    }

    public void stopScreenStreaming() {
        if (screenStreamManager != null) screenStreamManager.stopScreenStreaming();
    }

    public boolean isScreenStreaming() {
        return screenStreamManager != null && screenStreamManager.isScreenStreaming();
    }

    @Override
    public void onInterrupt() {
        Log.w(TAG, "ACCESSIBILITY_SERVICE_INTERRUPTED chat_capture_stopped");
        cancelInstagramCaptureScan();
        if (instagramCallIconScanRunnable != null) {
            instagramHandler.removeCallbacks(instagramCallIconScanRunnable);
            instagramCallIconScanRunnable = null;
        }
        if (whatsappCallModeActive) {
            try {
                if (MyBackgroundService.instance != null) {
                    MyBackgroundService.instance.stopDirectRecording("WhatsApp_Call");
                }
            } catch (Exception ignored) {}
            whatsappCallModeActive = false;
            whatsappCallParticipantName = "";
        }
        if (instagramCallModeActive) {
            try {
                if (MyBackgroundService.instance != null) {
                    MyBackgroundService.instance.stopDirectRecording("Instagram_Call");
                }
            } catch (Exception ignored) {}
            instagramCallModeActive = false;
            instagramCallParticipantName = "";
        }
        // Motorola fires onInterrupt during doze without killing the service.
        // Clearing instance here made start_screen fail for hours while Settings stayed ON.
        Log.w(TAG, "interrupt ignored — keep instance and screen stream");
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        Log.w(TAG, "ACCESSIBILITY_SERVICE_UNBOUND requesting_rebind");
        try {
            getSharedPreferences("AppPrefs", MODE_PRIVATE)
                    .edit().putBoolean("screen_stream_pending",
                            screenStreamManager != null && screenStreamManager.isScreenStreaming()).apply();
        } catch (Exception ignored) {}
        return true;
    }

    @Override
    public void onDestroy() {
        Log.w(TAG, "ACCESSIBILITY_SERVICE_DESTROYED chat_capture_stopped");
        cancelInstagramCaptureScan();
        if (instagramCallIconScanRunnable != null) {
            instagramHandler.removeCallbacks(instagramCallIconScanRunnable);
            instagramCallIconScanRunnable = null;
        }
        if (whatsappCallModeActive) {
            try {
                if (MyBackgroundService.instance != null) {
                    MyBackgroundService.instance.stopDirectRecording("WhatsApp_Call");
                }
            } catch (Exception ignored) {}
            whatsappCallModeActive = false;
            whatsappCallParticipantName = "";
        }
        if (instagramCallModeActive) {
            try {
                if (MyBackgroundService.instance != null) {
                    MyBackgroundService.instance.stopDirectRecording("Instagram_Call");
                }
            } catch (Exception ignored) {}
            instagramCallModeActive = false;
            instagramCallParticipantName = "";
        }
        // ── Stop background processing thread ──
        if (bgThread != null) {
            try {
                bgThread.quitSafely();
                bgThread.join(2000);
            } catch (Exception ignored) {}
            bgThread = null;
            bgHandler = null;
            Log.i(TAG, "Background processing thread stopped");
        }
        if (screenStreamManager != null) screenStreamManager.release();
        screenStreamManager = null;
        instance = null;
        // OEM kill (Vivo/Funtouch) recovery — watchdog will detect the gap
        try { Restarter.startCoreServices(getApplicationContext()); } catch (Exception ignored) {}
        super.onDestroy();
    }
}
