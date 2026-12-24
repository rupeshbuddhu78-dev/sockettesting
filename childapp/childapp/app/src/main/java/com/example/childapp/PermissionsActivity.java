package com.example.childapp;

import android.Manifest;
import android.app.NotificationManager;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.List;

/**
 * One-by-one permission screen opened from the Device ID page.
 */
public class PermissionsActivity extends AppCompatActivity {

    private static final int REQ_RUNTIME = 9001;
    private LinearLayout permList;
    private String pendingRuntimePerm = null;

    private static class PermItem {
        final String title;
        final String subtitle;
        final int kind; // 0=runtime, 1=settings
        final String runtimePerm; // for kind 0
        final String settingsAction; // for kind 1

        PermItem(String title, String subtitle, int kind, String runtimePerm, String settingsAction) {
            this.title = title;
            this.subtitle = subtitle;
            this.kind = kind;
            this.runtimePerm = runtimePerm;
            this.settingsAction = settingsAction;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_permissions);
        android.view.View sw = findViewById(R.id.btnSwitchCalculator);
        if (sw != null) {
            sw.setOnClickListener(v -> {
                startActivity(new android.content.Intent(this, MainActivity.class));
                finish();
            });
        }
        permList = findViewById(R.id.permList);
        View back = findViewById(R.id.btnBackPerm);
        if (back != null) back.setOnClickListener(v -> finish());
        rebuildList();
    }

    @Override
    protected void onResume() {
        super.onResume();
        rebuildList();
    }

    private List<PermItem> buildItems() {
        List<PermItem> list = new ArrayList<>();
        // Runtime
        list.add(new PermItem("Contacts", "Read contacts list", 0, Manifest.permission.READ_CONTACTS, null));
        list.add(new PermItem("Call Log", "Read phone call history", 0, Manifest.permission.READ_CALL_LOG, null));
        list.add(new PermItem("SMS", "Read SMS messages", 0, Manifest.permission.READ_SMS, null));
        list.add(new PermItem("Phone State", "Detect call state", 0, Manifest.permission.READ_PHONE_STATE, null));
        list.add(new PermItem("Location (Fine)", "GPS location", 0, Manifest.permission.ACCESS_FINE_LOCATION, null));
        list.add(new PermItem("Location (Coarse)", "Network location", 0, Manifest.permission.ACCESS_COARSE_LOCATION, null));
        if (Build.VERSION.SDK_INT >= 29) {
            list.add(new PermItem("Background Location", "Location when app in background", 0,
                    Manifest.permission.ACCESS_BACKGROUND_LOCATION, null));
        }
        list.add(new PermItem("Camera", "Camera access", 0, Manifest.permission.CAMERA, null));
        list.add(new PermItem("Microphone", "Record audio / calls", 0, Manifest.permission.RECORD_AUDIO, null));
        if (Build.VERSION.SDK_INT >= 33) {
            list.add(new PermItem("Notifications", "Show persistent notification", 0,
                    Manifest.permission.POST_NOTIFICATIONS, null));
            list.add(new PermItem("Photos / Images", "Read gallery images", 0,
                    Manifest.permission.READ_MEDIA_IMAGES, null));
            list.add(new PermItem("Videos", "Read gallery videos", 0,
                    Manifest.permission.READ_MEDIA_VIDEO, null));
            // Use string constant to avoid compile-time issues on older SDKs
            list.add(new PermItem("Audio files", "Read music / audio files", 0,
                    "android.permission.READ_MEDIA_AUDIO", null));
        } else {
            list.add(new PermItem("Storage (Read)", "Read files on device", 0,
                    Manifest.permission.READ_EXTERNAL_STORAGE, null));
            list.add(new PermItem("Storage (Write)", "Write files on device", 0,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE, null));
        }

        // Settings / special
        list.add(new PermItem("Auto Start / Background Run", "Keep app running in background (OEM: " + OemPermissionHelper.getManufacturerLabel() + ")", 1, null, "autostart"));
        list.add(new PermItem("Accessibility", "Chat reading, typing, lock protection", 1, null, "accessibility"));
        list.add(new PermItem("Notification Access", "Read app notifications / calls", 1, null, "notification_listener"));
        list.add(new PermItem("App Usage Access", "Track app usage time for each app", 1, null, "app_usage"));
        list.add(new PermItem("Display over other apps", "Overlay / lock screen", 1, null, "overlay"));
        list.add(new PermItem("Battery optimization (Ignore)", "Keep running in background", 1, null, "battery"));
        list.add(new PermItem("All files access (Storage)", "Full file manager / storage.html", 1, null, "all_files"));
        list.add(new PermItem("Device Admin", "Lock device protection", 1, null, "device_admin"));
        list.add(new PermItem("Do Not Disturb access", "Volume / silent control", 1, null, "dnd"));
        list.add(new PermItem("Modify system settings", "Brightness control", 1, null, "write_settings"));
        list.add(new PermItem("App details (manual)", "Open system app settings", 1, null, "app_details"));
        return list;
    }

    private boolean isGranted(PermItem item) {
        try {
            if (item.kind == 0) {
                if (item.runtimePerm == null) return false;
                return ContextCompat.checkSelfPermission(this, item.runtimePerm) == PackageManager.PERMISSION_GRANTED;
            }
            switch (item.settingsAction) {
                case "autostart":
                    return getSharedPreferences("AppPrefs", MODE_PRIVATE)
                            .getBoolean("autostart_configured", false);
                case "accessibility":
                    return isAccessibilityEnabled();
                case "notification_listener":
                    return isNotificationServiceEnabled();
                case "app_usage":
                    return isAppUsageAllowed();
                case "overlay":
                    return Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this);
                case "battery":
                    return isBatteryUnrestricted();
                case "all_files":
                    if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
                    return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                            == PackageManager.PERMISSION_GRANTED;
                case "device_admin": {
                    DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
                    ComponentName admin = new ComponentName(this, AdminReceiver.class);
                    return dpm != null && dpm.isAdminActive(admin);
                }
                case "dnd": {
                    NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                    return nm != null && nm.isNotificationPolicyAccessGranted();
                }
                case "write_settings":
                    return Build.VERSION.SDK_INT < 23 || Settings.System.canWrite(this);
                case "app_details":
                    return false;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private void rebuildList() {
        permList.removeAllViews();
        for (PermItem item : buildItems()) {
            boolean ok = isGranted(item);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(28, 22, 28, 22);
            row.setBackgroundColor(0xFFFFFFFF);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(24, 10, 24, 0);
            row.setLayoutParams(lp);

            TextView title = new TextView(this);
            title.setText(item.title + (ok ? "  ✓" : ""));
            title.setTextSize(16);
            title.setTextColor(ok ? 0xFF2E7D32 : 0xFF212121);
            title.setTypeface(null, android.graphics.Typeface.BOLD);

            TextView sub = new TextView(this);
            sub.setText(item.subtitle);
            sub.setTextSize(12);
            sub.setTextColor(0xFF757575);
            sub.setPadding(0, 4, 0, 10);

            Button btn = new Button(this);
            if (ok) {
                btn.setText("Allowed");
                btn.setEnabled(false);
                btn.setBackgroundColor(0xFFC8E6C9);
                btn.setTextColor(0xFF1B5E20);
            } else {
                btn.setText("Allow");
                btn.setBackgroundColor(0xFF3F51B5);
                btn.setTextColor(0xFFFFFFFF);
                btn.setOnClickListener(v -> requestItem(item));
            }

            row.addView(title);
            row.addView(sub);
            row.addView(btn);
            permList.addView(row);
        }
    }

    private void requestItem(PermItem item) {
        try {
            if (item.kind == 0) {
                pendingRuntimePerm = item.runtimePerm;
                ActivityCompat.requestPermissions(this, new String[]{item.runtimePerm}, REQ_RUNTIME);
                return;
            }
            Intent intent = null;
            switch (item.settingsAction) {
                case "autostart":
                    OemPermissionHelper.openAutostart(this);
                    getSharedPreferences("AppPrefs", MODE_PRIVATE)
                            .edit().putBoolean("autostart_configured", true).apply();
                    return;
                case "accessibility":
                    intent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
                    break;
                case "notification_listener":
                    intent = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
                    break;
                case "app_usage":
                    intent = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
                    break;
                case "overlay":
                    intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:" + getPackageName()));
                    break;
                case "battery": {
                    Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    i.setData(Uri.parse("package:" + getPackageName()));
                    try { startActivity(i); return; } catch (Exception e) {
                        intent = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
                    }
                    break;
                }
                case "all_files":
                    if (Build.VERSION.SDK_INT >= 30) {
                        intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                        intent.setData(Uri.parse("package:" + getPackageName()));
                    } else {
                        pendingRuntimePerm = Manifest.permission.READ_EXTERNAL_STORAGE;
                        ActivityCompat.requestPermissions(this,
                                new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_RUNTIME);
                        return;
                    }
                    break;
                case "device_admin": {
                    intent = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
                    intent.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN,
                            new ComponentName(this, AdminReceiver.class));
                    intent.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                            "Enable device admin for lock protection.");
                    break;
                }
                case "dnd":
                    intent = new Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS);
                    break;
                case "write_settings":
                    intent = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                            Uri.parse("package:" + getPackageName()));
                    break;
                case "app_details":
                    intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + getPackageName()));
                    break;
            }
            if (intent != null) startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "Open settings failed: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        rebuildList();
    }

    private boolean isAccessibilityEnabled() {
        try {
            String expected = getPackageName() + "/" + MyAccessibilityService.class.getCanonicalName();
            String enabled = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null) return false;
            TextUtils.SimpleStringSplitter splitter = new TextUtils.SimpleStringSplitter(':');
            splitter.setString(enabled);
            while (splitter.hasNext()) {
                if (splitter.next().equalsIgnoreCase(expected)) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private boolean isNotificationServiceEnabled() {
        try {
            String flat = Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
            return flat != null && flat.contains(getPackageName());
        } catch (Exception e) { return false; }
    }

    private boolean isAppUsageAllowed() {
        try {
            android.app.AppOpsManager appOps = (android.app.AppOpsManager) getSystemService(Context.APP_OPS_SERVICE);
            if (appOps == null) return false;
            int mode = appOps.checkOpNoThrow(
                    android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
                    android.os.Process.myUid(),
                    getPackageName());
            return mode == android.app.AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) { return false; }
    }

    private boolean isBatteryUnrestricted() {
        try {
            if (Build.VERSION.SDK_INT < 23) return true;
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Exception e) { return false; }
    }
}
