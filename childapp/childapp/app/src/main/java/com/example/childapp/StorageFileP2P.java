package com.example.childapp;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;
import org.webrtc.DataChannel;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;

import java.io.File;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import io.socket.client.Socket;

/**
 * Storage file preview over WebRTC DataChannel (same Open Relay TURN as gallery/screen).
 * Socket.IO is signaling only. File bytes go P2P, not HTTP upload.
 */
public class StorageFileP2P {
    private static final String TAG = "StorageP2P";
    private static final String ICE_API = NativeServerConfig.url("/api/ice-servers");
    private static final int CHUNK_BYTES = 16 * 1024;
    private static final long MAX_BYTES = 200L * 1024L * 1024L;
    private static final long OPEN_WAIT_MS = 25000L;
    private static final AtomicBoolean WEBRTC_INITIALIZED = new AtomicBoolean(false);

    private final Context context;
    private final Socket socket;
    private final String deviceId;
    private final Handler main = new Handler(Looper.getMainLooper());

    private volatile PeerConnection peerConnection;
    private volatile DataChannel dataChannel;
    private volatile String activeRequestId;
    private volatile String activeParentSocketId;
    private volatile String activePath;
    private volatile int peerGen = 0;
    private volatile long lastStartAt = 0;
    private volatile String lastStartPath = "";
    private final AtomicBoolean sendStarted = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean parentAck = new AtomicBoolean(false);

    public StorageFileP2P(Context context, Socket socket) {
        this.context = context.getApplicationContext();
        this.socket = socket;
        this.deviceId = this.context.getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
                .getString("device_id", "UNKNOWN").trim().toUpperCase(java.util.Locale.US);
        registerHandlers();
    }

    private JSONObject parseObj(Object[] args) {
        if (args == null || args.length == 0 || args[0] == null) return null;
        Object a = args[0];
        try {
            if (a instanceof JSONObject) return (JSONObject) a;
            if (a instanceof String) {
                String s = ((String) a).trim();
                if (s.startsWith("{")) return new JSONObject(s);
                return null;
            }
            if (a instanceof java.util.Map) return new JSONObject((java.util.Map<?, ?>) a);
            String s = String.valueOf(a);
            if (s.startsWith("{")) return new JSONObject(s);
        } catch (Exception e) {
            Log.w(TAG, "parseObj " + e.getMessage());
        }
        return null;
    }

    private void registerHandlers() {
        if (socket == null) return;
        socket.on("storage-file-request", args -> {
            try {
                JSONObject req = parseObj(args);
                if (req == null) {
                    Log.w(TAG, "storage-file-request bad payload " + (args.length > 0 ? args[0] : "empty"));
                    return;
                }
                String path = req.optString("path", req.optString("filePath", ""));
                String parentId = req.optString("parentSocketId", req.optString("senderSocketId", ""));
                String requestId = req.optString("requestId", UUID.randomUUID().toString());
                Log.i(TAG, "request path=" + path + " req=" + requestId + " parent=" + parentId);
                startTransfer(path, parentId, requestId);
            } catch (Exception e) {
                Log.e(TAG, "storage-file-request", e);
            }
        });
        socket.on("storage-answer", args -> {
            try {
                if (peerConnection == null) return;
                JSONObject data = parseObj(args);
                if (data == null) return;
                JSONObject answer = data.optJSONObject("answer");
                String sdp = answer != null ? answer.optString("sdp", "") : data.optString("sdp", "");
                if (sdp.isEmpty()) return;
                PeerConnection.SignalingState st = peerConnection.signalingState();
                if (st == PeerConnection.SignalingState.STABLE || peerConnection.getRemoteDescription() != null) {
                    Log.i(TAG, "ignore extra answer state=" + st);
                    return;
                }
                Log.i(TAG, "got answer bytes=" + sdp.length());
                peerConnection.setRemoteDescription(new SimpleSdpObserver(),
                        new SessionDescription(SessionDescription.Type.ANSWER, sdp));
            } catch (Exception e) {
                Log.e(TAG, "storage-answer", e);
            }
        });
        socket.on("storage-candidate", args -> {
            try {
                if (peerConnection == null) return;
                JSONObject data = parseObj(args);
                if (data == null) return;
                JSONObject c = data.optJSONObject("candidate");
                String cand = c != null ? c.optString("candidate", "") : data.optString("candidate", "");
                if (cand.isEmpty()) return;
                String mid = c != null ? c.optString("sdpMid", "0") : data.optString("sdpMid", "0");
                int mline = c != null ? c.optInt("sdpMLineIndex", 0) : data.optInt("sdpMLineIndex", 0);
                peerConnection.addIceCandidate(new IceCandidate(mid, mline, cand));
            } catch (Exception e) {
                Log.e(TAG, "storage-candidate", e);
            }
        });
        socket.on("storage-file-close", args -> closePeer("parent-close"));
    }

    /** Also used when parent still sends the old storage_file: command. */
    public void startFromCommand(String path) {
        startTransfer(path, "", UUID.randomUUID().toString());
    }

    private void startTransfer(String path, String parentSocketId, String requestId) {
        if (path == null || path.trim().isEmpty()) {
            emitError(requestId, parentSocketId, "No file path");
            return;
        }
        String p = path.trim();
        long now = System.currentTimeMillis();
        if (p.equals(lastStartPath) && now - lastStartAt < 4000L) {
            if (parentSocketId != null && !parentSocketId.isEmpty()) activeParentSocketId = parentSocketId;
            Log.i(TAG, "skip duplicate start " + p + " keepReq=" + activeRequestId);
            return;
        }
        lastStartPath = p;
        lastStartAt = now;
        closePeer("new-request");
        activePath = path.trim();
        activeParentSocketId = parentSocketId;
        activeRequestId = requestId;
        sendStarted.set(false);
        closed.set(false);
        parentAck.set(false);
        final int gen = ++peerGen;
        new Thread(() -> setupPeer(gen), "storage-p2p").start();
    }

    private void setupPeer(int gen) {
        try {
            File file = new StorageManager(context).getFile(activePath);
            if (file == null || !file.exists() || !file.isFile()) {
                emitError(activeRequestId, activeParentSocketId, "File not found");
                return;
            }
            if (file.length() > MAX_BYTES) {
                emitError(activeRequestId, activeParentSocketId, "File too large (max 200MB)");
                return;
            }
            if (WEBRTC_INITIALIZED.compareAndSet(false, true)) {
                try {
                    PeerConnectionFactory.initialize(
                            PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions());
                } catch (Exception initErr) {
                    Log.w(TAG, "WebRTC already init: " + initErr.getMessage());
                }
            }
            PeerConnectionFactory factory = PeerConnectionFactory.builder().createPeerConnectionFactory();
            List<PeerConnection.IceServer> ice = buildIceServers();
            PeerConnection.RTCConfiguration config = new PeerConnection.RTCConfiguration(ice);
            config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
            config.iceCandidatePoolSize = 8;
            config.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY;
            config.iceTransportsType = PeerConnection.IceTransportsType.ALL;
            peerConnection = factory.createPeerConnection(config, new PeerConnection.Observer() {
                @Override public void onIceCandidate(IceCandidate candidate) { emitCandidate(candidate); }
                @Override public void onDataChannel(DataChannel channel) { attachChannel(channel, gen); }
                @Override public void onIceConnectionChange(PeerConnection.IceConnectionState state) {
                    Log.i(TAG, "ICE " + state);
                    if (state == PeerConnection.IceConnectionState.FAILED) {
                        emitError(activeRequestId, activeParentSocketId, "WebRTC ICE failed");
                    }
                }
                @Override public void onSignalingChange(PeerConnection.SignalingState s) {}
                @Override public void onIceConnectionReceivingChange(boolean b) {}
                @Override public void onIceGatheringChange(PeerConnection.IceGatheringState s) {}
                @Override public void onIceCandidatesRemoved(IceCandidate[] c) {}
                @Override public void onAddStream(org.webrtc.MediaStream s) {}
                @Override public void onRemoveStream(org.webrtc.MediaStream s) {}
                @Override public void onRenegotiationNeeded() {}
                @Override public void onAddTrack(org.webrtc.RtpReceiver r, org.webrtc.MediaStream[] m) {}
            });
            if (peerConnection == null) throw new IllegalStateException("PeerConnection unavailable");
            final PeerConnection myPc = peerConnection;
            DataChannel.Init init = new DataChannel.Init();
            init.ordered = true;
            attachChannel(myPc.createDataChannel("storage", init), gen);
            myPc.createOffer(new SimpleSdpObserver() {
                @Override public void onCreateSuccess(SessionDescription offer) {
                    myPc.setLocalDescription(new SimpleSdpObserver() {
                        @Override public void onSetSuccess() {
                            Log.i(TAG, "offer ready req=" + activeRequestId);
                            emitOffer(offer);
                        }
                    }, offer);
                }
            }, new MediaConstraints());
            long start = System.currentTimeMillis();
            while (gen == peerGen && !closed.get() && System.currentTimeMillis() - start < OPEN_WAIT_MS) {
                DataChannel dc = dataChannel;
                if (dc != null && dc.state() == DataChannel.State.OPEN) return;
                Thread.sleep(200);
            }
            if (gen == peerGen && (dataChannel == null || dataChannel.state() != DataChannel.State.OPEN)) {
                emitError(activeRequestId, activeParentSocketId, "WebRTC connect timeout");
            }
        } catch (Exception e) {
            Log.e(TAG, "setupPeer", e);
            emitError(activeRequestId, activeParentSocketId, e.getMessage());
        }
    }

    private void attachChannel(DataChannel channel, int gen) {
        dataChannel = channel;
        channel.registerObserver(new DataChannel.Observer() {
            @Override public void onBufferedAmountChange(long previousAmount) {}
            @Override public void onStateChange() {
                Log.i(TAG, "DC " + channel.state());
                if (channel.state() == DataChannel.State.OPEN) startSend(channel, gen);
            }
            @Override public void onMessage(DataChannel.Buffer buffer) {
                try {
                    ByteBuffer data = buffer.data;
                    byte[] raw = new byte[data.remaining()];
                    data.get(raw);
                    String s = new String(raw, java.nio.charset.StandardCharsets.UTF_8);
                    if (s.contains("\"ack\"") || s.contains("kind\":\"ack")) parentAck.set(true);
                } catch (Exception ignored) {}
            }
        });
        if (channel.state() == DataChannel.State.OPEN) startSend(channel, gen);
    }

    private void startSend(DataChannel channel, int gen) {
        if (!sendStarted.compareAndSet(false, true)) return;
        new Thread(() -> sendFile(channel, gen), "storage-send").start();
    }

    private void sendFile(DataChannel channel, int gen) {
        File file = new StorageManager(context).getFile(activePath);
        try {
            if (file == null || !file.exists()) {
                sendText(channel, new JSONObject().put("kind", "error").put("error", "File not found").toString());
                return;
            }
            String mime = guessMime(file.getName());
            JSONObject meta = new JSONObject();
            meta.put("kind", "meta");
            meta.put("requestId", activeRequestId);
            meta.put("path", activePath);
            meta.put("name", file.getName());
            meta.put("mime", mime);
            meta.put("size", file.length());
            sendText(channel, meta.toString());
            byte[] buf = new byte[CHUNK_BYTES];
            try (FileInputStream fis = new FileInputStream(file)) {
                int n;
                while (gen == peerGen && (n = fis.read(buf)) > 0) {
                    if (channel.state() != DataChannel.State.OPEN) throw new IllegalStateException("channel closed");
                    while (channel.bufferedAmount() > 512L * 1024L && channel.state() == DataChannel.State.OPEN) {
                        Thread.sleep(15);
                    }
                    byte[] piece = java.util.Arrays.copyOf(buf, n);
                    if (!channel.send(new DataChannel.Buffer(ByteBuffer.wrap(piece), true))) {
                        throw new IllegalStateException("chunk rejected");
                    }
                }
            }
            drainChannel(channel, 90000);
            sendText(channel, new JSONObject().put("kind", "done").put("requestId", activeRequestId).put("size", file.length()).toString());
            drainChannel(channel, 20000);
            Log.i(TAG, "sent " + file.length() + " bytes " + file.getName() + " waiting ack");
            long ackWait = System.currentTimeMillis();
            while (!parentAck.get() && channel.state() == DataChannel.State.OPEN && System.currentTimeMillis() - ackWait < 20000) {
                Thread.sleep(50);
            }
            Log.i(TAG, "ack=" + parentAck.get() + " buf=" + channel.bufferedAmount());
            Thread.sleep(400);
            closePeer("done");
        } catch (Exception e) {
            Log.e(TAG, "sendFile", e);
            try {
                sendText(channel, new JSONObject().put("kind", "error").put("error", String.valueOf(e.getMessage())).toString());
            } catch (Exception ignored) {}
            emitError(activeRequestId, activeParentSocketId, e.getMessage());
        }
    }

    private void drainChannel(DataChannel channel, long timeoutMs) {
        long start = System.currentTimeMillis();
        while (channel != null && channel.state() == DataChannel.State.OPEN
                && channel.bufferedAmount() > 0
                && System.currentTimeMillis() - start < timeoutMs) {
            try { Thread.sleep(30); } catch (InterruptedException ie) { break; }
        }
    }

    private void emitOffer(SessionDescription offer) {
        try {
            JSONObject o = baseEvent();
            o.put("path", activePath == null ? "" : activePath);
            o.put("offer", new JSONObject().put("type", "offer").put("sdp", offer.description));
            socket.emit("storage-offer", o);
            Log.i(TAG, "emitted storage-offer req=" + activeRequestId + " path=" + activePath);
        } catch (Exception e) {
            Log.e(TAG, "emitOffer", e);
        }
    }

    private void emitCandidate(IceCandidate c) {
        try {
            JSONObject o = baseEvent();
            o.put("candidate", new JSONObject()
                    .put("sdpMid", c.sdpMid)
                    .put("sdpMLineIndex", c.sdpMLineIndex)
                    .put("candidate", c.sdp));
            socket.emit("storage-candidate", o);
        } catch (Exception ignored) {}
    }

    private void emitError(String requestId, String parentId, String message) {
        try {
            if (socket == null) return;
            JSONObject o = new JSONObject();
            o.put("requestId", requestId == null ? "" : requestId);
            o.put("deviceId", deviceId);
            o.put("target", deviceId);
            if (parentId != null && !parentId.isEmpty()) o.put("targetSocketId", parentId);
            o.put("error", message == null ? "failed" : message);
            socket.emit("storage-error", o);
        } catch (Exception ignored) {}
    }

    private JSONObject baseEvent() throws Exception {
        JSONObject o = new JSONObject();
        o.put("requestId", activeRequestId);
        o.put("deviceId", deviceId);
        o.put("target", deviceId);
        if (activeParentSocketId != null && !activeParentSocketId.isEmpty()) {
            o.put("targetSocketId", activeParentSocketId);
        }
        return o;
    }

    private static void sendText(DataChannel channel, String text) {
        channel.send(new DataChannel.Buffer(
                ByteBuffer.wrap(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)), false));
    }

    public void closePeer(String reason) {
        closed.set(true);
        peerGen++;
        sendStarted.set(false);
        Log.i(TAG, "closePeer " + reason);
        final DataChannel dc = dataChannel;
        final PeerConnection pc = peerConnection;
        dataChannel = null;
        peerConnection = null;
        main.post(() -> {
            try { if (dc != null) dc.close(); } catch (Exception ignored) {}
            try { if (pc != null) pc.close(); } catch (Exception ignored) {}
        });
    }

    private static String guessMime(String name) {
        String n = name == null ? "" : name.toLowerCase(java.util.Locale.US);
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".mkv")) return "video/x-matroska";
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".m4a")) return "audio/mp4";
        if (n.endsWith(".aac")) return "audio/aac";
        if (n.endsWith(".wav")) return "audio/wav";
        if (n.endsWith(".ogg")) return "audio/ogg";
        return "application/octet-stream";
    }

    private static List<PeerConnection.IceServer> buildIceServers() {
        List<PeerConnection.IceServer> fromServer = fetchIceServersFromServer();
        if (fromServer != null && !fromServer.isEmpty()) return fromServer;
        return buildLocalIceServers();
    }

    /** Shared STUN/TURN config for the other P2P managers (gallery). */
    public static List<PeerConnection.IceServer> buildPublicIceServers() {
        return buildIceServers();
    }

    private static List<PeerConnection.IceServer> fetchIceServersFromServer() {
        java.net.HttpURLConnection conn = null;
        try {
            java.net.URL url = new java.net.URL(ICE_API);
            conn = (java.net.HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "application/json");
            if (conn.getResponseCode() != 200) return null;
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            java.io.InputStream in = conn.getInputStream();
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            JSONObject root = new JSONObject(bos.toString("UTF-8"));
            org.json.JSONArray arr = root.optJSONArray("iceServers");
            if (arr == null || arr.length() == 0) return null;
            List<PeerConnection.IceServer> list = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject s = arr.getJSONObject(i);
                Object urlsObj = s.opt("urls");
                String username = s.optString("username", "");
                String credential = s.optString("credential", s.optString("password", ""));
                List<String> urls = new ArrayList<>();
                if (urlsObj instanceof org.json.JSONArray) {
                    org.json.JSONArray ua = (org.json.JSONArray) urlsObj;
                    for (int j = 0; j < ua.length(); j++) urls.add(ua.getString(j));
                } else if (urlsObj != null) {
                    urls.add(String.valueOf(urlsObj));
                }
                for (String u : urls) {
                    PeerConnection.IceServer.Builder b = PeerConnection.IceServer.builder(u);
                    if (username != null && !username.isEmpty()) b.setUsername(username).setPassword(credential);
                    list.add(b.createIceServer());
                }
            }
            return list;
        } catch (Exception e) {
            Log.w(TAG, "ICE fetch: " + e.getMessage());
            return null;
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Exception ignored) {}
        }
    }

    private static List<PeerConnection.IceServer> buildLocalIceServers() {
        List<PeerConnection.IceServer> ice = new ArrayList<>();
        ice.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer());
        ice.add(PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer());
        ice.add(PeerConnection.IceServer.builder("stun:openrelay.metered.ca:80").createIceServer());
        String[] creds = generateOpenRelayCredentials();
        String[] urls = new String[] {
                "turn:openrelay.metered.ca:80",
                "turn:openrelay.metered.ca:443",
                "turn:openrelay.metered.ca:443?transport=tcp",
                "turns:openrelay.metered.ca:443",
                "turn:staticauth.openrelay.metered.ca:80",
                "turn:staticauth.openrelay.metered.ca:443",
                "turn:staticauth.openrelay.metered.ca:443?transport=tcp"
        };
        for (String u : urls) {
            ice.add(PeerConnection.IceServer.builder(u).setUsername(creds[0]).setPassword(creds[1]).createIceServer());
        }
        ice.add(PeerConnection.IceServer.builder("turn:openrelay.metered.ca:80")
                .setUsername("openrelayproject").setPassword("openrelayproject").createIceServer());
        ice.add(PeerConnection.IceServer.builder("turn:openrelay.metered.ca:443?transport=tcp")
                .setUsername("openrelayproject").setPassword("openrelayproject").createIceServer());
        return ice;
    }

    private static String[] generateOpenRelayCredentials() {
        try {
            long expiry = (System.currentTimeMillis() / 1000L) + 24L * 3600L;
            String username = expiry + ":storage";
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA1");
            mac.init(new javax.crypto.spec.SecretKeySpec(
                    "openrelayprojectsecret".getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA1"));
            byte[] raw = mac.doFinal(username.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            String password = android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP);
            return new String[] { username, password };
        } catch (Exception e) {
            return new String[] { "openrelayproject", "openrelayproject" };
        }
    }

    private static class SimpleSdpObserver implements SdpObserver {
        @Override public void onCreateSuccess(SessionDescription s) {}
        @Override public void onSetSuccess() {}
        @Override public void onCreateFailure(String error) { Log.e(TAG, "sdp create " + error); }
        @Override public void onSetFailure(String error) { Log.e(TAG, "sdp set " + error); }
    }
}
