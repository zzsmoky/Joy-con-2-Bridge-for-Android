package dev.joycon2.bridge.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.widget.RemoteViews;

import androidx.core.content.ContextCompat;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;

import dev.joycon2.bridge.R;
import dev.joycon2.bridge.ble.JoyCon2BleController;
import dev.joycon2.bridge.model.BridgeMode;
import dev.joycon2.bridge.model.BridgeStage;
import dev.joycon2.bridge.model.BridgeState;
import dev.joycon2.bridge.uinput.ShizukuUinputClient;
import dev.joycon2.bridge.uinput.ShizukuUinputService;
import dev.joycon2.bridge.ui.MainActivity;
import dev.joycon2.bridge.util.AppLocaleHelper;

/**
 * Foreground service keeping the Joy-Con 2 BLE bridge alive with a persistent 3-action
 * notification bar: Combined, Dual, and Exit.
 */
public final class JoyCon2BridgeService extends Service
        implements ShizukuUinputClient.Listener, JoyCon2BleController.Listener {
    public interface Listener {
        void onStateChanged(BridgeState state);

        void onServiceExited();
    }

    public static final String ACTION_START = "dev.joycon2.bridge.action.START";
    public static final String ACTION_MODE_COMBINED = "dev.joycon2.bridge.action.MODE_COMBINED";
    public static final String ACTION_MODE_DUAL = "dev.joycon2.bridge.action.MODE_DUAL";
    public static final String ACTION_EXIT = "dev.joycon2.bridge.action.EXIT";

    private static final String CHANNEL_ID = "joycon2_bridge_controls";
    private static final int NOTIFICATION_ID = 8201;
    private static final int MAX_LOGS = 80;
    private static final String PREFS = "joycon2_bridge_settings";
    private static final String KEY_MODE = "mode";
    private static final String KEY_SWAP_AB = "swap_ab";
    private static final String KEY_SWAP_XY = "swap_xy";
    private static final String KEY_DUAL_L_AB = "dual_left_swap_ab";
    private static final String KEY_DUAL_L_XY = "dual_left_swap_xy";
    private static final String KEY_DUAL_R_AB = "dual_right_swap_ab";
    private static final String KEY_DUAL_R_XY = "dual_right_swap_xy";
    private static final String KEY_STICK_DEADZONE = "stick_deadzone_pct";
    private static final String KEY_DEEP_SLEEP_MIN = "screen_off_deep_sleep_min";
    private static final String KEY_WAKE_SCREEN = "wake_screen_on_controller";
    private static final String KEY_WAKE_BEACON = "wake_controller_beacon";
    private static final int DEFAULT_STICK_DEADZONE_PCT = 0;
    private static final int DEFAULT_DEEP_SLEEP_MIN = 5;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final LocalBinder binder = new LocalBinder();
    private final Deque<String> logs = new ArrayDeque<>();

    private ShizukuUinputClient uinputClient;
    private JoyCon2BleController bleController;
    private Listener listener;

    private BridgeStage stage = BridgeStage.CONNECTING_SHIZUKU;
    private BridgeMode mode = BridgeMode.COMBINED;
    private boolean leftConnected;
    private boolean rightConnected;
    private String leftStatus = "";
    private String rightStatus = "";
    private boolean bleScanning;
    private long virtualReports;
    private int shizukuUid = -1;
    private boolean classicGrabbed;
    private String detail = "";
    private boolean swapAB;
    private boolean swapXY;
    private boolean dualLeftSwapAB;
    private boolean dualLeftSwapXY;
    private boolean dualRightSwapAB;
    private boolean dualRightSwapXY;
    private int stickDeadzonePercent = DEFAULT_STICK_DEADZONE_PCT;
    private int screenOffDeepSleepMinutes = DEFAULT_DEEP_SLEEP_MIN;
    private boolean wakeScreenOnController = true;
    private boolean wakeControllerBeacon = true;
    private boolean screenReceiverRegistered;

    private final BroadcastReceiver screenStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || bleController == null) {
                return;
            }
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                bleController.setScreenInteractive(false);
            } else if (Intent.ACTION_SCREEN_ON.equals(action)
                    || Intent.ACTION_USER_PRESENT.equals(action)) {
                bleController.setScreenInteractive(true);
            }
        }
    };

    private boolean foreground;
    private boolean emitPending;
    private BridgeStage lastNotifStage;
    private BridgeMode lastNotifMode;
    private int lastNotifCount = -1;

    public final class LocalBinder extends Binder {
        public JoyCon2BridgeService service() {
            return JoyCon2BridgeService.this;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        mode = BridgeMode.fromCode(prefs.getInt(KEY_MODE, BridgeMode.COMBINED.code()));
        swapAB = prefs.getBoolean(KEY_SWAP_AB, false);
        swapXY = prefs.getBoolean(KEY_SWAP_XY, false);
        dualLeftSwapAB = prefs.getBoolean(KEY_DUAL_L_AB, false);
        dualLeftSwapXY = prefs.getBoolean(KEY_DUAL_L_XY, false);
        dualRightSwapAB = prefs.getBoolean(KEY_DUAL_R_AB, false);
        dualRightSwapXY = prefs.getBoolean(KEY_DUAL_R_XY, false);
        leftStatus = AppLocaleHelper.getString(this, R.string.metrics_disconnected);
        rightStatus = AppLocaleHelper.getString(this, R.string.metrics_disconnected);
        detail = AppLocaleHelper.getString(this, R.string.shizuku_detail_connecting);
        stickDeadzonePercent = Math.max(0, Math.min(20,
                prefs.getInt(KEY_STICK_DEADZONE, DEFAULT_STICK_DEADZONE_PCT)));
        screenOffDeepSleepMinutes = sanitizeDeepSleepMinutes(
                prefs.getInt(KEY_DEEP_SLEEP_MIN, DEFAULT_DEEP_SLEEP_MIN));
        wakeScreenOnController = prefs.getBoolean(KEY_WAKE_SCREEN, true);
        wakeControllerBeacon = prefs.getBoolean(KEY_WAKE_BEACON, true);

        registerScreenStateReceiver();
        ensureControllersStarted();
    }

    private void registerScreenStateReceiver() {
        if (screenReceiverRegistered) {
            return;
        }
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        ContextCompat.registerReceiver(
                this,
                screenStateReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
        );
        screenReceiverRegistered = true;
    }

    private void ensureControllersStarted() {
        if (uinputClient == null) {
            uinputClient = new ShizukuUinputClient(this, this);
            uinputClient.start(mode);
        }
        if (bleController == null) {
            bleController = new JoyCon2BleController(this, this);
            pushMappingToBle();
            pushPowerPolicyToBle();
            PowerManager pm = getSystemService(PowerManager.class);
            bleController.setScreenInteractive(pm == null || pm.isInteractive());
            appendLog("Joy-Con 2 Bridge started");
            if (JoyCon2BleController.hasBlePermissions(this)) {
                bleController.start();
            }
        }
    }

    public void ensureRunning() {
        ensureForeground();
        ensureControllersStarted();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_EXIT.equals(action)) {
            exitBridge();
            return START_NOT_STICKY;
        }
        ensureForeground();
        ensureControllersStarted();
        if (ACTION_MODE_COMBINED.equals(action)) {
            setMode(BridgeMode.COMBINED);
        } else if (ACTION_MODE_DUAL.equals(action)) {
            setMode(BridgeMode.DUAL);
        }
        return START_STICKY;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        refreshLocalizedState();
    }

    public void refreshLocalizedState() {
        createNotificationChannel();
        if (bleController != null) {
            bleController.refreshStatusNow();
        }
        updateNotification(true);
        scheduleEmit();
    }

    @Override
    public void onDestroy() {
        if (screenReceiverRegistered) {
            try {
                unregisterReceiver(screenStateReceiver);
            } catch (RuntimeException ignored) {
            }
            screenReceiverRegistered = false;
        }
        teardownControllers();
        listener = null;
        super.onDestroy();
    }

    public void setListener(Listener listener) {
        this.listener = listener;
        if (uinputClient != null) {
            uinputClient.setUiActive(listener != null);
        }
        emitNow();
    }

    public void clearListener(Listener target) {
        if (this.listener == target) {
            this.listener = null;
            if (uinputClient != null) {
                uinputClient.setUiActive(false);
            }
        }
    }

    public void onBlePermissionsGranted() {
        if (bleController != null) {
            bleController.start();
        }
        scheduleEmit();
    }

    public void setMode(BridgeMode newMode) {
        BridgeMode target = newMode == null ? BridgeMode.COMBINED : newMode;
        ensureForeground();
        if (mode != target) {
            mode = target;
            getSharedPreferences(PREFS, MODE_PRIVATE)
                    .edit()
                    .putInt(KEY_MODE, target.code())
                    .apply();
            appendLog("Mode switched to: " + modeLabel(target));
        }
        pushMappingToBle();
        if (uinputClient != null) {
            uinputClient.selectMode(target);
        }
        updateNotification(true);
        scheduleEmit();
    }

    public void setCombinedSwaps(boolean swapAB, boolean swapXY) {
        if (this.swapAB == swapAB && this.swapXY == swapXY) return;
        this.swapAB = swapAB;
        this.swapXY = swapXY;
        getSharedPreferences(PREFS, MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_SWAP_AB, swapAB)
                .putBoolean(KEY_SWAP_XY, swapXY)
                .apply();
        pushMappingToBle();
        scheduleEmit();
    }

    public void setDualSwaps(
            boolean leftAB,
            boolean leftXY,
            boolean rightAB,
            boolean rightXY
    ) {
        if (dualLeftSwapAB == leftAB
                && dualLeftSwapXY == leftXY
                && dualRightSwapAB == rightAB
                && dualRightSwapXY == rightXY) {
            return;
        }
        dualLeftSwapAB = leftAB;
        dualLeftSwapXY = leftXY;
        dualRightSwapAB = rightAB;
        dualRightSwapXY = rightXY;
        getSharedPreferences(PREFS, MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_DUAL_L_AB, leftAB)
                .putBoolean(KEY_DUAL_L_XY, leftXY)
                .putBoolean(KEY_DUAL_R_AB, rightAB)
                .putBoolean(KEY_DUAL_R_XY, rightXY)
                .apply();
        pushMappingToBle();
        scheduleEmit();
    }

    public void setStickDeadzonePercent(int percent) {
        int clamped = Math.max(0, Math.min(20, percent));
        if (this.stickDeadzonePercent == clamped) {
            return;
        }
        this.stickDeadzonePercent = clamped;
        getSharedPreferences(PREFS, MODE_PRIVATE)
                .edit()
                .putInt(KEY_STICK_DEADZONE, clamped)
                .apply();
        appendLog("Stick deadzone set to " + clamped + "%");
        pushMappingToBle();
        scheduleEmit();
    }

    public void setPowerPolicy(
            int deepSleepMinutes,
            boolean wakeScreen,
            boolean wakeBeacon
    ) {
        int clamped = sanitizeDeepSleepMinutes(deepSleepMinutes);
        if (this.screenOffDeepSleepMinutes == clamped
                && this.wakeScreenOnController == wakeScreen
                && this.wakeControllerBeacon == wakeBeacon) {
            return;
        }
        this.screenOffDeepSleepMinutes = clamped;
        this.wakeScreenOnController = wakeScreen;
        this.wakeControllerBeacon = wakeBeacon;
        getSharedPreferences(PREFS, MODE_PRIVATE)
                .edit()
                .putInt(KEY_DEEP_SLEEP_MIN, clamped)
                .putBoolean(KEY_WAKE_SCREEN, wakeScreen)
                .putBoolean(KEY_WAKE_BEACON, wakeBeacon)
                .apply();
        pushPowerPolicyToBle();
        scheduleEmit();
    }

    public void sendWakeControllerBeacon() {
        if (bleController != null) {
            bleController.triggerWakeBeaconsNow();
        }
    }

    public void retryShizukuIfNeeded() {
        if (uinputClient != null && stage != BridgeStage.ACTIVE) {
            uinputClient.retry();
        }
    }

    public void retryAll() {
        ensureForeground();
        if (uinputClient != null) {
            uinputClient.retry();
        }
        if (bleController != null) {
            bleController.rescan();
        }
    }

    public boolean testRumble() {
        boolean sent = false;
        if (uinputClient != null) {
            sent = uinputClient.testVirtualRumble();
        }
        if (bleController != null) {
            sent = bleController.testRumble() || sent;
        }
        return sent;
    }

    public void triggerTesterRumble(
            int gamepadIndex,
            int strongMagnitude,
            int weakMagnitude,
            int durationMs
    ) {
        if (bleController == null) {
            return;
        }
        int source = mode == BridgeMode.COMBINED
                ? ShizukuUinputService.RUMBLE_SOURCE_COMBINED
                : (gamepadIndex == 1
                        ? ShizukuUinputService.RUMBLE_SOURCE_RIGHT
                        : ShizukuUinputService.RUMBLE_SOURCE_LEFT);
        bleController.handleRumble(source, strongMagnitude, weakMagnitude, durationMs);
    }

    public void stopTesterRumble(int gamepadIndex) {
        if (bleController == null) {
            return;
        }
        int source = mode == BridgeMode.COMBINED
                ? ShizukuUinputService.RUMBLE_SOURCE_COMBINED
                : (gamepadIndex == 1
                        ? ShizukuUinputService.RUMBLE_SOURCE_RIGHT
                        : ShizukuUinputService.RUMBLE_SOURCE_LEFT);
        bleController.stopRumble(source);
    }

    public void exitBridge() {
        appendLog("Exiting Joy-Con 2 Bridge…");
        teardownControllers();
        stopForeground(STOP_FOREGROUND_REMOVE);
        foreground = false;
        Listener current = listener;
        if (current != null) {
            current.onServiceExited();
        }
        stopSelf();
    }

    @Override
    public void onUinputStatus(
            BridgeStage newStage,
            BridgeMode activeMode,
            String newDetail,
            long reportCount,
            int uid,
            boolean grabbed
    ) {
        runOnMain(() -> {
            stage = newStage;
            if (activeMode != null && newStage == BridgeStage.ACTIVE) {
                mode = activeMode;
            }
            detail = newDetail == null ? "" : newDetail;
            virtualReports = reportCount;
            shizukuUid = uid;
            classicGrabbed = grabbed;
            updateNotification(false);
            scheduleEmit();
        });
    }

    @Override
    public void onUinputRumble(int source, int strongMagnitude, int weakMagnitude, int durationMs) {
        JoyCon2BleController controller = bleController;
        if (controller != null) {
            controller.handleRumble(source, strongMagnitude, weakMagnitude, durationMs);
        }
    }

    @Override
    public void onUinputLog(String message) {
        runOnMain(() -> appendLog(message));
    }

    @Override
    public void onBleStatusChanged(
            boolean leftOk,
            boolean rightOk,
            String leftText,
            String rightText,
            boolean scanning
    ) {
        runOnMain(() -> {
            leftConnected = leftOk;
            rightConnected = rightOk;
            leftStatus = leftText;
            rightStatus = rightText;
            bleScanning = scanning;
            updateNotification(false);
            scheduleEmit();
        });
    }

    @Override
    public void onBleLog(String message) {
        runOnMain(() -> appendLog(message));
    }

    @Override
    public void onPushState(
            int slot,
            int buttons,
            int hatX,
            int hatY,
            int lx,
            int ly,
            int rx,
            int ry,
            int brake,
            int gas
    ) {
        // Direct Binder hot path on GATT thread; zero main-thread hop.
        ShizukuUinputClient client = uinputClient;
        if (client != null) {
            client.pushState(slot, buttons, hatX, hatY, lx, ly, rx, ry, brake, gas);
        }
    }

    @Override
    public void onWakeDeviceRequested(String reason) {
        PowerManager pm = getSystemService(PowerManager.class);
        if (pm == null || pm.isInteractive()) {
            return;
        }
        try {
            @SuppressWarnings("deprecation")
            PowerManager.WakeLock wakeLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "JoyCon2Bridge:BleWake"
            );
            wakeLock.acquire(2_500L);
            appendLog("Woke screen via BLE (" + reason + ")");
        } catch (RuntimeException error) {
            appendLog("Failed to wake screen: " + error.getMessage());
        }
    }

    private void pushPowerPolicyToBle() {
        if (bleController != null) {
            bleController.updatePowerPolicy(
                    screenOffDeepSleepMinutes,
                    wakeScreenOnController,
                    wakeControllerBeacon
            );
        }
    }

    private void pushMappingToBle() {
        if (bleController != null) {
            bleController.updateMapping(
                    mode,
                    swapAB,
                    swapXY,
                    dualLeftSwapAB,
                    dualLeftSwapXY,
                    dualRightSwapAB,
                    dualRightSwapXY,
                    stickDeadzonePercent
            );
        }
    }

    private void teardownControllers() {
        if (bleController != null) {
            bleController.stopAndShutdown();
            bleController = null;
        }
        if (uinputClient != null) {
            uinputClient.stop();
            uinputClient = null;
        }
    }

    private void ensureForeground() {
        if (foreground) {
            return;
        }
        try {
            startForeground(NOTIFICATION_ID, buildNotification());
            foreground = true;
            recordNotificationState();
        } catch (RuntimeException error) {
            appendLog("Failed to start foreground notification: " + error.getMessage());
        }
    }

    private static int sanitizeDeepSleepMinutes(int value) {
        return value < 0 ? JoyCon2BleController.DEEP_SLEEP_IMMEDIATE : Math.min(60, value);
    }

    private void createNotificationChannel() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                AppLocaleHelper.getString(this, R.string.app_name),
                NotificationManager.IMPORTANCE_DEFAULT
        );
        channel.setDescription(AppLocaleHelper.getString(this, R.string.notification_channel_desc));
        channel.setSound(null, null);
        channel.enableVibration(false);
        channel.enableLights(false);
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    private Notification buildNotification() {
        Intent launchIntent = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(
                this,
                0,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        int count = (leftConnected ? 1 : 0) + (rightConnected ? 1 : 0);
        String stateSummary = AppLocaleHelper.getString(
                this,
                R.string.notif_status_format,
                stageShortLabel(stage),
                count
        );
        RemoteViews compact = buildNotificationViews(R.layout.notification_compact, stateSummary);
        RemoteViews expanded = buildNotificationViews(R.layout.notification_expanded, stateSummary);

        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(AppLocaleHelper.getString(this, R.string.app_name) + " · " + modeLabel(mode))
                .setContentText(stateSummary)
                .setContentIntent(contentIntent)
                .setCustomContentView(compact)
                .setCustomBigContentView(expanded)
                .setStyle(new Notification.DecoratedCustomViewStyle())
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();
    }

    private RemoteViews buildNotificationViews(int layoutId, String stateSummary) {
        RemoteViews views = new RemoteViews(getPackageName(), layoutId);
        views.setTextViewText(R.id.notif_title, modeLabel(mode));
        views.setTextViewText(R.id.notif_status, stateSummary);

        boolean combined = mode == BridgeMode.COMBINED;
        views.setTextViewText(R.id.notif_btn_combined, AppLocaleHelper.getString(this, R.string.notif_action_combined));
        views.setTextViewText(R.id.notif_btn_dual, AppLocaleHelper.getString(this, R.string.notif_action_dual));
        views.setTextViewText(R.id.notif_btn_exit, AppLocaleHelper.getString(this, R.string.notif_action_exit));
        views.setInt(
                R.id.notif_btn_combined,
                "setBackgroundResource",
                combined ? R.drawable.notification_pill_active_bg : R.drawable.notification_pill_bg
        );
        views.setInt(
                R.id.notif_btn_dual,
                "setBackgroundResource",
                combined ? R.drawable.notification_pill_bg : R.drawable.notification_pill_active_bg
        );
        if (combined) {
            views.setTextColor(R.id.notif_btn_combined, getColor(R.color.notif_pill_active_text));
        } else {
            views.setTextColor(R.id.notif_btn_dual, getColor(R.color.notif_pill_active_text));
        }

        views.setOnClickPendingIntent(
                R.id.notif_btn_combined,
                serviceAction(ACTION_MODE_COMBINED, 101)
        );
        views.setOnClickPendingIntent(
                R.id.notif_btn_dual,
                serviceAction(ACTION_MODE_DUAL, 102)
        );
        views.setOnClickPendingIntent(
                R.id.notif_btn_exit,
                serviceAction(ACTION_EXIT, 103)
        );
        return views;
    }

    private PendingIntent serviceAction(String action, int requestCode) {
        Intent intent = new Intent(this, JoyCon2BridgeService.class).setAction(action);
        return PendingIntent.getService(
                this,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    private void updateNotification(boolean force) {
        if (!foreground) {
            return;
        }
        int count = (leftConnected ? 1 : 0) + (rightConnected ? 1 : 0);
        if (!force
                && stage == lastNotifStage
                && mode == lastNotifMode
                && count == lastNotifCount) {
            return;
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID, buildNotification());
            recordNotificationState();
        }
    }

    private void recordNotificationState() {
        lastNotifStage = stage;
        lastNotifMode = mode;
        lastNotifCount = (leftConnected ? 1 : 0) + (rightConnected ? 1 : 0);
    }

    private void appendLog(String line) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(() -> appendLog(line));
            return;
        }
        logs.addLast(LocalTime.now().format(TIME_FMT) + "  " + line);
        while (logs.size() > MAX_LOGS) {
            logs.removeFirst();
        }
        scheduleEmit();
    }

    private void scheduleEmit() {
        if (emitPending || listener == null) {
            return;
        }
        emitPending = true;
        mainHandler.postDelayed(() -> {
            emitPending = false;
            emitNow();
        }, 70L);
    }

    private void emitNow() {
        Listener current = listener;
        if (current == null) {
            return;
        }
        current.onStateChanged(new BridgeState(
                stage,
                mode,
                leftConnected,
                rightConnected,
                leftStatus,
                rightStatus,
                bleScanning,
                JoyCon2BleController.hasBlePermissions(this),
                virtualReports,
                shizukuUid,
                classicGrabbed,
                detail,
                swapAB,
                swapXY,
                dualLeftSwapAB,
                dualLeftSwapXY,
                dualRightSwapAB,
                dualRightSwapXY,
                stickDeadzonePercent,
                screenOffDeepSleepMinutes,
                wakeScreenOnController,
                wakeControllerBeacon,
                new ArrayList<>(logs)
        ));
    }

    private void runOnMain(Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
        } else {
            mainHandler.post(action);
        }
    }

    private String modeLabel(BridgeMode currentMode) {
        return AppLocaleHelper.getString(
                this,
                currentMode == BridgeMode.DUAL
                        ? R.string.mode_dual_title
                        : R.string.mode_combined_title
        );
    }

    private String stageShortLabel(BridgeStage currentStage) {
        int resId = switch (currentStage) {
            case ACTIVE -> R.string.stage_short_active;
            case SHIZUKU_STOPPED -> R.string.stage_short_shizuku_stopped;
            case PERMISSION_REQUIRED -> R.string.stage_short_permission;
            case ERROR -> R.string.stage_short_error;
            default -> R.string.stage_short_init;
        };
        return AppLocaleHelper.getString(this, resId);
    }
}
