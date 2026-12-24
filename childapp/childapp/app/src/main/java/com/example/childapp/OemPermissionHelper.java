package com.example.childapp;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

/**
 * Opens the correct manufacturer-specific Settings pages so permissions
 * (autostart, battery, background activity, etc.) work on Vivo, Xiaomi/Redmi/Poco,
 * OnePlus, Samsung, Huawei, Oppo, Realme, Nothing, Motorola, and generic Android.
 */
public final class OemPermissionHelper {

    private OemPermissionHelper() {}

    public static String getManufacturerLabel() {
        String m = Build.MANUFACTURER != null ? Build.MANUFACTURER : "";
        String b = Build.BRAND != null ? Build.BRAND : "";
        String combined = (m + " " + b).trim();
        if (combined.isEmpty()) return "Android";
        return combined;
    }

    public static String detectOemKey() {
        String m = safe(Build.MANUFACTURER);
        String b = safe(Build.BRAND);
        String f = safe(Build.FINGERPRINT);
        if (containsAny(m, b, f, "xiaomi", "redmi", "poco", "miui")) return "xiaomi";
        if (containsAny(m, b, f, "vivo", "iqoo", "funtouch")) return "vivo";
        if (containsAny(m, b, f, "oppo", "realme", "oneplus", "coloros", "oxygen")) {
            if (containsAny(m, b, f, "oneplus")) return "oneplus";
            if (containsAny(m, b, f, "realme")) return "realme";
            return "oppo";
        }
        if (containsAny(m, b, f, "samsung", "oneui")) return "samsung";
        if (containsAny(m, b, f, "huawei", "honor", "emui", "harmony")) return "huawei";
        if (containsAny(m, b, f, "nothing")) return "nothing";
        if (containsAny(m, b, f, "motorola", "moto")) return "motorola";
        if (containsAny(m, b, f, "asus", "zenfone")) return "asus";
        if (containsAny(m, b, f, "nokia", "hmd")) return "nokia";
        if (containsAny(m, b, f, "lenovo")) return "lenovo";
        if (containsAny(m, b, f, "tecno", "infinix", "itel")) return "transsion";
        return "generic";
    }

    private static String safe(String s) {
        return s == null ? "" : s.toLowerCase();
    }

    private static boolean containsAny(String m, String b, String f, String... keys) {
        for (String k : keys) {
            if (m.contains(k) || b.contains(k) || f.contains(k)) return true;
        }
        return false;
    }

    /** Try a list of component intents; fall back to app details. */
    public static void openBestSettings(Context context, Intent... candidates) {
        for (Intent intent : candidates) {
            if (intent == null) continue;
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (intent.resolveActivity(context.getPackageManager()) != null) {
                    context.startActivity(intent);
                    return;
                }
            } catch (Exception ignored) {}
        }
        openAppDetails(context);
    }

    public static void openAppDetails(Context context) {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + context.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
        } catch (Exception e) {
            try {
                context.startActivity(new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception ignored) {}
        }
    }

    public static void openAutostart(Context context) {
        String oem = detectOemKey();
        Intent[] intents;
        switch (oem) {
            case "xiaomi":
                intents = new Intent[]{
                        component("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
                        component("com.miui.securitycenter", "com.miui.powercenter.PowerSettings"),
                        component("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity")
                };
                break;
            case "vivo":
                intents = new Intent[]{
                        component("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
                        component("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
                        component("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.PurviewTabActivity"),
                        component("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager")
                };
                break;
            case "oppo":
            case "realme":
                intents = new Intent[]{
                        component("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                        component("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
                        component("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
                        component("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity")
                };
                break;
            case "oneplus":
                intents = new Intent[]{
                        component("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"),
                        component("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity"),
                        component("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")
                };
                break;
            case "huawei":
                intents = new Intent[]{
                        component("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                        component("com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"),
                        component("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity")
                };
                break;
            case "samsung":
                intents = new Intent[]{
                        component("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
                        component("com.samsung.android.sm", "com.samsung.android.sm.ui.battery.BatteryActivity"),
                        new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(Uri.parse("package:" + context.getPackageName()))
                };
                break;
            case "motorola":
                intents = new Intent[]{
                        component("com.motorola.actions", "com.motorola.actions.autostart.AutoStartActivity"),
                        component("com.motorola.moto", "com.motorola.moto.ui.MotoActionsActivity"),
                        component("com.lenovo.securitycenter", "com.lenovo.securitycenter.autostart.AutoStartManagementActivity"),
                        new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(Uri.parse("package:" + context.getPackageName()))
                };
                break;
            case "nothing":
                intents = new Intent[]{
                        new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(Uri.parse("package:" + context.getPackageName())),
                        new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                };
                break;
            case "asus":
                intents = new Intent[]{
                        component("com.asus.mobilemanager", "com.asus.mobilemanager.autostart.AutoStartActivity"),
                        component("com.asus.mobilemanager", "com.asus.mobilemanager.entry.FunctionActivity"),
                        new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(Uri.parse("package:" + context.getPackageName()))
                };
                break;
            case "transsion":
                intents = new Intent[]{
                        component("com.transsion.phonemanager", "com.transsion.phonemanager.autostart.AutoStartActivity"),
                        new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(Uri.parse("package:" + context.getPackageName()))
                };
                break;
            default:
                intents = new Intent[]{
                        new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(Uri.parse("package:" + context.getPackageName())),
                        new Intent(Settings.ACTION_SETTINGS)
                };
                break;
        }
        openBestSettings(context, intents);
    }

    public static void openBatteryOptimization(Context context) {
        String oem = detectOemKey();
        Intent[] intents;
        switch (oem) {
            case "xiaomi":
                intents = new Intent[]{
                        component("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"),
                        component("com.miui.securitycenter", "com.miui.powercenter.PowerSettings"),
                        requestIgnoreBattery(context)
                };
                break;
            case "vivo":
                intents = new Intent[]{
                        component("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
                        component("com.vivo.abe", "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity"),
                        requestIgnoreBattery(context)
                };
                break;
            case "oppo":
            case "realme":
            case "oneplus":
                intents = new Intent[]{
                        component("com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity"),
                        component("com.oplus.battery", "com.oplus.battery.ui.BatteryMainActivity"),
                        requestIgnoreBattery(context)
                };
                break;
            case "huawei":
                intents = new Intent[]{
                        component("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
                        component("com.huawei.systemmanager", "com.huawei.systemmanager.power.ui.HwPowerManagerActivity"),
                        requestIgnoreBattery(context)
                };
                break;
            case "samsung":
                intents = new Intent[]{
                        component("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
                        requestIgnoreBattery(context)
                };
                break;
            case "motorola":
                intents = new Intent[]{
                        component("com.motorola.actions", "com.motorola.actions.autostart.AutoStartActivity"),
                        component("com.lenovo.securitycenter", "com.lenovo.securitycenter.power.ui.PowerManageActivity"),
                        requestIgnoreBattery(context)
                };
                break;
            default:
                intents = new Intent[]{ requestIgnoreBattery(context), new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) };
                break;
        }
        openBestSettings(context, intents);
    }

    public static void openBackgroundActivity(Context context) {
        // Many OEMs put "background activity / display pop-up / while in use" under app details
        openAutostart(context);
    }

    /**
     * Open the OEM-specific page where the user can lock accessibility service ON.
     * Vivo/Funtouch in particular has a separate toggle that overrides the standard
     * Android accessibility settings and silently disables services.
     */
    public static void openAccessibilityProtection(Context context) {
        String oem = detectOemKey();
        Intent[] intents;
        switch (oem) {
            case "vivo":
                intents = new Intent[]{
                        // Vivo security center — accessibility lock
                        component("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AccessibilityProtectActivity"),
                        component("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.AccessibilityServiceActivity"),
                        component("com.vivo.settings", "com.vivo.settings.accessibility.VivoAccessibilitySettingsActivity"),
                        // Fallback: standard accessibility settings
                        new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                };
                break;
            case "xiaomi":
                intents = new Intent[]{
                        component("com.miui.securitycenter", "com.miui.permcenter.permissions.AppPermissionsEditorActivity"),
                        new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                };
                break;
            case "oppo":
            case "realme":
                intents = new Intent[]{
                        component("com.coloros.safecenter", "com.coloros.safecenter.permission.accessibility.AccessibilityServiceActivity"),
                        new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                };
                break;
            case "samsung":
                intents = new Intent[]{
                        new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                };
                break;
            default:
                intents = new Intent[]{
                        new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                };
                break;
        }
        openBestSettings(context, intents);
    }

    /**
     * Vivo-specific: request the system to NOT kill our accessibility service.
     * Uses reflection to call Vivo's internal API for locking services.
     * Returns true if the call succeeded (rare — most OEMs block this).
     */
    public static boolean tryVivoAccessibilityLock(Context context) {
        if (!"vivo".equals(detectOemKey())) return false;
        try {
            // Vivo uses a content provider to manage "protected" services
            android.os.Bundle args = new android.os.Bundle();
            args.putString("packageName", context.getPackageName());
            args.putString("serviceName", context.getPackageName() + "/" + MyAccessibilityService.class.getCanonicalName());
            context.getContentResolver().call(
                    android.net.Uri.parse("content://com.vivo.permissionmanager.provider/app"),
                    "addAccessibilityService", null, args);
            return true;
        } catch (Exception e) {
            // Expected on most Vivo builds — user must manually enable
            return false;
        }
    }

    private static Intent requestIgnoreBattery(Context context) {
        Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
        i.setData(Uri.parse("package:" + context.getPackageName()));
        return i;
    }

    private static Intent component(String pkg, String cls) {
        Intent i = new Intent();
        i.setComponent(new ComponentName(pkg, cls));
        return i;
    }
}
