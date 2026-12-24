package com.example.childapp;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

/**
 * Lists phone storage folders/files for parent dashboard (storage.html).
 */
public class StorageManager {

    private static final String TAG = "StorageManager";
    private final Context context;

    public StorageManager(Context context) {
        this.context = context;
    }

    private String deviceId() {
        return context.getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
                .getString("device_id", "UNKNOWN");
    }

    /** List root or a subfolder. path empty = external storage root. */
    public String listPath(String relativePath) {
        JSONObject root = new JSONObject();
        try {
            File base = Environment.getExternalStorageDirectory();
            File dir = (relativePath == null || relativePath.trim().isEmpty())
                    ? base
                    : new File(base, relativePath);

            if (!dir.exists()) {
                root.put("error", "Path not found");
                root.put("path", relativePath);
                return root.toString();
            }

            // Storage stats
            long total = base.getTotalSpace();
            long free = base.getFreeSpace();
            long used = total - free;

            root.put("deviceId", deviceId());
            root.put("path", relativePath == null ? "" : relativePath);
            root.put("absolutePath", dir.getAbsolutePath());
            root.put("totalBytes", total);
            root.put("usedBytes", used);
            root.put("freeBytes", free);
            root.put("totalGB", String.format(Locale.US, "%.2f", total / 1e9));
            root.put("usedGB", String.format(Locale.US, "%.2f", used / 1e9));
            root.put("freeGB", String.format(Locale.US, "%.2f", free / 1e9));
            root.put("usedPercent", total > 0 ? (int) ((used * 100) / total) : 0);

            JSONArray items = new JSONArray();
            File[] files = dir.listFiles();
            if (files != null) {
                Arrays.sort(files, (a, b) -> {
                    if (a.isDirectory() && !b.isDirectory()) return -1;
                    if (!a.isDirectory() && b.isDirectory()) return 1;
                    return a.getName().compareToIgnoreCase(b.getName());
                });
                SimpleDateFormat sdf = new SimpleDateFormat("dd/MM/yy h:mm a", Locale.getDefault());
                for (File f : files) {
                    try {
                        if (f.getName().startsWith(".")) continue; // skip hidden
                        JSONObject o = new JSONObject();
                        o.put("name", f.getName());
                        o.put("isDir", f.isDirectory());
                        o.put("size", f.isFile() ? f.length() : 0);
                        o.put("sizeLabel", f.isDirectory() ? folderCountLabel(f) : humanSize(f.length()));
                        o.put("modified", sdf.format(new Date(f.lastModified())));
                        o.put("modifiedMs", f.lastModified());
                        String rel = (relativePath == null || relativePath.isEmpty())
                                ? f.getName()
                                : relativePath + "/" + f.getName();
                        o.put("path", rel);
                        o.put("type", f.isDirectory() ? "folder" : fileType(f.getName()));
                        items.put(o);
                    } catch (Exception ignored) {}
                }
            }
            root.put("items", items);
            root.put("count", items.length());
            root.put("timestamp", System.currentTimeMillis());
        } catch (Exception e) {
            Log.e(TAG, "listPath: " + e.getMessage());
            try { root.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return root.toString();
    }

    public File getFile(String relativePath) {
        return new File(Environment.getExternalStorageDirectory(), relativePath == null ? "" : relativePath);
    }

    public static final long MAX_STORAGE_FILE_BYTES = 200L * 1024 * 1024;

    /** Read file bytes up to 200MB (small-file fallback only; large files stream). */
    public byte[] readFileBytes(String relativePath) {
        try {
            File file = getFile(relativePath);
            if (!file.exists() || !file.isFile()) return null;
            long max = MAX_STORAGE_FILE_BYTES;
            if (file.length() > max) return null;
            byte[] bytes = new byte[(int) file.length()];
            try (FileInputStream fis = new FileInputStream(file)) {
                int off = 0;
                while (off < bytes.length) {
                    int r = fis.read(bytes, off, bytes.length - off);
                    if (r < 0) break;
                    off += r;
                }
                if (off != bytes.length) return java.util.Arrays.copyOf(bytes, off);
            }
            return bytes;
        } catch (Exception e) {
            Log.e(TAG, "readFileBytes: " + e.getMessage());
            return null;
        }
    }

    /** Read file as base64 (legacy / small files). */
    public String readFileBase64(String relativePath) {
        JSONObject out = new JSONObject();
        try {
            File base = Environment.getExternalStorageDirectory();
            File file = new File(base, relativePath);
            if (!file.exists() || !file.isFile()) {
                out.put("error", "File not found");
                return out.toString();
            }
            long max = MAX_STORAGE_FILE_BYTES; // 200MB
            if (file.length() > max) {
                out.put("error", "File too large (max 200MB)");
                out.put("size", file.length());
                return out.toString();
            }
            byte[] bytes = new byte[(int) file.length()];
            try (FileInputStream fis = new FileInputStream(file)) {
                int read = fis.read(bytes);
                if (read != bytes.length) {
                    bytes = Arrays.copyOf(bytes, read);
                }
            }
            out.put("name", file.getName());
            out.put("path", relativePath);
            out.put("size", file.length());
            out.put("type", fileType(file.getName()));
            out.put("mime", mimeFor(file.getName()));
            out.put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP));
            out.put("timestamp", System.currentTimeMillis());
        } catch (Exception e) {
            try { out.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return out.toString();
    }

    private String folderCountLabel(File dir) {
        File[] kids = dir.listFiles();
        int n = kids == null ? 0 : kids.length;
        return n + (n == 1 ? " item" : " items");
    }

    private String humanSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024 * 1024 * 1024) return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024));
        return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }

    private String fileType(String name) {
        String n = name.toLowerCase(Locale.US);
        if (n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png") || n.endsWith(".webp") || n.endsWith(".gif") || n.endsWith(".bmp"))
            return "image";
        if (n.endsWith(".mp4") || n.endsWith(".mkv") || n.endsWith(".webm") || n.endsWith(".3gp") || n.endsWith(".avi"))
            return "video";
        if (n.endsWith(".mp3") || n.endsWith(".m4a") || n.endsWith(".aac") || n.endsWith(".wav") || n.endsWith(".ogg") || n.endsWith(".flac"))
            return "audio";
        if (n.endsWith(".pdf") || n.endsWith(".doc") || n.endsWith(".docx") || n.endsWith(".txt"))
            return "document";
        return "file";
    }

    private String mimeFor(String name) {
        String n = name.toLowerCase(Locale.US);
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".m4a")) return "audio/mp4";
        if (n.endsWith(".pdf")) return "application/pdf";
        return "application/octet-stream";
    }
}
