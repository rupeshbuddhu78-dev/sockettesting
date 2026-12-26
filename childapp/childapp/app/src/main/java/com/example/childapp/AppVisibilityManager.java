package com.example.childapp;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import org.json.JSONObject;

/**
 * Hide/show launcher icon by enabling/disabling the launcher ALIAS
 * (MainActivityAlias). The real MainActivity component is never touched,
 * so OEM launchers (Samsung One UI, Vivo FuntouchOS, Xiaomi MIUI) cannot
 * kill/crash the running process when the icon is hidden.
 * Verifies component state. Does not kill the process (DONT_KILL_APP).
 */
public class AppVisibilityManager {
    private static final String TAG = "AppVisibility";
    public static final String STATE_VISIBLE = "VISIBLE";
    public static final String STATE_HIDDEN = "HIDDEN_FROM_LAUNCHER_WHERE_SUPPORTED";

    private final Context context;
    private final ComponentName launcherComponent;

    public AppVisibilityManager(Context context) {
        this.context = context.getApplicationContext();
        // ── FIX (Samsung/Vivo/Redmi crash on hide) ──
        // Previously this toggled MainActivity itself. Disabling the real
        // activity while the process runs crashes the app on One UI,
        // FuntouchOS and MIUI (DONT_KILL_APP is ignored there and the
        // launcher kills the task). We now toggle a dedicated launcher
        // ALIAS (MainActivityAlias, see AndroidManifest.xml) so the real
        // activity/component is never disabled and the process survives.
        this.launcherComponent = new ComponentName(
                this.context, this.context.getPackageName() + ".MainActivityAlias");
    }

    public String getManufacturer() {
        String m = Build.MANUFACTURER != null ? Build.MANUFACTURER : "";
        String b = Build.BRAND != null ? Build.BRAND : "";
        return (m + "/" + b).trim();
    }

    public boolean isLauncherVisible() {
        try {
            int state = context.getPackageManager().getComponentEnabledSetting(launcherComponent);
            return state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
        } catch (Exception e) {
            return true;
        }
    }

    public String getState() {
        return isLauncherVisible() ? STATE_VISIBLE : STATE_HIDDEN;
    }

    public JSONObject hideFromLauncher() { return setHidden(true); }
    public JSONObject showInLauncher() { return setHidden(false); }

    private JSONObject setHidden(boolean hide) {
        JSONObject ack = baseAck(hide ? "hide_app" : "show_app");
        try {
            PackageManager pm = context.getPackageManager();
            int target = hide
                    ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    : PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
            // DONT_KILL_APP = services keep running after hide
            pm.setComponentEnabledSetting(launcherComponent, target, PackageManager.DONT_KILL_APP);

            int after = pm.getComponentEnabledSetting(launcherComponent);
            boolean ok = hide
                    ? (after == PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
                    : (after == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                        || after == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT);

            if (ok) {
                ack.put("status", "success");
                ack.put("state", hide ? STATE_HIDDEN : STATE_VISIBLE);
                ack.put("message", hide
                        ? "Launcher icon hidden (verified)"
                        : "Launcher icon visible (verified)");
            } else {
                ack.put("status", "error");
                ack.put("state", getState());
                ack.put("message", "Component state unexpected: " + after);
            }
            ack.put("oemNote", oemNote());
            ack.put("componentState", after);
            Log.d(TAG, "setHidden hide=" + hide + " " + ack);
        } catch (SecurityException se) {
            try {
                ack.put("status", "unsupported");
                ack.put("state", getState());
                ack.put("message", "Not supported on this device: " + se.getMessage());
            } catch (Exception ignored) {}
        } catch (Exception e) {
            try {
                ack.put("status", "error");
                ack.put("state", getState());
                ack.put("message", e.getMessage() != null ? e.getMessage() : "error");
            } catch (Exception ignored) {}
        }
        return ack;
    }

    public JSONObject currentStatusAck() {
        JSONObject ack = baseAck("app_visibility_status");
        try {
            ack.put("status", "success");
            ack.put("state", getState());
            ack.put("message", isLauncherVisible() ? "Visible in launcher" : "Hidden from launcher");
            ack.put("oemNote", oemNote());
        } catch (Exception ignored) {}
        return ack;
    }

    private JSONObject baseAck(String command) {
        JSONObject ack = new JSONObject();
        try {
            ack.put("command", command);
            ack.put("status", "error");
            ack.put("manufacturer", getManufacturer());
            ack.put("androidVersion", Build.VERSION.SDK_INT);
            ack.put("model", Build.MODEL != null ? Build.MODEL : "");
            ack.put("state", getState());
            ack.put("message", "");
            ack.put("timestamp", System.currentTimeMillis());
        } catch (Exception ignored) {}
        return ack;
    }

    private String oemNote() {
        String k = ((Build.MANUFACTURER != null ? Build.MANUFACTURER : "") + " "
                + (Build.BRAND != null ? Build.BRAND : "")).toLowerCase();
        if (k.contains("samsung")) return "Samsung/One UI: usually works; may remain in Settings>Apps";
        if (k.contains("xiaomi") || k.contains("redmi") || k.contains("poco")) return "MIUI: usually works; icon may refresh after delay";
        if (k.contains("vivo")) return "Vivo: usually works";
        if (k.contains("oppo") || k.contains("realme")) return "ColorOS: usually works; slight icon cache delay possible";
        if (k.contains("oneplus")) return "OnePlus: usually works";
        if (k.contains("nothing")) return "Nothing: usually works";
        if (k.contains("motorola") || k.contains("moto")) return "Motorola: usually works";
        if (k.contains("google") || k.contains("pixel")) return "Pixel/Stock: usually works";
        return "Generic: component disable; depends on launcher";
    }
}
