package dev.joycon2.bridge.uinput;

import static android.content.pm.PackageManager.PERMISSION_GRANTED;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;

import dev.joycon2.bridge.BuildConfig;
import dev.joycon2.bridge.R;
import dev.joycon2.bridge.model.BridgeMode;
import dev.joycon2.bridge.model.BridgeStage;
import dev.joycon2.bridge.util.AppLocaleHelper;
import rikka.shizuku.Shizuku;

/** App-process client for {@link ShizukuUinputService}. */
public final class ShizukuUinputClient {
    public interface Listener {
        void onUinputStatus(
                BridgeStage stage,
                BridgeMode activeMode,
                String detail,
                long reportCount,
                int shizukuUid,
                boolean classicGrabbed
        );

        void onUinputRumble(int source, int strongMagnitude, int weakMagnitude, int durationMs);

        void onUinputLog(String message);
    }

    private static final int REQUEST_SHIZUKU_PERMISSION = 8101;
    private static final long FOREGROUND_POLL_MS = 800L;
    private static final long BACKGROUND_POLL_MS = 5_000L;
    private static final int SLOT_COUNT = 3;

    private static final class SlotSnapshot {
        boolean valid;
        int buttons;
        int hatX;
        int hatY;
        int lx;
        int ly;
        int rx;
        int ry;
        int brake;
        int gas;

        boolean matches(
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
            return valid
                    && this.buttons == buttons
                    && this.hatX == hatX
                    && this.hatY == hatY
                    && this.lx == lx
                    && this.ly == ly
                    && this.rx == rx
                    && this.ry == ry
                    && this.brake == brake
                    && this.gas == gas;
        }

        void store(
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
            this.valid = true;
            this.buttons = buttons;
            this.hatX = hatX;
            this.hatY = hatY;
            this.lx = lx;
            this.ly = ly;
            this.rx = rx;
            this.ry = ry;
            this.brake = brake;
            this.gas = gas;
        }

        void invalidate() {
            this.valid = false;
        }
    }

    private final Context appContext;
    private final HandlerThread workerThread;
    private final Handler worker;
    private final Listener listener;
    private final Shizuku.UserServiceArgs serviceArgs;
    private final Object pushCacheLock = new Object();
    private final SlotSnapshot[] lastPushed = new SlotSnapshot[]{
            new SlotSnapshot(), new SlotSnapshot(), new SlotSnapshot()
    };

    private volatile IUinputBridgeService remote;
    private volatile BridgeMode desiredMode = BridgeMode.COMBINED;
    private volatile boolean uiActive;
    private volatile boolean started;
    private boolean binding;

    private final IRumbleCallback.Stub rumbleStub = new IRumbleCallback.Stub() {
        @Override
        public void onRumble(int source, int strongMagnitude, int weakMagnitude, int durationMs) {
            listener.onUinputRumble(source, strongMagnitude, weakMagnitude, durationMs);
        }
    };

    private final Shizuku.OnBinderReceivedListener binderReceivedListener;
    private final Shizuku.OnBinderDeadListener binderDeadListener;
    private final Shizuku.OnRequestPermissionResultListener permissionListener;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            binding = false;
            if (binder == null || !binder.pingBinder()) {
                fail("Shizuku UserService returned an invalid Binder");
                return;
            }
            IUinputBridgeService service = IUinputBridgeService.Stub.asInterface(binder);
            remote = service;
            invalidatePushCache();
            worker.post(() -> initConnectedService(service));
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            binding = false;
            remote = null;
            invalidatePushCache();
            fail("Shizuku UserService disconnected");
        }
    };

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            IUinputBridgeService service = remote;
            if (!started || service == null) {
                return;
            }
            pollRemote(service);
            worker.postDelayed(this, uiActive ? FOREGROUND_POLL_MS : BACKGROUND_POLL_MS);
        }
    };

    public ShizukuUinputClient(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
        workerThread = new HandlerThread("joycon2-shizuku-client", Process.THREAD_PRIORITY_DISPLAY);
        workerThread.start();
        worker = new Handler(workerThread.getLooper());
        serviceArgs = new Shizuku.UserServiceArgs(new ComponentName(
                BuildConfig.APPLICATION_ID,
                ShizukuUinputService.class.getName()
        ))
                .daemon(false)
                .processNameSuffix("uinput")
                .debuggable(false)
                .version(BuildConfig.VERSION_CODE);
        binderReceivedListener = () -> {
            this.listener.onUinputLog("Shizuku connected");
            ensurePermissionAndBind(false);
        };
        binderDeadListener = () -> {
            binding = false;
            remote = null;
            this.listener.onUinputStatus(
                    BridgeStage.SHIZUKU_STOPPED,
                    desiredMode,
                    AppLocaleHelper.getString(appContext, R.string.shizuku_detail_stopped),
                    0L,
                    -1,
                    false
            );
        };
        permissionListener = (requestCode, grantResult) -> {
            if (requestCode != REQUEST_SHIZUKU_PERMISSION) {
                return;
            }
            if (grantResult == PERMISSION_GRANTED) {
                this.listener.onUinputLog("Shizuku permission granted");
                bindService();
            } else {
                this.listener.onUinputStatus(
                        BridgeStage.PERMISSION_REQUIRED,
                        desiredMode,
                        AppLocaleHelper.getString(appContext, R.string.shizuku_detail_denied),
                        0L,
                        currentUid(),
                        false
                );
            }
        };
    }

    public void start(BridgeMode initialMode) {
        if (started) {
            return;
        }
        started = true;
        desiredMode = initialMode == null ? BridgeMode.COMBINED : initialMode;
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener);
        Shizuku.addBinderDeadListener(binderDeadListener);
        Shizuku.addRequestPermissionResultListener(permissionListener);
        ensurePermissionAndBind(true);
    }

    public void selectMode(BridgeMode mode) {
        desiredMode = mode == null ? BridgeMode.COMBINED : mode;
        IUinputBridgeService service = remote;
        if (service != null) {
            worker.post(() -> applyModeNow(service));
        } else {
            ensurePermissionAndBind(true);
        }
    }

    public void retry() {
        ensurePermissionAndBind(true);
        IUinputBridgeService service = remote;
        if (service != null) {
            worker.post(() -> applyModeNow(service));
        }
    }

    public void setUiActive(boolean active) {
        if (uiActive == active) {
            return;
        }
        uiActive = active;
        if (!started || remote == null) {
            return;
        }
        worker.removeCallbacks(pollTask);
        worker.postDelayed(pollTask, active ? 0L : BACKGROUND_POLL_MS);
    }

    /**
     * Direct fire-and-forget Binder IPC from the BLE GATT callback thread (no queue hop).
     * Deduplicates unchanged frames before crossing Binder IPC to cut cross-process wakeups
     * and lock contention under heavy game load.
     */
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
        IUinputBridgeService service = remote;
        if (service == null) {
            return;
        }
        if (slot >= 0 && slot < SLOT_COUNT) {
            synchronized (pushCacheLock) {
                SlotSnapshot prev = lastPushed[slot];
                if (prev.matches(buttons, hatX, hatY, lx, ly, rx, ry, brake, gas)) {
                    return;
                }
                prev.store(buttons, hatX, hatY, lx, ly, rx, ry, brake, gas);
            }
        }
        try {
            service.pushState(slot, buttons, hatX, hatY, lx, ly, rx, ry, brake, gas);
        } catch (RemoteException | RuntimeException ignored) {
            invalidatePushCache();
        }
    }

    private void invalidatePushCache() {
        synchronized (pushCacheLock) {
            for (SlotSnapshot snapshot : lastPushed) {
                snapshot.invalidate();
            }
        }
    }

    public boolean testVirtualRumble() {
        IUinputBridgeService service = remote;
        if (service == null) {
            return false;
        }
        worker.post(() -> {
            if (remote != service) {
                return;
            }
            try {
                String res = service.testVirtualRumble();
                if (res != null) {
                    listener.onUinputLog(res);
                }
            } catch (RemoteException | RuntimeException error) {
                listener.onUinputLog("FF_RUMBLE test failed: " + safeMessage(error));
            }
        });
        return true;
    }

    public void stop() {
        if (!started) {
            return;
        }
        started = false;
        worker.removeCallbacksAndMessages(null);
        IUinputBridgeService service = remote;
        remote = null;
        invalidatePushCache();
        if (service != null) {
            try {
                service.registerRumbleCallback(null);
            } catch (RemoteException ignored) {
            }
            try {
                service.stopMode();
            } catch (RemoteException ignored) {
            }
        }
        try {
            if (Shizuku.pingBinder()) {
                Shizuku.unbindUserService(serviceArgs, connection, true);
            }
        } catch (RuntimeException ignored) {
        }
        Shizuku.removeBinderReceivedListener(binderReceivedListener);
        Shizuku.removeBinderDeadListener(binderDeadListener);
        Shizuku.removeRequestPermissionResultListener(permissionListener);
        workerThread.quitSafely();
    }

    private void initConnectedService(IUinputBridgeService service) {
        try {
            String probe = service.probe();
            if (probe == null || probe.startsWith("Error:")) {
                fail(probe == null ? "Shizuku probe returned no response" : probe);
                return;
            }
            listener.onUinputLog("Virtual gamepad backend ready: " + probe);
            service.registerRumbleCallback(rumbleStub);
            applyModeNow(service);
            worker.removeCallbacks(pollTask);
            worker.postDelayed(pollTask, uiActive ? FOREGROUND_POLL_MS : BACKGROUND_POLL_MS);
        } catch (RemoteException | RuntimeException error) {
            fail("Shizuku initialization failed: " + safeMessage(error));
        }
    }

    private void applyModeNow(IUinputBridgeService service) {
        if (remote != service) {
            return;
        }
        BridgeMode target = desiredMode;
        try {
            String result = service.startMode(target.code(), true);
            if (result == null || result.startsWith("Error:")) {
                fail(result == null ? "Failed to switch mode" : result);
                return;
            }
            invalidatePushCache();
            listener.onUinputLog("Virtual gamepad mode switched: " + result);
            pollRemote(service);
        } catch (RemoteException | RuntimeException error) {
            fail("Mode switch error: " + safeMessage(error));
        }
    }

    private void pollRemote(IUinputBridgeService service) {
        try {
            int code = service.getActiveMode();
            BridgeMode active = code == 0 ? desiredMode : BridgeMode.fromCode(code);
            boolean grabbed = service.isPhysicalGrabbed();
            long reports = service.getReportCount();
            String detail = service.getStatus();
            BridgeStage stage = (detail != null && detail.startsWith("Error:"))
                    ? BridgeStage.ERROR
                    : BridgeStage.ACTIVE;
            listener.onUinputStatus(stage, active, detail, reports, currentUid(), grabbed);
        } catch (RemoteException | RuntimeException error) {
            fail("Shizuku status query failed: " + safeMessage(error));
        }
    }

    private void ensurePermissionAndBind(boolean allowRequest) {
        if (!started) {
            return;
        }
        if (!Shizuku.pingBinder()) {
            listener.onUinputStatus(
                    BridgeStage.SHIZUKU_STOPPED,
                    desiredMode,
                    AppLocaleHelper.getString(appContext, R.string.shizuku_detail_start_first),
                    0L,
                    -1,
                    false
            );
            return;
        }
        if (Shizuku.isPreV11()) {
            fail(AppLocaleHelper.getString(appContext, R.string.shizuku_detail_v11_required));
            return;
        }
        if (Shizuku.checkSelfPermission() != PERMISSION_GRANTED) {
            listener.onUinputStatus(
                    BridgeStage.PERMISSION_REQUIRED,
                    desiredMode,
                    AppLocaleHelper.getString(appContext, R.string.shizuku_detail_waiting_perm),
                    0L,
                    currentUid(),
                    false
            );
            if (allowRequest && !Shizuku.shouldShowRequestPermissionRationale()) {
                try {
                    Shizuku.requestPermission(REQUEST_SHIZUKU_PERMISSION);
                } catch (RuntimeException error) {
                    fail("Failed to request Shizuku permission: " + safeMessage(error));
                }
            }
            return;
        }
        bindService();
    }

    private void bindService() {
        if (remote != null || binding) {
            return;
        }
        binding = true;
        listener.onUinputStatus(
                BridgeStage.CONNECTING_SHIZUKU,
                desiredMode,
                AppLocaleHelper.getString(appContext, R.string.shizuku_detail_starting_backend),
                0L,
                currentUid(),
                false
        );
        try {
            Shizuku.bindUserService(serviceArgs, connection);
        } catch (RuntimeException error) {
            binding = false;
            fail("Failed to bind Shizuku UserService: " + safeMessage(error));
        }
    }

    private void fail(String message) {
        listener.onUinputLog(message);
        listener.onUinputStatus(BridgeStage.ERROR, desiredMode, message, 0L, currentUid(), false);
    }

    private static int currentUid() {
        try {
            return Shizuku.pingBinder() ? Shizuku.getUid() : -1;
        } catch (RuntimeException ignored) {
            return -1;
        }
    }

    private static String safeMessage(Throwable error) {
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }
}
