package dev.joycon2.bridge.ble;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelUuid;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.util.SparseArray;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import dev.joycon2.bridge.R;
import dev.joycon2.bridge.model.BridgeMode;
import dev.joycon2.bridge.uinput.ShizukuUinputService;
import dev.joycon2.bridge.util.AppLocaleHelper;

/**
 * Dual-controller BLE orchestrator for Nintendo Switch 2 native BLE ({@code ab7de9be-...}).
 *
 * <p>Discovers Switch 2 controllers via Nintendo Company ID {@code 0x0553}
 * ({@code 01 00 03 7E}), Switch 2 GATT service UUID, or saved MAC / device name, connects
 * Left & Right concurrently over {@code TRANSPORT_LE} with staggered HIGH priority and LE 2M PHY,
 * merges zero-allocation frames into {@code /dev/uinput}, manages screen-off sleep / BLE wake,
 * and routes haptic rumble back over BLE.
 */
@SuppressLint("MissingPermission")
public final class JoyCon2BleController implements JoyCon2GattSession.Listener {
    public interface Listener {
        void onBleStatusChanged(
                boolean leftConnected,
                boolean rightConnected,
                String leftStatus,
                String rightStatus,
                boolean scanning
        );

        void onBleLog(String message);

        void onPushState(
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
        );

        void onWakeDeviceRequested(String reason);
    }

    public static final int DEEP_SLEEP_IMMEDIATE = -1;
    public static final int DEEP_SLEEP_NEVER = 0;

    private static final String TAG = "JoyCon2BleCtrl";
    private static final String PREFS = "joycon2_ble_peers";
    private static final String KEY_LEFT_MAC = "left_mac";
    private static final String KEY_RIGHT_MAC = "right_mac";
    private static final ParcelUuid SWITCH2_SERVICE_PARCEL =
            new ParcelUuid(Switch2Protocol.NINTENDO_SERVICE_UUID);
    private static final long RETRY_COOLDOWN_MS = 2_500L;
    private static final long BONDED_FALLBACK_DELAY_MS = 3_500L;
    private static final long RESUME_SCAN_AFTER_CONNECT_MS = 700L;
    private static final long STATUS_TICK_MS = 900L;
    private static final long FAST_SCAN_BURST_MS = 20_000L;
    private static final long PEER_FAST_SCAN_EXTEND_MS = 12_000L;
    private static final long PEER_WAKE_BEACON_COOLDOWN_MS = 10_000L;
    private static final long WAKE_FALLBACK_PROBE_DELAY_MS = 4_200L;
    private static final long SCAN_REFRESH_INTERVAL_MS = 25 * 60_000L;
    private static final long DEEP_SLEEP_POST_DISCONNECT_GUARD_MS = 3_000L;
    private static final long SCREEN_OFF_WAKE_GRACE_MS = 1_500L;
    private static final long WAKE_BEACON_DURATION_MS = 1_600L;
    private static final long WAKE_BEACON_GAP_MS = 200L;
    private static final byte[] SWITCH2_MFG_PREFIX = new byte[]{0x01, 0x00, 0x03, 0x7E};
    private static final byte[] SWITCH2_MFG_MASK = new byte[]{
            (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF
    };

    private final Context appContext;
    private final Listener listener;
    private final HandlerThread controlThread;
    private final Handler controlHandler;
    private final Object stateLock = new Object();
    private final Map<String, Long> lastAttemptMs = new HashMap<>();
    private final Set<String> loggedAdMacs = new HashSet<>();

    private final Switch2Protocol.MutableInputFrame leftFrame =
            new Switch2Protocol.MutableInputFrame();
    private final Switch2Protocol.MutableInputFrame rightFrame =
            new Switch2Protocol.MutableInputFrame();
    private final Switch2Protocol.VirtualOutput combinedOut =
            new Switch2Protocol.VirtualOutput();
    private final Switch2Protocol.VirtualOutput leftOut =
            new Switch2Protocol.VirtualOutput();
    private final Switch2Protocol.VirtualOutput rightOut =
            new Switch2Protocol.VirtualOutput();

    private volatile boolean running;
    private volatile BridgeMode mode = BridgeMode.COMBINED;
    private volatile boolean swapAB;
    private volatile boolean swapXY;
    private volatile boolean dualLeftSwapAB;
    private volatile boolean dualLeftSwapXY;
    private volatile boolean dualRightSwapAB;
    private volatile boolean dualRightSwapXY;
    private volatile float stickDeadzone = 0.0f;
    private volatile boolean screenInteractive = true;
    private volatile int screenOffDeepSleepMinutes = 5;
    private volatile boolean wakeScreenOnController = true;
    private volatile boolean wakeControllerBeacon = true;
    private volatile boolean deepSleeping;
    private volatile long screenOffElapsedMs;
    private volatile long deepSleepEnteredMs;
    private volatile long lastWakeDeviceMs;

    private JoyCon2GattSession leftSession;
    private JoyCon2GattSession rightSession;
    private boolean leftConfirmed;
    private boolean rightConfirmed;
    private boolean scanning;
    private int activeScanMode = -1;
    private long fastScanUntilMs;
    private long scanStartedMs;
    private long lastPeerWakeBeaconMs;
    private BluetoothLeScanner activeScanner;
    private BluetoothLeAdvertiser activeAdvertiser;
    private boolean wakeAdvertising;
    private String savedLeftMac;
    private String savedRightMac;

    private final Runnable bondedFallbackTask = this::probeBondedAndSavedPeers;
    private final Runnable resumeScanTask = () -> {
        if (running && !bothReady()) {
            startScanForCurrentPowerState(false);
        }
    };
    private final Runnable downgradeFastScanTask = () -> {
        if (running && scanning && !bothReady() && activeScanMode == ScanSettings.SCAN_MODE_LOW_LATENCY) {
            int targetMode = screenInteractive
                    ? ScanSettings.SCAN_MODE_BALANCED
                    : ScanSettings.SCAN_MODE_LOW_POWER;
            restartScanWithMode(targetMode);
        }
    };
    private final Runnable deepSleepTimerTask = this::enterDeepSleepIfStillScreenOff;
    private final Runnable startStandbyScanTask = () -> {
        if (running && !screenInteractive && !bothReady()) {
            restartScanWithMode(ScanSettings.SCAN_MODE_LOW_POWER);
        }
    };
    private final Runnable statusTickTask = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            checkDeepSleepElapsed();
            refreshLongRunningScanIfNeeded();
            emitStatus();
            controlHandler.postDelayed(this, STATUS_TICK_MS);
        }
    };
    private final Runnable stopLeftRumbleTask = () -> sendSessionRumble(leftSession, 0, 0);
    private final Runnable stopRightRumbleTask = () -> sendSessionRumble(rightSession, 0, 0);
    private Runnable tuneStep1Task;
    private Runnable tuneStep2Task;
    private Runnable tuneStep3Task;
    private Runnable tuneStep4Task;
    private Runnable wakeBeaconStepTask;
    private Runnable wakeBeaconStopTask;

    public JoyCon2BleController(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
        controlThread = new HandlerThread("joycon2-ble-controller", Process.THREAD_PRIORITY_URGENT_DISPLAY);
        controlThread.start();
        controlHandler = new Handler(controlThread.getLooper());
        SharedPreferences prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        savedLeftMac = prefs.getString(KEY_LEFT_MAC, null);
        savedRightMac = prefs.getString(KEY_RIGHT_MAC, null);
    }

    public static boolean hasBlePermissions(Context context) {
        return context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                == PackageManager.PERMISSION_GRANTED
                && context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean hasAdvertisePermission(Context context) {
        return context.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE)
                == PackageManager.PERMISSION_GRANTED;
    }

    public void updatePowerPolicy(
            int screenOffDeepSleepMinutes,
            boolean wakeScreenOnController,
            boolean wakeControllerBeacon
    ) {
        controlHandler.post(() -> {
            this.screenOffDeepSleepMinutes = screenOffDeepSleepMinutes < 0
                    ? DEEP_SLEEP_IMMEDIATE
                    : Math.min(60, screenOffDeepSleepMinutes);
            this.wakeScreenOnController = wakeScreenOnController;
            this.wakeControllerBeacon = wakeControllerBeacon;
            if (!running || screenInteractive) {
                return;
            }
            controlHandler.removeCallbacks(deepSleepTimerTask);
            if (this.screenOffDeepSleepMinutes == DEEP_SLEEP_IMMEDIATE
                    && !deepSleeping
                    && anyConnectedOrConnecting()) {
                enterDeepSleepIfStillScreenOff();
            } else if (this.screenOffDeepSleepMinutes > 0 && !deepSleeping && anyConnectedOrConnecting()) {
                long timeoutMs = this.screenOffDeepSleepMinutes * 60_000L;
                long elapsed = screenOffElapsedMs > 0L
                        ? SystemClock.elapsedRealtime() - screenOffElapsedMs : 0L;
                long remaining = Math.max(0L, timeoutMs - elapsed);
                controlHandler.postDelayed(deepSleepTimerTask, remaining);
            }
        });
    }

    public void refreshStatusNow() {
        controlHandler.post(this::emitStatus);
    }

    public void setScreenInteractive(boolean interactive) {
        controlHandler.post(() -> {
            if (this.screenInteractive == interactive) {
                return;
            }
            this.screenInteractive = interactive;
            if (!running) {
                return;
            }
            if (!interactive) {
                onScreenTurnedOff();
            } else {
                onScreenTurnedOn();
            }
        });
    }

    public void triggerWakeBeaconsNow() {
        controlHandler.post(() -> {
            if (!running) {
                return;
            }
            triggerWakeControllerBeacons("manual");
        });
    }

    public void updateMapping(
            BridgeMode mode,
            boolean swapAB,
            boolean swapXY,
            boolean dualLeftSwapAB,
            boolean dualLeftSwapXY,
            boolean dualRightSwapAB,
            boolean dualRightSwapXY,
            int stickDeadzonePercent
    ) {
        boolean modeChanged;
        synchronized (stateLock) {
            BridgeMode targetMode = mode == null ? BridgeMode.COMBINED : mode;
            modeChanged = this.mode != targetMode;
            this.mode = targetMode;
            this.swapAB = swapAB;
            this.swapXY = swapXY;
            this.dualLeftSwapAB = dualLeftSwapAB;
            this.dualLeftSwapXY = dualLeftSwapXY;
            this.dualRightSwapAB = dualRightSwapAB;
            this.dualRightSwapXY = dualRightSwapXY;
            this.stickDeadzone = Math.max(0, Math.min(20, stickDeadzonePercent)) / 100.0f;
            if (running) {
                pushCurrentStateLocked(0);
            }
        }
        if (modeChanged && running) {
            controlHandler.post(this::syncPlayerLeds);
        }
    }

    public void start() {
        controlHandler.post(() -> {
            if (!hasBlePermissions(appContext)) {
                log("Waiting for Bluetooth scan/connect permissions");
                emitStatus();
                return;
            }
            BluetoothAdapter adapter = bluetoothAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                log("Bluetooth adapter is disabled");
                emitStatus();
                return;
            }
            if (running) {
                if (!bothReady()) {
                    startScanForCurrentPowerState(true);
                    controlHandler.removeCallbacks(bondedFallbackTask);
                    controlHandler.postDelayed(bondedFallbackTask, BONDED_FALLBACK_DELAY_MS);
                }
                emitStatus();
                return;
            }
            running = true;
            deepSleeping = false;
            lastAttemptMs.clear();
            loggedAdMacs.clear();
            log("Started Joy-Con 2 dual BLE engine");
            connectAlreadyConnectedGattPeers();
            startScanForCurrentPowerState(true);
            controlHandler.removeCallbacks(bondedFallbackTask);
            controlHandler.postDelayed(bondedFallbackTask, BONDED_FALLBACK_DELAY_MS);
            controlHandler.removeCallbacks(statusTickTask);
            controlHandler.postDelayed(statusTickTask, STATUS_TICK_MS);
            emitStatus();
        });
    }

    public void rescan() {
        controlHandler.post(() -> {
            if (!running) {
                start();
                return;
            }
            deepSleeping = false;
            lastAttemptMs.clear();
            loggedAdMacs.clear();
            connectAlreadyConnectedGattPeers();
            if (bothReady()) {
                log("Both controllers ready; re-negotiating staggered HIGH priority & LE 2M PHY");
                scheduleDualLinkTuning("manual-rescan");
            } else {
                stopScan();
                startScanForCurrentPowerState(true);
                if (wakeControllerBeacon) {
                    triggerWakeControllerBeacons("rescan");
                }
                controlHandler.removeCallbacks(bondedFallbackTask);
                controlHandler.postDelayed(bondedFallbackTask, WAKE_FALLBACK_PROBE_DELAY_MS);
            }
            emitStatus();
            syncPlayerLeds();
        });
    }

    public void handleRumble(int source, int strongMagnitude, int weakMagnitude, int durationMs) {
        if (!running) {
            return;
        }
        int rawLeft = magnitudeToPercent(strongMagnitude);
        int rawRight = magnitudeToPercent(weakMagnitude);
        int fallback = Math.max(rawLeft, rawRight);
        int leftPct = (rawLeft == 0 && rawRight > 0 && source == ShizukuUinputService.RUMBLE_SOURCE_LEFT)
                ? rawRight : rawLeft;
        int rightPct = (rawRight == 0 && rawLeft > 0 && source == ShizukuUinputService.RUMBLE_SOURCE_RIGHT)
                ? rawLeft : rawRight;
        int clampedDuration = durationMs <= 0 ? 180 : Math.max(40, Math.min(2_000, durationMs));

        controlHandler.post(() -> {
            if (!running) {
                return;
            }
            boolean targetLeft = source == ShizukuUinputService.RUMBLE_SOURCE_COMBINED
                    || source == ShizukuUinputService.RUMBLE_SOURCE_LEFT;
            boolean targetRight = source == ShizukuUinputService.RUMBLE_SOURCE_COMBINED
                    || source == ShizukuUinputService.RUMBLE_SOURCE_RIGHT;

            if (targetLeft && leftSession != null && leftSession.isReady()) {
                int pct = source == ShizukuUinputService.RUMBLE_SOURCE_COMBINED
                        ? (leftPct > 0 ? leftPct : fallback)
                        : fallback;
                controlHandler.removeCallbacks(stopLeftRumbleTask);
                sendSessionRumble(leftSession, pct, pct);
                if (pct > 0) {
                    controlHandler.postDelayed(stopLeftRumbleTask, clampedDuration);
                }
            }
            if (targetRight && rightSession != null && rightSession.isReady()) {
                int pct = source == ShizukuUinputService.RUMBLE_SOURCE_COMBINED
                        ? (rightPct > 0 ? rightPct : fallback)
                        : fallback;
                controlHandler.removeCallbacks(stopRightRumbleTask);
                sendSessionRumble(rightSession, pct, pct);
                if (pct > 0) {
                    controlHandler.postDelayed(stopRightRumbleTask, clampedDuration);
                }
            }
        });
    }

    public void stopRumble(int source) {
        handleRumble(source, 0, 0, 0);
    }

    public boolean testRumble() {
        if (!running) {
            return false;
        }
        synchronized (stateLock) {
            boolean any = (leftSession != null && leftSession.isReady())
                    || (rightSession != null && rightSession.isReady());
            if (!any) {
                return false;
            }
        }
        handleRumble(ShizukuUinputService.RUMBLE_SOURCE_COMBINED, 45_000, 45_000, 350);
        log("Sent BLE rumble test pulse (69%, 350 ms)");
        return true;
    }

    public void stopAndShutdown() {
        controlHandler.post(() -> {
            running = false;
            deepSleeping = false;
            controlHandler.removeCallbacksAndMessages(null);
            stopScan();
            stopWakeBeaconAdvertising();
            JoyCon2GattSession left;
            JoyCon2GattSession right;
            synchronized (stateLock) {
                left = leftSession;
                right = rightSession;
                leftSession = null;
                rightSession = null;
                leftConfirmed = false;
                rightConfirmed = false;
                leftFrame.reset();
                rightFrame.reset();
            }
            if (left != null) left.close();
            if (right != null) right.close();
            emitStatus();
            controlThread.quitSafely();
        });
    }

    @Override
    public void onSessionReady(JoyCon2GattSession session) {
        controlHandler.post(() -> {
            if (!running) {
                session.close();
                return;
            }
            synchronized (stateLock) {
                if (session == leftSession && leftConfirmed) {
                    rememberMac(KEY_LEFT_MAC, session.address());
                } else if (session == rightSession && rightConfirmed) {
                    rememberMac(KEY_RIGHT_MAC, session.address());
                }
            }
            if (bothReady()) {
                fastScanUntilMs = 0L;
                stopScan();
                stopWakeBeaconAdvertising();
                if (!screenInteractive) {
                    log("Both controllers connected while screen is off; entering LOW_POWER shallow sleep");
                    scheduleShallowSleepForConnected("screen-off-ready");
                } else {
                    log("Both controllers ready; stopping scan and negotiating HIGH priority & LE 2M PHY");
                    scheduleDualLinkTuning("both-ready");
                }
            } else {
                if (!screenInteractive) {
                    session.enterLowPowerSleep("screen-off-single");
                } else {
                    scheduleSingleLinkTuning(session, "single-ready");
                    long now = SystemClock.elapsedRealtime();
                    fastScanUntilMs = Math.max(fastScanUntilMs, now + PEER_FAST_SCAN_EXTEND_MS);
                    if (wakeControllerBeacon
                            && !wakeAdvertising
                            && (now - lastPeerWakeBeaconMs) >= PEER_WAKE_BEACON_COOLDOWN_MS) {
                        lastPeerWakeBeaconMs = now;
                        triggerWakeControllerBeacons("peer-ready");
                    }
                }
                controlHandler.removeCallbacks(resumeScanTask);
                controlHandler.postDelayed(resumeScanTask, 200L);
            }
            emitStatus();
            syncPlayerLeds();
        });
    }

    private void syncPlayerLeds() {
        boolean dual = mode == BridgeMode.DUAL;
        JoyCon2GattSession left;
        JoyCon2GattSession right;
        synchronized (stateLock) {
            left = leftSession;
            right = rightSession;
        }
        if (left != null) {
            left.setPlayerLed(Switch2Protocol.playerLedMaskFor(Switch2Protocol.SIDE_LEFT, dual));
        }
        if (right != null) {
            right.setPlayerLed(Switch2Protocol.playerLedMaskFor(Switch2Protocol.SIDE_RIGHT, dual));
        }
    }

    private void cancelLinkTuning() {
        if (tuneStep1Task != null) controlHandler.removeCallbacks(tuneStep1Task);
        if (tuneStep2Task != null) controlHandler.removeCallbacks(tuneStep2Task);
        if (tuneStep3Task != null) controlHandler.removeCallbacks(tuneStep3Task);
        if (tuneStep4Task != null) controlHandler.removeCallbacks(tuneStep4Task);
        tuneStep1Task = null;
        tuneStep2Task = null;
        tuneStep3Task = null;
        tuneStep4Task = null;
    }

    private void scheduleSingleLinkTuning(JoyCon2GattSession session, String reason) {
        cancelLinkTuning();
        if (session == null) {
            return;
        }
        tuneStep1Task = () -> {
            if (running && session.isReady()) {
                session.requestHighPriority(reason);
            }
        };
        tuneStep2Task = () -> {
            if (running && session.isReady()) {
                session.requestPreferred2mPhy(reason);
            }
        };
        controlHandler.postDelayed(tuneStep1Task, 350L);
        controlHandler.postDelayed(tuneStep2Task, 950L);
    }

    private void scheduleDualLinkTuning(String reason) {
        cancelLinkTuning();
        JoyCon2GattSession left;
        JoyCon2GattSession right;
        synchronized (stateLock) {
            left = leftSession;
            right = rightSession;
        }
        // Stagger parameter updates by 700 ms so Android's prevent_concurrent_conn_param_updates
        // never drops the second handle's request, then upgrade both ACLs to LE 2M PHY.
        tuneStep1Task = () -> {
            if (running && left != null && left.isReady()) {
                if ("manual-rescan".equals(reason) && left.isRateDegraded()) {
                    left.kickHighPriority(reason);
                } else {
                    left.requestHighPriority(reason);
                }
            }
        };
        tuneStep2Task = () -> {
            if (running && right != null && right.isReady()) {
                if ("manual-rescan".equals(reason) && right.isRateDegraded()) {
                    right.kickHighPriority(reason);
                } else {
                    right.requestHighPriority(reason);
                }
            }
        };
        tuneStep3Task = () -> {
            if (running && left != null && left.isReady()) {
                left.requestPreferred2mPhy(reason);
            }
        };
        tuneStep4Task = () -> {
            if (running && right != null && right.isReady()) {
                right.requestPreferred2mPhy(reason);
            }
        };
        controlHandler.postDelayed(tuneStep1Task, 450L);
        controlHandler.postDelayed(tuneStep2Task, 1_150L);
        controlHandler.postDelayed(tuneStep3Task, 1_750L);
        controlHandler.postDelayed(tuneStep4Task, 2_350L);
    }

    @Override
    public void onSideDetected(JoyCon2GattSession session, int detectedSide) {
        if (!running || detectedSide == 0) {
            return;
        }
        synchronized (stateLock) {
            applyConfirmedSideLocked(session, detectedSide);
        }
        controlHandler.post(this::emitStatus);
    }

    @Override
    public void onSwitch2InputFrame(
            JoyCon2GattSession session,
            Switch2Protocol.MutableInputFrame frame
    ) {
        if (!running) {
            return;
        }
        if (frame.buttons != 0L) {
            maybeWakeDeviceOnButtonPress("controller button press");
        }
        synchronized (stateLock) {
            int inferred = Switch2Protocol.inferSideFromFrame(frame);
            int side = resolveSessionSideLocked(session, inferred);
            if (side == Switch2Protocol.SIDE_LEFT) {
                leftFrame.copyFrom(frame);
            } else if (side == Switch2Protocol.SIDE_RIGHT) {
                rightFrame.copyFrom(frame);
            } else {
                return;
            }
            pushCurrentStateLocked(side);
        }
    }

    @Override
    public void onSessionClosed(JoyCon2GattSession session, String reason) {
        controlHandler.post(() -> {
            synchronized (stateLock) {
                boolean cleared = false;
                if (leftSession == session) {
                    leftSession = null;
                    leftConfirmed = false;
                    leftFrame.reset();
                    cleared = true;
                } else if (rightSession == session) {
                    rightSession = null;
                    rightConfirmed = false;
                    rightFrame.reset();
                    cleared = true;
                }
                if (cleared && running) {
                    pushCurrentStateLocked(0);
                }
            }
            emitStatus();
            if (running && !bothReady()) {
                controlHandler.removeCallbacks(resumeScanTask);
                controlHandler.postDelayed(resumeScanTask, 700L);
            }
        });
    }

    @Override
    public void onSessionLog(String message) {
        listener.onBleLog(message);
    }

    private int resolveSessionSideLocked(JoyCon2GattSession session, int inferredSide) {
        if (session == leftSession) {
            if (!leftConfirmed && inferredSide != 0) {
                return applyConfirmedSideLocked(session, inferredSide);
            }
            return Switch2Protocol.SIDE_LEFT;
        }
        if (session == rightSession) {
            if (!rightConfirmed && inferredSide != 0) {
                return applyConfirmedSideLocked(session, inferredSide);
            }
            return Switch2Protocol.SIDE_RIGHT;
        }
        return 0;
    }

    private int applyConfirmedSideLocked(JoyCon2GattSession session, int detectedSide) {
        if (session == leftSession) {
            if (detectedSide == Switch2Protocol.SIDE_LEFT) {
                leftConfirmed = true;
                session.setSide(Switch2Protocol.SIDE_LEFT);
                session.setPlayerLed(Switch2Protocol.playerLedMaskFor(
                        Switch2Protocol.SIDE_LEFT, mode == BridgeMode.DUAL));
                rememberMac(KEY_LEFT_MAC, session.address());
                return Switch2Protocol.SIDE_LEFT;
            }
            if (detectedSide == Switch2Protocol.SIDE_RIGHT && rightSession == null) {
                rightSession = session;
                rightConfirmed = true;
                leftSession = null;
                leftConfirmed = false;
                leftFrame.reset();
                session.setSide(Switch2Protocol.SIDE_RIGHT);
                session.setPlayerLed(Switch2Protocol.playerLedMaskFor(
                        Switch2Protocol.SIDE_RIGHT, mode == BridgeMode.DUAL));
                rememberMac(KEY_RIGHT_MAC, session.address());
                return Switch2Protocol.SIDE_RIGHT;
            }
            return Switch2Protocol.SIDE_LEFT;
        }
        if (session == rightSession) {
            if (detectedSide == Switch2Protocol.SIDE_RIGHT) {
                rightConfirmed = true;
                session.setSide(Switch2Protocol.SIDE_RIGHT);
                session.setPlayerLed(Switch2Protocol.playerLedMaskFor(
                        Switch2Protocol.SIDE_RIGHT, mode == BridgeMode.DUAL));
                rememberMac(KEY_RIGHT_MAC, session.address());
                return Switch2Protocol.SIDE_RIGHT;
            }
            if (detectedSide == Switch2Protocol.SIDE_LEFT && leftSession == null) {
                leftSession = session;
                leftConfirmed = true;
                rightSession = null;
                rightConfirmed = false;
                rightFrame.reset();
                session.setSide(Switch2Protocol.SIDE_LEFT);
                session.setPlayerLed(Switch2Protocol.playerLedMaskFor(
                        Switch2Protocol.SIDE_LEFT, mode == BridgeMode.DUAL));
                rememberMac(KEY_LEFT_MAC, session.address());
                return Switch2Protocol.SIDE_LEFT;
            }
            return Switch2Protocol.SIDE_RIGHT;
        }
        return 0;
    }

    private void pushCurrentStateLocked(int changedSide) {
        boolean hasLeft = leftSession != null && leftSession.isReady();
        boolean hasRight = rightSession != null && rightSession.isReady();
        float dz = stickDeadzone;

        if (mode == BridgeMode.COMBINED) {
            Switch2Protocol.mapCombined(
                    leftFrame, hasLeft,
                    rightFrame, hasRight,
                    swapAB, swapXY, dz, combinedOut
            );
            pushOutput(ShizukuUinputService.SLOT_COMBINED, combinedOut);
            return;
        }

        if (changedSide == 0 || changedSide == Switch2Protocol.SIDE_LEFT) {
            Switch2Protocol.mapSidewaysLeft(
                    hasLeft ? leftFrame : null, dualLeftSwapAB, dualLeftSwapXY, dz, leftOut
            );
            pushOutput(ShizukuUinputService.SLOT_DUAL_LEFT, leftOut);
        }
        if (changedSide == 0 || changedSide == Switch2Protocol.SIDE_RIGHT) {
            Switch2Protocol.mapSidewaysRight(
                    hasRight ? rightFrame : null, dualRightSwapAB, dualRightSwapXY, dz, rightOut
            );
            pushOutput(ShizukuUinputService.SLOT_DUAL_RIGHT, rightOut);
        }
    }

    private void pushOutput(int slot, Switch2Protocol.VirtualOutput out) {
        listener.onPushState(
                slot,
                out.buttons,
                out.hatX,
                out.hatY,
                out.lx,
                out.ly,
                out.rx,
                out.ry,
                out.brake,
                out.gas
        );
    }

    private void connectAlreadyConnectedGattPeers() {
        BluetoothManager manager = bluetoothManager();
        if (manager == null) {
            return;
        }
        try {
            List<BluetoothDevice> connected = manager.getConnectedDevices(BluetoothProfile.GATT);
            if (connected == null) {
                return;
            }
            for (BluetoothDevice device : connected) {
                if (device == null) continue;
                String name = safeDeviceName(device);
                if (isCandidate(name, device.getAddress())) {
                    tryAttach(device, name, 0);
                }
            }
        } catch (RuntimeException ignored) {
        }
    }

    private void probeBondedAndSavedPeers() {
        if (!running || !screenInteractive || deepSleeping || bothConnectedOrConnecting()) {
            return;
        }
        BluetoothAdapter adapter = bluetoothAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            return;
        }
        long delayMs = 0L;
        if (leftSession == null && savedLeftMac != null) {
            scheduleDirectProbe(adapter, savedLeftMac, Switch2Protocol.SIDE_LEFT, delayMs);
            delayMs += 1_500L;
        }
        if (rightSession == null && savedRightMac != null) {
            scheduleDirectProbe(adapter, savedRightMac, Switch2Protocol.SIDE_RIGHT, delayMs);
            delayMs += 1_500L;
        }
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice device : bonded) {
                    if (device == null || isTracked(device.getAddress())) continue;
                    String name = safeDeviceName(device);
                    if (!isCandidate(name, device.getAddress())) continue;
                    int side = Switch2Protocol.inferSideFromName(name);
                    if ((side == Switch2Protocol.SIDE_LEFT && leftSession != null)
                            || (side == Switch2Protocol.SIDE_RIGHT && rightSession != null)) {
                        continue;
                    }
                    String addr = device.getAddress();
                    long scheduled = delayMs;
                    delayMs += 1_500L;
                    controlHandler.postDelayed(() -> {
                        if (running && !isTracked(addr)) {
                            tryAttach(device, name, side);
                        }
                    }, scheduled);
                }
            }
        } catch (RuntimeException ignored) {
        }
    }

    private void scheduleDirectProbe(
            BluetoothAdapter adapter,
            String address,
            int side,
            long delayMs
    ) {
        controlHandler.postDelayed(() -> {
            if (!running || isTracked(address)) return;
            if (side == Switch2Protocol.SIDE_LEFT && leftSession != null) return;
            if (side == Switch2Protocol.SIDE_RIGHT && rightSession != null) return;
            try {
                BluetoothDevice device = adapter.getRemoteDevice(address);
                tryAttach(device, safeDeviceName(device), side);
            } catch (RuntimeException ignored) {
            }
        }, delayMs);
    }

    private void onScreenTurnedOff() {
        screenOffElapsedMs = SystemClock.elapsedRealtime();
        fastScanUntilMs = 0L;
        cancelLinkTuning();
        stopWakeBeaconAdvertising();
        controlHandler.removeCallbacks(bondedFallbackTask);
        controlHandler.removeCallbacks(downgradeFastScanTask);
        controlHandler.removeCallbacks(deepSleepTimerTask);
        controlHandler.removeCallbacks(startStandbyScanTask);

        if (screenOffDeepSleepMinutes == DEEP_SLEEP_IMMEDIATE) {
            if (anyConnectedOrConnecting()) {
                enterDeepSleepIfStillScreenOff();
            } else {
                deepSleeping = true;
                deepSleepEnteredMs = screenOffElapsedMs;
                restartScanWithMode(ScanSettings.SCAN_MODE_LOW_POWER);
                emitStatus();
            }
            return;
        }

        if (anyConnectedOrConnecting()) {
            log("Screen off: switching links to LOW_POWER shallow sleep (instant 67 Hz resume)");
            scheduleShallowSleepForConnected("screen-off");
            if (screenOffDeepSleepMinutes > 0) {
                long timeoutMs = screenOffDeepSleepMinutes * 60_000L;
                controlHandler.postDelayed(deepSleepTimerTask, timeoutMs);
            }
        }
        if (!bothReady()) {
            // Hardware-offloaded filtered LOW_POWER scan stays alive while screen is OFF.
            restartScanWithMode(ScanSettings.SCAN_MODE_LOW_POWER);
        }
        emitStatus();
    }

    private void onScreenTurnedOn() {
        boolean wasDeep = deepSleeping;
        screenOffElapsedMs = 0L;
        deepSleepEnteredMs = 0L;
        deepSleeping = false;
        controlHandler.removeCallbacks(deepSleepTimerTask);
        controlHandler.removeCallbacks(startStandbyScanTask);
        cancelLinkTuning();

        JoyCon2GattSession left;
        JoyCon2GattSession right;
        synchronized (stateLock) {
            left = leftSession;
            right = rightSession;
        }
        boolean anyReady = false;
        if (left != null) {
            left.exitLowPowerSleep();
            anyReady |= left.isReady();
        }
        if (right != null) {
            right.exitLowPowerSleep();
            anyReady |= right.isReady();
        }

        if (bothReady()) {
            log("Screen on: restoring HIGH priority & LE 2M PHY on both controllers");
            scheduleWakeFastRestore(left, right);
        } else {
            if (anyReady) {
                log("Screen on: restoring active controller and scanning for missing side");
                scheduleWakeFastRestore(left, right);
            } else if (wasDeep) {
                log("Screen on: exiting deep-sleep standby and reconnecting");
            }
            startScanForCurrentPowerState(true);
            if (wakeControllerBeacon) {
                triggerWakeControllerBeacons("screen-on");
            }
            controlHandler.removeCallbacks(bondedFallbackTask);
            controlHandler.postDelayed(bondedFallbackTask, WAKE_FALLBACK_PROBE_DELAY_MS);
        }
        emitStatus();
    }

    private void scheduleShallowSleepForConnected(String reason) {
        cancelLinkTuning();
        JoyCon2GattSession left;
        JoyCon2GattSession right;
        synchronized (stateLock) {
            left = leftSession;
            right = rightSession;
        }
        tuneStep1Task = () -> {
            if (running && !screenInteractive && left != null && left.isReady()) {
                left.enterLowPowerSleep(reason);
            }
        };
        tuneStep2Task = () -> {
            if (running && !screenInteractive && right != null && right.isReady()) {
                right.enterLowPowerSleep(reason);
            }
        };
        controlHandler.postDelayed(tuneStep1Task, 120L);
        controlHandler.postDelayed(tuneStep2Task, 620L);
    }

    private void scheduleWakeFastRestore(JoyCon2GattSession left, JoyCon2GattSession right) {
        cancelLinkTuning();
        tuneStep1Task = () -> {
            if (running && screenInteractive && left != null && left.isReady()) {
                left.requestHighPriority("screen-on");
            }
        };
        tuneStep2Task = () -> {
            if (running && screenInteractive && right != null && right.isReady()) {
                right.requestHighPriority("screen-on");
            }
        };
        tuneStep3Task = () -> {
            if (running && screenInteractive && left != null && left.isReady() && !left.is2mPhyActive()) {
                left.requestPreferred2mPhy("screen-on");
            }
        };
        tuneStep4Task = () -> {
            if (running && screenInteractive && right != null && right.isReady() && !right.is2mPhyActive()) {
                right.requestPreferred2mPhy("screen-on");
            }
        };
        controlHandler.postDelayed(tuneStep1Task, 100L);
        controlHandler.postDelayed(tuneStep2Task, 700L);
        controlHandler.postDelayed(tuneStep3Task, 1_300L);
        controlHandler.postDelayed(tuneStep4Task, 1_900L);
    }

    private void checkDeepSleepElapsed() {
        if (screenInteractive || deepSleeping || screenOffDeepSleepMinutes <= 0 || screenOffElapsedMs <= 0L) {
            return;
        }
        if (!anyConnectedOrConnecting()) {
            return;
        }
        long timeoutMs = screenOffDeepSleepMinutes * 60_000L;
        if (SystemClock.elapsedRealtime() - screenOffElapsedMs >= timeoutMs) {
            enterDeepSleepIfStillScreenOff();
        }
    }

    private void enterDeepSleepIfStillScreenOff() {
        if (!running || screenInteractive || deepSleeping
                || screenOffDeepSleepMinutes == DEEP_SLEEP_NEVER) {
            return;
        }
        controlHandler.removeCallbacks(deepSleepTimerTask);
        controlHandler.removeCallbacks(startStandbyScanTask);
        cancelLinkTuning();
        stopWakeBeaconAdvertising();
        stopScan();
        deepSleeping = true;
        deepSleepEnteredMs = SystemClock.elapsedRealtime();

        JoyCon2GattSession left;
        JoyCon2GattSession right;
        synchronized (stateLock) {
            left = leftSession;
            right = rightSession;
            leftSession = null;
            rightSession = null;
            leftConfirmed = false;
            rightConfirmed = false;
            leftFrame.reset();
            rightFrame.reset();
            pushCurrentStateLocked(0);
        }
        if (left != null) left.close();
        if (right != null) right.close();
        if (screenOffDeepSleepMinutes == DEEP_SLEEP_IMMEDIATE) {
            log("Screen off (immediate): disconnected controllers and entering LOW_POWER standby");
        } else {
            log("Screen-off timeout (" + screenOffDeepSleepMinutes
                    + " min): disconnected controllers and entered hardware-filtered LOW_POWER standby");
        }
        // Delay standby scan briefly so trailing disconnect packets cannot bounce the screen back on.
        controlHandler.postDelayed(startStandbyScanTask, DEEP_SLEEP_POST_DISCONNECT_GUARD_MS);
        emitStatus();
    }

    private void maybeWakeDeviceOnButtonPress(String reason) {
        if (screenInteractive || !wakeScreenOnController) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (screenOffElapsedMs > 0L && (now - screenOffElapsedMs) < SCREEN_OFF_WAKE_GRACE_MS) {
            return;
        }
        if (now - lastWakeDeviceMs < 2_500L) {
            return;
        }
        lastWakeDeviceMs = now;
        listener.onWakeDeviceRequested(reason);
    }

    private void triggerWakeControllerBeacons(String reason) {
        if (!running || !wakeControllerBeacon || bothReady()) {
            return;
        }
        if (!hasAdvertisePermission(appContext)) {
            Log.i(TAG, "BLUETOOTH_ADVERTISE not granted; skipping Switch 2 wake beacon");
            return;
        }
        BluetoothAdapter adapter = bluetoothAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            return;
        }
        BluetoothLeAdvertiser advertiser = adapter.getBluetoothLeAdvertiser();
        if (advertiser == null) {
            Log.i(TAG, "BLE advertising unsupported on this device; skipping wake beacon");
            return;
        }
        List<String> targets = new ArrayList<>(2);
        synchronized (stateLock) {
            if (leftSession == null && savedLeftMac != null) {
                targets.add(savedLeftMac);
            }
            if (rightSession == null && savedRightMac != null) {
                targets.add(savedRightMac);
            }
        }
        if (targets.isEmpty()) {
            return;
        }
        stopWakeBeaconAdvertising();
        log("Broadcasting Switch 2 wake beacon [" + reason + "] (" + targets.size() + " offline)");
        broadcastWakeBeaconAt(advertiser, targets, 0);
    }

    private void broadcastWakeBeaconAt(
            BluetoothLeAdvertiser advertiser,
            List<String> targets,
            int index
    ) {
        if (!running || bothReady() || index >= targets.size()) {
            stopWakeBeaconAdvertising();
            return;
        }
        String mac = targets.get(index);
        byte[] payload = Switch2Protocol.buildWakeControllerManufacturerData(mac);
        if (payload == null) {
            broadcastWakeBeaconAt(advertiser, targets, index + 1);
            return;
        }
        AdvertiseSettings settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(false)
                .setTimeout((int) WAKE_BEACON_DURATION_MS)
                .build();
        AdvertiseData data = new AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .addManufacturerData(Switch2Protocol.NINTENDO_COMPANY_ID, payload)
                .build();
        try {
            activeAdvertiser = advertiser;
            wakeAdvertising = true;
            Log.i(TAG, "Broadcasting Switch 2 wake beacon -> " + mac
                    + " mfg=" + Switch2Protocol.toHex(payload, 12));
            advertiser.startAdvertising(settings, data, wakeAdvertiseCallback);
        } catch (RuntimeException error) {
            wakeAdvertising = false;
            Log.w(TAG, "Wake beacon advertising exception: " + error.getMessage());
            return;
        }
        wakeBeaconStopTask = () -> {
            stopWakeBeaconOnly();
            if (running && !bothReady() && index + 1 < targets.size()) {
                wakeBeaconStepTask = () -> broadcastWakeBeaconAt(advertiser, targets, index + 1);
                controlHandler.postDelayed(wakeBeaconStepTask, WAKE_BEACON_GAP_MS);
            }
        };
        controlHandler.postDelayed(wakeBeaconStopTask, WAKE_BEACON_DURATION_MS);
    }

    private void stopWakeBeaconAdvertising() {
        if (wakeBeaconStepTask != null) {
            controlHandler.removeCallbacks(wakeBeaconStepTask);
            wakeBeaconStepTask = null;
        }
        if (wakeBeaconStopTask != null) {
            controlHandler.removeCallbacks(wakeBeaconStopTask);
            wakeBeaconStopTask = null;
        }
        stopWakeBeaconOnly();
    }

    private void stopWakeBeaconOnly() {
        if (!wakeAdvertising) {
            return;
        }
        wakeAdvertising = false;
        BluetoothLeAdvertiser advertiser = activeAdvertiser;
        activeAdvertiser = null;
        if (advertiser != null) {
            try {
                advertiser.stopAdvertising(wakeAdvertiseCallback);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private final AdvertiseCallback wakeAdvertiseCallback = new AdvertiseCallback() {
        @Override
        public void onStartSuccess(AdvertiseSettings settingsInEffect) {
            Log.i(TAG, "Switch 2 wake beacon active (mode=" + settingsInEffect.getMode() + ")");
        }

        @Override
        public void onStartFailure(int errorCode) {
            Log.w(TAG, "Switch 2 wake beacon failed code=" + errorCode);
            wakeAdvertising = false;
        }
    };

    private List<ScanFilter> buildWakeScanFilters() {
        List<ScanFilter> filters = new ArrayList<>(4);
        if (savedLeftMac != null && BluetoothAdapter.checkBluetoothAddress(savedLeftMac)) {
            filters.add(new ScanFilter.Builder().setDeviceAddress(savedLeftMac).build());
        }
        if (savedRightMac != null && BluetoothAdapter.checkBluetoothAddress(savedRightMac)) {
            filters.add(new ScanFilter.Builder().setDeviceAddress(savedRightMac).build());
        }
        filters.add(new ScanFilter.Builder()
                .setManufacturerData(
                        Switch2Protocol.NINTENDO_COMPANY_ID,
                        SWITCH2_MFG_PREFIX,
                        SWITCH2_MFG_MASK
                )
                .build());
        filters.add(new ScanFilter.Builder()
                .setServiceUuid(SWITCH2_SERVICE_PARCEL)
                .build());
        return filters;
    }

    private void refreshLongRunningScanIfNeeded() {
        if (!scanning || bothReady() || scanStartedMs <= 0L) {
            return;
        }
        if ((SystemClock.elapsedRealtime() - scanStartedMs) >= SCAN_REFRESH_INTERVAL_MS) {
            Log.i(TAG, "Refreshing BLE scan before Android 30-min scan timeout");
            stopScan();
            startScanForCurrentPowerState(false);
        }
    }

    private void startScanForCurrentPowerState(boolean fastBurst) {
        if (!screenInteractive) {
            fastScanUntilMs = 0L;
            restartScanWithMode(ScanSettings.SCAN_MODE_LOW_POWER);
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (fastBurst) {
            fastScanUntilMs = Math.max(fastScanUntilMs, now + FAST_SCAN_BURST_MS);
        }
        int desiredMode = now < fastScanUntilMs
                ? ScanSettings.SCAN_MODE_LOW_LATENCY
                : ScanSettings.SCAN_MODE_BALANCED;
        restartScanWithMode(desiredMode);
    }

    private void restartScanWithMode(int scanMode) {
        if (!running || bothReady()) {
            return;
        }
        if (scanning && activeScanMode == scanMode) {
            if (scanMode == ScanSettings.SCAN_MODE_LOW_LATENCY) {
                long remaining = Math.max(500L, fastScanUntilMs - SystemClock.elapsedRealtime());
                controlHandler.removeCallbacks(downgradeFastScanTask);
                controlHandler.postDelayed(downgradeFastScanTask, Math.min(FAST_SCAN_BURST_MS, remaining));
            }
            return;
        }
        stopScan();
        BluetoothAdapter adapter = bluetoothAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            return;
        }
        BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) {
            return;
        }
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(scanMode)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .build();
        // Always pass hardware-offloadable ScanFilters so Android keeps listening
        // even when screen is OFF with minimal radio power draw.
        List<ScanFilter> filters = buildWakeScanFilters();
        try {
            scanner.startScan(filters, settings, scanCallback);
            activeScanner = scanner;
            activeScanMode = scanMode;
            scanStartedMs = SystemClock.elapsedRealtime();
            scanning = true;
            if (scanMode == ScanSettings.SCAN_MODE_LOW_LATENCY) {
                long remaining = Math.max(500L, fastScanUntilMs - scanStartedMs);
                controlHandler.removeCallbacks(downgradeFastScanTask);
                controlHandler.postDelayed(downgradeFastScanTask, Math.min(FAST_SCAN_BURST_MS, remaining));
            }
            Log.i(TAG, "Started hardware-filtered BLE scan mode=" + scanMode
                    + " filters=" + filters.size());
            emitStatus();
        } catch (RuntimeException error) {
            log("Failed to start BLE scan: " + error.getMessage());
        }
    }

    private void stopScan() {
        controlHandler.removeCallbacks(downgradeFastScanTask);
        if (!scanning) {
            return;
        }
        scanning = false;
        activeScanMode = -1;
        scanStartedMs = 0L;
        BluetoothLeScanner scanner = activeScanner;
        activeScanner = null;
        if (scanner != null) {
            try {
                scanner.stopScan(scanCallback);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            handleScanResult(result);
        }

        @Override
        public void onBatchScanResults(List<ScanResult> results) {
            if (results == null) return;
            for (ScanResult result : results) {
                handleScanResult(result);
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            controlHandler.post(() -> {
                scanning = false;
                activeScanner = null;
                log("BLE scan failed code=" + errorCode);
            });
        }
    };

    private void handleScanResult(ScanResult result) {
        if (!running || result == null || result.getDevice() == null) {
            return;
        }
        BluetoothDevice device = result.getDevice();
        ScanRecord record = result.getScanRecord();
        List<ParcelUuid> uuids = record == null ? null : record.getServiceUuids();
        boolean hasSwitch2Service = uuids != null && uuids.contains(SWITCH2_SERVICE_PARCEL);

        byte[] nintendoMfg = findNintendoManufacturerData(record);
        boolean hasSwitch2Mfg = Switch2Protocol.looksLikeSwitch2ManufacturerData(nintendoMfg);

        String advName = record == null || record.getDeviceName() == null
                ? "" : record.getDeviceName();
        String name = !advName.isEmpty() ? advName : safeDeviceName(device);
        boolean nameMatch = Switch2Protocol.isSwitch2Name(name)
                || isCandidate(name, device.getAddress());

        if (!hasSwitch2Service && !hasSwitch2Mfg && !nameMatch) {
            return;
        }

        int advSide = Switch2Protocol.sideFromManufacturerData(nintendoMfg);
        if (advSide == 0) {
            advSide = Switch2Protocol.inferSideFromName(name);
        }
        String displayName = !name.isEmpty()
                ? name
                : (advSide == Switch2Protocol.SIDE_LEFT
                        ? "Joy-Con 2 (L)"
                        : (advSide == Switch2Protocol.SIDE_RIGHT
                                ? "Joy-Con 2 (R)"
                                : "Switch 2 BLE"));

        String addr = device.getAddress();
        int finalAdvSide = advSide;
        boolean isWakeAd = Switch2Protocol.isWakeConsoleAdvertisement(nintendoMfg);
        controlHandler.post(() -> {
            if (!running) return;
            if (addr != null && loggedAdMacs.add(addr)) {
                String mfgHex = nintendoMfg == null ? "-" : Switch2Protocol.toHex(nintendoMfg, 16);
                Log.i(TAG, "Discovered BLE candidate: name=" + displayName
                        + " mac=" + addr
                        + " rssi=" + result.getRssi()
                        + " s2Svc=" + hasSwitch2Service
                        + " s2Mfg=" + hasSwitch2Mfg + "(" + mfgHex + ")"
                        + " wake=" + isWakeAd
                        + " side=" + finalAdvSide);
            }
            if (!screenInteractive && deepSleeping && deepSleepEnteredMs > 0L
                    && (SystemClock.elapsedRealtime() - deepSleepEnteredMs)
                    < DEEP_SLEEP_POST_DISCONNECT_GUARD_MS) {
                return;
            }
            if (!screenInteractive && wakeScreenOnController && !isTracked(addr)) {
                long now = SystemClock.elapsedRealtime();
                if (now - lastWakeDeviceMs >= 2_500L) {
                    lastWakeDeviceMs = now;
                    deepSleeping = false;
                    log("Captured controller ad while screen off (" + displayName + "); waking device");
                    listener.onWakeDeviceRequested(isWakeAd ? "BLE wake-console ad" : "BLE reconnect ad");
                }
            }
            tryAttach(device, displayName, finalAdvSide);
        });
    }

    private static byte[] findNintendoManufacturerData(ScanRecord record) {
        if (record == null) {
            return null;
        }
        byte[] official = record.getManufacturerSpecificData(Switch2Protocol.NINTENDO_COMPANY_ID);
        if (Switch2Protocol.looksLikeSwitch2ManufacturerData(official)) {
            return official;
        }
        SparseArray<byte[]> all = record.getManufacturerSpecificData();
        if (all != null) {
            for (int i = 0; i < all.size(); i++) {
                byte[] value = all.valueAt(i);
                if (Switch2Protocol.looksLikeSwitch2ManufacturerData(value)) {
                    return value;
                }
            }
        }
        return official;
    }

    private void tryAttach(BluetoothDevice device, String name, int advSide) {
        if (!running || device == null) {
            return;
        }
        String addr = device.getAddress();
        if (addr == null || isTracked(addr)) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        Long last = lastAttemptMs.get(addr);
        if (last != null && (now - last) < RETRY_COOLDOWN_MS) {
            return;
        }

        int side = advSide != 0 ? advSide : resolveInitialSide(addr, name);
        boolean confirmed = side != 0;
        JoyCon2GattSession session;
        synchronized (stateLock) {
            if (side == Switch2Protocol.SIDE_LEFT) {
                if (leftSession != null) return;
                session = new JoyCon2GattSession(
                        appContext, device, side, name, controlHandler, this);
                leftSession = session;
                leftConfirmed = confirmed;
            } else if (side == Switch2Protocol.SIDE_RIGHT) {
                if (rightSession != null) return;
                session = new JoyCon2GattSession(
                        appContext, device, side, name, controlHandler, this);
                rightSession = session;
                rightConfirmed = confirmed;
            } else if (leftSession == null) {
                session = new JoyCon2GattSession(
                        appContext, device, Switch2Protocol.SIDE_LEFT, name, controlHandler, this);
                leftSession = session;
                leftConfirmed = false;
            } else if (rightSession == null) {
                session = new JoyCon2GattSession(
                        appContext, device, Switch2Protocol.SIDE_RIGHT, name, controlHandler, this);
                rightSession = session;
                rightConfirmed = false;
            } else {
                return;
            }
        }
        session.setPlayerLed(Switch2Protocol.playerLedMaskFor(
                session.side(), mode == BridgeMode.DUAL));
        lastAttemptMs.put(addr, now);
        // Pause scan briefly during connectGatt so the LE initiator does not collide with scanning.
        boolean wasScanning = scanning;
        if (wasScanning) {
            stopScan();
        }
        session.connect();
        if (wasScanning && !bothReady()) {
            controlHandler.removeCallbacks(resumeScanTask);
            controlHandler.postDelayed(resumeScanTask, RESUME_SCAN_AFTER_CONNECT_MS);
        }
        emitStatus();
    }

    private int resolveInitialSide(String address, String name) {
        if (address.equalsIgnoreCase(savedLeftMac)) return Switch2Protocol.SIDE_LEFT;
        if (address.equalsIgnoreCase(savedRightMac)) return Switch2Protocol.SIDE_RIGHT;
        int byName = Switch2Protocol.inferSideFromName(name);
        if (byName != 0) return byName;
        BluetoothAdapter adapter = bluetoothAdapter();
        if (adapter != null) {
            try {
                Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                if (bonded != null) {
                    for (BluetoothDevice peer : bonded) {
                        if (peer != null && address.equalsIgnoreCase(peer.getAddress())) {
                            int bondedSide = Switch2Protocol.inferSideFromName(safeDeviceName(peer));
                            if (bondedSide != 0) return bondedSide;
                        }
                    }
                }
            } catch (RuntimeException ignored) {
            }
        }
        return 0;
    }

    private boolean isCandidate(String name, String address) {
        if (address != null
                && (address.equalsIgnoreCase(savedLeftMac)
                || address.equalsIgnoreCase(savedRightMac))) {
            return true;
        }
        if (name == null || name.isEmpty()) return false;
        if (Switch2Protocol.isSwitch2Name(name)) return true;
        String lower = name.toLowerCase(Locale.US);
        return lower.contains("joy-con")
                || lower.contains("joycon")
                || lower.contains("joy con")
                || lower.contains("pro controller");
    }

    private boolean isTracked(String address) {
        if (address == null) return false;
        synchronized (stateLock) {
            return (leftSession != null && address.equalsIgnoreCase(leftSession.address()))
                    || (rightSession != null && address.equalsIgnoreCase(rightSession.address()));
        }
    }

    private boolean bothReady() {
        synchronized (stateLock) {
            return leftSession != null && leftSession.isReady()
                    && rightSession != null && rightSession.isReady();
        }
    }

    private boolean bothConnectedOrConnecting() {
        synchronized (stateLock) {
            return leftSession != null && rightSession != null;
        }
    }

    private boolean anyConnectedOrConnecting() {
        synchronized (stateLock) {
            return leftSession != null || rightSession != null;
        }
    }

    private void rememberMac(String key, String mac) {
        if (mac == null || mac.isEmpty()) return;
        if (KEY_LEFT_MAC.equals(key)) {
            if (mac.equalsIgnoreCase(savedLeftMac)) return;
            savedLeftMac = mac;
        } else {
            if (mac.equalsIgnoreCase(savedRightMac)) return;
            savedRightMac = mac;
        }
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(key, mac)
                .apply();
    }

    private void sendSessionRumble(JoyCon2GattSession session, int leftPct, int rightPct) {
        if (session != null && session.isReady()) {
            session.sendVibrate(leftPct, rightPct);
        }
    }

    private static int magnitudeToPercent(int magnitude) {
        if (magnitude <= 0) return 0;
        int clamped = Math.min(65_535, magnitude);
        return Math.max(15, Math.min(100, Math.round(clamped * 100f / 65_535f)));
    }

    private void emitStatus() {
        boolean leftOk;
        boolean rightOk;
        String leftText;
        String rightText;
        String fallbackText = AppLocaleHelper.getString(
                appContext,
                scanning ? R.string.metrics_scanning : R.string.metrics_disconnected
        );
        synchronized (stateLock) {
            leftOk = leftSession != null && leftSession.isReady();
            rightOk = rightSession != null && rightSession.isReady();
            leftText = leftSession == null ? fallbackText : leftSession.metricsText();
            rightText = rightSession == null ? fallbackText : rightSession.metricsText();
        }
        listener.onBleStatusChanged(leftOk, rightOk, leftText, rightText, scanning);
    }

    private BluetoothManager bluetoothManager() {
        return appContext.getSystemService(BluetoothManager.class);
    }

    private BluetoothAdapter bluetoothAdapter() {
        BluetoothManager manager = bluetoothManager();
        return manager == null ? null : manager.getAdapter();
    }

    private static String safeDeviceName(BluetoothDevice device) {
        try {
            String name = device.getName();
            return name == null ? "" : name;
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    private void log(String message) {
        Log.i(TAG, message);
        listener.onBleLog(message);
    }
}
