package dev.joycon2.bridge.ble;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.joycon2.bridge.R;
import dev.joycon2.bridge.util.AppLocaleHelper;

/**
 * Native BLE GATT session for Nintendo Switch 2 controllers
 * ({@code 00c5af5d-...} session unlock + {@code ab7de9be-...} Switch 2 HID service).
 *
 * <p>Official Switch 2 initialization sequence (prevents 15 s pairing sleep timeout and enables
 * high-rate 67 Hz BLE input streaming over LE 2M PHY):
 * <ol>
 *   <li>Negotiate MTU 247 and discover GATT services.</li>
 *   <li>Write {@code 01 00} to {@code 00c5af5d-1964-4e30-8f51-1956f96bd282} (session unlock).</li>
 *   <li>Subscribe CCCD on {@code c765a961-...} (command response).</li>
 *   <li>Send {@code 0x07 0x01} (init), {@code 0x0A 0x02} (connect click),
 *       {@code 0x09 0x07} (solid Player 1 LED — stops pairing blink & sleep timeout),
 *       {@code 0x0C 0x02} + {@code 0x0C 0x04} (enable buttons + sticks + rumble).</li>
 *   <li>Write {@code 85 00} to report-rate descriptor {@code 679d5510-...6ecb} on the native
 *       input characteristic ({@code 0x07} Left / {@code 0x08} Right / {@code 0x09} Pro 2 / {@code 0x05}).</li>
 *   <li>Write {@code 01 00} to CCCD {@code 0x2902} of that input characteristic to begin streaming.</li>
 * </ol>
 */
@SuppressLint("MissingPermission")
public final class JoyCon2GattSession {
    public interface Listener {
        void onSessionReady(JoyCon2GattSession session);

        void onSideDetected(JoyCon2GattSession session, int detectedSide);

        void onSwitch2InputFrame(JoyCon2GattSession session, Switch2Protocol.MutableInputFrame frame);

        void onSessionClosed(JoyCon2GattSession session, String reason);

        void onSessionLog(String message);
    }

    private enum InitStep {
        IDLE,
        SESSION_CONTROL,
        CMD_RESP_CCCD,
        INIT_COMMANDS,
        REPORT_RATE_DESC,
        INPUT_CCCD,
        DONE
    }

    private static final String TAG = "JoyCon2Gatt";
    private static final long CONNECT_TIMEOUT_MS = 8_000L;
    private static final long MTU_FALLBACK_DISCOVER_MS = 1_200L;
    private static final long INIT_CMD_PACE_MS = 35L;
    private static final int INITIAL_HEX_LOGS = 6;
    private static final float LOW_RATE_THRESHOLD_HZ = 45.0f;
    private static final int LOW_RATE_TRIGGER_WINDOWS = 3;
    private static final long PRIORITY_RECOVER_COOLDOWN_MS = 8_000L;
    private static final long PRIORITY_KICK_GAP_MS = 350L;
    private static final int MAX_PRIORITY_KICKS = 4;
    private static final ThreadLocal<Boolean> GATT_THREAD_BOOSTED = new ThreadLocal<>();

    private final Context appContext;
    private final BluetoothDevice device;
    private final String address;
    private final String deviceName;
    private final Handler watchdogHandler;
    private final Listener listener;
    private final Object writeLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean discoveryRequested = new AtomicBoolean(false);
    private final Switch2Protocol.MutableInputFrame scratchFrame =
            new Switch2Protocol.MutableInputFrame();

    private final Deque<byte[]> initCommands = new ArrayDeque<>();
    private volatile InitStep initStep = InitStep.IDLE;
    private int rawDiagLogs;

    private volatile int side;
    private volatile BluetoothGatt gatt;
    private volatile BluetoothGattCharacteristic inputChar;
    private volatile BluetoothGattCharacteristic cmdRespChar;
    private volatile BluetoothGattCharacteristic writeChar;
    private volatile BluetoothGattCharacteristic sessionControlChar;
    private volatile boolean ready;
    private volatile boolean lowPowerSleeping;
    private volatile int activeTxPhy = BluetoothDevice.PHY_LE_1M;
    private volatile int activeRxPhy = BluetoothDevice.PHY_LE_1M;
    private volatile int desiredLedMask = Switch2Protocol.PLAYER_LED_1;
    private int appliedLedMask = -1;

    private boolean writeInFlight;
    private byte[] pendingCommand;
    private BluetoothGattCharacteristic pendingCommandChar;
    private byte[] pendingRumble;
    private BluetoothGattCharacteristic pendingRumbleChar;

    private long totalPackets;
    private long lastPacketNs;
    private long windowStartNs;
    private long windowPackets;
    private long windowIntervalSumNs;
    private long windowIntervalCount;
    private long windowMaxIntervalNs;
    private int lastCounter = -1;
    private int counterSkipLogs;
    private int lowRateWindows;
    private long lastRecoveryMs;
    private int priorityKickCount;
    private volatile float measuredHz;
    private volatile float avgIntervalMs;
    private volatile float maxIntervalMs;

    private final Runnable connectWatchdog = () -> {
        if (!closed.get() && !ready) {
            closeInternal("connect timeout (8s)");
        }
    };

    private final Runnable mtuFallbackDiscover = () -> {
        BluetoothGatt active = gatt;
        if (!closed.get() && active != null) {
            discoverServicesOnce(active);
        }
    };

    private final Runnable priorityKickHighTask = () -> requestHighPriority("kick");

    public JoyCon2GattSession(
            Context context,
            BluetoothDevice device,
            int initialSide,
            String displayName,
            Handler watchdogHandler,
            Listener listener
    ) {
        this.appContext = context.getApplicationContext();
        this.device = device;
        this.address = device.getAddress();
        this.deviceName = displayName == null ? "" : displayName;
        this.side = initialSide;
        this.watchdogHandler = watchdogHandler;
        this.listener = listener;
    }

    public String address() {
        return address;
    }

    public int side() {
        return side;
    }

    public void setSide(int side) {
        this.side = side;
    }

    public boolean isReady() {
        return ready && !closed.get();
    }

    public void requestHighPriority(String reason) {
        BluetoothGatt active = gatt;
        if (!closed.get() && active != null) {
            try {
                boolean ok = active.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
                Log.i(TAG, "Request HIGH priority [" + reason + "] " + label() + " -> " + ok);
            } catch (RuntimeException ignored) {
            }
        }
    }

    public void requestPreferred2mPhy(String reason) {
        BluetoothGatt active = gatt;
        if (!closed.get() && active != null) {
            try {
                active.setPreferredPhy(
                        BluetoothDevice.PHY_LE_2M_MASK,
                        BluetoothDevice.PHY_LE_2M_MASK,
                        BluetoothDevice.PHY_OPTION_NO_PREFERRED
                );
                active.readPhy();
                Log.i(TAG, "Request LE 2M PHY [" + reason + "] " + label());
            } catch (RuntimeException error) {
                Log.w(TAG, "LE 2M PHY request failed [" + reason + "] " + label()
                        + ": " + error.getMessage());
            }
        }
    }

    public void kickHighPriority(String reason) {
        BluetoothGatt active = gatt;
        if (closed.get() || active == null) {
            return;
        }
        watchdogHandler.removeCallbacks(priorityKickHighTask);
        try {
            boolean balOk = active.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED);
            Log.i(TAG, "33 Hz recovery kick [" + reason + "] BALANCED(" + balOk + ") -> HIGH in "
                    + PRIORITY_KICK_GAP_MS + " ms: " + label());
        } catch (RuntimeException ignored) {
        }
        watchdogHandler.postDelayed(priorityKickHighTask, PRIORITY_KICK_GAP_MS);
    }

    public boolean isRateDegraded() {
        return measuredHz >= 15.0f && measuredHz <= LOW_RATE_THRESHOLD_HZ;
    }

    public boolean is2mPhyActive() {
        return activeTxPhy == BluetoothDevice.PHY_LE_2M
                && activeRxPhy == BluetoothDevice.PHY_LE_2M;
    }

    public void enterLowPowerSleep(String reason) {
        BluetoothGatt active = gatt;
        if (closed.get() || active == null || lowPowerSleeping) {
            return;
        }
        lowPowerSleeping = true;
        lowRateWindows = 0;
        priorityKickCount = 0;
        watchdogHandler.removeCallbacks(priorityKickHighTask);
        try {
            boolean ok = active.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER);
            Log.i(TAG, "Enter shallow sleep LOW_POWER [" + reason + "] " + label() + " -> " + ok);
        } catch (RuntimeException ignored) {
        }
    }

    public void exitLowPowerSleep() {
        if (!lowPowerSleeping) {
            return;
        }
        lowPowerSleeping = false;
        lowRateWindows = 0;
        priorityKickCount = 0;
    }

    public String shortMac() {
        return address.length() >= 5 ? address.substring(address.length() - 5) : address;
    }

    public String metricsText() {
        if (closed.get()) {
            return AppLocaleHelper.getString(appContext, R.string.metrics_disconnected);
        }
        if (!ready) {
            return AppLocaleHelper.getString(appContext, R.string.metrics_connecting, shortMac());
        }
        String phyTag = activeRxPhy == BluetoothDevice.PHY_LE_2M
                ? "2M"
                : (activeRxPhy == BluetoothDevice.PHY_LE_CODED ? "CODED" : "1M");
        if (lowPowerSleeping) {
            return AppLocaleHelper.getString(
                    appContext,
                    R.string.metrics_sleep,
                    measuredHz,
                    avgIntervalMs
            );
        }
        long idleMs = lastPacketNs == 0L
                ? -1L
                : (SystemClock.elapsedRealtimeNanos() - lastPacketNs) / 1_000_000L;
        if (idleMs < 0L || idleMs > 2_000L) {
            return AppLocaleHelper.getString(
                    appContext,
                    R.string.metrics_idle,
                    phyTag,
                    shortMac(),
                    totalPackets
            );
        }
        return AppLocaleHelper.getString(
                appContext,
                R.string.metrics_active,
                phyTag,
                measuredHz,
                avgIntervalMs,
                maxIntervalMs
        );
    }

    public void connect() {
        if (closed.get()) {
            return;
        }
        log("BLE connecting " + label());
        watchdogHandler.postDelayed(connectWatchdog, CONNECT_TIMEOUT_MS);
        try {
            BluetoothGatt created = device.connectGatt(
                    appContext,
                    false,
                    gattCallback,
                    BluetoothDevice.TRANSPORT_LE,
                    BluetoothDevice.PHY_LE_1M_MASK | BluetoothDevice.PHY_LE_2M_MASK
            );
            if (created == null) {
                closeInternal("connectGatt returned null");
                return;
            }
            gatt = created;
        } catch (RuntimeException error) {
            closeInternal("connectGatt exception: " + error.getMessage());
        }
    }

    public void setPlayerLed(int ledMask) {
        int normalized = ledMask & 0x0F;
        desiredLedMask = normalized;
        if (closed.get() || !ready || writeChar == null) {
            return;
        }
        synchronized (writeLock) {
            if (appliedLedMask == normalized) {
                return;
            }
            appliedLedMask = normalized;
            Log.i(TAG, "Setting Switch 2 player LED 0x" + Integer.toHexString(normalized)
                    + " (" + label() + ")");
            sendCommandPayloadLocked(writeChar, Switch2Protocol.buildSetPlayerLed(normalized));
        }
    }

    public void sendVibrate(int leftPercent, int rightPercent) {
        if (closed.get() || !ready || writeChar == null) {
            return;
        }
        int maxPct = Math.max(leftPercent, rightPercent);
        int sampleId = maxPct <= 0
                ? Switch2Protocol.VIB_SAMPLE_STOP
                : (maxPct >= 50
                        ? Switch2Protocol.VIB_SAMPLE_LOW_BUZZ
                        : Switch2Protocol.VIB_SAMPLE_STRONG_CLICK);
        sendRumblePayload(writeChar, Switch2Protocol.buildPlayVibrationSample(sampleId));
    }

    private void sendCommandPayloadLocked(BluetoothGattCharacteristic target, byte[] payload) {
        if (closed.get() || gatt == null || target == null) {
            return;
        }
        if (writeInFlight) {
            pendingCommandChar = target;
            pendingCommand = payload;
            return;
        }
        writePayloadLocked(target, payload, true);
    }

    private void sendRumblePayload(BluetoothGattCharacteristic target, byte[] payload) {
        synchronized (writeLock) {
            if (closed.get() || gatt == null || target == null) {
                return;
            }
            if (writeInFlight) {
                pendingRumbleChar = target;
                pendingRumble = payload;
                return;
            }
            writePayloadLocked(target, payload, true);
        }
    }

    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        watchdogHandler.removeCallbacks(connectWatchdog);
        watchdogHandler.removeCallbacks(mtuFallbackDiscover);
        watchdogHandler.removeCallbacks(priorityKickHighTask);
        BluetoothGatt activeGatt = gatt;
        BluetoothGattCharacteristic activeWrite = writeChar;
        boolean wasReady = ready;
        ready = false;
        lowPowerSleeping = false;
        if (activeGatt != null && activeWrite != null && wasReady) {
            try {
                writeCharacteristicCompat(
                        activeGatt,
                        activeWrite,
                        Switch2Protocol.buildPlayVibrationSample(Switch2Protocol.VIB_SAMPLE_STOP),
                        true
                );
            } catch (RuntimeException ignored) {
            }
        }
        if (activeGatt != null) {
            try {
                activeGatt.disconnect();
            } catch (RuntimeException ignored) {
            }
            try {
                activeGatt.close();
            } catch (RuntimeException ignored) {
            }
        }
        clearRefs();
    }

    private void clearRefs() {
        gatt = null;
        inputChar = null;
        cmdRespChar = null;
        writeChar = null;
        sessionControlChar = null;
        initCommands.clear();
        initStep = InitStep.IDLE;
    }

    private void writePayloadLocked(
            BluetoothGattCharacteristic target,
            byte[] payload,
            boolean preferNoResponse
    ) {
        BluetoothGatt activeGatt = gatt;
        if (activeGatt == null || target == null) {
            return;
        }
        writeInFlight = true;
        boolean ok = writeCharacteristicCompat(activeGatt, target, payload, preferNoResponse);
        if (!ok) {
            writeInFlight = false;
            Log.w(TAG, "Write failed on " + label() + " char=" + target.getUuid());
        }
    }

    private void drainPendingWrites() {
        synchronized (writeLock) {
            writeInFlight = false;
            if (closed.get() || gatt == null) {
                pendingCommand = null;
                pendingCommandChar = null;
                pendingRumble = null;
                pendingRumbleChar = null;
                return;
            }
            if (pendingCommand != null && pendingCommandChar != null) {
                byte[] next = pendingCommand;
                BluetoothGattCharacteristic nextChar = pendingCommandChar;
                pendingCommand = null;
                pendingCommandChar = null;
                writePayloadLocked(nextChar, next, true);
            } else if (pendingRumble != null && pendingRumbleChar != null) {
                byte[] next = pendingRumble;
                BluetoothGattCharacteristic nextChar = pendingRumbleChar;
                pendingRumble = null;
                pendingRumbleChar = null;
                writePayloadLocked(nextChar, next, true);
            }
        }
    }

    private void closeInternal(String reason) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        watchdogHandler.removeCallbacks(connectWatchdog);
        watchdogHandler.removeCallbacks(mtuFallbackDiscover);
        watchdogHandler.removeCallbacks(priorityKickHighTask);
        ready = false;
        lowPowerSleeping = false;
        BluetoothGatt activeGatt = gatt;
        clearRefs();
        if (activeGatt != null) {
            try {
                activeGatt.disconnect();
            } catch (RuntimeException ignored) {
            }
            try {
                activeGatt.close();
            } catch (RuntimeException ignored) {
            }
        }
        log("BLE disconnected " + label() + " (" + reason + ")");
        listener.onSessionClosed(this, reason);
    }

    private void discoverServicesOnce(BluetoothGatt callbackGatt) {
        if (closed.get() || callbackGatt != gatt) {
            return;
        }
        if (!discoveryRequested.compareAndSet(false, true)) {
            return;
        }
        watchdogHandler.removeCallbacks(mtuFallbackDiscover);
        if (!callbackGatt.discoverServices()) {
            closeInternal("discoverServices failed");
        }
    }

    private void handleNotification(BluetoothGattCharacteristic characteristic, byte[] value) {
        if (closed.get() || value == null || value.length < 2) {
            return;
        }
        boostGattCallbackThreadOnce();
        UUID uuid = characteristic.getUuid();
        if (Switch2Protocol.isSwitch2InputUuid(uuid)) {
            if (Switch2Protocol.parseInputReport(uuid, value, scratchFrame)) {
                long nowNs = SystemClock.elapsedRealtimeNanos();
                totalPackets++;
                int counter = value[0] & 0xFF;
                int counterStep = lastCounter < 0 ? 1 : ((counter - lastCounter) & 0xFF);
                lastCounter = counter;
                if (totalPackets <= INITIAL_HEX_LOGS) {
                    Log.i(TAG, "RX[S2 " + shortUuid(uuid) + " " + label() + "] #" + totalPackets
                            + " cnt=" + counter + "(+" + counterStep + ")"
                            + " len=" + value.length
                            + " bat=" + scratchFrame.batteryLevel
                            + " btn=0x" + Long.toHexString(scratchFrame.buttons)
                            + " L=(" + scratchFrame.rawLeftX + "," + scratchFrame.rawLeftY + ")"
                            + " R=(" + scratchFrame.rawRightX + "," + scratchFrame.rawRightY + ")"
                            + " hex=" + Switch2Protocol.toHex(value, 16));
                } else if (counterStep > 1 && counterSkipLogs < 12) {
                    counterSkipLogs++;
                    Log.w(TAG, "S2 report counter skip [" + label() + "] cnt=" + counter
                            + " step=+" + counterStep + " hz=" + Math.round(measuredHz));
                }
                recordTiming(nowNs);
                listener.onSwitch2InputFrame(this, scratchFrame);
            } else if (rawDiagLogs < 8) {
                rawDiagLogs++;
                Log.i(TAG, "RX[S2-CTL " + shortUuid(uuid) + " " + label() + "] len=" + value.length
                        + " hex=" + Switch2Protocol.toHex(value, 24));
            }
        } else if (rawDiagLogs < 16) {
            rawDiagLogs++;
            Log.i(TAG, "RX[S2-RSP " + shortUuid(uuid) + " " + label() + "] len=" + value.length
                    + " hex=" + Switch2Protocol.toHex(value, 24));
        }
    }

    private void handleCharacteristicRead(
            BluetoothGattCharacteristic characteristic,
            byte[] value,
            int status
    ) {
        if (closed.get() || characteristic == null) {
            return;
        }
        if (Switch2Protocol.PNP_ID_UUID.equals(characteristic.getUuid())
                && status == BluetoothGatt.GATT_SUCCESS
                && value != null
                && value.length >= 5) {
            int vid = (value[1] & 0xFF) | ((value[2] & 0xFF) << 8);
            int pid = (value[3] & 0xFF) | ((value[4] & 0xFF) << 8);
            int detected = Switch2Protocol.sideFromProductId(pid);
            Log.i(TAG, String.format(
                    Locale.US,
                    "PnP ID [%s]: vid=0x%04X pid=0x%04X side=%d",
                    label(), vid, pid, detected
            ));
            if (detected != 0) {
                listener.onSideDetected(this, detected);
            }
        }
    }

    private void recordTiming(long nowNs) {
        if (lastPacketNs != 0L) {
            long deltaNs = nowNs - lastPacketNs;
            if (deltaNs > 0L && deltaNs < 500_000_000L) {
                windowIntervalSumNs += deltaNs;
                windowIntervalCount++;
                if (deltaNs > windowMaxIntervalNs) {
                    windowMaxIntervalNs = deltaNs;
                }
            }
        }
        lastPacketNs = nowNs;
        if (windowStartNs == 0L) {
            windowStartNs = nowNs;
        }
        windowPackets++;
        long elapsedNs = nowNs - windowStartNs;
        if (elapsedNs >= 1_000_000_000L) {
            float hz = (float) (windowPackets * 1_000_000_000.0 / elapsedNs);
            measuredHz = hz;
            if (windowIntervalCount > 0L) {
                avgIntervalMs = (float) (windowIntervalSumNs / 1_000_000.0 / windowIntervalCount);
                maxIntervalMs = (float) (windowMaxIntervalNs / 1_000_000.0);
            }
            windowStartNs = nowNs;
            windowPackets = 0L;
            windowIntervalSumNs = 0L;
            windowIntervalCount = 0L;
            windowMaxIntervalNs = 0L;
            maybeRecoverDegradedRate(hz);
        }
    }

    private void maybeRecoverDegradedRate(float hz) {
        if (closed.get() || !ready || lowPowerSleeping) {
            return;
        }
        if (hz > LOW_RATE_THRESHOLD_HZ) {
            lowRateWindows = 0;
            priorityKickCount = 0;
            return;
        }
        if (hz < 15.0f) {
            return;
        }
        lowRateWindows++;
        if (lowRateWindows < LOW_RATE_TRIGGER_WINDOWS) {
            return;
        }
        long nowMs = SystemClock.elapsedRealtime();
        if (nowMs - lastRecoveryMs < PRIORITY_RECOVER_COOLDOWN_MS) {
            return;
        }
        lowRateWindows = 0;
        lastRecoveryMs = nowMs;
        long staggerMs = side == Switch2Protocol.SIDE_RIGHT ? 750L : 0L;
        int attempt = ++priorityKickCount;
        if (attempt <= MAX_PRIORITY_KICKS) {
            watchdogHandler.postDelayed(() -> {
                kickHighPriority("auto-recover#" + attempt);
                if (!is2mPhyActive()) {
                    watchdogHandler.postDelayed(() -> requestPreferred2mPhy("auto-recover#" + attempt), 850L);
                }
            }, staggerMs);
        }
    }

    private static void boostGattCallbackThreadOnce() {
        if (Boolean.TRUE.equals(GATT_THREAD_BOOSTED.get())) {
            return;
        }
        GATT_THREAD_BOOSTED.set(Boolean.TRUE);
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
        } catch (RuntimeException ignored) {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
            } catch (RuntimeException ignoredAgain) {
            }
        }
    }

    private static String phyLabel(int phy) {
        return switch (phy) {
            case BluetoothDevice.PHY_LE_1M -> "1M";
            case BluetoothDevice.PHY_LE_2M -> "2M";
            case BluetoothDevice.PHY_LE_CODED -> "CODED";
            default -> String.valueOf(phy);
        };
    }

    private void logDiscoveredServices(BluetoothGatt callbackGatt) {
        List<BluetoothGattService> services = callbackGatt.getServices();
        StringBuilder sb = new StringBuilder();
        sb.append("GATT services [").append(label()).append("] (").append(services.size()).append("): ");
        for (int i = 0; i < services.size(); i++) {
            BluetoothGattService svc = services.get(i);
            if (i > 0) sb.append(" | ");
            sb.append(shortUuid(svc.getUuid())).append("{");
            List<BluetoothGattCharacteristic> chars = svc.getCharacteristics();
            for (int j = 0; j < chars.size(); j++) {
                if (j > 0) sb.append(",");
                BluetoothGattCharacteristic ch = chars.get(j);
                sb.append(shortUuid(ch.getUuid()))
                        .append(":p")
                        .append(Integer.toHexString(ch.getProperties()));
            }
            sb.append("}");
        }
        Log.i(TAG, sb.toString());
    }

    private static String shortUuid(UUID uuid) {
        String s = uuid.toString().toLowerCase(Locale.US);
        if (s.endsWith("-0000-1000-8000-00805f9b34fb") && s.startsWith("0000")) {
            return "0x" + s.substring(4, 8);
        }
        return s.substring(0, 8) + ".." + s.substring(s.length() - 4);
    }

    private String label() {
        return deviceName.isEmpty() ? shortMac() : deviceName + "[" + shortMac() + "]";
    }

    private void log(String message) {
        Log.i(TAG, message);
        listener.onSessionLog(message);
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt callbackGatt, int status, int newState) {
            if (closed.get()) {
                return;
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                closeInternal("GATT status=" + status);
                return;
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                log("BLE connected " + label() + ", negotiating MTU 247 & services");
                boolean mtuReq = false;
                try {
                    mtuReq = callbackGatt.requestMtu(247);
                } catch (RuntimeException ignored) {
                }
                if (mtuReq) {
                    watchdogHandler.postDelayed(mtuFallbackDiscover, MTU_FALLBACK_DISCOVER_MS);
                } else {
                    discoverServicesOnce(callbackGatt);
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                closeInternal("controller disconnected");
            }
        }

        @Override
        public void onPhyUpdate(BluetoothGatt callbackGatt, int txPhy, int rxPhy, int status) {
            if (closed.get()) {
                return;
            }
            if (status == BluetoothGatt.GATT_SUCCESS) {
                activeTxPhy = txPhy;
                activeRxPhy = rxPhy;
            }
            Log.i(TAG, "PHY update [" + label() + "]: tx=" + phyLabel(txPhy)
                    + " rx=" + phyLabel(rxPhy) + " status=" + status);
        }

        @Override
        public void onPhyRead(BluetoothGatt callbackGatt, int txPhy, int rxPhy, int status) {
            if (closed.get()) {
                return;
            }
            if (status == BluetoothGatt.GATT_SUCCESS) {
                activeTxPhy = txPhy;
                activeRxPhy = rxPhy;
            }
            Log.i(TAG, "PHY current [" + label() + "]: tx=" + phyLabel(txPhy)
                    + " rx=" + phyLabel(rxPhy) + " status=" + status);
        }

        @Override
        public void onMtuChanged(BluetoothGatt callbackGatt, int mtu, int status) {
            if (closed.get()) {
                return;
            }
            Log.i(TAG, "MTU[" + label() + "] = " + mtu + " (status=" + status + ")");
            discoverServicesOnce(callbackGatt);
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt callbackGatt, int status) {
            if (closed.get()) {
                return;
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                closeInternal("service discovery failed status=" + status);
                return;
            }
            logDiscoveredServices(callbackGatt);

            BluetoothGattService s2Service =
                    callbackGatt.getService(Switch2Protocol.NINTENDO_SERVICE_UUID);
            if (s2Service == null) {
                closeInternal("Switch 2 GATT service (ab7de9be) not found");
                return;
            }

            BluetoothGattCharacteristic s2LeftInput =
                    s2Service.getCharacteristic(Switch2Protocol.INPUT_REPORT_LEFT_UUID);
            BluetoothGattCharacteristic s2RightInput =
                    s2Service.getCharacteristic(Switch2Protocol.INPUT_REPORT_RIGHT_UUID);
            BluetoothGattCharacteristic s2Pro2Input =
                    s2Service.getCharacteristic(Switch2Protocol.INPUT_REPORT_PRO2_UUID);
            BluetoothGattCharacteristic s2CommonInput =
                    s2Service.getCharacteristic(Switch2Protocol.INPUT_REPORT_UUID);

            // Prefer the native per-device report (0x07 L / 0x08 R / 0x09 Pro 2), else 0x05.
            BluetoothGattCharacteristic primaryInput = s2LeftInput != null
                    ? s2LeftInput
                    : (s2RightInput != null
                            ? s2RightInput
                            : (s2Pro2Input != null ? s2Pro2Input : s2CommonInput));

            if (primaryInput == null) {
                closeInternal("Switch 2 input report characteristic not found");
                return;
            }

            inputChar = primaryInput;
            cmdRespChar = s2Service.getCharacteristic(Switch2Protocol.CMD_RESPONSE_UUID);
            writeChar = findCharacteristic(callbackGatt, Switch2Protocol.WRITE_COMMAND_UUID);
            if (writeChar == null) {
                writeChar = firstWritableCharacteristic(s2Service);
            }
            BluetoothGattService ctrlSvc =
                    callbackGatt.getService(Switch2Protocol.SESSION_CONTROL_SERVICE_UUID);
            sessionControlChar = ctrlSvc == null
                    ? null : ctrlSvc.getCharacteristic(Switch2Protocol.SESSION_CONTROL_WRITE_UUID);

            if (s2LeftInput != null) {
                listener.onSideDetected(JoyCon2GattSession.this, Switch2Protocol.SIDE_LEFT);
            } else if (s2RightInput != null) {
                listener.onSideDetected(JoyCon2GattSession.this, Switch2Protocol.SIDE_RIGHT);
            }

            // Build official Switch 2 initialization command queue.
            int initialLedMask = desiredLedMask;
            appliedLedMask = initialLedMask;
            initCommands.clear();
            initCommands.addLast(Switch2Protocol.buildInitHandshake());
            initCommands.addLast(Switch2Protocol.buildPlayVibrationSample(
                    Switch2Protocol.VIB_SAMPLE_CONNECT_CLICK));
            initCommands.addLast(Switch2Protocol.buildSetPlayerLed(initialLedMask));
            initCommands.addLast(Switch2Protocol.buildSetFeatureMask(
                    Switch2Protocol.FEATURE_MASK_LOW_LATENCY));
            initCommands.addLast(Switch2Protocol.buildEnableFeatures(
                    Switch2Protocol.FEATURE_MASK_LOW_LATENCY));

            beginSwitch2Init(callbackGatt);
        }

        @Override
        public void onDescriptorWrite(
                BluetoothGatt callbackGatt,
                BluetoothGattDescriptor descriptor,
                int status
        ) {
            if (closed.get()) {
                return;
            }
            String descTag = descriptor == null ? "?" : shortUuid(descriptor.getUuid());
            String charTag = descriptor != null && descriptor.getCharacteristic() != null
                    ? shortUuid(descriptor.getCharacteristic().getUuid()) : "?";
            Log.i(TAG, "S2 Desc[" + charTag + "/" + descTag + " " + label() + "] status=" + status);
            advanceSwitch2Init(callbackGatt);
        }

        @Override
        public void onCharacteristicWrite(
                BluetoothGatt callbackGatt,
                BluetoothGattCharacteristic characteristic,
                int status
        ) {
            if (closed.get()) {
                return;
            }
            if (initStep != InitStep.DONE) {
                String charTag = characteristic == null ? "?" : shortUuid(characteristic.getUuid());
                Log.i(TAG, "S2 Write[" + charTag + " step=" + initStep + " " + label()
                        + "] status=" + status);
                if (initStep == InitStep.SESSION_CONTROL) {
                    advanceSwitch2Init(callbackGatt);
                    return;
                }
                if (initStep == InitStep.INIT_COMMANDS) {
                    watchdogHandler.postDelayed(() -> {
                        if (!closed.get() && gatt == callbackGatt) {
                            sendNextSwitch2InitCommand(callbackGatt);
                        }
                    }, INIT_CMD_PACE_MS);
                    return;
                }
            }
            drainPendingWrites();
        }

        @Override
        public void onCharacteristicChanged(
                BluetoothGatt callbackGatt,
                BluetoothGattCharacteristic characteristic,
                byte[] value
        ) {
            handleNotification(characteristic, value);
        }

        @SuppressWarnings("deprecation")
        @Override
        public void onCharacteristicChanged(
                BluetoothGatt callbackGatt,
                BluetoothGattCharacteristic characteristic
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                handleNotification(characteristic, characteristic.getValue());
            }
        }

        @Override
        public void onCharacteristicRead(
                BluetoothGatt callbackGatt,
                BluetoothGattCharacteristic characteristic,
                byte[] value,
                int status
        ) {
            handleCharacteristicRead(characteristic, value, status);
        }

        @SuppressWarnings("deprecation")
        @Override
        public void onCharacteristicRead(
                BluetoothGatt callbackGatt,
                BluetoothGattCharacteristic characteristic,
                int status
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                handleCharacteristicRead(characteristic, characteristic.getValue(), status);
            }
        }
    };

    private void beginSwitch2Init(BluetoothGatt callbackGatt) {
        initStep = InitStep.IDLE;
        advanceSwitch2Init(callbackGatt);
    }

    private void advanceSwitch2Init(BluetoothGatt callbackGatt) {
        if (closed.get() || callbackGatt != gatt) {
            return;
        }
        switch (initStep) {
            case IDLE -> {
                initStep = InitStep.SESSION_CONTROL;
                BluetoothGattCharacteristic ctrl = sessionControlChar;
                if (ctrl != null && writeCharacteristicCompat(
                        callbackGatt, ctrl, Switch2Protocol.buildSessionControlEnable(), false
                )) {
                    return;
                }
                advanceSwitch2Init(callbackGatt);
            }
            case SESSION_CONTROL -> {
                initStep = InitStep.CMD_RESP_CCCD;
                BluetoothGattCharacteristic resp = cmdRespChar;
                if (resp != null && enableCharacteristicCccd(callbackGatt, resp)) {
                    return;
                }
                advanceSwitch2Init(callbackGatt);
            }
            case CMD_RESP_CCCD -> {
                initStep = InitStep.INIT_COMMANDS;
                sendNextSwitch2InitCommand(callbackGatt);
            }
            case INIT_COMMANDS -> {
                initStep = InitStep.REPORT_RATE_DESC;
                BluetoothGattCharacteristic in = inputChar;
                BluetoothGattDescriptor rateDesc = in == null
                        ? null : in.getDescriptor(Switch2Protocol.REPORT_RATE_DESCRIPTOR_UUID);
                if (rateDesc != null && writeDescriptorCompat(
                        callbackGatt, rateDesc, Switch2Protocol.buildReportRateConfig()
                )) {
                    Log.i(TAG, "Writing Switch 2 report-rate descriptor 679d5510 = 85 00 (" + label() + ")");
                    return;
                }
                advanceSwitch2Init(callbackGatt);
            }
            case REPORT_RATE_DESC -> {
                initStep = InitStep.INPUT_CCCD;
                BluetoothGattCharacteristic in = inputChar;
                if (in != null && enableCharacteristicCccd(callbackGatt, in)) {
                    Log.i(TAG, "Subscribing Switch 2 input channel " + shortUuid(in.getUuid())
                            + " (" + label() + ")");
                    return;
                }
                advanceSwitch2Init(callbackGatt);
            }
            case INPUT_CCCD -> {
                initStep = InitStep.DONE;
                drainPendingWrites();
                String inTag = inputChar == null ? "?" : shortUuid(inputChar.getUuid());
                markSessionReady("Switch 2 BLE stream ready (" + inTag + "): " + label());
                if (desiredLedMask != appliedLedMask) {
                    setPlayerLed(desiredLedMask);
                }
            }
            default -> {
            }
        }
    }

    private void sendNextSwitch2InitCommand(BluetoothGatt callbackGatt) {
        if (closed.get() || callbackGatt != gatt) {
            return;
        }
        BluetoothGattCharacteristic cmdChar = writeChar;
        while (!initCommands.isEmpty()) {
            byte[] next = initCommands.pollFirst();
            if (next == null || cmdChar == null) {
                continue;
            }
            Log.i(TAG, "Sending S2 init command: " + Switch2Protocol.toHex(next, 16)
                    + " (" + label() + ")");
            if (writeCharacteristicCompat(callbackGatt, cmdChar, next, true)) {
                return;
            }
            Log.w(TAG, "Failed to write S2 init command, skipping");
        }
        advanceSwitch2Init(callbackGatt);
    }

    private boolean enableCharacteristicCccd(
            BluetoothGatt callbackGatt,
            BluetoothGattCharacteristic ch
    ) {
        if (!callbackGatt.setCharacteristicNotification(ch, true)) {
            return false;
        }
        BluetoothGattDescriptor cccd = ch.getDescriptor(Switch2Protocol.CCCD_UUID);
        if (cccd == null) {
            return false;
        }
        return writeDescriptorCompat(
                callbackGatt, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        );
    }

    private void markSessionReady(String message) {
        if (ready || closed.get()) {
            return;
        }
        ready = true;
        watchdogHandler.removeCallbacks(connectWatchdog);
        log(message);
        listener.onSessionReady(this);
    }

    private static BluetoothGattCharacteristic findCharacteristic(
            BluetoothGatt callbackGatt,
            UUID uuid
    ) {
        for (BluetoothGattService service : callbackGatt.getServices()) {
            BluetoothGattCharacteristic found = service.getCharacteristic(uuid);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static BluetoothGattCharacteristic firstWritableCharacteristic(
            BluetoothGattService service
    ) {
        for (BluetoothGattCharacteristic ch : service.getCharacteristics()) {
            int props = ch.getProperties();
            if ((props & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                    || (props & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                return ch;
            }
        }
        return null;
    }

    @SuppressWarnings("deprecation")
    private static boolean writeDescriptorCompat(
            BluetoothGatt gatt,
            BluetoothGattDescriptor descriptor,
            byte[] value
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS;
        }
        descriptor.setValue(value);
        return gatt.writeDescriptor(descriptor);
    }

    @SuppressWarnings("deprecation")
    private static boolean writeCharacteristicCompat(
            BluetoothGatt gatt,
            BluetoothGattCharacteristic characteristic,
            byte[] value,
            boolean preferNoResponse
    ) {
        int props = characteristic.getProperties();
        boolean canNoResp = (props & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
        boolean canDefault = (props & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0;
        int writeType = (preferNoResponse && canNoResp) || !canDefault
                ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return gatt.writeCharacteristic(characteristic, value, writeType)
                    == BluetoothStatusCodes.SUCCESS;
        }
        characteristic.setWriteType(writeType);
        characteristic.setValue(value);
        return gatt.writeCharacteristic(characteristic);
    }
}
