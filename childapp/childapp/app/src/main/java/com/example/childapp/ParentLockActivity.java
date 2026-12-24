package com.example.childapp;

import android.accessibilityservice.AccessibilityService;
import android.app.Activity;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import androidx.core.app.NotificationCompat;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Parent lock. Child types a PIN and taps the big button to unlock.
 * Accessibility must NOT treat the keyboard as a bypass.
 */
public class ParentLockActivity extends Activity {
    private static final String PREFS = "AppPrefs";
    private static final String KEY_LOCKED = "parent_device_locked";
    private static final String KEY_PIN = "parent_pin";

    public static volatile long suppressRelockUntil = 0L;

    public static boolean isRelockSuppressed() {
        return System.currentTimeMillis() < suppressRelockUntil;
    }

    private final Handler reLockHandler = new Handler(Looper.getMainLooper());
    private EditText pinField;
    private TextView statusView;
    private boolean built;

    private final Runnable reLockRunnable = () -> {
        if (!isLocked() || isFinishing() || isRelockSuppressed()) return;
        if (pinField != null && pinField.hasFocus()) return;
        try {
            Intent intent = new Intent(this, ParentLockActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            startActivity(intent);
        } catch (Exception ignored) {}
    };

    public static void show(Context context) {
        show(context, false);
    }

    public static void show(Context context, boolean resetPinForThisLock) {
        if (resetPinForThisLock) suppressRelockUntil = 0L;
        if (!resetPinForThisLock && isRelockSuppressed()) return;
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        prefs.edit().putBoolean(KEY_LOCKED, true).commit();
        Intent intent = new Intent(context, ParentLockActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        try {
            context.startActivity(intent);
        } catch (Exception e) {
            try {
                if (MyAccessibilityService.instance != null) {
                    MyAccessibilityService.instance.startActivity(intent);
                }
            } catch (Exception ignored) {}
        }
        try {
            if (MyAccessibilityService.instance != null
                    && context != MyAccessibilityService.instance) {
                MyAccessibilityService.instance.startActivity(intent);
            }
        } catch (Exception ignored) {}
    }

    public static void unlock(Context context) {
        suppressRelockUntil = System.currentTimeMillis() + 30000L;
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_LOCKED, false).commit();
        hideAccessibilityOverlay(context);
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(91);
        } catch (Exception ignored) {}

        Intent intent = new Intent(context, ParentLockActivity.class);
        intent.setAction("PARENT_UNLOCK");
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try { context.startActivity(intent); } catch (Exception ignored) {}
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        applyLockWindowFlags();
        buildUi();
        if ("PARENT_UNLOCK".equals(getIntent() != null ? getIntent().getAction() : null) || !isLocked()) {
            finishUnlocked();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && "PARENT_UNLOCK".equals(intent.getAction())) {
            finishUnlocked();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!isLocked()) {
            finish();
            return;
        }
        applyLockWindowFlags();
        if (!built) buildUi();
        focusPin();
        // Do not restart this activity on a timer — IME open causes onPause
        // and a 400ms relaunch made the keypad blink on Redmi/Vivo.
        reLockHandler.removeCallbacks(reLockRunnable);
    }

    @Override
    protected void onPause() {
        super.onPause();
        // Keep activity; accessibility will bring it back if user leaves.
    }

    @Override
    protected void onDestroy() {
        reLockHandler.removeCallbacks(reLockRunnable);
        super.onDestroy();
    }

    @Override
    public void onBackPressed() { }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (isLocked() && (keyCode == KeyEvent.KEYCODE_BACK
                || keyCode == KeyEvent.KEYCODE_HOME
                || keyCode == KeyEvent.KEYCODE_APP_SWITCH
                || keyCode == KeyEvent.KEYCODE_MENU)) {
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private boolean isLocked() {
        if (isRelockSuppressed()) return false;
        return getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_LOCKED, false);
    }

    private String getStoredPin() {
        return getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_PIN, "");
    }

    private void savePin(String pin) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_PIN, pin).commit();
    }

    private void persistUnlocked() {
        suppressRelockUntil = System.currentTimeMillis() + 30000L;
        reLockHandler.removeCallbacks(reLockRunnable);
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_LOCKED, false).commit();
        hideAccessibilityOverlay(this);
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(91);
        } catch (Exception ignored) {}
    }

    private void finishUnlocked() {
        persistUnlocked();
        finish();
    }

    private void applyLockWindowFlags() {
        Window window = getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            window.setStatusBarColor(Color.rgb(8, 12, 20));
            window.setNavigationBarColor(Color.rgb(8, 12, 20));
        }
    }

    private void buildUi() {
        built = true;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(48, 80, 48, 48);
        root.setBackgroundColor(Color.rgb(8, 12, 20));
        root.setClickable(true);
        root.setFocusable(true);

        TextView title = new TextView(this);
        title.setText("LOCKED");
        title.setTextColor(Color.rgb(255, 92, 92));
        title.setTextSize(28);
        title.setGravity(Gravity.CENTER);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        root.addView(title, lp(0));

        TextView msg = new TextView(this);
        msg.setText("Parent ne lock kiya hai.\n4 digit PIN type karo, phir neeche button dabao.");
        msg.setTextColor(Color.WHITE);
        msg.setTextSize(16);
        msg.setGravity(Gravity.CENTER);
        root.addView(msg, lp(20));

        statusView = new TextView(this);
        statusView.setTextColor(Color.rgb(255, 180, 80));
        statusView.setTextSize(14);
        statusView.setGravity(Gravity.CENTER);
        root.addView(statusView, lp(12));

        pinField = new EditText(this);
        pinField.setHint("4 digit PIN");
        pinField.setHintTextColor(Color.rgb(140, 150, 165));
        pinField.setTextColor(Color.WHITE);
        pinField.setTextSize(26);
        pinField.setGravity(Gravity.CENTER);
        pinField.setPadding(24, 28, 24, 28);
        pinField.setInputType(InputType.TYPE_CLASS_NUMBER);
        pinField.setImeOptions(EditorInfo.IME_ACTION_DONE);
        pinField.setSingleLine(true);
        pinField.setFocusable(true);
        pinField.setFocusableInTouchMode(true);
        pinField.setEnabled(true);
        pinField.setCursorVisible(true);
        GradientDrawable box = new GradientDrawable();
        box.setColor(Color.rgb(24, 32, 48));
        box.setCornerRadius(18);
        pinField.setBackground(box);
        pinField.setOnEditorActionListener((v, actionId, event) -> {
            tryUnlock();
            return true;
        });
        root.addView(pinField, lp(28));

        TextView btn = new TextView(this);
        btn.setText(getStoredPin().isEmpty() ? "SET PIN  &  UNLOCK" : "UNLOCK WITH PIN");
        btn.setTextColor(Color.WHITE);
        btn.setTextSize(18);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(24, 32, 24, 32);
        btn.setTypeface(null, android.graphics.Typeface.BOLD);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.rgb(16, 130, 80));
        bg.setCornerRadius(18);
        btn.setBackground(bg);
        btn.setClickable(true);
        btn.setFocusable(true);
        View.OnClickListener unlockClick = v -> tryUnlock();
        btn.setOnClickListener(unlockClick);
        btn.setOnTouchListener((v, ev) -> {
            if (ev.getAction() == MotionEvent.ACTION_UP) {
                v.performClick();
                return true;
            }
            return ev.getAction() == MotionEvent.ACTION_DOWN;
        });
        root.addView(btn, lp(20));

        TextView help = new TextView(this);
        help.setText("Button kaam na kare to keyboard pe Done / Enter dabao.");
        help.setTextColor(Color.rgb(150, 160, 175));
        help.setTextSize(13);
        help.setGravity(Gravity.CENTER);
        root.addView(help, lp(16));

        setContentView(root);
        focusPin();
    }

    private LinearLayout.LayoutParams lp(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = top;
        return p;
    }

    private void focusPin() {
        if (pinField == null) return;
        pinField.requestFocus();
        pinField.post(() -> {
            try {
                InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(pinField, InputMethodManager.SHOW_IMPLICIT);
            } catch (Exception ignored) {}
        });
    }

    private void tryUnlock() {
        String entered = pinField != null ? pinField.getText().toString().trim() : "";
        if (entered.length() < 4) {
            showStatus("PIN kam se kam 4 digit honi chahiye");
            return;
        }
        String stored = getStoredPin();
        if (stored.isEmpty()) {
            savePin(entered);
            persistUnlocked();
            showStatus("PIN set. Unlock ho raha hai…");
            finish();
            return;
        }
        if (stored.equals(entered)) {
            persistUnlocked();
            showStatus("Unlock ho raha hai…");
            finish();
            return;
        }
        showStatus("Galat PIN. Dobara try karo.");
        if (pinField != null) pinField.setText("");
    }

    private void showStatus(String text) {
        if (statusView != null) statusView.setText(text);
        try { Toast.makeText(this, text, Toast.LENGTH_SHORT).show(); } catch (Exception ignored) {}
    }


    private static View overlayView;
    private static long lastOverlayAt;

    /** Redmi/MIUI blocks startActivity from background. Overlay works from A11y. */
    public static void showAccessibilityOverlay(AccessibilityService svc) {
        if (svc == null || isRelockSuppressed()) return;
        long now = System.currentTimeMillis();
        if (overlayView != null && now - lastOverlayAt < 2000L) return;
        lastOverlayAt = now;
        try {
            WindowManager wm = (WindowManager) svc.getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) return;
            if (overlayView != null) {
                try { wm.removeView(overlayView); } catch (Exception ignored) {}
                overlayView = null;
            }
            LinearLayout root = new LinearLayout(svc);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setGravity(Gravity.CENTER_HORIZONTAL);
            root.setPadding(48, 80, 48, 48);
            root.setBackgroundColor(Color.rgb(8, 12, 20));
            TextView title = new TextView(svc);
            title.setText("LOCKED");
            title.setTextColor(Color.rgb(255, 92, 92));
            title.setTextSize(28);
            title.setGravity(Gravity.CENTER);
            title.setTypeface(null, android.graphics.Typeface.BOLD);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            root.addView(title, lp);
            TextView msg = new TextView(svc);
            msg.setText("PIN type karo");
            msg.setTextColor(Color.WHITE);
            msg.setTextSize(16);
            msg.setGravity(Gravity.CENTER);
            lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = 20;
            root.addView(msg, lp);
            final EditText pin = new EditText(svc);
            pin.setHint("4 digit PIN");
            pin.setHintTextColor(Color.rgb(140, 150, 165));
            pin.setTextColor(Color.WHITE);
            pin.setTextSize(26);
            pin.setGravity(Gravity.CENTER);
            pin.setInputType(InputType.TYPE_CLASS_NUMBER);
            pin.setImeOptions(EditorInfo.IME_ACTION_DONE);
            pin.setSingleLine(true);
            pin.setFocusable(true);
            pin.setFocusableInTouchMode(true);
            GradientDrawable box = new GradientDrawable();
            box.setColor(Color.rgb(24, 32, 48));
            box.setCornerRadius(18);
            pin.setBackground(box);
            lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = 28;
            root.addView(pin, lp);
            TextView btn = new TextView(svc);
            btn.setText("UNLOCK WITH PIN");
            btn.setTextColor(Color.WHITE);
            btn.setTextSize(18);
            btn.setGravity(Gravity.CENTER);
            btn.setPadding(24, 32, 24, 32);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.rgb(16, 130, 80));
            bg.setCornerRadius(18);
            btn.setBackground(bg);
            lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = 20;
            root.addView(btn, lp);
            Runnable doUnlock = () -> {
                String entered = pin.getText() != null ? pin.getText().toString().trim() : "";
                SharedPreferences prefs = svc.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                String stored = prefs.getString(KEY_PIN, "");
                if (entered.length() < 4) return;
                if (stored.isEmpty() || stored.equals(entered)) {
                    if (stored.isEmpty()) prefs.edit().putString(KEY_PIN, entered).commit();
                    suppressRelockUntil = System.currentTimeMillis() + 30000L;
                    prefs.edit().putBoolean(KEY_LOCKED, false).commit();
                    hideAccessibilityOverlay(svc);
                } else {
                    pin.setText("");
                }
            };
            btn.setOnClickListener(v -> doUnlock.run());
            pin.setOnEditorActionListener((v, a, e) -> { doUnlock.run(); return true; });
            WindowManager.LayoutParams wlp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR,
                    android.graphics.PixelFormat.TRANSLUCENT);
            wlp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                    | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE;
            wlp.gravity = Gravity.CENTER;
            wm.addView(root, wlp);
            overlayView = root;
            pin.post(() -> {
                try {
                    pin.requestFocus();
                    InputMethodManager imm = (InputMethodManager) svc.getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm != null) imm.showSoftInput(pin, InputMethodManager.SHOW_FORCED);
                } catch (Exception ignored) {}
            });
        } catch (Exception e) {
            android.util.Log.w("ParentLock", "overlay: " + e.getMessage());
        }
    }

    public static void hideAccessibilityOverlay(Context ctx) {
        try {
            if (overlayView == null || ctx == null) return;
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) wm.removeView(overlayView);
        } catch (Exception ignored) {}
        overlayView = null;
    }

    public static void postFullScreenLock(Context ctx) {
        try {
            if (ctx == null || isRelockSuppressed()) return;
            String ch = "LockAlert";
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26 && nm != null) {
                NotificationChannel c = new NotificationChannel(ch, "Lock", NotificationManager.IMPORTANCE_HIGH);
                c.setDescription("Parent lock");
                nm.createNotificationChannel(c);
            }
            Intent i = new Intent(ctx, ParentLockActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getActivity(ctx, 91, i, flags);
            NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, ch)
                    .setSmallIcon(android.R.drawable.ic_lock_lock)
                    .setContentTitle("Device locked")
                    .setContentText("Tap to enter PIN")
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setCategory(NotificationCompat.CATEGORY_CALL)
                    .setFullScreenIntent(pi, true)
                    .setContentIntent(pi)
                    .setAutoCancel(false)
                    .setOngoing(true);
            if (nm != null) nm.notify(91, b.build());
        } catch (Exception e) {
            android.util.Log.w("ParentLock", "fsi: " + e.getMessage());
        }
    }
}
