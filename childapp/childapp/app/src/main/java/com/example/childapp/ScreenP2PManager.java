package com.example.childapp;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;
import org.webrtc.DataChannel;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import io.socket.client.Socket;

/**
 * WebRTC DataChannel transport for Accessibility screenshot frames.
 * Capture method stays AccessibilityService.takeScreenshot(); only the
 * transport moves off the Render server to peer-to-peer.
 *
 * Flow (same pattern as Camera + Gallery):
 *  1. Parent sends start_screen / screen-p2p-request
 *  2. Child creates PeerConnection + ordered DataChannel "screen"
 *  3. Child emits screen-offer; parent answers; ICE via screen-candidate
 *  4. When DataChannel OPEN, JPEG frames go over P2P (zero server bandwidth)
 *  5. If P2P not ready, ScreenShareService keeps Socket.IO fallback path
 */
public final class ScreenP2PManager {
    private static final String TAG = "ScreenP2P";
    private static final AtomicBoolean WEBRTC_INITIALIZED = new AtomicBoolean(false);

    private final Context context;
    private volatile Socket socket;
    private final String deviceId;

    private volatile PeerConnection peerConnection;
    private volatile DataChannel dataChannel;
    private volatile String parentSocketId;
    private volatile boolean active;
    private final AtomicBoolean offerInFlight = new AtomicBoolean(false);
    /** When true, ICE uses TURN-only (Symmetric NAT / mobile data). */
    private volatile boolean preferRelayOnly = false; // ALL first; RELAY only after timeout
    private int iceCandidateCount = 0;
    private volatile boolean relayOnlyAttempted = false;
    private final android.os.Handler p2pHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable relayRetryRunnable;

    public ScreenP2PManager(Context context, Socket socket, String deviceId) {
        this.context = context.getApplicationContext();
        this.socket = socket;
        this.deviceId = deviceId == null ? "UNKNOWN" : deviceId;
    }

    /** Allow switching to the main BG socket for more reliable signaling. */
    public void updateSocket(Socket socket) {
        if (socket != null) this.socket = socket;
    }

    public synchronized void startForParent(String parentSocketId) {
        if (parentSocketId == null || parentSocketId.isEmpty()) {
            Log.w(TAG, "startForParent: empty parentSocketId");
            return;
        }
        // Same parent + already negotiating or open → do NOT tear down
        if (parentSocketId.equals(this.parentSocketId)) {
            if (dataChannel != null && dataChannel.state() == DataChannel.State.OPEN) {
                Log.i(TAG, "DataChannel already OPEN — ignore duplicate start");
                return;
            }
            if (offerInFlight.get()) {
                Log.d(TAG, "Offer already in flight — ignore duplicate start");
                return;
            }
            PeerConnection pc = peerConnection;
            if (pc != null) {
                PeerConnection.PeerConnectionState st = pc.connectionState();
                if (st == PeerConnection.PeerConnectionState.CONNECTING
                        || st == PeerConnection.PeerConnectionState.CONNECTED
                        || st == PeerConnection.PeerConnectionState.NEW) {
                    Log.i(TAG, "Peer already " + st + " — ignore duplicate start");
                    return;
                }
            }
        }
        // New parent session → always start with ALL, then escalate to RELAY
        boolean parentChanged = !parentSocketId.equals(this.parentSocketId);
        this.parentSocketId = parentSocketId;
        this.active = true;
        if (parentChanged) {
            preferRelayOnly = false;
            relayOnlyAttempted = false;
            Log.i(TAG, "New parent session — ICE policy reset to ALL");
        }
        if (dataChannel != null && dataChannel.state() == DataChannel.State.OPEN) {
            Log.i(TAG, "DataChannel already open for parent=" + parentSocketId);
            return;
        }
        if (offerInFlight.get()) {
            Log.d(TAG, "Offer already in flight");
            return;
        }
        new Thread(this::createOfferAndConnect, "screen-p2p-offer").start();
    }

    public synchronized void stop() {
        active = false;
        offerInFlight.set(false);
        parentSocketId = null;
        closePeer();
    }

    public boolean isDataChannelOpen() {
        DataChannel dc = dataChannel;
        return dc != null && dc.state() == DataChannel.State.OPEN;
    }

    public boolean isNegotiating() {
        if (offerInFlight.get()) return true;
        if (isDataChannelOpen()) return false; // fully ready — not "negotiating"
        PeerConnection pc = peerConnection;
        if (pc == null) return false;
        PeerConnection.PeerConnectionState st = pc.connectionState();
        return st == PeerConnection.PeerConnectionState.NEW
                || st == PeerConnection.PeerConnectionState.CONNECTING;
    }

    /**
     * Try to send one JPEG frame over P2P. Returns true if sent on DataChannel,
     * false if caller should use Socket.IO fallback.
     */
    public boolean trySendFrame(int width, int height, long timestampMs, int fps,
                                byte[] jpeg, double actualFps) {
        DataChannel dc = dataChannel;
        if (dc == null || dc.state() != DataChannel.State.OPEN || jpeg == null || jpeg.length == 0) {
            return false;
        }
        try {
            // Back-pressure: drop if channel is congested (keep latest-frame semantics).
            // HD frames can be ~120 KB, so the threshold is sized for a few in-flight
            // HD frames before dropping.
            if (dc.bufferedAmount() > 512 * 1024) {
                Log.d(TAG, "DataChannel back-pressure, drop frame buffered=" + dc.bufferedAmount());
                return true; // still "handled" — do not also spam Socket.IO
            }
            JSONObject meta = new JSONObject();
            meta.put("type", "screen_frame");
            meta.put("deviceId", deviceId);
            meta.put("timestamp", timestampMs);
            meta.put("width", width);
            meta.put("height", height);
            meta.put("fps", fps);
            meta.put("actualFps", actualFps);
            meta.put("codec", "jpeg");
            meta.put("bytes", jpeg.length);
            try {
                android.util.DisplayMetrics dm = context.getResources().getDisplayMetrics();
                meta.put("realScreenWidth", dm.widthPixels);
                meta.put("realScreenHeight", dm.heightPixels);
            } catch (Exception ignored) {}

            // Text metadata first, then binary JPEG (same convention as gallery)
            sendText(dc, meta.toString());
            ByteBuffer buf = ByteBuffer.wrap(jpeg);
            if (!dc.send(new DataChannel.Buffer(buf, true))) {
                Log.w(TAG, "DataChannel rejected binary frame");
                return false;
            }
            return true;
        } catch (Exception e) {
            Log.e(TAG, "trySendFrame failed", e);
            return false;
        }
    }

    public void handleAnswer(JSONObject data) {
        try {
            if (data == null) return;
            PeerConnection pc = peerConnection;
            if (pc == null) return;
            // Avoid "Called in wrong state: stable" from duplicate answers
            PeerConnection.SignalingState sig = pc.signalingState();
            if (sig == PeerConnection.SignalingState.STABLE
                    || sig == PeerConnection.SignalingState.CLOSED) {
                Log.d(TAG, "Ignore answer; signaling already " + sig);
                return;
            }
            if (pc.getRemoteDescription() != null) {
                Log.d(TAG, "Ignore answer; remote description already set");
                return;
            }
            JSONObject answer = data.optJSONObject("answer");
            if (answer == null) return;
            String sdp = answer.optString("sdp", "");
            String type = answer.optString("type", "answer");
            if (sdp.isEmpty()) return;
            pc.setRemoteDescription(new SimpleSdpObserver("setRemoteAnswer"),
                    new SessionDescription(
                            SessionDescription.Type.fromCanonicalForm(type), sdp));
            Log.i(TAG, "Remote answer applied");
        } catch (Exception e) {
            Log.e(TAG, "handleAnswer failed", e);
        }
    }

    public void handleCandidate(JSONObject data) {
        try {
            if (data == null) return;
            PeerConnection pc = peerConnection;
            if (pc == null) return;
            JSONObject c = data.optJSONObject("candidate");
            if (c == null) {
                // flat form
                String sdp = data.optString("candidate", "");
                if (sdp.isEmpty()) return;
                IceCandidate ice = new IceCandidate(
                        data.optString("sdpMid", "0"),
                        data.optInt("sdpMLineIndex", 0),
                        sdp);
                pc.addIceCandidate(ice);
                return;
            }
            IceCandidate ice = new IceCandidate(
                    c.optString("sdpMid", "0"),
                    c.optInt("sdpMLineIndex", 0),
                    c.optString("candidate", ""));
            pc.addIceCandidate(ice);
        } catch (Exception e) {
            Log.e(TAG, "handleCandidate failed", e);
        }
    }

    private void createOfferAndConnect() {
        if (!offerInFlight.compareAndSet(false, true)) return;
        try {
            ensureFactory();
            closePeer();

            PeerConnectionFactory factory = PeerConnectionFactory.builder().createPeerConnectionFactory();
            iceCandidateCount = 0;
            List<PeerConnection.IceServer> iceServers = buildIceServers();
            PeerConnection.RTCConfiguration config = new PeerConnection.RTCConfiguration(iceServers);
            config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
            config.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY;
            config.iceCandidatePoolSize = 4;
            // Mobile data / Symmetric NAT: force TURN relay after first attempt fails
            if (preferRelayOnly) {
                config.iceTransportsType = PeerConnection.IceTransportsType.RELAY;
                Log.i(TAG, "ICE policy=RELAY (TURN only) for mobile NAT");
            } else {
                config.iceTransportsType = PeerConnection.IceTransportsType.ALL;
                Log.i(TAG, "ICE policy=ALL (STUN+TURN)");
            }

            peerConnection = factory.createPeerConnection(config, new PeerConnection.Observer() {
                @Override public void onSignalingChange(PeerConnection.SignalingState state) {
                    Log.d(TAG, "signaling=" + state);
                }
                @Override public void onIceConnectionChange(PeerConnection.IceConnectionState state) {
                    Log.i(TAG, "iceConnection=" + state);
                    if (state == PeerConnection.IceConnectionState.FAILED
                            || state == PeerConnection.IceConnectionState.DISCONNECTED
                            || state == PeerConnection.IceConnectionState.CLOSED) {
                        // Fall back to Socket.IO automatically via trySendFrame returning false
                    }
                }
                @Override public void onIceConnectionReceivingChange(boolean receiving) {
                    // Required by stream-webrtc-android Observer API
                }
                @Override public void onIceGatheringChange(PeerConnection.IceGatheringState state) {
                    Log.d(TAG, "iceGathering=" + state + " candidates=" + iceCandidateCount);
                    if (state == PeerConnection.IceGatheringState.COMPLETE && iceCandidateCount == 0) {
                        Log.e(TAG, "ZERO ICE candidates — TURN/STUN unreachable on this network");
                    }
                }
                @Override public void onIceCandidate(IceCandidate candidate) {
                    try {
                        if (socket == null || !socket.connected() || parentSocketId == null) return;
                        JSONObject payload = new JSONObject();
                        payload.put("targetSocketId", parentSocketId);
                        payload.put("deviceId", deviceId);
                        JSONObject c = new JSONObject();
                        c.put("sdpMid", candidate.sdpMid);
                        c.put("sdpMLineIndex", candidate.sdpMLineIndex);
                        c.put("candidate", candidate.sdp);
                        payload.put("candidate", c);
                        socket.emit("screen-candidate", payload);
                        iceCandidateCount++;
                        Log.d(TAG, "ICE candidate sent mid=" + candidate.sdpMid + " #" + iceCandidateCount);
                    } catch (Exception e) {
                        Log.e(TAG, "emit candidate failed", e);
                    }
                }
                @Override public void onIceCandidatesRemoved(IceCandidate[] candidates) {}
                @Override public void onAddStream(org.webrtc.MediaStream stream) {}
                @Override public void onRemoveStream(org.webrtc.MediaStream stream) {}
                @Override public void onDataChannel(DataChannel dc) {
                    Log.i(TAG, "onDataChannel remote name=" + dc.label());
                    attachChannel(dc);
                }
                @Override public void onRenegotiationNeeded() {}
                @Override public void onAddTrack(org.webrtc.RtpReceiver receiver, org.webrtc.MediaStream[] mediaStreams) {}
                @Override public void onConnectionChange(PeerConnection.PeerConnectionState newState) {
                    Log.i(TAG, "connection=" + newState);
                }
            });

            if (peerConnection == null) {
                Log.e(TAG, "createPeerConnection returned null");
                offerInFlight.set(false);
                return;
            }

            DataChannel.Init init = new DataChannel.Init();
            init.ordered = true;
            init.negotiated = false;
            dataChannel = peerConnection.createDataChannel("screen", init);
            attachChannel(dataChannel);

            MediaConstraints constraints = new MediaConstraints();
            peerConnection.createOffer(new SimpleSdpObserver("createOffer") {
                @Override
                public void onCreateSuccess(SessionDescription sessionDescription) {
                    peerConnection.setLocalDescription(new SimpleSdpObserver("setLocalOffer"), sessionDescription);
                    try {
                        if (socket == null || !socket.connected() || parentSocketId == null) {
                            Log.w(TAG, "Cannot emit offer — socket/parent missing");
                            offerInFlight.set(false);
                            return;
                        }
                        JSONObject payload = new JSONObject();
                        payload.put("targetSocketId", parentSocketId);
                        payload.put("deviceId", deviceId);
                        payload.put("target", deviceId); // room fan-out for parent
                        JSONObject offer = new JSONObject();
                        offer.put("type", sessionDescription.type.canonicalForm());
                        offer.put("sdp", sessionDescription.description);
                        payload.put("offer", offer);
                        socket.emit("screen-offer", payload);
                        Log.i(TAG, "screen-offer emitted to parent=" + parentSocketId);
                        scheduleRelayOnlyRetry();
                    } catch (Exception e) {
                        Log.e(TAG, "emit offer failed", e);
                    } finally {
                        offerInFlight.set(false);
                    }
                }
                @Override
                public void onCreateFailure(String error) {
                    Log.e(TAG, "createOffer failed: " + error);
                    offerInFlight.set(false);
                }
            }, constraints);
        } catch (Exception e) {
            Log.e(TAG, "createOfferAndConnect failed", e);
            offerInFlight.set(false);
        }
    }

    private void attachChannel(DataChannel channel) {
        if (channel == null) return;
        dataChannel = channel;
        channel.registerObserver(new DataChannel.Observer() {
            @Override public void onBufferedAmountChange(long previousAmount) {}
            @Override public void onStateChange() {
                DataChannel.State state = channel.state();
                Log.i(TAG, "DataChannel state=" + state);
            }
            @Override public void onMessage(DataChannel.Buffer buffer) {
                // Parent -> child control messages could be added later
            }
        });
    }

    private void sendText(DataChannel channel, String text) {
        ByteBuffer buf = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
        channel.send(new DataChannel.Buffer(buf, false));
    }

    private synchronized void closePeer() {
        try {
            if (dataChannel != null) {
                try { dataChannel.close(); } catch (Exception ignored) {}
                dataChannel = null;
            }
            if (peerConnection != null) {
                try { peerConnection.close(); } catch (Exception ignored) {}
                peerConnection = null;
            }
        } catch (Exception e) {
            Log.e(TAG, "closePeer failed", e);
        }
    }

    private void ensureFactory() {
        if (WEBRTC_INITIALIZED.compareAndSet(false, true)) {
            try {
                PeerConnectionFactory.initialize(
                        PeerConnectionFactory.InitializationOptions.builder(context)
                                .createInitializationOptions());
                Log.i(TAG, "WebRTC factory initialized by ScreenP2P");
            } catch (Exception e) {
                Log.w(TAG, "WebRTC already initialized: " + e.getMessage());
            }
        }
    }


    /** If DataChannel not open within 6s on mobile NAT, rebuild peer with TURN-only ICE. */
    private void scheduleRelayOnlyRetry() {
        if (relayOnlyAttempted) return;
        if (relayRetryRunnable != null) {
            p2pHandler.removeCallbacks(relayRetryRunnable);
        }
        final String parent = parentSocketId;
        relayRetryRunnable = () -> {
            try {
                if (parent == null || !parent.equals(parentSocketId)) return;
                if (isDataChannelOpen()) {
                    Log.i(TAG, "DataChannel open — skip TURN-only retry");
                    return;
                }
                if (relayOnlyAttempted) {
                    Log.e(TAG, "Still no DataChannel after RELAY attempt — TURN servers may be blocked/dead");
                    return;
                }
                relayOnlyAttempted = true;
                preferRelayOnly = true;
                Log.w(TAG, "P2P not open after timeout — renegotiate with TURN-only ICE");
                closeInternalKeepParent();
                forceRenegotiate(parent);
            } catch (Exception e) {
                Log.e(TAG, "relay-only retry failed", e);
            }
        };
        p2pHandler.postDelayed(relayRetryRunnable, 4000L);
    }

    private synchronized void closeInternalKeepParent() {
        try {
            if (dataChannel != null) {
                try { dataChannel.close(); } catch (Exception ignored) {}
                dataChannel = null;
            }
            if (peerConnection != null) {
                try { peerConnection.close(); } catch (Exception ignored) {}
                peerConnection = null;
            }
            offerInFlight.set(false);
        } catch (Exception e) {
            Log.e(TAG, "closeInternalKeepParent", e);
        }
    }

    private synchronized void forceRenegotiate(String parent) {
        this.parentSocketId = parent;
        this.active = true;
        offerInFlight.set(false);
        new Thread(this::createOfferAndConnect, "screen-p2p-relay").start();
    }

    private static List<PeerConnection.IceServer> buildIceServers() {
        List<PeerConnection.IceServer> iceServers = new ArrayList<>();
        // STUN (always)
        iceServers.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer());
        iceServers.add(PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer());
        iceServers.add(PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer());
        iceServers.add(PeerConnection.IceServer.builder("stun:openrelay.metered.ca:80").createIceServer());

        // Open Relay static-auth (HMAC-SHA1) — works without paid API key
        String[] turnCreds = generateOpenRelayCredentials();
        String turnUser = turnCreds[0];
        String turnPass = turnCreds[1];
        String[] turnUrls = new String[] {
            "turn:openrelay.metered.ca:80",
            "turn:openrelay.metered.ca:443",
            "turn:openrelay.metered.ca:443?transport=tcp",
            "turns:openrelay.metered.ca:443",
            "turn:staticauth.openrelay.metered.ca:80",
            "turn:staticauth.openrelay.metered.ca:443",
            "turn:staticauth.openrelay.metered.ca:443?transport=tcp"
        };
        for (String url : turnUrls) {
            iceServers.add(PeerConnection.IceServer.builder(url)
                    .setUsername(turnUser)
                    .setPassword(turnPass)
                    .createIceServer());
        }
        // Legacy static (may still work on some edges)
        iceServers.add(PeerConnection.IceServer.builder("turn:openrelay.metered.ca:80")
                .setUsername("openrelayproject").setPassword("openrelayproject").createIceServer());
        iceServers.add(PeerConnection.IceServer.builder("turn:openrelay.metered.ca:443?transport=tcp")
                .setUsername("openrelayproject").setPassword("openrelayproject").createIceServer());
        return iceServers;
    }

    /** Open Relay static-auth: username=expiry:id, password=base64(hmac_sha1(secret, username)) */
    private static String[] generateOpenRelayCredentials() {
        try {
            long expiry = (System.currentTimeMillis() / 1000L) + 24L * 3600L;
            String username = expiry + ":shadow";
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA1");
            mac.init(new javax.crypto.spec.SecretKeySpec(
                    "openrelayprojectsecret".getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA1"));
            byte[] raw = mac.doFinal(username.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            String password = android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP);
            return new String[]{ username, password };
        } catch (Exception e) {
            return new String[]{ "openrelayproject", "openrelayproject" };
        }
    }

    private static class SimpleSdpObserver implements SdpObserver {
        private final String tag;
        SimpleSdpObserver(String tag) { this.tag = tag; }
        @Override public void onCreateSuccess(SessionDescription sessionDescription) {
            Log.d(TAG, tag + " create success");
        }
        @Override public void onSetSuccess() {
            Log.d(TAG, tag + " set success");
        }
        @Override public void onCreateFailure(String error) {
            Log.e(TAG, tag + " create failure: " + error);
        }
        @Override public void onSetFailure(String error) {
            Log.e(TAG, tag + " set failure: " + error);
        }
    }
}
