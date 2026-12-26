package com.example.childapp;

import android.content.ContentResolver;
import android.content.Context;
import android.content.ContentUris;
import android.os.Environment;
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

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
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

/** Gallery: exactly two transfer modes — Socket.IO server relay (photos) and
 *  Cloudinary upload (photos + videos). P2P/WebRTC was removed by design. */
public class GalleryUploader {
    private static final String TAG = "Gallery";
    private static final String BASE_URL = NativeServerConfig.baseUrl();
    private static final int MAX_ITEMS = 5500;
    private static final int MAX_IMAGES = 5000;
    private static final int MAX_VIDEOS = 500;
    private static final long MAX_ITEM_BYTES = 100L * 1024L * 1024L; // 100MB per video/photo for Cloudinary
    private static final int CHUNK_BYTES = 16 * 1024;
    /** Photos up to this size are relayed/uploaded as ORIGINAL bytes (no re-encode). */
    private static final int RAW_IMAGE_BYTES = 8 * 1024 * 1024;

    private final Context context;
    private final ApiService apiService;
    private final String deviceId;
    private final Socket socket;
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private volatile String activeRequestId;
    private volatile String activeParentSocketId;
    private volatile String activeMediaType = "images";
    private volatile List<GalleryItem> activeItems = Collections.emptyList();
    private volatile boolean fallbackStarted;
    private volatile boolean transferCompleted;
    private volatile boolean relayActive;
    private volatile int activeOffset = 0;
    private volatile int activeLimit = 50;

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
        Log.d(TAG, "Legacy gallery command received; waiting for parent request");
    }

    /**
     * Cloud-upload ledger: remembers which items (id + size + modifiedAt) were
     * already uploaded to Cloudinary, so a repeated "Save to Cloud" request NEVER
     * re-uploads the same photo/video (no duplicates, no wasted bandwidth).
     * Cleared only by the explicit 'reset_gallery' command.
     */
    private static final String LEDGER_PREFS = "gallery_cloud_ledger";
    private String ledgerKey(GalleryItem item) {
        return item.id + "|" + item.sourceSize + "|" + item.modifiedAt;
    }
    private boolean wasAlreadyUploaded(GalleryItem item) {
        try {
            java.util.Set<String> ledger = context.getSharedPreferences(LEDGER_PREFS, Context.MODE_PRIVATE)
                    .getStringSet("uploaded", java.util.Collections.emptySet());
            return ledger != null && ledger.contains(ledgerKey(item));
        } catch (Exception e) { return false; }
    }
    private void markUploaded(GalleryItem item) {
        try {
            android.content.SharedPreferences prefs = context.getSharedPreferences(LEDGER_PREFS, Context.MODE_PRIVATE);
            java.util.Set<String> ledger = new java.util.HashSet<>(
                    prefs.getStringSet("uploaded", java.util.Collections.emptySet()));
            ledger.add(ledgerKey(item));
            prefs.edit().putStringSet("uploaded", ledger).apply();
        } catch (Exception ignored) {}
    }

    /** reset_gallery: clears the upload ledger so the parent can force a full re-upload. */
    public void resetGalleryHistory() {
        try {
            context.getSharedPreferences(LEDGER_PREFS, Context.MODE_PRIVATE)
                    .edit().remove("uploaded").apply();
            Log.w(TAG, "Reset gallery request received — cloud upload ledger cleared");
        } catch (Exception e) {
            Log.w(TAG, "resetGalleryHistory failed", e);
        }
    }

    private void registerSocketHandlers() {
        if (socket == null) return;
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

        // ── Parent-requested Socket.IO relay (the primary websocket photo mode) ──
        socket.on("gallery-relay-start", args -> {
            try {
                if (args.length == 0 || !(args[0] instanceof JSONObject)) return;
                JSONObject request = (JSONObject) args[0];
                String parentId = request.optString("requesterSocketId",
                        request.optString("parentSocketId", ""));
                if (parentId.isEmpty()) parentId = request.optString("senderSocketId", "");
                String mediaType = request.optString("mediaType", "images");
                if ("videos".equalsIgnoreCase(mediaType)) {
                    Log.w(TAG, "relay request for videos ignored; use Cloudinary for videos");
                    return;
                }
                int limit = request.optInt("limit", 100);
                startRelayTransfer(request.optString("requestId", UUID.randomUUID().toString()),
                        parentId, "images", request.optInt("offset", 0),
                        limit <= 0 ? 100 : Math.min(limit, 500));
            } catch (Exception e) { Log.e(TAG, "gallery-relay-start", e); }
        });

        // ── stop_gallery: parent is leaving gallery or starting screen share ──
        // Immediately halt any in-flight relay / Cloudinary transfer.
        socket.on("stop_gallery", args -> {
            Log.i(TAG, "stop_gallery received — clean halt before next start");
            relayActive = false;
            transferCompleted = true;
            fallbackStarted = true; // block late restarts after stop
            activeRequestId = "";
            activeParentSocketId = "";
            activeItems = java.util.Collections.emptyList();
            busy.set(false);
            Log.i(TAG, "stop_gallery complete — ready for next gallery-relay-start");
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
        // Cloudinary save always takes priority over an in-flight relay
        if (busy.get()) {
            Log.w(TAG, "Stopping active transfer so Cloudinary sync can run type=" + mediaType);
            relayActive = false;
            transferCompleted = true;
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
            }
        }, "gallery-cloudinary").start();
    }

    /** Parent explicitly asked for the Socket.IO relay transfer (websocket photo mode). */
    private void startRelayTransfer(String requestId, String parentSocketId, String mediaType, int offset, int limit) {
        if (socket == null || !socket.connected()) return;
        if (parentSocketId == null || parentSocketId.isEmpty()) return;
        // Cancel any in-flight relay / cloud transfer for a (possibly different) request
        relayActive = false;
        transferCompleted = true;
        fallbackStarted = true;
        busy.set(false);
        if (!busy.compareAndSet(false, true)) return;
        activeRequestId = (requestId == null || requestId.isEmpty()) ? UUID.randomUUID().toString() : requestId;
        activeParentSocketId = parentSocketId;
        activeMediaType = normalizeMediaType(mediaType);
        activeOffset = Math.max(0, offset);
        activeLimit = limit <= 0 ? 100 : Math.min(limit, 500);
        transferCompleted = false;
        relayActive = true;
        Log.i(TAG, "Relay START id=" + activeRequestId + " parent=" + parentSocketId
                + " offset=" + activeOffset + " limit=" + activeLimit);
        new Thread(() -> {
            try {
                activeItems = readGalleryItems(activeMediaType, activeOffset, activeLimit);
                runRelayTransfer();
            } catch (OutOfMemoryError oom) {
                Log.e(TAG, "Relay OOM — aborted", oom);
                System.gc();
                relayActive = false;
                busy.set(false);
            } catch (Throwable t) {
                Log.e(TAG, "relay transfer failed", t);
                relayActive = false;
                busy.set(false);
            }
        }, "gallery-relay").start();
    }

    /** Stream manifest + base64 file chunks over the Socket.IO relay events. */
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
                        if (!emitRelayJson(new JSONObject()
                                .put("requestId", activeRequestId)
                                .put("id", item.id)
                                .put("seq", seq)
                                .put("chunk", b64), "gallery-relay-chunk")) {
                            dropped = true;
                            break;
                        }
                        seq++;
                        // Pacing: ~16KB base64 every 12ms ≈ 1.3 MB/s — keeps the socket
                        // responsive for commands and avoids flooding the server relay.
                        try { Thread.sleep(12L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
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
        int skipped = 0;
        final int total = activeItems.size();
        for (GalleryItem item : activeItems) {
            index++;
            // ── Duplicate guard: never re-upload an item that is already on
            //    Cloudinary (ledger key = id + size + modifiedAt). Cleared only
            //    by the explicit 'reset_gallery' command. ──
            if (wasAlreadyUploaded(item)) {
                skipped++;
                if (skipped % 25 == 1) Log.d(TAG, "Duplicate guard: " + skipped + " items already uploaded — skipping");
                continue;
            }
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
                            markUploaded(item); // duplicate guard for future requests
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
        if (skipped > 0) {
            Log.i(TAG, "Cloudinary sync: " + uploaded + " new uploads, " + skipped + " already-uploaded items skipped (no duplicates)");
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
                    // ── CORRUPTION FIX ──
                    // The old path decoded EVERY photo into RGB_565 with
                    // inSampleSize=2 and re-compressed to JPEG@70. On many
                    // devices (Ultra-HDR JPEG, HEIC, OEM decoders on Samsung/
                    // Vivo/Redmi) RGB_565 decoding produces BLACK or wrong-
                    // colored images. Now the ORIGINAL file bytes are sent
                    // untouched (no decode, no re-encode) for normal-sized
                    // photos; only oversized images are downscaled once with
                    // full-color ARGB_8888.
                    if (sourceSize <= 0 || sourceSize <= RAW_IMAGE_BYTES) {
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        boolean overflow = false;
                        try (InputStream in = openStreamPublic(resolver)) {
                            byte[] buffer = new byte[64 * 1024];
                            int read;
                            while (in != null && (read = in.read(buffer)) != -1) {
                                out.write(buffer, 0, read);
                                if (out.size() > RAW_IMAGE_BYTES) { overflow = true; break; }
                            }
                        }
                        if (!overflow && out.size() > 0) {
                            bytes = out.toByteArray();
                            return bytes; // original bytes — zero corruption possible
                        }
                    }
                    // Oversized image (>8MB): downscale ONCE, full color
                    BitmapFactory.Options options = new BitmapFactory.Options();
                    options.inSampleSize = 4;
                    options.inPreferredConfig = Bitmap.Config.ARGB_8888;
                    Bitmap bitmap;
                    try (InputStream in = openStreamPublic(resolver)) { bitmap = BitmapFactory.decodeStream(in, null, options); }
                    if (bitmap == null) return null;
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out); bitmap.recycle();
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
}
