package io.github.rippelz.rustudio;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.ImageView;

/**
 * Low-priority Foreground Service that keeps Rustudio's process out of Android's
 * Cached App Freezer and protects active editor sessions, unsaved place state,
 * and Team Create connections from aggressive background OOM kills when the user
 * switches to another app (Discord, browser, Files, etc.).
 *
 * While the person has Keep Awake on in the MCP panel, it also holds a wake
 * lock, so that MCP calls are answered with the screen off, and shows a small
 * floating bubble while another app is in front. Some phones have their own
 * freezer that ignores foreground services and wake locks: Hiber on an
 * Infinix X6525 (Android 13) froze Rustudio 5 s after leaving it and closed
 * its sockets 3 s later. Its log shows that it spares apps with a visible
 * overlay window ("importantcase is : float_window").
 *
 * Automatically stops when the user swipes Rustudio from Recents
 * (`onTaskRemoved` + `android:stopWithTask="true"`), taps the notification's
 * Stop action, or closes the Activity cleanly.
 */
public class KeepAliveService extends Service {
    private static final String TAG = "RustudioKeepAlive";
    private static final String CHANNEL_ID = "rustudio_session_keepalive";
    private static final int NOTIF_ID = 41010;
    public static final String ACTION_STOP = "io.github.rippelz.rustudio.ACTION_STOP_KEEPALIVE";

    private static volatile boolean running = false;

    // Guarded by the class: set from the native thread, held by the service.
    private static boolean keepAwake = false;
    private static KeepAliveService instance;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    // Main thread only.
    private static boolean activityVisible = false;
    private View bubble;

    /** Remembered while the service is stopped, and applied once it runs. */
    public static void setKeepAwake(boolean on) {
        synchronized (KeepAliveService.class) {
            if (keepAwake == on) {
                return;
            }
            keepAwake = on;
            if (instance != null && running) {
                instance.syncLocks();
                instance.refreshNotification();
            }
        }
        MAIN.post(KeepAliveService::syncBubble);
    }

    /** Main thread: whether Rustudio itself is on screen. */
    public static void setActivityVisible(boolean visible) {
        activityVisible = visible;
        syncBubble();
    }

    /** Main thread: shows the bubble only for Keep Awake, behind another app. */
    private static void syncBubble() {
        KeepAliveService service;
        boolean show;
        synchronized (KeepAliveService.class) {
            service = instance;
            show = keepAwake && running && !activityVisible;
        }
        if (service == null) {
            return;
        }
        if (show && Settings.canDrawOverlays(service)) {
            service.showBubble();
        } else {
            service.hideBubble();
        }
    }

    private void showBubble() {
        if (bubble != null) {
            return;
        }
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            float density = getResources().getDisplayMetrics().density;
            int size = Math.round(40 * density);
            int pad = Math.round(6 * density);
            GradientDrawable circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            circle.setColor(0xCC202124);
            ImageView view = new ImageView(this);
            view.setBackground(circle);
            view.setPadding(pad, pad, pad, pad);
            view.setImageDrawable(getApplicationInfo().loadIcon(getPackageManager()));
            view.setContentDescription("Return to Rustudio");
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                size,
                size,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            );
            lp.gravity = Gravity.TOP | Gravity.LEFT;
            lp.y = getResources().getDisplayMetrics().heightPixels / 3;
            lp.setTitle("Rustudio MCP");
            view.setOnClickListener(v -> openRustudio());
            view.setOnTouchListener(new BubbleDrag(wm, lp));
            wm.addView(view, lp);
            bubble = view;
        } catch (Throwable t) {
            Log.w(TAG, "bubble failed", t);
        }
    }

    private void hideBubble() {
        View view = bubble;
        bubble = null;
        if (view == null) {
            return;
        }
        try {
            ((WindowManager) getSystemService(WINDOW_SERVICE)).removeViewImmediate(view);
        } catch (Throwable t) {
            Log.w(TAG, "bubble removal failed", t);
        }
    }

    private void openRustudio() {
        try {
            Intent intent = new Intent(this, RustudioActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            startActivity(intent);
        } catch (Throwable t) {
            Log.w(TAG, "return from bubble failed", t);
        }
    }

    /** Moves the bubble with the finger; a touch that stays put is a click. */
    private static final class BubbleDrag implements View.OnTouchListener {
        private final WindowManager wm;
        private final WindowManager.LayoutParams lp;
        private float downX;
        private float downY;
        private int startX;
        private int startY;
        private boolean moved;

        BubbleDrag(WindowManager wm, WindowManager.LayoutParams lp) {
            this.wm = wm;
            this.lp = lp;
        }

        @Override
        public boolean onTouch(View view, MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = event.getRawX();
                    downY = event.getRawY();
                    startX = lp.x;
                    startY = lp.y;
                    moved = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = event.getRawX() - downX;
                    float dy = event.getRawY() - downY;
                    int slop = ViewConfiguration.get(view.getContext()).getScaledTouchSlop();
                    if (moved || Math.hypot(dx, dy) > slop) {
                        moved = true;
                        // Kept on screen: a bubble nobody can see may not count.
                        android.util.DisplayMetrics dm = view.getResources().getDisplayMetrics();
                        lp.x = Math.max(0, Math.min(dm.widthPixels - lp.width, startX + Math.round(dx)));
                        lp.y = Math.max(0, Math.min(dm.heightPixels - lp.height, startY + Math.round(dy)));
                        wm.updateViewLayout(view, lp);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (!moved) {
                        view.performClick();
                    }
                    return true;
                default:
                    return false;
            }
        }
    }

    /** Holds the locks only while the service runs and the switch is on. */
    private void syncLocks() {
        synchronized (KeepAliveService.class) {
            boolean hold = keepAwake && running;
            try {
                if (hold && wakeLock == null) {
                    PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                    if (pm != null) {
                        PowerManager.WakeLock lock =
                            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rustudio:mcp");
                        lock.setReferenceCounted(false);
                        lock.acquire();
                        wakeLock = lock;
                    }
                } else if (!hold && wakeLock != null) {
                    PowerManager.WakeLock lock = wakeLock;
                    wakeLock = null;
                    lock.release();
                }
            } catch (Throwable t) {
                Log.w(TAG, "wake lock " + (hold ? "acquire" : "release") + " failed", t);
            }
            try {
                // Android 14 treats this mode as low latency, which does
                // nothing with the screen off.
                if (hold && wifiLock == null && Build.VERSION.SDK_INT < 34) {
                    WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                    if (wm != null) {
                        @SuppressWarnings("deprecation")
                        WifiManager.WifiLock lock =
                            wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "rustudio:mcp");
                        lock.setReferenceCounted(false);
                        lock.acquire();
                        wifiLock = lock;
                    }
                } else if (!hold && wifiLock != null) {
                    WifiManager.WifiLock lock = wifiLock;
                    wifiLock = null;
                    lock.release();
                }
            } catch (Throwable t) {
                Log.w(TAG, "Wi-Fi lock " + (hold ? "acquire" : "release") + " failed", t);
            }
        }
    }

    private void refreshNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIF_ID, buildNotification());
            }
        } catch (Throwable t) {
            Log.w(TAG, "notification update failed", t);
        }
    }

    public static boolean isRunning() {
        return running;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        synchronized (KeepAliveService.class) {
            instance = this;
        }
        ensureChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopAndCleanup();
            return START_NOT_STICKY;
        }
        try {
            Notification notif = buildNotification();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIF_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                );
            } else {
                startForeground(NOTIF_ID, notif);
            }
            running = true;
        } catch (Throwable t) {
            Log.w(TAG, "startForeground failed; continuing without FGS keep-alive", t);
            running = false;
            stopSelf();
        }
        syncLocks();
        syncBubble();
        return START_NOT_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        stopAndCleanup();
        // User swiped Rustudio away from Recents: terminate the process cleanly
        // so reopening never attaches to a winit/NativeActivity stuck in
        // onDestroy() (which would render a permanent black screen).
        android.os.Process.killProcess(android.os.Process.myPid());
        System.exit(0);
    }

    @Override
    public void onDestroy() {
        running = false;
        syncLocks();
        hideBubble();
        synchronized (KeepAliveService.class) {
            if (instance == this) {
                instance = null;
            }
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void stopAndCleanup() {
        running = false;
        syncLocks();
        hideBubble();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                @SuppressWarnings("deprecation")
                boolean remove = true;
                stopForeground(remove);
            }
        } catch (Throwable ignored) {
        }
        stopSelf();
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        NotificationChannel ch = new NotificationChannel(
            CHANNEL_ID,
            "Active Editor Session",
            NotificationManager.IMPORTANCE_LOW
        );
        ch.setDescription("Keeps Rustudio alive in the background while you switch apps.");
        ch.setShowBadge(false);
        ch.setSound(null, null);
        ch.enableVibration(false);
        ch.enableLights(false);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification() {
        Intent resumeIntent = new Intent(this, RustudioActivity.class);
        resumeIntent.addFlags(
            Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        );
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent resumePi = PendingIntent.getActivity(this, 1, resumeIntent, piFlags);

        Intent stopIntent = new Intent(this, KeepAliveService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 2, stopIntent, piFlags);

        Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            ? new Notification.Builder(this, CHANNEL_ID)
            : new Notification.Builder(this);

        int icon = getApplicationInfo().icon;
        if (icon != 0) {
            b.setSmallIcon(icon);
        }
        b.setContentTitle("Rustudio session active")
            .setContentText(keepAwake
                ? "Keeping your device awake for MCP. Tap to return."
                : "Keeping your project alive in the background. Tap to return.")
            .setContentIntent(resumePi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_DEFERRED);
        }

        Notification.Action stopAction = new Notification.Action.Builder(
            null,
            "Pause Keep-Alive",
            stopPi
        ).build();
        b.addAction(stopAction);

        return b.build();
    }
}
