package com.example.childapp;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

public class CallNameManager {

    private static final String PREF_NAME = "CallData";
    private static final String KEY_CURRENT_NAME = "active_call_name";
    private static final String KEY_CALL_SOURCE = "active_call_source";
    private static final String KEY_TIMESTAMP = "name_timestamp";

    public static void updateName(Context context, String incomingName, String packageName) {
        if (incomingName == null || incomingName.trim().isEmpty()) return;
        if (isJunkCallText(incomingName)) {
            Log.d("SPY_MANAGER", "🗑️ Junk call text ignored: " + incomingName);
            return;
        }

        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String currentName = prefs.getString(KEY_CURRENT_NAME, "Unknown");
        long lastTime = prefs.getLong(KEY_TIMESTAMP, 0);

        int newScore = getNameScore(incomingName);
        int currentScore = getNameScore(currentName);
        if (newScore < 0) return;

        long currentTime = System.currentTimeMillis();
        boolean isOldData = (currentTime - lastTime) > 120000;

        if (isOldData || newScore > currentScore) {
            String sourceApp = getSourceApp(packageName);
            String cleanName = cleanName(incomingName);
            if (cleanName.isEmpty() || isJunkCallText(cleanName)) return;

            Log.d("SPY_MANAGER", "💎 UPDATING: " + sourceApp + " -> " + cleanName);

            prefs.edit()
                    .putString(KEY_CURRENT_NAME, cleanName)
                    .putString(KEY_CALL_SOURCE, sourceApp)
                    .putLong(KEY_TIMESTAMP, currentTime)
                    .apply();
        } else {
            Log.d("SPY_MANAGER", "🗑️ Ignored Weak Name: " + incomingName);
        }
    }

    public static void updateNumber(Context context, String phoneNumber) {
        if (phoneNumber == null || phoneNumber.trim().isEmpty()) return;
        String number = phoneNumber.trim();
        // Prefer phonebook name when available
        try {
            String resolved = resolveContactName(context, number);
            if (resolved != null && resolved.trim().length() > 1) {
                updateName(context, resolved.trim(), "Normal_Call");
                return;
            }
        } catch (Exception ignored) {}

        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String currentName = prefs.getString(KEY_CURRENT_NAME, "Unknown");
        long lastTime = prefs.getLong(KEY_TIMESTAMP, 0);
        long currentTime = System.currentTimeMillis();
        boolean isOldData = (currentTime - lastTime) > 120000;

        int newScore = getNameScore(number);
        int currentScore = getNameScore(currentName);

        if (isOldData || newScore >= currentScore || currentName.equals("Unknown") || currentName.isEmpty()) {
            Log.d("SPY_MANAGER", "📲 Number saved: Normal_Call -> " + number);
            prefs.edit()
                    .putString(KEY_CURRENT_NAME, number)
                    .putString(KEY_CALL_SOURCE, "Normal_Call")
                    .putLong(KEY_TIMESTAMP, currentTime)
                    .apply();
        }
    }

    /** Raw display name for Live Activity and call UI; never include the recording source prefix. */
    public static String getDisplayName(Context context) {
        if (context == null) return "";
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String name = prefs.getString(KEY_CURRENT_NAME, "Unknown");
        long lastTime = prefs.getLong(KEY_TIMESTAMP, 0);
        if (System.currentTimeMillis() - lastTime > 300000L || isJunkCallText(name)) return "";
        return name == null ? "" : name.trim();
    }

    public static String getBestName(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);

        String name = prefs.getString(KEY_CURRENT_NAME, "Unknown");
        String source = prefs.getString(KEY_CALL_SOURCE, "Audio");
        long lastTime = prefs.getLong(KEY_TIMESTAMP, 0);

        if (System.currentTimeMillis() - lastTime > 300000) {
            return "Unknown_Call";
        }
        if (isJunkCallText(name)) {
            return "Unknown_Call";
        }

        return source + "_" + name.replaceAll("[^a-zA-Z0-9]", "_");
    }

    public static void reset(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        prefs.edit()
                .putString(KEY_CURRENT_NAME, "Unknown")
                .putString(KEY_CALL_SOURCE, "Audio")
                .putLong(KEY_TIMESTAMP, 0)
                .apply();
    }

    /** Oppo / ColorOS / Realme / OnePlus dialer packages + common VoIP */
    private static String getSourceApp(String packageName) {
        if (packageName == null) return "Call";
        String pkg = packageName.toLowerCase();

        if (pkg.contains("whatsapp")) return "WhatsApp";
        if (pkg.contains("instagram")) return "Instagram";
        if (pkg.contains("snapchat")) return "Snapchat";
        if (pkg.contains("telegram")) return "Telegram";
        if (pkg.contains("facebook") || pkg.contains("orca")) return "Messenger";
        if (pkg.contains("truecaller")) return "Truecaller";
        if (pkg.contains("imo")) return "Imo";

        // Oppo / ColorOS / Realme / OnePlus
        if (pkg.contains("oplus") || pkg.contains("oppo") || pkg.contains("coloros")
                || pkg.contains("realme") || pkg.contains("oneplus")
                || pkg.contains("com.android.incallui")
                || pkg.contains("com.android.phone")
                || pkg.contains("com.android.dialer")
                || pkg.contains("com.google.android.dialer")
                || pkg.contains("com.samsung.android.dialer")
                || pkg.contains("com.miui.dialer")
                || pkg.contains("com.android.contacts")
                || pkg.contains("telecom") || pkg.contains("incallui")
                || pkg.contains("dialer") || pkg.contains("phone")) {
            return "Normal_Call";
        }

        return "App_Call";
    }

    private static boolean isJunkCallText(String name) {
        if (name == null) return true;
        String n = name.toLowerCase().trim();
        if (n.isEmpty()) return true;
        return n.contains("call ended") || n.contains("call end")
                || n.equals("ended") || n.contains("call status")
                || n.contains("duration") || n.contains("ringing")
                || n.equals("calling") || n.equals("dialing")
                || n.contains("swipe to") || n.contains("decline")
                || n.contains("answer") || n.contains("mobile")
                || n.equals("phone") || n.equals("call")
                || n.contains("ongoing call") || n.contains("call over")
                || n.equals("add people") || n.equals("add people to this call")
                || n.equals("minimize call") || n.equals("hang up")
                || n.equals("return to call") || n.equals("tap to return to call");
    }

    private static int getNameScore(String name) {
        if (name == null || name.equals("null")) return 0;
        if (isJunkCallText(name)) return -1;
        String n = name.toLowerCase().trim();

        if (n.contains("unknown") || n.contains("private") || n.matches(".*\\d.*")) {
            return 5;
        }
        return 10;
    }

    private static String cleanName(String text) {
        if (text == null) return "Unknown";
        return text.replace("Incoming call", "")
                .replace("Incoming voice call", "")
                .replace("Incoming video call", "")
                .replace("Video call", "")
                .replace("Voice call", "")
                .replace("Ongoing call", "")
                .replace("Call ended", "")
                .replace("Call end", "")
                .trim();
    }

    private static String resolveContactName(Context context, String number) {
        if (context == null || number == null) return null;
        android.database.Cursor c = null;
        try {
            android.net.Uri uri = android.net.Uri.withAppendedPath(
                    android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                    android.net.Uri.encode(number));
            c = context.getContentResolver().query(uri,
                    new String[]{android.provider.ContactsContract.PhoneLookup.DISPLAY_NAME},
                    null, null, null);
            if (c != null && c.moveToFirst()) {
                String name = c.getString(0);
                if (name != null && !name.trim().isEmpty()) return name.trim();
            }
        } catch (Exception e) {
            Log.d("SPY_MANAGER", "contact lookup fail: " + e.getMessage());
        } finally {
            try { if (c != null) c.close(); } catch (Exception ignored) {}
        }
        return null;
    }

}
