package com.example.childapp;

import android.content.ContentResolver;
import android.content.Context;
import android.content.ContentUris;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.security.MessageDigest;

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
import java.util.Collections;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import io.socket.client.Socket;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.RequestBody;
import okio.BufferedSink;
import okhttp3.ResponseBody;
import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;
import retrofit2.Retrofit;
import retrofit2.converter.gson.GsonConverterFactory;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;

/** Gallery photos: WebRTC DataChannel (P2P) only. No Socket.IO relay. Cloudinary only on explicit parent request. */
public class GalleryUploader {
    private static final String TAG = "GalleryP2P";
    private static final String BASE_URL = NativeServerConfig.baseUrl();
    private static final int MAX_ITEMS = 5500;
    private static final int MAX_IMAGES = 5000;
    private static final int MAX_VIDEOS = 500;
    private static final long MAX_ITEM_BYTES = 100L * 1024L * 1024L; // 100MB per video/photo for Cloudinary
    private static final int CHUNK_BYTES = 16 * 1024;
    private static final long REQUEST_TIMEOUT_MS = 35_000L; // Redmi/MIUI NAT needs more ICE time

    private final Context context;
    private final ApiService apiService;
    private final String deviceId;
    private final Socket socket;
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private volatile PeerConnection peerConnection;
    private volatile DataChannel dataChannel;
    private volatile String activeRequestId;
    private volatile String activeParentSocketId;
    private volatile String activeMediaType = "images";
    private volatile List<GalleryItem> activeItems = Collections.emptyList();
    private volatile boolean fallbackStarted;
    private volatile boolean transferCompleted;
    private volatile boolean relayActive;
    private final AtomicBoolean sendStarted = new AtomicBoolean(false);
    // ── Relay flow-control (ack per chunk): parent confirms every received
    //    chunk via gallery-relay-ack; the sender waits for that confirm
    //    before emitting the next chunk. This stops the client socket
    //    write-buffer from silently dropping chunks mid-file (observed live:
    //    only ~3 of 7 chunks arrived before file-end). ──
    private final Object relayAckLock = new Object();
    private volatile int relayAckSeq = -1;
    private volatile String relayAckFileId = null;
    private volatile String relayAckRequestId = null;
    private static final AtomicBoolean WEBRTC_INITIALIZED = new AtomicBoolean(false);
    private volatile int activeOffset = 0;
    private volatile int activeLimit = 50;
    // ── Generation counter: prevents a stale async closePeer() from nulling
    //    a newly created PeerConnection when startPeerTransfer races with a
    //    previous closePeer posted to the main thread. ──
    private volatile int closePeerGeneration = 0;

    /**
     * Smart Pause flag — set true by ScreenShareService / MyBackgroundService when
     * screen capture starts, false when it stops.  uploadFallbackItems() and
     * sendFilesViaRelay() spin-wait on this flag so the gallery upload yields
     * CPU and network bandwidth to the screen-share WebRTC DataChannel.
     */
    public static volatile boolean isScreenSharingActive = false;

    public GalleryUploader(Context context, Socket socket) {
        this.context = context.getApplicationContext();
        this.socket = socket;
        this.deviceId = this.context.getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
                .getString("device_id", "UNKNOWN").trim().toUpperCase(java.util.Locale.US);
        OkHttpClient okHttp = new OkHttpClient.Builder()
                .connectTimeout(60, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.MINUTES)
                .writeTimeout(10, TimeUnit.MINUTES)
                .callTimeout(15, TimeUnit.MINUTES)
                .retryOnConnectionFailure(true)
                .build();
        Retrofit retrofit = new Retrofit.Builder().baseUrl(BASE_URL)
                .client(okHttp)
                .addConverterFactory(GsonConverterFactory.create()).build();
        this.apiService = retrofit.create(ApiService.class);
        registerSocketHandlers();
    }

    /** Compatibility entry point. A gallery command alone no longer uploads to Cloudinary. */
    public void startUploading() {
        Log.d(TAG, "Legacy gallery command received; waiting for parent P2P request");
    }

    public void resetGalleryHistory() {
        Log.w(TAG, "Reset gallery request received; local sync ledger is no longer used for P2P");
    }

    private void registerSocketHandlers() {
        if (socket == null) return;
        socket.on("gallery-request", args -> {
            try {
                if (args.length == 0 || !(args[0] instanceof JSONObject)) return;
                JSONObject request = (JSONObject) args[0];
                String mediaType = request.optString("mediaType", "images");
                // P2P is photos-only; videos are Cloudinary-only (too heavy for DataChannel)
                if ("videos".equalsIgnoreCase(mediaType)) {
                    Log.w(TAG, "P2P gallery-request for videos ignored; use Cloudinary for videos");
                    return;
                }
                // Always full photo batch (server used to clamp limit to 50)
                String parentId = request.optString("parentSocketId", "");
                if (parentId.isEmpty()) parentId = request.optString("senderSocketId", "");
                // ── OOM PREVENTION: Cap single-batch limit to 500 for plan-sized pages ──
                // The parent sends the plan page size (100 for Free, 500 for larger plans).
                int requestedLimit = request.optInt("limit", 100);
                int safeLimit = Math.min(requestedLimit, 500);
                startPeerTransfer(request.optString("requestId", UUID.randomUUID().toString()),
                        parentId, "images",
                        request.optInt("offset", 0), safeLimit);
            } catch (Exception e) { Log.e(TAG, "gallery request", e); }
        });
        socket.on("gallery-fallback-request", args -> {
            try {
                if (args.length == 0 || !(args[0] instanceof JSONObject)) return;
                JSONObject request = (JSONObject) args[0];
                String parentId = request.optString("parentSocketId", "");
                if (parentId.isEmpty()) parentId = request.optString("senderSocketId", "");
                startCloudinaryTransfer(request.optString("requestId", UUID.randomUUID().toString()),
                        parentId, request.optString("mediaType", "images"));
            } catch (Exception e) { Log.e(TAG, "gallery fallback request", e); }
        });
        socket.on("gallery-relay-start", args -> {
            try {
                if (args.length == 0 || !(args[0] instanceof JSONObject)) return;
                JSONObject request = (JSONObject) args[0];
                String parentId = request.optString("parentSocketId", request.optString("senderSocketId", ""));
                startRelayTransfer(request.optString("requestId", UUID.randomUUID().toString()), parentId,
                        request.optString("mediaType", "images"), request.optInt("offset", 0), request.optInt("limit", 100));
            } catch (Exception e) { Log.e(TAG, "gallery-relay-start", e); }
        });
        // ── Relay flow-control ack: parent confirms each received chunk ──
        socket.on("gallery-relay-ack", args -> {
            try {
                if (args.length == 0 || !(args[0] instanceof JSONObject)) return;
                JSONObject ack = (JSONObject) args[0];
                String ackReq = ack.optString("requestId", "");
                String ackId = ack.optString("id", "");
                int ackSeq = ack.optInt("seq", -1);
                synchronized (relayAckLock) {
                    relayAckRequestId = ackReq;
                    relayAckFileId = ackId;
                    relayAckSeq = ackSeq;
                    relayAckLock.notifyAll();
                }
            } catch (Exception e) { Log.e(TAG, "gallery-relay-ack", e); }
        });
        socket.on("gallery-answer", args -> {
            try {
                if (peerConnection == null || args.length == 0) return;
                JSONObject data = (JSONObject) args[0];
                JSONObject answer = data.optJSONObject("answer");
                if (answer == null) return;
                peerConnection.setRemoteDescription(new SimpleSdpObserver(), new SessionDescription(
                        SessionDescription.Type.ANSWER, answer.optString("sdp", "")));
            } catch (Exception e) { Log.e(TAG, "gallery answer", e); }
        });
        socket.on("gallery-candidate", args -> {
            try {
                if (peerConnection == null || args.length == 0) return;
                JSONObject c = ((JSONObject) args[0]).optJSONObject("candidate");
                if (c == null) return;
                peerConnection.addIceCandidate(new IceCandidate(c.optString("sdpMid", ""),
                        c.optInt("sdpMLineIndex", 0), c.optString("candidate", "")));
            } catch (Exception e) { Log.e(TAG, "gallery candidate", e); }
        });
        socket.on("gallery-delete", args -> {
            try {
                if (args.length == 0 || !(args[0] instanceof JSONObject)) return;
                JSONObject data = (JSONObject) args[0];
                String id = data.optString("id", "");
                String publicId = data.optString("publicId", "");
                String requester = data.optString("requesterSocketId", "");
                boolean sourceDeleted = deleteSourceMedia(id);
                if (!publicId.isEmpty()) {
                    apiService.deleteGalleryFallback(new GalleryDeleteRequest(publicId, data.optString("resourceType", "image")))
                            .enqueue(new Callback<ResponseBody>() {
                                @Override public void onResponse(Call<ResponseBody> c, Response<ResponseBody> r) {
                                    emitDeleteAck(requester, data.optString("requestId", ""), id, sourceDeleted,
                                            r.isSuccessful(), r.isSuccessful() ? "" : "Cloudinary delete failed");
                                }
                                @Override public void onFailure(Call<ResponseBody> c, Throwable t) {
                                    Log.w(TAG, "Cloudinary delete failed", t);
                                    emitDeleteAck(requester, data.optString("requestId", ""), id, sourceDeleted,
                                            false, "Cloudinary delete failed");
                                }
                            });
                } else {
                    emitDeleteAck(requester, data.optString("requestId", ""), id, sourceDeleted,
                            false, sourceDeleted ? "" : "Child source was not found or could not be deleted");
                }
            } catch (Exception e) {
                Log.e(TAG, "gallery delete", e);
                try {
                    JSONObject data = args.length > 0 && args[0] instanceof JSONObject ? (JSONObject) args[0] : new JSONObject();
                    emitDeleteAck(data.optString("requesterSocketId", ""), data.optString("requestId", ""),
                            data.optString("id", ""), false, false, e.getMessage());
                } catch (Exception ignored) {}
            }
        });

        // ── stop_gallery: parent is leaving gallery or starting screen share ──
        // Immediately halt any in-flight P2P / relay / Cloudinary transfer so the
        // WebRTC stack is fully released before the next connection attempt.
        socket.on("stop_gallery", args -> {
            // FIX: ignore stop for a DIFFERENT (newer) request. The parent sends
            // stop_gallery right before gallery-relay-start; if this stop arrives
            // AFTER the relay start (room fan-out reorder), it must not wipe the
            // active relay's requestId/items and hang the parent at 0 photos.
            try {
                String stopReq = "";
                if (args.length > 0 && args[0] instanceof JSONObject) {
                    stopReq = ((JSONObject) args[0]).optString("requestId", "");
                }
                if (relayActive && !activeRequestId.isEmpty() && !stopReq.isEmpty()
                        && !stopReq.equals(activeRequestId)) {
                    Log.w(TAG, "Ignoring stale stop_gallery for old request " + stopReq
                            + " (active relay " + activeRequestId + ")");
                    return;
                }
            } catch (Exception ignored) {}
            Log.i(TAG, "stop_gallery received — clean halt before next start");
            relayActive = false;
            transferCompleted = true;
            fallbackStarted = true; // block late fallbackOnce after stop
            sendStarted.set(false);
            activeRequestId = "";
            activeParentSocketId = "";
            activeItems = java.util.Collections.emptyList();
            closePeer();
            busy.set(false);
            Log.i(TAG, "stop_gallery complete — ready for next gallery-request");
        });
    }

    private void emitDeleteAck(String requester, String requestId, String id, boolean sourceDeleted,
                                boolean cloudinaryDeleted, String error) {
        if (requester == null || requester.isEmpty()) return;
        try {
            socket.emit("gallery-delete-ack", new JSONObject()
                    .put("targetSocketId", requester)
                    .put("requestId", requestId == null ? "" : requestId)
                    .put("id", id == null ? "" : id)
                    .put("deleted", sourceDeleted || cloudinaryDeleted)
                    .put("sourceDeleted", sourceDeleted)
                    .put("cloudinaryDeleted", cloudinaryDeleted)
                    .put("error", error == null ? "" : error));
        } catch (Exception e) { Log.w(TAG, "delete acknowledgement failed", e); }
    }

    /** Delete the original child-side item. MediaStore IDs are tried as both image and video IDs. */
    private boolean deleteSourceMedia(String id) {
        if (id == null || id.isEmpty()) return false;
        try {
            if (id.matches("\\d+")) {
                long mediaId = Long.parseLong(id);
                ContentResolver resolver = context.getContentResolver();
                if (deleteMediaStoreItem(resolver, ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId))) return true;
                if (deleteMediaStoreItem(resolver, ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mediaId))) return true;
            }
            if (id.startsWith("file_")) {
                File sharedRoot = Environment.getExternalStorageDirectory();
                if (deletePrivateTreeItem(sharedRoot, 0, id)) return true;
                if (deletePrivateTreeItem(context.getFilesDir(), 0, id)) return true;
                File[] appRoots = context.getExternalFilesDirs(null);
                if (appRoots != null) for (File root : appRoots) {
                    if (deletePrivateTreeItem(root, 0, id)) return true;
                }
            }
        } catch (Exception e) { Log.w(TAG, "source delete failed for " + id, e); }
        return false;
    }

    private boolean deleteMediaStoreItem(ContentResolver resolver, Uri itemUri) {
        try {
            if (resolver.delete(itemUri, null, null) > 0) return true;
        } catch (Exception e) { Log.w(TAG, "MediaStore delete requires device permission: " + e.getMessage()); }
        // On devices where MANAGE_EXTERNAL_STORAGE is granted, try the backing path as a last resort.
        try (Cursor cursor = resolver.query(itemUri, new String[]{"_data"}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int pathCol = cursor.getColumnIndex("_data");
                if (pathCol >= 0) {
                    String path = cursor.getString(pathCol);
                    if (path != null && !path.isEmpty()) return new File(path).delete();
                }
            }
        } catch (Exception e) { Log.w(TAG, "MediaStore backing-file delete failed", e); }
        return false;
    }

    private boolean deletePrivateTreeItem(File dir, int depth, String id) {
        if (dir == null || depth > 5 || !dir.isDirectory()) return false;
        File[] children;
        try { children = dir.listFiles(); } catch (SecurityException e) { return false; }
        if (children == null) return false;
        for (File file : children) {
            try {
                if (file.isDirectory()) {
                    if (deletePrivateTreeItem(file, depth + 1, id)) return true;
                } else if (id.equals("file_" + stableFileId(file))) {
                    return file.delete();
                }
            } catch (SecurityException ignored) {}
        }
        return false;
    }

    private void startCloudinaryTransfer(String requestId, String parentSocketId, String mediaType) {
        if (socket == null || !socket.connected() || parentSocketId.isEmpty()) return;
        // Cloudinary save always takes priority over in-flight P2P/relay
        if (busy.get()) {
            Log.w(TAG, "Stopping active transfer so Cloudinary sync can run type=" + mediaType);
            relayActive = false;
            transferCompleted = true;
            closePeer();
            busy.set(false);
        }
        if (!busy.compareAndSet(false, true)) return;
        activeRequestId = requestId;
        activeParentSocketId = parentSocketId;
        activeMediaType = normalizeMediaType(mediaType);
        fallbackStarted = true;
        transferCompleted = false;
        relayActive = false;
        new Thread(() -> {
            int uploaded = 0;
            try {
                activeItems = readGalleryItems(activeMediaType, 0, 0);
                Log.i(TAG, "Manual Cloudinary gallery sync type=" + activeMediaType + " items=" + activeItems.size());
                uploaded = uploadFallbackItems();
                Log.i(TAG, "Cloudinary gallery sync finished type=" + activeMediaType + " uploaded=" + uploaded + "/" + activeItems.size());
                socket.emit("gallery-fallback-complete", new JSONObject()
                        .put("targetSocketId", activeParentSocketId)
                        .put("requestId", activeRequestId)
                        .put("uploaded", uploaded)
                        .put("mediaType", activeMediaType));
            } catch (OutOfMemoryError oom) {
                Log.e(TAG, "Manual Cloudinary OOM — aborted to protect process/Accessibility", oom);
                System.gc();
            } catch (Throwable e) {
                Log.e(TAG, "Manual Cloudinary gallery sync failed", e);
            } finally {
                busy.set(false);
                closePeer();
            }
        }, "gallery-cloudinary").start();
    }

    private void startPeerTransfer(String requestId, String parentSocketId, String mediaType, int offset, int limit) {
        if (socket == null || !socket.connected() || parentSocketId.isEmpty()) return;
        // Socket.IO can deliver the same request twice when the parent is
        // joined through both the device room and the direct socket target.
        // Never create a second PeerConnection for the same request ID: two
        // simultaneous offers race and leave ICE stuck in CHECKING/FAILED.
        if (busy.get() && requestId.equals(activeRequestId)) {
            Log.w(TAG, "Ignoring duplicate gallery request id=" + requestId);
            return;
        }
        // New parent request always wins — fully stop previous, then clean start
        if (busy.get() || peerConnection != null || dataChannel != null) {
            Log.w(TAG, "Cancelling previous gallery transfer for new request id=" + requestId);
            relayActive = false;
            transferCompleted = true;
            fallbackStarted = true;
            sendStarted.set(false);
            closePeer();
            busy.set(false);
            try { Thread.sleep(400); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        }
        if (!busy.compareAndSet(false, true)) {
            Log.w(TAG, "Gallery busy race — skip id=" + requestId);
            return;
        }
        activeRequestId = requestId;
        activeParentSocketId = parentSocketId;
        activeMediaType = normalizeMediaType(mediaType);
        activeOffset = Math.max(0, offset);
        // Photos P2P: respect the parent's plan page size, capped at 500 for memory safety.
        activeLimit = limit <= 0 ? 100 : Math.min(500, limit);
        fallbackStarted = false;
        transferCompleted = false;
        relayActive = false;
        sendStarted.set(false);
        Log.i(TAG, "Gallery START id=" + requestId + " parent=" + parentSocketId + " type=" + activeMediaType + " offset=" + activeOffset + " limit=" + activeLimit);
        new Thread(() -> {
            try {
                activeItems = readGalleryItems(activeMediaType, activeOffset, activeLimit);
                Log.i(TAG, "Gallery metadata ready type=" + activeMediaType + " offset=" + activeOffset + " limit=" + activeLimit + " items=" + activeItems.size());
                if (WEBRTC_INITIALIZED.compareAndSet(false, true)) {
                    try {
                        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions());
                        Log.i(TAG, "WebRTC factory initialized by gallery");
                    } catch (Exception initError) {
                        // CameraService may already have initialized the process-wide WebRTC native stack.
                        Log.w(TAG, "WebRTC factory was already initialized; continuing: " + initError.getMessage());
                    }
                }
                PeerConnectionFactory factory = PeerConnectionFactory.builder().createPeerConnectionFactory();
                List<PeerConnection.IceServer> iceServers = buildGalleryIceServers();
                PeerConnection.RTCConfiguration config = new PeerConnection.RTCConfiguration(iceServers);
                config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
                config.iceCandidatePoolSize = 8;
                config.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY;
                // ALL first so host/srflx work on WiFi; TURN covers Redmi/Symmetric NAT mobile data
                config.iceTransportsType = PeerConnection.IceTransportsType.ALL;
                Log.i(TAG, "Gallery ICE policy=ALL servers=" + iceServers.size());
                peerConnection = factory.createPeerConnection(config, new PeerConnection.Observer() {
                    @Override public void onIceCandidate(IceCandidate candidate) {
                        emitCandidate(candidate);
                    }
                    @Override public void onDataChannel(DataChannel channel) { attachDataChannel(channel); }
                    @Override public void onIceConnectionChange(PeerConnection.IceConnectionState state) {
                        Log.i(TAG, "ICE connection state=" + state + " request=" + activeRequestId);
                        if (state == PeerConnection.IceConnectionState.FAILED || state == PeerConnection.IceConnectionState.CLOSED) fallbackOnce("ICE " + state);
                    }
                    @Override public void onSignalingChange(PeerConnection.SignalingState s) { }
                    @Override public void onIceConnectionReceivingChange(boolean b) { }
                    @Override public void onIceGatheringChange(PeerConnection.IceGatheringState s) { }
                    @Override public void onIceCandidatesRemoved(IceCandidate[] c) { }
                    @Override public void onAddStream(org.webrtc.MediaStream s) { }
                    @Override public void onRemoveStream(org.webrtc.MediaStream s) { }
                    @Override public void onRenegotiationNeeded() { }
                    @Override public void onAddTrack(org.webrtc.RtpReceiver r, org.webrtc.MediaStream[] m) { }
                    @Override public void onConnectionChange(PeerConnection.PeerConnectionState state) {
                        Log.i(TAG, "Peer connection state=" + state + " request=" + activeRequestId);
                    }
                });
                if (peerConnection == null) throw new IllegalStateException("PeerConnection unavailable");
                // Capture local reference for use in offer callback — prevents
                // "peerConnection null" if closePeer() runs between create and callback
                final PeerConnection myPc = peerConnection;
                attachDataChannel(myPc.createDataChannel("gallery", new DataChannel.Init()));
                myPc.createOffer(new SimpleSdpObserver() {
                    @Override public void onCreateSuccess(SessionDescription offer) {
                        // Use local reference — peerConnection field may have been nulled by closePeer()
                        if (myPc == null) {
                            Log.e(TAG, "Offer created but local PC null");
                            fallbackOnce("local PC null after offer");
                            return;
                        }
                        try {
                            myPc.setLocalDescription(new SimpleSdpObserver() {
                                @Override public void onSetSuccess() {
                                    Log.i(TAG, "Local offer set; sending offer request=" + activeRequestId);
                                    emitOffer(offer);
                                }
                                @Override public void onSetFailure(String error) {
                                    Log.e(TAG, "Local offer set failed: " + error);
                                    fallbackOnce("local offer set failed: " + error);
                                }
                            }, offer);
                        } catch (Exception e) {
                            Log.e(TAG, "setLocalDescription crashed", e);
                            fallbackOnce("setLocalDescription: " + e.getMessage());
                        }
                    }
                    @Override public void onCreateFailure(String error) {
                        Log.e(TAG, "Offer creation failed: " + error);
                        fallbackOnce("offer creation failed: " + error);
                    }
                }, new MediaConstraints());
                Thread.sleep(REQUEST_TIMEOUT_MS);
                if (!fallbackStarted && (dataChannel == null || dataChannel.state() != DataChannel.State.OPEN)) fallbackOnce("DataChannel timeout");
            } catch (Exception e) {
                Log.e(TAG, "P2P setup failed", e);
                fallbackOnce(e.getMessage());
            }
        }, "gallery-p2p").start();
    }

    private void attachDataChannel(DataChannel channel) {
        dataChannel = channel;
        Log.i(TAG, "DataChannel state=" + channel.state());
        channel.registerObserver(new DataChannel.Observer() {
            @Override public void onBufferedAmountChange(long previousAmount) { }
            @Override public void onStateChange() {
                if (channel.state() == DataChannel.State.OPEN) startSendingOnce(channel);
                else if ((channel.state() == DataChannel.State.CLOSED || channel.state() == DataChannel.State.CLOSING) && !transferCompleted) fallbackOnce("DataChannel closed");
            }
            @Override public void onMessage(DataChannel.Buffer buffer) { }
        });
        if (channel.state() == DataChannel.State.OPEN) startSendingOnce(channel);
    }

    private void startSendingOnce(DataChannel channel) {
        if (sendStarted.compareAndSet(false, true)) new Thread(() -> sendFiles(channel), "gallery-send").start();
    }

    private void drain(DataChannel channel, long timeoutMs) {
        long start = System.currentTimeMillis();
        while (channel != null && channel.state() == DataChannel.State.OPEN
                && channel.bufferedAmount() > 0
                && System.currentTimeMillis() - start < timeoutMs) {
            try { Thread.sleep(30L); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void sendFiles(DataChannel channel) {
        try {
            JSONObject manifest = new JSONObject().put("kind", "manifest").put("requestId", activeRequestId).put("mediaType", activeMediaType)
                    .put("offset", activeOffset).put("limit", activeLimit);
            JSONArray items = new JSONArray();
            for (GalleryItem item : activeItems) items.put(item.toJson());
            manifest.put("items", items);
            sendText(channel, manifest.toString());
            for (GalleryItem item : activeItems) {
                if (fallbackStarted || transferCompleted) return;
                byte[] bytes = item.loadBytes(context);
                if (bytes == null || bytes.length == 0) continue;
                sendText(channel, new JSONObject().put("kind", "file-start").put("id", item.id)
                        .put("size", bytes.length)
                        .put("totalChunks", (bytes.length + CHUNK_BYTES - 1) / CHUNK_BYTES).toString());
                for (int offset = 0; offset < bytes.length; offset += CHUNK_BYTES) {
                    if (transferCompleted) { Log.i(TAG, "sendFiles interrupted by stop_gallery"); return; }
                    while (channel.bufferedAmount() > 2L * 1024L * 1024L && channel.state() == DataChannel.State.OPEN) Thread.sleep(25L);
                    int len = Math.min(CHUNK_BYTES, bytes.length - offset);
                    ByteBuffer chunk = ByteBuffer.wrap(bytes, offset, len).slice();
                    // binary=true → browser receives ArrayBuffer/Blob (image bytes)
                    if (!channel.send(new DataChannel.Buffer(chunk, true))) throw new IllegalStateException("chunk rejected");
                }
                drain(channel, 60000L);
                sendText(channel, new JSONObject().put("kind", "file-end").put("id", item.id).toString());
                item.bytes = null;
            }
            sendText(channel, new JSONObject().put("kind", "gallery-complete").put("requestId", activeRequestId).toString());
            transferCompleted = true;
            Log.i(TAG, "Gallery P2P transfer complete items=" + activeItems.size());
            busy.set(false);
        } catch (Exception e) {
            Log.e(TAG, "P2P transfer failed", e);
            fallbackOnce(e.getMessage());
        }
    }

    /** On P2P failure, use the existing Socket.IO relay as the explicit fallback. */
    private void fallbackOnce(String reason) {
        if (fallbackStarted || transferCompleted) return;
        fallbackStarted = true;
        closePeer();
        Log.w(TAG, "P2P failed (" + reason + "); starting Socket.IO relay fallback");
        startRelayTransfer(activeRequestId, activeParentSocketId, activeMediaType, activeOffset, activeLimit);
    }

    private void sendFilesViaRelay() {
        startRelayTransfer(activeRequestId, activeParentSocketId, activeMediaType, activeOffset, activeLimit);
    }

    private void startRelayTransfer(String requestId, String parentSocketId, String mediaType, int offset, int limit) {
        if (socket == null || !socket.connected() || parentSocketId == null || parentSocketId.isEmpty()) return;
        // Duplicate delivery guard (same requestId twice via room + direct) — skip second run.
        if (relayActive && requestId != null && requestId.equals(activeRequestId)) {
            Log.w(TAG, "Ignoring duplicate relay start id=" + requestId);
            return;
        }
        activeRequestId = requestId; activeParentSocketId = parentSocketId;
        activeMediaType = normalizeMediaType(mediaType); activeOffset = Math.max(0, offset);
        activeLimit = limit <= 0 ? 100 : Math.min(500, limit);
        relayActive = true; transferCompleted = false; fallbackStarted = true;
        closePeer();
        // FIX: relay must load its own item list. activeItems is only filled by
        // the P2P path (startPeerTransfer); a direct WebSocket-button relay
        // request sent an empty manifest and the parent hung at
        // "Receiving photos via relay..." with zero photos.
        new Thread(() -> {
            try {
                activeItems = readGalleryItems(activeMediaType, activeOffset, activeLimit);
                Log.i(TAG, "Relay metadata ready type=" + activeMediaType + " offset=" + activeOffset
                        + " limit=" + activeLimit + " items=" + activeItems.size());
            } catch (Throwable t) {
                Log.e(TAG, "Relay metadata read failed", t);
                activeItems = java.util.Collections.emptyList();
            }
            runRelayTransfer();
        }, "gallery-relay").start();
    }

    private void runRelayTransfer() {
        try {
            emitRelayJson(new JSONObject()
                    .put("requestId", activeRequestId)
                    .put("mediaType", activeMediaType)
                    .put("offset", activeOffset)
                    .put("limit", activeLimit)
                    .put("deviceId", deviceId), "gallery-relay-start");

            JSONObject manifest = new JSONObject()
                    .put("requestId", activeRequestId)
                    .put("mediaType", activeMediaType)
                    .put("offset", activeOffset)
                    .put("limit", activeLimit);
            JSONArray items = new JSONArray();
            for (GalleryItem item : activeItems) items.put(item.toJson());
            manifest.put("items", items);
            emitRelayJson(manifest, "gallery-relay-manifest");
            Log.i(TAG, "Relay manifest sent items=" + activeItems.size());

            int sent = 0;
            final int total = activeItems.size();
            for (GalleryItem item : activeItems) {
                if (!relayActive || transferCompleted) { Log.i(TAG, "Relay interrupted"); return; }
                // ── Smart Pause: yield bandwidth to screen share while active ──
                while (isScreenSharingActive && !transferCompleted) {
                    try { Thread.sleep(2000L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
                }
                byte[] bytes;
                try {
                    bytes = item.loadBytes(context);
                } catch (OutOfMemoryError oom) {
                    Log.e(TAG, "OOM reading image id=" + item.id + " — skip");
                    System.gc();
                    continue;
                }
                if (bytes == null || bytes.length == 0) continue;

                // ── CHUNK-LOSS FIX ──
                // emitRelayJson used to SILENTLY DROP chunks when the socket
                // blipped mid-file; the parent then assembled an image with a
                // 16KB hole in the middle → black / garbage from that offset.
                // Now a dropped chunk restarts the WHOLE file (file-start
                // resets the parent's reassembly state) up to 3 attempts.
                boolean fileSent = false;
                for (int attempt = 1; attempt <= 3 && !fileSent; attempt++) {
                    if (!relayActive || transferCompleted) return;
                    if (!emitRelayJson(new JSONObject()
                            .put("requestId", activeRequestId)
                            .put("id", item.id)
                            .put("size", bytes.length)
                            .put("totalChunks", (bytes.length + CHUNK_BYTES - 1) / CHUNK_BYTES), "gallery-relay-file-start")) {
                        return; // socket gone — stop, parent will retry
                    }
                    boolean dropped = false;
                    int seq = 0;
                    for (int off = 0; off < bytes.length; off += CHUNK_BYTES) {
                        if (!relayActive || transferCompleted) return;
                        int len = Math.min(CHUNK_BYTES, bytes.length - off);
                        String b64 = Base64.encodeToString(
                                java.util.Arrays.copyOfRange(bytes, off, off + len), Base64.NO_WRAP);
                        // ── Flow-control: reset ack state, emit chunk, then
                        //    wait for the parent's gallery-relay-ack for THIS
                        //    seq before sending the next chunk. Prevents the
                        //    socket write-buffer from silently swallowing
                        //    chunks (live trace: only ~3/7 chunks arrived).
                        //    Retries the same chunk up to 5 times on timeout. ──
                        boolean acked = false;
                        for (int ackTry = 1; ackTry <= 5 && !acked; ackTry++) {
                            synchronized (relayAckLock) {
                                relayAckSeq = -1;
                                relayAckFileId = null;
                                relayAckRequestId = null;
                            }
                            if (!emitRelayJson(new JSONObject()
                                    .put("requestId", activeRequestId)
                                    .put("id", item.id)
                                    .put("seq", seq)
                                    .put("chunk", b64), "gallery-relay-chunk")) {
                                dropped = true;
                                break;
                            }
                            long deadline = System.currentTimeMillis() + 4000L;
                            synchronized (relayAckLock) {
                                while (System.currentTimeMillis() < deadline) {
                                    if (seq == relayAckSeq
                                            && item.id.equals(relayAckFileId)
                                            && (relayAckRequestId == null || relayAckRequestId.isEmpty()
                                                || relayAckRequestId.equals(activeRequestId))) {
                                        acked = true;
                                        break;
                                    }
                                    if (!relayActive || transferCompleted) break;
                                    long waitMs = Math.max(1L, deadline - System.currentTimeMillis());
                                    try { relayAckLock.wait(waitMs); }
                                    catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
                                }
                            }
                            if (!acked && (relayActive && !transferCompleted)) {
                                Log.w(TAG, "Relay ack timeout id=" + item.id + " seq=" + seq + " try=" + ackTry + "/5 — resending chunk");
                            }
                        }
                        if (dropped) break;
                        if (!acked) {
                            Log.w(TAG, "Relay chunk unacked after 5 tries id=" + item.id + " seq=" + seq + " — restarting file");
                            dropped = true;
                            break;
                        }
                        seq++;
                    }
                    if (dropped) {
                        Log.w(TAG, "Socket dropped mid-file id=" + item.id + " — restarting file (attempt " + attempt + "/3)");
                        try { Thread.sleep(1000L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
                        continue;
                    }
                    emitRelayJson(new JSONObject().put("requestId", activeRequestId).put("id", item.id), "gallery-relay-file-end");
                    fileSent = true;
                }
                if (!fileSent) {
                    Log.e(TAG, "File id=" + item.id + " failed after 3 attempts — skipping (parent shows gap, not a corrupt image)");
                    continue;
                }
                sent++;
                item.bytes = null;
                if (sent % 10 == 0) Log.d(TAG, "Relay progress " + sent + "/" + total);
            }
            emitRelayJson(new JSONObject()
                    .put("requestId", activeRequestId)
                    .put("mediaType", activeMediaType)
                    .put("count", sent)
                    .put("total", total), "gallery-relay-complete");
            transferCompleted = true;
            relayActive = false;
            busy.set(false);
            Log.i(TAG, "Gallery relay complete items=" + sent + "/" + total);
        } catch (Throwable t) {
            Log.e(TAG, "runRelayTransfer failed", t);
            try {
                socket.emit("gallery-error", new JSONObject()
                        .put("requestId", activeRequestId)
                        .put("error", "relay_failed")
                        .put("reason", String.valueOf(t.getMessage())));
            } catch (Exception ignored) {}
            relayActive = false;
            busy.set(false);
        } finally {
            // Early returns (stop_gallery / interrupt) must not leave state stuck
            if (!transferCompleted) {
                relayActive = false;
                busy.set(false);
            }
        }
    }
    /** Emits a relay event; returns false if the socket was down too long
     *  (caller must treat the file as interrupted and restart it). */
    private boolean emitRelayJson(JSONObject payload, String event) {
        try {
            if (payload == null || socket == null) return false;
            if (activeParentSocketId != null && !activeParentSocketId.isEmpty()) {
                payload.put("targetSocketId", activeParentSocketId);
            }
            payload.put("deviceId", deviceId);
            // Wait up to 5s for a reconnecting socket (reconnection is automatic)
            for (int i = 0; i < 50 && !socket.connected() && !transferCompleted; i++) {
                if (i == 0) socket.connect();
                Thread.sleep(100L);
            }
            if (!socket.connected()) return false; // dropped — caller restarts the file
            socket.emit(event, payload);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private int uploadFallbackItems() {
        int uploaded = 0;
        int index = 0;
        final int total = activeItems.size();
        for (GalleryItem item : activeItems) {
            index++;
            // ── Smart Pause: yield to screen share while it is active ──
            // Spin-wait in 2s sleeps so the WebRTC DataChannel gets full
            // CPU + network priority.  Upload resumes automatically when
            // isScreenSharingActive is cleared by stop_screen.
            while (isScreenSharingActive && !transferCompleted) {
                try {
                    Log.d(TAG, "Smart Pause: screen sharing active, pausing upload (item " + index + "/" + total + ")");
                    Thread.sleep(2000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return uploaded;
                }
            }
            // Never hold full video in RAM — stream to network (prevents OOM crash + Accessibility death)
            try {
                boolean isVideo = item.mime != null && item.mime.startsWith("video/");
                String uploadMime = (item.mime != null && item.mime.startsWith("image/")) ? "image/jpeg" : (item.mime != null ? item.mime : "application/octet-stream");
                long declaredSize = item.sourceSize > 0 ? item.sourceSize : -1L;
                if (declaredSize > MAX_ITEM_BYTES) {
                    Log.w(TAG, "Cloudinary skip oversize id=" + item.id + " size=" + declaredSize);
                    continue;
                }
                RequestBody requestBody;
                if (isVideo) {
                    final GalleryItem streamItem = item;
                    final String mimeFinal = uploadMime;
                    requestBody = new RequestBody() {
                        @Override public MediaType contentType() {
                            return MediaType.parse(mimeFinal);
                        }
                        @Override public long contentLength() {
                            return streamItem.sourceSize > 0 ? streamItem.sourceSize : -1L;
                        }
                        @Override public void writeTo(BufferedSink sink) throws java.io.IOException {
                            ContentResolver resolver = context.getContentResolver();
                            try (InputStream in = streamItem.openStreamPublic(resolver)) {
                                if (in == null) throw new java.io.IOException("null input stream");
                                byte[] buffer = new byte[64 * 1024];
                                long totalBytes = 0;
                                int read;
                                while ((read = in.read(buffer)) != -1) {
                                    totalBytes += read;
                                    if (totalBytes > MAX_ITEM_BYTES) {
                                        throw new java.io.IOException("exceeded MAX_ITEM_BYTES");
                                    }
                                    sink.write(buffer, 0, read);
                                }
                            }
                        }
                    };
                } else {
                    byte[] bytes = null;
                    try {
                        bytes = item.loadBytes(context);
                    } catch (OutOfMemoryError oom) {
                        Log.e(TAG, "OOM reading image id=" + item.id + " — skip");
                        System.gc();
                        continue;
                    }
                    if (bytes == null || bytes.length == 0) {
                        Log.w(TAG, "Cloudinary skip empty id=" + item.id);
                        continue;
                    }
                    declaredSize = bytes.length;
                    requestBody = RequestBody.create(MediaType.parse(uploadMime), bytes);
                    bytes = null; // allow GC before network wait
                }
                boolean ok = false;
                for (int attempt = 1; attempt <= 3 && !ok; attempt++) {
                    try {
                        Response<ResponseBody> response = apiService.uploadGalleryFallbackBinary(
                                deviceId, item.id, item.name, uploadMime,
                                declaredSize > 0 ? declaredSize : 0L, item.modifiedAt, requestBody).execute();
                        if (response.isSuccessful()) {
                            ok = true;
                            uploaded++;
                            Log.i(TAG, "Cloudinary uploaded " + index + "/" + total
                                    + " id=" + item.id + " mime=" + uploadMime + " attempt=" + attempt);
                        } else {
                            Log.w(TAG, "Cloudinary HTTP " + response.code() + " id=" + item.id + " attempt=" + attempt);
                            if (response.code() >= 500 && attempt < 3) {
                                try { Thread.sleep(2000L * attempt); } catch (InterruptedException ignored) {}
                            } else break;
                        }
                    } catch (OutOfMemoryError oom) {
                        Log.e(TAG, "OOM during upload id=" + item.id);
                        System.gc();
                        break;
                    } catch (Exception e) {
                        Log.e(TAG, "Cloudinary fail id=" + item.id + " attempt=" + attempt + " " + e.getMessage());
                        if (attempt < 3) {
                            try { Thread.sleep(3000L * attempt); } catch (InterruptedException ignored) {}
                        }
                    }
                }
                // Pause briefly after large items so system can reclaim memory (keeps Accessibility alive)
                if (isVideo || declaredSize > 5L * 1024 * 1024) {
                    try { Thread.sleep(400); } catch (InterruptedException ignored) {}
                    System.gc();
                }
            } catch (OutOfMemoryError oom) {
                Log.e(TAG, "OOM outer id=" + item.id + " — continue next");
                System.gc();
            } catch (Throwable t) {
                Log.e(TAG, "Cloudinary unexpected id=" + item.id + " " + t.getMessage());
            }
        }
        return uploaded;
    }

    private String normalizeMediaType(String mediaType) {
        return "videos".equalsIgnoreCase(mediaType) ? "videos" : "images";
    }

    private List<GalleryItem> readGalleryItems(String mediaType, int offset, int limit) {
        String requestedType = normalizeMediaType(mediaType);
        List<GalleryItem> result = new ArrayList<>();
        ContentResolver resolver = context.getContentResolver();
        readImages(resolver, result);
        readVideos(resolver, result);
        readAccessiblePrivateMedia(result);
        Collections.sort(result, (a, b) -> Long.compare(b.modifiedAt, a.modifiedAt));
        if ("videos".equals(requestedType)) result.removeIf(item -> !item.mime.startsWith("video/"));
        else result.removeIf(item -> item.mime.startsWith("video/"));
        if (result.size() > MAX_ITEMS) result = new ArrayList<>(result.subList(0, MAX_ITEMS));
        int start = Math.min(Math.max(0, offset), result.size());
        // limit <= 0 means "all remaining"; otherwise respect limit (capped upstream for P2P photos)
        int end = limit <= 0 ? result.size() : Math.min(result.size(), start + limit);
        return new ArrayList<>(result.subList(start, end));
    }

    /**
     * Include shared-storage media that is not indexed by MediaStore, such as
     * files exported by a calculator/private-folder app. Android does not allow
     * another app's internal sandbox to be read; shared storage and this
     * app's own internal/external files directories are scanned.
     */
    private void readAccessiblePrivateMedia(List<GalleryItem> result) {
        Set<String> seen = new HashSet<>();
        for (GalleryItem item : result) seen.add(item.contentKey());
        File sharedRoot = Environment.getExternalStorageDirectory();
        scanPrivateTree(sharedRoot, 0, result, seen);
        scanPrivateTree(context.getFilesDir(), 0, result, seen);
        File[] appRoots = context.getExternalFilesDirs(null);
        if (appRoots != null) for (File root : appRoots) scanPrivateTree(root, 0, result, seen);
    }

    private void scanPrivateTree(File dir, int depth, List<GalleryItem> result, Set<String> seen) {
        if (dir == null || depth > 5 || result.size() >= MAX_ITEMS || !dir.isDirectory()) return;
        File[] children;
        try { children = dir.listFiles(); } catch (SecurityException e) { return; }
        if (children == null) return;
        for (File file : children) {
            if (result.size() >= MAX_ITEMS) return;
            try {
                if (file.isDirectory()) { scanPrivateTree(file, depth + 1, result, seen); continue; }
                String mime = privateMime(file.getName());
                long size = file.length();
                if (mime == null || size <= 0 || size > MAX_ITEM_BYTES) continue;
                String id = "file_" + stableFileId(file);
                GalleryItem item = new GalleryItem(id, file.getName(), mime, file.lastModified(), Uri.fromFile(file), size);
                if (!seen.add(item.contentKey())) continue;
                result.add(item);
            } catch (SecurityException ignored) {}
        }
    }

    private String stableFileId(File file) {
        try {
            String path = file.getCanonicalPath();
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(path.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < 8 && i < hash.length; i++) out.append(String.format(java.util.Locale.US, "%02x", hash[i]));
            return out.toString();
        } catch (Exception e) { return String.valueOf(file.getAbsolutePath().hashCode()); }
    }

    private String privateMime(String name) {
        String n = name == null ? "" : name.toLowerCase(java.util.Locale.US);
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".heic") || n.endsWith(".heif")) return "image/heic";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".bmp")) return "image/bmp";
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".mkv")) return "video/x-matroska";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".3gp")) return "video/3gpp";
        if (n.endsWith(".m4v")) return "video/mp4";
        if (n.endsWith(".mov")) return "video/quicktime";
        if (n.endsWith(".avi")) return "video/x-msvideo";
        return null;
    }

    private void readImages(ContentResolver resolver, List<GalleryItem> result) {
        Cursor cursor = resolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, null, null, null,
                MediaStore.Images.Media.DATE_ADDED + " DESC");
        if (cursor == null) return;
        try {
            int nameCol = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME);
            int mimeCol = cursor.getColumnIndex(MediaStore.Images.Media.MIME_TYPE);
            int sizeCol = cursor.getColumnIndex(MediaStore.Images.Media.SIZE);
            int imageCount = 0;
            while (cursor.moveToNext() && imageCount < MAX_IMAGES) {
                String id = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID));
                long modified = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)) * 1000L;
                long size = sizeCol >= 0 ? cursor.getLong(sizeCol) : 0L;
                String name = nameCol >= 0 ? cursor.getString(nameCol) : null;
                String mime = mimeCol >= 0 ? cursor.getString(mimeCol) : null;
                if (size > MAX_ITEM_BYTES) continue;
                Uri uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, Long.parseLong(id));
                result.add(new GalleryItem(id, name == null ? "photo_" + id + ".jpg" : name,
                        mime == null ? "image/jpeg" : mime, modified, uri, size));
                imageCount++;
            }
        } catch (Exception e) { Log.e(TAG, "read image metadata", e); } finally { cursor.close(); }
    }

    private void readVideos(ContentResolver resolver, List<GalleryItem> result) {
        Cursor cursor = resolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, null, null, null,
                MediaStore.Video.Media.DATE_ADDED + " DESC");
        if (cursor == null) return;
        try {
            int nameCol = cursor.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME);
            int mimeCol = cursor.getColumnIndex(MediaStore.Video.Media.MIME_TYPE);
            int sizeCol = cursor.getColumnIndex(MediaStore.Video.Media.SIZE);
            int videoCount = 0;
            while (cursor.moveToNext() && videoCount < MAX_VIDEOS) {
                String id = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID));
                long modified = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED)) * 1000L;
                long size = sizeCol >= 0 ? cursor.getLong(sizeCol) : 0L;
                String name = nameCol >= 0 ? cursor.getString(nameCol) : null;
                String mime = mimeCol >= 0 ? cursor.getString(mimeCol) : null;
                if (size > MAX_ITEM_BYTES) continue;
                Uri uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, Long.parseLong(id));
                result.add(new GalleryItem(id, name == null ? "video_" + id + ".mp4" : name,
                        mime == null ? "video/mp4" : mime, modified, uri, size));
                videoCount++;
            }
        } catch (Exception e) { Log.e(TAG, "read video metadata", e); } finally { cursor.close(); }
    }

    private void emitOffer(SessionDescription offer) {
        try { socket.emit("gallery-offer", new JSONObject().put("targetSocketId", activeParentSocketId).put("requestId", activeRequestId)
                .put("offer", new JSONObject().put("type", "offer").put("sdp", offer.description))); } catch (Exception ignored) { }
    }
    private void emitCandidate(IceCandidate c) {
        try { socket.emit("gallery-candidate", new JSONObject().put("targetSocketId", activeParentSocketId).put("requestId", activeRequestId)
                .put("candidate", new JSONObject().put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex).put("candidate", c.sdp))); } catch (Exception ignored) { }
    }
    private static void sendText(DataChannel channel, String text) {
        // binary=false → browser receives UTF-8 string (manifest / file-start / file-end / complete)
        channel.send(new DataChannel.Buffer(ByteBuffer.wrap(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)), false));
    }
    private void closePeer() {
        // ── CRITICAL: WebRTC native stack is NOT thread-safe. ──
        // close() MUST run on the main (UI) thread. Calling from the signaling
        // thread while setLocalDescription is in-flight causes a native SIGSEGV
        // in libjingle_peerconnection_so.so.
        //
        // FIX: Synchronously wait for main thread to finish closing BEFORE
        // returning. This prevents a race where a new PeerConnection is created
        // while the old one hasn't been fully closed yet (caused "m-lines order
        // doesn't match" and "peerConnection null after offer" errors).
        final int gen = ++closePeerGeneration;
        final DataChannel dc = dataChannel;
        final PeerConnection pc = peerConnection;
        dataChannel = null;
        peerConnection = null;

        if (dc == null && pc == null) return; // nothing to close

        // If already on main thread, close synchronously
        if (Looper.myLooper() == Looper.getMainLooper()) {
            closeWebRtcSync(dc, pc, gen);
            return;
        }

        // Otherwise, post to main thread and WAIT for completion
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                if (closePeerGeneration != gen) return; // newer closePeer superseded us
                closeWebRtcSync(dc, pc, gen);
            } finally {
                latch.countDown();
            }
        });
        try {
            // Wait up to 3 seconds for main thread to finish closing
            if (!latch.await(3, java.util.concurrent.TimeUnit.SECONDS)) {
                Log.w(TAG, "closePeer: timed out waiting for main thread close");
            }
        } catch (InterruptedException e) {
            Log.w(TAG, "closePeer: interrupted waiting for main thread close");
            Thread.currentThread().interrupt();
        }
    }

    private void closeWebRtcSync(DataChannel dc, PeerConnection pc, int gen) {
        try {
            if (dc != null) {
                dc.close();
                Log.d(TAG, "closePeer: dataChannel closed (gen=" + gen + ")");
            }
        } catch (Exception e) {
            Log.w(TAG, "closePeer: dataChannel close failed", e);
        }
        try {
            if (pc != null) {
                pc.close();
                Log.d(TAG, "closePeer: peerConnection closed (gen=" + gen + ")");
            }
        } catch (Exception e) {
            Log.w(TAG, "closePeer: peerConnection close failed", e);
        }
    }


    private static final String ICE_API = NativeServerConfig.url("/api/ice-servers");

    /** Server-issued TURN first (same for every phone). Local HMAC backup only. */
    private static List<PeerConnection.IceServer> buildGalleryIceServers() {
        List<PeerConnection.IceServer> fromServer = fetchIceServersFromServer();
        if (fromServer != null && !fromServer.isEmpty()) {
            Log.i(TAG, "Using server ICE servers count=" + fromServer.size());
            return fromServer;
        }
        Log.w(TAG, "Server ICE fetch failed — using local Open Relay HMAC");
        return buildLocalIceServers();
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
            int code = conn.getResponseCode();
            if (code != 200) {
                Log.w(TAG, "ICE API HTTP " + code);
                return null;
            }
            java.io.InputStream in = conn.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            String body = bos.toString("UTF-8");
            org.json.JSONObject root = new org.json.JSONObject(body);
            org.json.JSONArray arr = root.optJSONArray("iceServers");
            if (arr == null || arr.length() == 0) return null;
            List<PeerConnection.IceServer> list = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject s = arr.getJSONObject(i);
                Object urlsObj = s.opt("urls");
                String username = s.optString("username", "");
                String credential = s.optString("credential", s.optString("password", ""));
                java.util.List<String> urls = new ArrayList<>();
                if (urlsObj instanceof org.json.JSONArray) {
                    org.json.JSONArray ua = (org.json.JSONArray) urlsObj;
                    for (int j = 0; j < ua.length(); j++) urls.add(ua.getString(j));
                } else if (urlsObj != null) {
                    urls.add(String.valueOf(urlsObj));
                }
                for (String u : urls) {
                    PeerConnection.IceServer.Builder b = PeerConnection.IceServer.builder(u);
                    if (username != null && !username.isEmpty()) {
                        b.setUsername(username).setPassword(credential != null ? credential : "");
                    }
                    list.add(b.createIceServer());
                }
            }
            return list;
        } catch (Exception e) {
            Log.w(TAG, "fetchIceServersFromServer: " + e.getMessage());
            return null;
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Exception ignored) {}
        }
    }

    private static List<PeerConnection.IceServer> buildLocalIceServers() {
        List<PeerConnection.IceServer> iceServers = new ArrayList<>();
        iceServers.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer());
        iceServers.add(PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer());
        iceServers.add(PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer());
        iceServers.add(PeerConnection.IceServer.builder("stun:openrelay.metered.ca:80").createIceServer());
        String[] creds = generateOpenRelayCredentials();
        String user = creds[0];
        String pass = creds[1];
        String[] urls = new String[] {
            "turn:openrelay.metered.ca:80",
            "turn:openrelay.metered.ca:443",
            "turn:openrelay.metered.ca:443?transport=tcp",
            "turns:openrelay.metered.ca:443",
            "turn:staticauth.openrelay.metered.ca:80",
            "turn:staticauth.openrelay.metered.ca:443",
            "turn:staticauth.openrelay.metered.ca:443?transport=tcp"
        };
        for (String url : urls) {
            iceServers.add(PeerConnection.IceServer.builder(url).setUsername(user).setPassword(pass).createIceServer());
        }
        iceServers.add(PeerConnection.IceServer.builder("turn:openrelay.metered.ca:80")
                .setUsername("openrelayproject").setPassword("openrelayproject").createIceServer());
        iceServers.add(PeerConnection.IceServer.builder("turn:openrelay.metered.ca:443?transport=tcp")
                .setUsername("openrelayproject").setPassword("openrelayproject").createIceServer());
        return iceServers;
    }

    private static String[] generateOpenRelayCredentials() {
        try {
            long expiry = (System.currentTimeMillis() / 1000L) + 24L * 3600L;
            String username = expiry + ":gallery";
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

    private static class GalleryItem {
        final String id, name, mime; final long modifiedAt, sourceSize; final Uri uri; byte[] bytes;
        GalleryItem(String id, String name, String mime, long modifiedAt, Uri uri, long sourceSize) {
            this.id=id; this.name=name; this.mime=mime; this.modifiedAt=modifiedAt; this.uri=uri; this.sourceSize=sourceSize;
        }
        byte[] loadBytes(Context context) {
            if (bytes != null) return bytes;
            try {
                ContentResolver resolver = context.getContentResolver();
                if (mime.startsWith("image/")) {
                    BitmapFactory.Options options = new BitmapFactory.Options();
                    options.inSampleSize = 2;
                    options.inPreferredConfig = Bitmap.Config.RGB_565;
                    Bitmap bitmap;
                    try (InputStream in = openStreamPublic(resolver)) { bitmap = BitmapFactory.decodeStream(in, null, options); }
                    if (bitmap == null) return null;
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 70, out); bitmap.recycle();
                    bytes = out.toByteArray();
                } else {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    try (InputStream in = openStreamPublic(resolver)) {
                        byte[] buffer = new byte[CHUNK_BYTES]; int read; long total = 0;
                        while (in != null && (read = in.read(buffer)) != -1) {
                            total += read; if (total > MAX_ITEM_BYTES) return null; out.write(buffer, 0, read);
                        }
                    }
                    bytes = out.toByteArray();
                }
                return bytes;
            } catch (Exception e) { Log.w(TAG, "read item " + id + ": " + e.getMessage()); return null; }
        }
        InputStream openStreamPublic(ContentResolver resolver) throws java.io.IOException {
            try {
                if (uri != null && "file".equalsIgnoreCase(uri.getScheme())) {
                    return new FileInputStream(new File(uri.getPath()));
                }
                InputStream in = resolver.openInputStream(uri);
                if (in == null) throw new java.io.IOException("openInputStream returned null for " + id);
                return in;
            } catch (java.io.IOException e) {
                throw e;
            } catch (Exception e) {
                throw new java.io.IOException("openStream failed: " + e.getMessage(), e);
            }
        }
        String contentKey() { return name + "|" + sourceSize + "|" + modifiedAt; }
        JSONObject toJson() throws Exception { return new JSONObject().put("id", id).put("name", name).put("mime", mime).put("size", sourceSize).put("modifiedAt", modifiedAt).put("type", mime.startsWith("video/") ? "video" : "image"); }
    }
    private static class SimpleSdpObserver implements SdpObserver {
        @Override public void onCreateSuccess(SessionDescription s) { }
        @Override public void onSetSuccess() { }
        @Override public void onCreateFailure(String s) { }
        @Override public void onSetFailure(String s) { }
    }
}
