package com.example.childapp;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.provider.MediaStore;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.webrtc.DataChannel;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import io.socket.client.Socket;

/**
 * Gallery photos over a WebRTC DataChannel (P2P first). Socket.IO is used for
 * signaling only. The frames sent on the channel match the protocol the
 * parent page already understands (kind:manifest / file-start / binary
 * chunks / file-end / gallery-complete). This is the FAST path — the
 * Socket.IO relay (GalleryUploader) stays as the automatic fallback when
 * P2P cannot connect (blocked NAT, TURN down, etc.).
 */
public class GalleryP2PManager {
    private static final String TAG = "GalleryP2P";
    private static final int CHUNK_BYTES = 16 * 1024;
    private static final long MAX_P2P_ITEM_BYTES = 25L * 1024L * 1024L;
    private static final long OPEN_WAIT_MS = 25000L;
    private static final int MAX_P2P_ITEMS = 500;
    /** Photos up to this size are sent as ORIGINAL bytes (no re-encode). */
    private static final int RAW_IMAGE_BYTES = 8 * 1024 * 1024;
    private static final AtomicBoolean WEBRTC_INITIALIZED = new AtomicBoolean(false);

    private final Context context;
    private final Socket socket;
    private final String deviceId;

    private volatile PeerConnection peerConnection;
    private volatile DataChannel dataChannel;
    private volatile String activeRequestId;
    private volatile String activeParentSocketId;
    private volatile int activeOffset;
    private volatile int activeLimit;
    private volatile int peerGen = 0;
    private final AtomicBoolean sendStarted = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final List<IceCandidate> pendingCandidates = new ArrayList<>();
    private volatile boolean remoteDescriptionSet = false;
    /** Legacy gallery-* signaling is the proven wire protocol used by the reference app. */
    private volatile boolean legacyProtocol = false;

    public GalleryP2PManager(Context context, Socket socket) {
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
        socket.on("gallery-request", args -> {
            try {
                JSONObject req = parseObj(args);
                if (req == null) return;
                legacyProtocol = true;
                String parentId = req.optString("parentSocketId", req.optString("senderSocketId", ""));
                String requestId = req.optString("requestId", UUID.randomUUID().toString());
                int offset = Math.max(0, req.optInt("offset", 0));
                int limit = Math.min(MAX_P2P_ITEMS, Math.max(1, req.optInt("limit", 100)));
                startTransfer(requestId, parentId, offset, limit);
            } catch (Exception e) { Log.e(TAG, "gallery-request", e); }
        });
        socket.on("gallery-p2p-request", args -> {
            try {
                JSONObject req = parseObj(args);
                if (req == null) return;
                legacyProtocol = false;
                String parentId = req.optString("parentSocketId", req.optString("senderSocketId", ""));
                String requestId = req.optString("requestId", UUID.randomUUID().toString());
                int offset = Math.max(0, req.optInt("offset", 0));
                int limit = req.optInt("limit", 100);
                if (limit <= 0) limit = 100;
                limit = Math.min(limit, MAX_P2P_ITEMS);
                Log.i(TAG, "P2P request id=" + requestId + " parent=" + parentId
                        + " offset=" + offset + " limit=" + limit);
                startTransfer(requestId, parentId, offset, limit);
            } catch (Exception e) {
                Log.e(TAG, "gallery-p2p-request", e);
            }
        });
        socket.on("gallery-p2p-answer", args -> {
            try {
                if (peerConnection == null) return;
                JSONObject data = parseObj(args);
                if (data == null) return;
                String incomingRequestId = data.optString("requestId", "");
                if (!incomingRequestId.isEmpty() && !incomingRequestId.equals(activeRequestId)) return;
                JSONObject answer = data.optJSONObject("answer");
                String sdp = answer != null ? answer.optString("sdp", "") : data.optString("sdp", "");
                if (sdp == null || sdp.isEmpty()) return;
                PeerConnection.SignalingState st = peerConnection.signalingState();
                if (st != PeerConnection.SignalingState.HAVE_LOCAL_OFFER) {
                    Log.i(TAG, "ignore extra answer state=" + st);
                    return;
                }
                Log.i(TAG, "got answer bytes=" + sdp.length());
                peerConnection.setRemoteDescription(new SimpleSdpObserver() {
                    @Override public void onSetSuccess() {
                        remoteDescriptionSet = true;
                        List<IceCandidate> queued;
                        synchronized (pendingCandidates) {
                            queued = new ArrayList<>(pendingCandidates);
                            pendingCandidates.clear();
                        }
                        for (IceCandidate candidate : queued) {
                            try { peerConnection.addIceCandidate(candidate); }
                            catch (Exception e) { Log.w(TAG, "queued ICE failed: " + e.getMessage()); }
                        }
                    }
                },
                        new SessionDescription(SessionDescription.Type.ANSWER, sdp));
            } catch (Exception e) {
                Log.e(TAG, "gallery-p2p-answer", e);
            }
        });
        socket.on("gallery-p2p-candidate", args -> {
            try {
                if (peerConnection == null) return;
                JSONObject data = parseObj(args);
                if (data == null) return;
                String incomingRequestId = data.optString("requestId", "");
                if (!incomingRequestId.isEmpty() && !incomingRequestId.equals(activeRequestId)) return;
                JSONObject c = data.optJSONObject("candidate");
                String cand = c != null ? c.optString("candidate", "") : data.optString("candidate", "");
                if (cand == null || cand.isEmpty()) return;
                String mid = c != null ? c.optString("sdpMid", "0") : data.optString("sdpMid", "0");
                int mline = c != null ? c.optInt("sdpMLineIndex", 0) : data.optInt("sdpMLineIndex", 0);
                IceCandidate candidate = new IceCandidate(mid, mline, cand);
                if (!remoteDescriptionSet) {
                    synchronized (pendingCandidates) { pendingCandidates.add(candidate); }
                } else {
                    peerConnection.addIceCandidate(candidate);
                }
            } catch (Exception e) {
                Log.e(TAG, "gallery-p2p-candidate", e);
            }
        });
        socket.on("gallery-answer", args -> {
            try {
                legacyProtocol = true;
                if (peerConnection == null) return;
                JSONObject data = parseObj(args);
                if (data == null) return;
                String incomingRequestId = data.optString("requestId", "");
                if (!incomingRequestId.isEmpty() && !incomingRequestId.equals(activeRequestId)) return;
                JSONObject answer = data.optJSONObject("answer");
                String sdp = answer != null ? answer.optString("sdp", "") : data.optString("sdp", "");
                if (sdp == null || sdp.isEmpty()) return;
                PeerConnection.SignalingState st = peerConnection.signalingState();
                if (st != PeerConnection.SignalingState.HAVE_LOCAL_OFFER) {
                    Log.i(TAG, "ignore extra answer state=" + st);
                    return;
                }
                Log.i(TAG, "got answer bytes=" + sdp.length());
                peerConnection.setRemoteDescription(new SimpleSdpObserver() {
                    @Override public void onSetSuccess() {
                        remoteDescriptionSet = true;
                        List<IceCandidate> queued;
                        synchronized (pendingCandidates) {
                            queued = new ArrayList<>(pendingCandidates);
                            pendingCandidates.clear();
                        }
                        for (IceCandidate candidate : queued) {
                            try { peerConnection.addIceCandidate(candidate); }
                            catch (Exception e) { Log.w(TAG, "queued ICE failed: " + e.getMessage()); }
                        }
                    }
                },
                        new SessionDescription(SessionDescription.Type.ANSWER, sdp));
            } catch (Exception e) {
                Log.e(TAG, "gallery-answer", e);
            }
        });
        socket.on("gallery-candidate", args -> {
            try {
                legacyProtocol = true;
                if (peerConnection == null) return;
                JSONObject data = parseObj(args);
                if (data == null) return;
                String incomingRequestId = data.optString("requestId", "");
                if (!incomingRequestId.isEmpty() && !incomingRequestId.equals(activeRequestId)) return;
                JSONObject c = data.optJSONObject("candidate");
                String cand = c != null ? c.optString("candidate", "") : data.optString("candidate", "");
                if (cand == null || cand.isEmpty()) return;
                String mid = c != null ? c.optString("sdpMid", "0") : data.optString("sdpMid", "0");
                int mline = c != null ? c.optInt("sdpMLineIndex", 0) : data.optInt("sdpMLineIndex", 0);
                IceCandidate candidate = new IceCandidate(mid, mline, cand);
                if (!remoteDescriptionSet) {
                    synchronized (pendingCandidates) { pendingCandidates.add(candidate); }
                } else {
                    peerConnection.addIceCandidate(candidate);
                }
            } catch (Exception e) {
                Log.e(TAG, "gallery-candidate", e);
            }
        });
        socket.on("gallery-p2p-close", args -> closePeer("parent-close"));
        socket.on("stop_gallery", args -> closePeer("stop_gallery"));
    }

    private void startTransfer(String requestId, String parentSocketId, int offset, int limit) {
        if (socket == null || !socket.connected()) {
            emitError(requestId, parentSocketId, "Child socket not connected");
            return;
        }
        closePeer("new-request");
        activeRequestId = requestId;
        activeParentSocketId = parentSocketId;
        activeOffset = offset;
        activeLimit = limit;
        remoteDescriptionSet = false;
        synchronized (pendingCandidates) { pendingCandidates.clear(); }
        sendStarted.set(false);
        closed.set(false);
        final int gen = ++peerGen;
        new Thread(() -> setupPeer(gen, offset, limit), "gallery-p2p").start();
    }

    private void setupPeer(int gen, int offset, int limit) {
        try {
            if (WEBRTC_INITIALIZED.compareAndSet(false, true)) {
                try {
                    PeerConnectionFactory.initialize(
                            PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions());
                } catch (Exception initErr) {
                    Log.w(TAG, "WebRTC already init: " + initErr.getMessage());
                }
            }
            PeerConnectionFactory factory = PeerConnectionFactory.builder().createPeerConnectionFactory();
            List<PeerConnection.IceServer> ice = StorageFileP2P.buildPublicIceServers();
            PeerConnection.RTCConfiguration config = new PeerConnection.RTCConfiguration(ice);
            config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
            config.iceCandidatePoolSize = 8;
            config.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY;
            peerConnection = factory.createPeerConnection(config, new PeerConnection.Observer() {
                @Override public void onIceCandidate(IceCandidate candidate) { emitCandidate(candidate); }
                @Override public void onDataChannel(DataChannel channel) { attachChannel(channel, gen); }
                @Override public void onIceConnectionChange(PeerConnection.IceConnectionState state) {
                    Log.i(TAG, "ICE " + state);
                    if (state == PeerConnection.IceConnectionState.FAILED) {
                        emitError(activeRequestId, activeParentSocketId, "WebRTC ICE failed — use relay");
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
            attachChannel(myPc.createDataChannel("gallery", init), gen);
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
                try { Thread.sleep(200); } catch (InterruptedException ie) { return; }
            }
            if (gen == peerGen && (dataChannel == null || dataChannel.state() != DataChannel.State.OPEN)) {
                emitError(activeRequestId, activeParentSocketId, "WebRTC connect timeout — use relay");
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
            @Override public void onMessage(DataChannel.Buffer buffer) {}
        });
        if (channel.state() == DataChannel.State.OPEN) startSend(channel, gen);
    }

    private void startSend(DataChannel channel, int gen) {
        if (!sendStarted.compareAndSet(false, true)) return;
        new Thread(() -> sendGallery(channel, gen), "gallery-p2p-send").start();
    }

    private void sendGallery(DataChannel channel, int gen) {
        try {
            List<P2PItem> items = readImages(activeRequestId, activeOffset, activeLimit);
            // manifest — same frame shape the parent page already parses
            JSONArray arr = new JSONArray();
            for (P2PItem item : items) {
                arr.put(new JSONObject()
                        .put("id", item.id)
                        .put("name", item.name)
                        .put("mime", item.mime)
                        .put("size", item.size)
                        .put("modifiedAt", item.modifiedAt)
                        .put("type", "image"));
            }
            sendText(channel, new JSONObject()
                    .put("kind", "manifest")
                    .put("mediaType", "images")
                    .put("items", arr).toString());
            Log.i(TAG, "P2P manifest sent items=" + items.size());

            int sent = 0;
            for (P2PItem item : items) {
                if (gen != peerGen || closed.get()) return;
                if (channel.state() != DataChannel.State.OPEN) {
                    Log.w(TAG, "channel closed mid-transfer at item " + item.id);
                    return;
                }
                while (GalleryUploader.isScreenSharingActive && channel.state() == DataChannel.State.OPEN) {
                    try { Thread.sleep(2000L); } catch (InterruptedException ie) { return; }
                }
                byte[] bytes = loadOriginalBytes(item.uri);
                if (bytes == null || bytes.length == 0) continue;
                sendText(channel, new JSONObject()
                        .put("kind", "file-start")
                        .put("id", item.id)
                        .put("size", bytes.length)
                        .put("totalChunks", (bytes.length + CHUNK_BYTES - 1) / CHUNK_BYTES).toString());
                int off = 0;
                while (off < bytes.length) {
                    if (gen != peerGen || channel.state() != DataChannel.State.OPEN) return;
                    int len = Math.min(CHUNK_BYTES, bytes.length - off);
                    // Backpressure: keep the send buffer bounded
                    while (channel.bufferedAmount() > 1024L * 1024L
                            && channel.state() == DataChannel.State.OPEN) {
                        try { Thread.sleep(10); } catch (InterruptedException ie) { return; }
                    }
                    // WebRTC expects a zero-based view of the exact chunk.
                    // The reference app uses slice(); passing a wrapped buffer
                    // with a non-zero position can make native WebRTC skip or
                    // misread image payloads on some Android devices.
                    ByteBuffer chunk = ByteBuffer.wrap(bytes, off, len).slice();
                    if (!channel.send(new DataChannel.Buffer(chunk, true))) {
                        Log.e(TAG, "chunk rejected id=" + item.id);
                        return;
                    }
                    off += len;
                }
                drain(channel, 60000);
                sendText(channel, new JSONObject().put("kind", "file-end").put("id", item.id).toString());
                sent++;
                if (sent % 10 == 0) Log.d(TAG, "P2P progress " + sent + "/" + items.size());
            }
            drain(channel, 60000);
            sendText(channel, new JSONObject()
                    .put("kind", "gallery-complete").put("count", sent).toString());
            Log.i(TAG, "P2P gallery complete sent=" + sent);
            Thread.sleep(500);
            closePeer("done");
        } catch (Exception e) {
            Log.e(TAG, "sendGallery", e);
            emitError(activeRequestId, activeParentSocketId, e.getMessage());
        }
    }

    private void drain(DataChannel channel, long timeoutMs) {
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
            o.put("offer", new JSONObject().put("type", "offer").put("sdp", offer.description));
            socket.emit(legacyProtocol ? "gallery-offer" : "gallery-p2p-offer", o);
            Log.i(TAG, "emitted gallery-p2p-offer req=" + activeRequestId);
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
            socket.emit(legacyProtocol ? "gallery-candidate" : "gallery-p2p-candidate", o);
        } catch (Exception ignored) {}
    }

    private void emitError(String requestId, String parentId, String message) {
        try {
            if (socket == null) return;
            JSONObject o = new JSONObject();
            o.put("requestId", requestId == null ? "" : requestId);
            o.put("deviceId", deviceId);
            if (parentId != null && !parentId.isEmpty()) o.put("targetSocketId", parentId);
            o.put("error", message == null ? "p2p failed" : message);
            socket.emit("gallery-p2p-error", o);
        } catch (Exception ignored) {}
    }

    private JSONObject baseEvent() throws Exception {
        JSONObject o = new JSONObject();
        o.put("requestId", activeRequestId);
        o.put("deviceId", deviceId);
        if (activeParentSocketId != null && !activeParentSocketId.isEmpty()) {
            o.put("targetSocketId", activeParentSocketId);
        }
        return o;
    }

    private static void sendText(DataChannel channel, String text) {
        for (int i = 0; i < 3; i++) {
            try {
                if (channel.send(new DataChannel.Buffer(
                        ByteBuffer.wrap(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)), false))) {
                    return;
                }
            } catch (Exception ignored) {}
            try { Thread.sleep(50); } catch (InterruptedException ie) { return; }
        }
        Log.w(TAG, "sendText failed: " + (text.length() > 64 ? text.substring(0, 64) : text));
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
        remoteDescriptionSet = false;
        synchronized (pendingCandidates) { pendingCandidates.clear(); }
        try { if (dc != null) dc.close(); } catch (Exception ignored) {}
        try { if (pc != null) pc.close(); } catch (Exception ignored) {}
    }

    // ────────────────────────── item reading ──────────────────────────

    private static class P2PItem {
        final String id, name, mime;
        final long modifiedAt, size;
        final Uri uri;
        P2PItem(String id, String name, String mime, long modifiedAt, long size, Uri uri) {
            this.id = id; this.name = name; this.mime = mime;
            this.modifiedAt = modifiedAt; this.size = size; this.uri = uri;
        }
    }

    private List<P2PItem> readImages(String requestId, int offset, int limit) {
        List<P2PItem> result = new ArrayList<>();
        try {
            ContentResolver resolver = context.getContentResolver();
            Cursor cursor = resolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, null,
                    null, null, MediaStore.Images.Media.DATE_ADDED + " DESC");
            if (cursor == null) return result;
            try {
                int skipped = 0;
                while (cursor.moveToNext()) {
                    if (result.size() >= limit) break;
                    String id = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID));
                    long modified = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)) * 1000L;
                    long size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE));
                    String name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME));
                    String mime = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE));
                    if (skipped < offset) { skipped++; continue; }
                    if (size > MAX_P2P_ITEM_BYTES) continue;
                    Uri uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, Long.parseLong(id));
                    result.add(new P2PItem(id, name == null ? "photo_" + id + ".jpg" : name,
                            mime == null ? "image/jpeg" : mime, modified, size, uri));
                }
            } finally {
                cursor.close();
            }
        } catch (Exception e) {
            Log.e(TAG, "readImages", e);
        }
        return result;
    }

    /** ORIGINAL bytes when reasonably sized; single full-color downscale for huge photos. */
    private byte[] loadOriginalBytes(Uri uri) {
        InputStream in = null;
        try {
            ContentResolver resolver = context.getContentResolver();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            in = resolver.openInputStream(uri);
            if (in == null) return null;
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
                if (out.size() > MAX_P2P_ITEM_BYTES) break; // will fail size filter anyway
            }
            byte[] raw = out.toByteArray();
            if (raw.length > 0 && raw.length <= RAW_IMAGE_BYTES) return raw;
            // Oversized (> 8MB): downscale once, full color (no RGB_565 corruption)
            try {
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inSampleSize = 4;
                options.inPreferredConfig = Bitmap.Config.ARGB_8888;
                Bitmap bitmap = BitmapFactory.decodeByteArray(raw, 0, raw.length, options);
                if (bitmap == null) return raw.length <= MAX_P2P_ITEM_BYTES ? raw : null;
                ByteArrayOutputStream scaled = new ByteArrayOutputStream();
                bitmap.compress(Bitmap.CompressFormat.JPEG, 85, scaled);
                bitmap.recycle();
                return scaled.toByteArray();
            } catch (OutOfMemoryError oom) {
                System.gc();
                return null;
            }
        } catch (Exception e) {
            Log.w(TAG, "loadOriginalBytes: " + e.getMessage());
            return null;
        } finally {
            try { if (in != null) in.close(); } catch (Exception ignored) {}
        }
    }

    private static class SimpleSdpObserver implements SdpObserver {
        @Override public void onCreateSuccess(SessionDescription s) {}
        @Override public void onSetSuccess() {}
        @Override public void onCreateFailure(String error) { Log.e(TAG, "sdp create " + error); }
        @Override public void onSetFailure(String error) { Log.e(TAG, "sdp set " + error); }
    }
}
