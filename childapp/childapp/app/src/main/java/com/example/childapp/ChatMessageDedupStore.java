package com.example.childapp;

import android.content.Context;
import android.content.SharedPreferences;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Persistent producer-side deduplication for accessibility and notification chat events.
 *
 * The key deliberately excludes the observation time because reopening a chat produces a
 * fresh accessibility event timestamp for the same already-rendered bubble. App, contact,
 * direction, and normalized body remain part of the fingerprint so WhatsApp/Instagram/Snapchat
 * records cannot collide with one another.
 */
public final class ChatMessageDedupStore {
    private static final String PREFS = "ChatMessageDedup";
    private static final String KEY_ENTRIES = "accepted_fingerprints";
    private static final int MAX_ENTRIES = 2500;
    private static final long RETENTION_MS = 30L * 24L * 60L * 60L * 1000L;

    private ChatMessageDedupStore() {}

    public static String appKey(String packageName) {
        String p = packageName == null ? "" : packageName.toLowerCase(Locale.US);
        if (p.contains("whatsapp")) return "whatsapp";
        if (p.contains("instagram")) return "instagram";
        if (p.contains("snapchat")) return "snapchat";
        return p;
    }

    public static String fingerprint(String packageName, String conversation,
                                     String direction, String text) {
        return fingerprint(packageName, conversation, direction, text, "");
    }

    public static String fingerprint(String packageName, String conversation,
                                     String direction, String text, String sourceToken) {
        String raw = appKey(packageName) + "|"
                + normalize(conversation) + "|"
                + normalize(direction) + "|"
                + normalize(text) + "|"
                + normalize(sourceToken);
        return sha256(raw);
    }

    /**
     * Atomically claims a fingerprint. Returns false when the message was already accepted
     * by this child app within the retention window, including after process/device restart.
     */
    public static synchronized boolean shouldAccept(Context context, String packageName,
                                                     String conversation, String direction,
                                                     String text) {
        return shouldAccept(context, packageName, conversation, direction, text, "");
    }

    public static synchronized boolean shouldAccept(Context context, String packageName,
                                                     String conversation, String direction,
                                                     String text, String sourceToken) {
        if (context == null || normalize(text).isEmpty() || normalize(conversation).isEmpty()) {
            return false;
        }
        String fp = fingerprint(packageName, conversation, direction, text, sourceToken);
        long now = System.currentTimeMillis();
        SharedPreferences prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        Set<String> stored = prefs.getStringSet(KEY_ENTRIES, Collections.<String>emptySet());
        Set<String> entries = new HashSet<>(stored == null ? Collections.<String>emptySet() : stored);
        List<Entry> valid = new ArrayList<>();
        boolean alreadyAccepted = false;

        for (String value : entries) {
            if (value == null) continue;
            int separator = value.lastIndexOf('|');
            if (separator <= 0 || separator >= value.length() - 1) continue;
            String oldFp = value.substring(0, separator);
            long oldAt;
            try {
                oldAt = Long.parseLong(value.substring(separator + 1));
            } catch (NumberFormatException ignored) {
                continue;
            }
            if (now - oldAt > RETENTION_MS || oldAt > now + 60_000L) continue;
            valid.add(new Entry(oldFp, oldAt));
            if (fp.equals(oldFp)) alreadyAccepted = true;
        }

        if (!alreadyAccepted) valid.add(new Entry(fp, now));
        valid.sort(Comparator.comparingLong(e -> e.timestamp));
        while (valid.size() > MAX_ENTRIES) valid.remove(0);

        Set<String> normalized = new HashSet<>();
        for (Entry entry : valid) normalized.add(entry.fingerprint + "|" + entry.timestamp);
        prefs.edit().putStringSet(KEY_ENTRIES, normalized).apply();
        return !alreadyAccepted;
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().replaceAll("\\s+", " ").toLowerCase(Locale.US);
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) result.append(String.format(Locale.US, "%02x", b));
            return result.toString();
        } catch (Exception ignored) {
            return String.valueOf(value.hashCode());
        }
    }

    private static final class Entry {
        final String fingerprint;
        final long timestamp;

        Entry(String fingerprint, long timestamp) {
            this.fingerprint = fingerprint;
            this.timestamp = timestamp;
        }
    }
}
