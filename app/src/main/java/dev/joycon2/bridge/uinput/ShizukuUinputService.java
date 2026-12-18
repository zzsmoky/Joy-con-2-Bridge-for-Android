package dev.joycon2.bridge.uinput;

import android.content.Context;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.InputDevice;

import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import dev.joycon2.bridge.model.BridgeMode;

/**
 * Shizuku shell-privileged UserService owning virtual {@code /dev/uinput} gamepads,
 * optional Classic BT HID silencing ({@code EVIOCGRAB}), and {@code FF_RUMBLE} forwarding to BLE.
 */
public final class ShizukuUinputService extends IUinputBridgeService.Stub {
    public static final String COMBINED_DEVICE_NAME = "Joy-Con 2 Bridge Gamepad";
    public static final String LEFT_DEVICE_NAME = "Joy-Con 2 Bridge L";
    public static final String RIGHT_DEVICE_NAME = "Joy-Con 2 Bridge R";

    public static final int SLOT_COMBINED = 0;
    public static final int SLOT_DUAL_LEFT = 1;
    public static final int SLOT_DUAL_RIGHT = 2;

    public static final int RUMBLE_SOURCE_COMBINED = 0;
    public static final int RUMBLE_SOURCE_LEFT = 1;
    public static final int RUMBLE_SOURCE_RIGHT = 2;

    private static final int VENDOR_ID = 0x1209;
    private static final int PID_COMBINED = 0x7201;
    private static final int PID_LEFT = 0x7202;
    private static final int PID_RIGHT = 0x7203;
    private static final long REGISTRATION_TIMEOUT_MS = 5_000L;

    static {
        System.loadLibrary("joycon2_uinput");
    }

    private final Object deviceLock = new Object();
    private final AtomicLong reportCount = new AtomicLong();
    private final ThreadLocal<Boolean> pushThreadBoosted = new ThreadLocal<>();

    private volatile int activeMode;
    private volatile boolean rumbleRunning;
    private volatile long generation;
    private volatile String status = "uinput standby";
    private volatile IRumbleCallback rumbleCallback;

    private long combinedGamepad;
    private long leftGamepad;
    private long rightGamepad;
    private long silencerHandle;
    private Thread silencerThread;
    private Thread combinedRumbleThread;
    private Thread leftRumbleThread;
    private Thread rightRumbleThread;

    public ShizukuUinputService() {
    }

    @SuppressWarnings("unused")
    public ShizukuUinputService(Context context) {
    }

    @Override
    public synchronized String probe() {
        String uinput = nativeProbeUinput();
        if (uinput.startsWith("Error:")) {
            return uinput;
        }
        return "uid=" + Process.myUid() + "; " + uinput;
    }

    @Override
    public synchronized String startMode(int modeCode, boolean grabClassicHid) {
        BridgeMode mode = BridgeMode.fromCode(modeCode);
        stopInternal();
        reportCount.set(0L);

        String check = nativeProbeUinput();
        if (check.startsWith("Error:")) {
            status = check;
            return check;
        }

        try {
            createDevicesForMode(mode);
        } catch (IOException | InterruptedException | RuntimeException error) {
            if (error instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            destroyDevices();
            String detail = nativeLastError();
            status = "Error: failed to create virtual gamepad: " + safeMessage(error)
                    + (detail.isEmpty() ? "" : "; " + detail);
            return status;
        }

        activeMode = mode.code();
        rumbleRunning = true;
        long currentGen = generation;
        startRumbleThreads(mode, currentGen);

        if (grabClassicHid) {
            long handle = nativeCreateSilencer();
            if (handle != 0L) {
                silencerHandle = handle;
                silencerThread = new Thread(
                        () -> nativeRunSilencer(handle),
                        "joycon2-classic-silencer"
                );
                silencerThread.setDaemon(true);
                silencerThread.start();
            }
        }

        status = (mode == BridgeMode.COMBINED
                ? COMBINED_DEVICE_NAME
                : LEFT_DEVICE_NAME + " + " + RIGHT_DEVICE_NAME)
                + " active (/dev/uinput + FF_RUMBLE)";
        return status;
    }

    @Override
    public synchronized void stopMode() {
        stopInternal();
        status = "uinput stopped";
    }

    @Override
    public int getActiveMode() {
        return activeMode;
    }

    @Override
    public boolean isPhysicalGrabbed() {
        long handle = silencerHandle;
        return handle != 0L && nativeIsSilencerGrabbed(handle);
    }

    @Override
    public long getReportCount() {
        return reportCount.get();
    }

    @Override
    public String getStatus() {
        return status;
    }

    @Override
    public void pushState(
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
        ensurePushThreadPriority();
        synchronized (deviceLock) {
            long handle = switch (slot) {
                case SLOT_COMBINED -> combinedGamepad;
                case SLOT_DUAL_LEFT -> leftGamepad;
                case SLOT_DUAL_RIGHT -> rightGamepad;
                default -> 0L;
            };
            if (handle == 0L) {
                return;
            }
            int written = nativeWriteState(
                    handle, buttons, hatX, hatY, lx, ly, rx, ry, brake, gas
            );
            if (written > 0) {
                reportCount.incrementAndGet();
            }
        }
    }

    @Override
    public void registerRumbleCallback(IRumbleCallback callback) {
        this.rumbleCallback = callback;
    }

    @Override
    public synchronized String testVirtualRumble() {
        int triggered = 0;
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice device = InputDevice.getDevice(id);
            if (device == null || !isOurVirtualDevice(device)) {
                continue;
            }
            Vibrator vibrator = device.getVibrator();
            if (vibrator != null && vibrator.hasVibrator()) {
                vibrator.vibrate(VibrationEffect.createOneShot(350L, 180));
                triggered++;
            }
        }
        return triggered == 0
                ? "No vibrating virtual gamepad registered"
                : "FF_RUMBLE triggered on " + triggered + " virtual gamepad(s)";
    }

    @Override
    public synchronized void destroy() {
        stopInternal();
        System.exit(0);
    }

    private void ensurePushThreadPriority() {
        if (Boolean.TRUE.equals(pushThreadBoosted.get())) {
            return;
        }
        pushThreadBoosted.set(Boolean.TRUE);
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
        } catch (RuntimeException ignored) {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
            } catch (RuntimeException ignoredAgain) {
            }
        }
    }

    private void createDevicesForMode(BridgeMode mode) throws IOException, InterruptedException {
        if (mode == BridgeMode.COMBINED) {
            long created = createAndAwaitDevice(COMBINED_DEVICE_NAME, PID_COMBINED);
            synchronized (deviceLock) {
                combinedGamepad = created;
                nativeWriteState(combinedGamepad, 0, 0, 0, 0, 0, 0, 0, 0, 0);
            }
            return;
        }
        long createdLeft = createAndAwaitDevice(LEFT_DEVICE_NAME, PID_LEFT);
        long createdRight;
        try {
            createdRight = createAndAwaitDevice(RIGHT_DEVICE_NAME, PID_RIGHT);
        } catch (IOException | InterruptedException | RuntimeException error) {
            nativeDestroyGamepad(createdLeft);
            throw error;
        }
        synchronized (deviceLock) {
            leftGamepad = createdLeft;
            rightGamepad = createdRight;
            nativeWriteState(leftGamepad, 0, 0, 0, 0, 0, 0, 0, 0, 0);
            nativeWriteState(rightGamepad, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        }
    }

    private long createAndAwaitDevice(String name, int productId)
            throws IOException, InterruptedException {
        Set<Integer> before = currentDeviceIds();
        long handle = nativeCreateGamepad(name, VENDOR_ID, productId);
        if (handle == 0L) {
            throw new IOException(nativeLastError());
        }
        long deadline = SystemClock.uptimeMillis() + REGISTRATION_TIMEOUT_MS;
        while (SystemClock.uptimeMillis() < deadline) {
            for (int id : InputDevice.getDeviceIds()) {
                InputDevice device = InputDevice.getDevice(id);
                if (device != null
                        && name.equals(device.getName())
                        && (!before.contains(id)
                        || device.supportsSource(InputDevice.SOURCE_GAMEPAD))) {
                    return handle;
                }
            }
            Thread.sleep(40L);
        }
        nativeDestroyGamepad(handle);
        throw new IOException("Android did not register " + name + " in time");
    }

    private void startRumbleThreads(BridgeMode mode, long gen) {
        if (mode == BridgeMode.COMBINED) {
            combinedRumbleThread = spawnRumbleThread(
                    combinedGamepad, RUMBLE_SOURCE_COMBINED, gen, "joycon2-ff-combined"
            );
        } else {
            leftRumbleThread = spawnRumbleThread(
                    leftGamepad, RUMBLE_SOURCE_LEFT, gen, "joycon2-ff-left"
            );
            rightRumbleThread = spawnRumbleThread(
                    rightGamepad, RUMBLE_SOURCE_RIGHT, gen, "joycon2-ff-right"
            );
        }
    }

    private Thread spawnRumbleThread(long handle, int source, long gen, String name) {
        Thread thread = new Thread(() -> runRumbleLoop(handle, source, gen), name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private void runRumbleLoop(long handle, int source, long gen) {
        int[] effect = new int[4];
        while (rumbleRunning && gen == generation) {
            int res = nativeReadRumble(handle, effect, -1);
            if (res < 0) {
                return;
            }
            if (res == 0) {
                continue;
            }
            IRumbleCallback cb = rumbleCallback;
            if (cb != null) {
                try {
                    cb.onRumble(source, effect[1], effect[2], effect[3]);
                } catch (RemoteException ignored) {
                }
            }
        }
    }

    private void stopInternal() {
        activeMode = 0;
        rumbleRunning = false;
        generation++;

        long silencer = silencerHandle;
        silencerHandle = 0L;
        if (silencer != 0L) {
            nativeStopSilencer(silencer);
        }
        joinThread(silencerThread, 800L);
        if (silencer != 0L && (silencerThread == null || !silencerThread.isAlive())) {
            nativeDestroySilencer(silencer);
        }
        silencerThread = null;

        if (combinedGamepad != 0L) nativeWakeGamepad(combinedGamepad);
        if (leftGamepad != 0L) nativeWakeGamepad(leftGamepad);
        if (rightGamepad != 0L) nativeWakeGamepad(rightGamepad);

        joinThread(combinedRumbleThread, 400L);
        joinThread(leftRumbleThread, 400L);
        joinThread(rightRumbleThread, 400L);
        combinedRumbleThread = null;
        leftRumbleThread = null;
        rightRumbleThread = null;

        destroyDevices();
    }

    private void destroyDevices() {
        synchronized (deviceLock) {
            if (combinedGamepad != 0L) {
                nativeWriteState(combinedGamepad, 0, 0, 0, 0, 0, 0, 0, 0, 0);
                nativeDestroyGamepad(combinedGamepad);
                combinedGamepad = 0L;
            }
            if (leftGamepad != 0L) {
                nativeWriteState(leftGamepad, 0, 0, 0, 0, 0, 0, 0, 0, 0);
                nativeDestroyGamepad(leftGamepad);
                leftGamepad = 0L;
            }
            if (rightGamepad != 0L) {
                nativeWriteState(rightGamepad, 0, 0, 0, 0, 0, 0, 0, 0, 0);
                nativeDestroyGamepad(rightGamepad);
                rightGamepad = 0L;
            }
        }
    }

    private static Set<Integer> currentDeviceIds() {
        Set<Integer> ids = new HashSet<>();
        for (int id : InputDevice.getDeviceIds()) {
            ids.add(id);
        }
        return ids;
    }

    private static boolean isOurVirtualDevice(InputDevice device) {
        String name = device.getName();
        return COMBINED_DEVICE_NAME.equals(name)
                || LEFT_DEVICE_NAME.equals(name)
                || RIGHT_DEVICE_NAME.equals(name);
    }

    private static void joinThread(Thread thread, long timeoutMs) {
        if (thread == null || thread == Thread.currentThread()) {
            return;
        }
        try {
            thread.join(timeoutMs);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static String safeMessage(Throwable error) {
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }

    private static native String nativeLastError();

    private static native String nativeProbeUinput();

    private static native long nativeCreateGamepad(String name, int vendorId, int productId);

    private static native void nativeWakeGamepad(long handle);

    private static native void nativeDestroyGamepad(long handle);

    private static native int nativeWriteState(
            long handle,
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

    private static native int nativeReadRumble(long handle, int[] outEffect, int timeoutMs);

    private static native long nativeCreateSilencer();

    private static native void nativeRunSilencer(long handle);

    private static native void nativeStopSilencer(long handle);

    private static native void nativeDestroySilencer(long handle);

    private static native boolean nativeIsSilencerGrabbed(long handle);
}
