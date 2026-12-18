package dev.joycon2.bridge.model;

import java.util.Collections;
import java.util.List;

/** Immutable state snapshot emitted by {@code JoyCon2BridgeService} to the Material 3 UI. */
public final class BridgeState {
    private final BridgeStage stage;
    private final BridgeMode mode;
    private final boolean leftConnected;
    private final boolean rightConnected;
    private final String leftStatus;
    private final String rightStatus;
    private final boolean bleScanning;
    private final boolean blePermissionGranted;
    private final long virtualReports;
    private final int shizukuUid;
    private final boolean classicGrabbed;
    private final String detail;
    private final boolean swapAB;
    private final boolean swapXY;
    private final boolean dualLeftSwapAB;
    private final boolean dualLeftSwapXY;
    private final boolean dualRightSwapAB;
    private final boolean dualRightSwapXY;
    private final int stickDeadzonePercent;
    private final int screenOffDeepSleepMinutes;
    private final boolean wakeScreenOnController;
    private final boolean wakeControllerBeacon;
    private final List<String> logLines;

    public BridgeState(
            BridgeStage stage,
            BridgeMode mode,
            boolean leftConnected,
            boolean rightConnected,
            String leftStatus,
            String rightStatus,
            boolean bleScanning,
            boolean blePermissionGranted,
            long virtualReports,
            int shizukuUid,
            boolean classicGrabbed,
            String detail,
            boolean swapAB,
            boolean swapXY,
            boolean dualLeftSwapAB,
            boolean dualLeftSwapXY,
            boolean dualRightSwapAB,
            boolean dualRightSwapXY,
            int stickDeadzonePercent,
            int screenOffDeepSleepMinutes,
            boolean wakeScreenOnController,
            boolean wakeControllerBeacon,
            List<String> logLines
    ) {
        this.stage = stage;
        this.mode = mode;
        this.leftConnected = leftConnected;
        this.rightConnected = rightConnected;
        this.leftStatus = leftStatus == null ? "" : leftStatus;
        this.rightStatus = rightStatus == null ? "" : rightStatus;
        this.bleScanning = bleScanning;
        this.blePermissionGranted = blePermissionGranted;
        this.virtualReports = virtualReports;
        this.shizukuUid = shizukuUid;
        this.classicGrabbed = classicGrabbed;
        this.detail = detail == null ? "" : detail;
        this.swapAB = swapAB;
        this.swapXY = swapXY;
        this.dualLeftSwapAB = dualLeftSwapAB;
        this.dualLeftSwapXY = dualLeftSwapXY;
        this.dualRightSwapAB = dualRightSwapAB;
        this.dualRightSwapXY = dualRightSwapXY;
        this.stickDeadzonePercent = stickDeadzonePercent;
        this.screenOffDeepSleepMinutes = screenOffDeepSleepMinutes;
        this.wakeScreenOnController = wakeScreenOnController;
        this.wakeControllerBeacon = wakeControllerBeacon;
        this.logLines = logLines == null ? Collections.emptyList() : List.copyOf(logLines);
    }

    public BridgeStage stage() {
        return stage;
    }

    public BridgeMode mode() {
        return mode;
    }

    public boolean leftConnected() {
        return leftConnected;
    }

    public boolean rightConnected() {
        return rightConnected;
    }

    public int connectedCount() {
        return (leftConnected ? 1 : 0) + (rightConnected ? 1 : 0);
    }

    public String leftStatus() {
        return leftStatus;
    }

    public String rightStatus() {
        return rightStatus;
    }

    public boolean bleScanning() {
        return bleScanning;
    }

    public boolean blePermissionGranted() {
        return blePermissionGranted;
    }

    public long virtualReports() {
        return virtualReports;
    }

    public int shizukuUid() {
        return shizukuUid;
    }

    public boolean classicGrabbed() {
        return classicGrabbed;
    }

    public String detail() {
        return detail;
    }

    public boolean swapAB() {
        return swapAB;
    }

    public boolean swapXY() {
        return swapXY;
    }

    public boolean dualLeftSwapAB() {
        return dualLeftSwapAB;
    }

    public boolean dualLeftSwapXY() {
        return dualLeftSwapXY;
    }

    public boolean dualRightSwapAB() {
        return dualRightSwapAB;
    }

    public boolean dualRightSwapXY() {
        return dualRightSwapXY;
    }

    public int stickDeadzonePercent() {
        return stickDeadzonePercent;
    }

    public int screenOffDeepSleepMinutes() {
        return screenOffDeepSleepMinutes;
    }

    public boolean wakeScreenOnController() {
        return wakeScreenOnController;
    }

    public boolean wakeControllerBeacon() {
        return wakeControllerBeacon;
    }

    public List<String> logLines() {
        return Collections.unmodifiableList(logLines);
    }
}
