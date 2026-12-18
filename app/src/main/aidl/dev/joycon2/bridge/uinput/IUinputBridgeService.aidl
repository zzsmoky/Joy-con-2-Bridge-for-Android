package dev.joycon2.bridge.uinput;

import dev.joycon2.bridge.uinput.IRumbleCallback;

interface IUinputBridgeService {
    void destroy() = 16777114;

    String probe() = 1;
    String startMode(int mode, boolean grabClassicHid) = 2;
    void stopMode() = 3;
    int getActiveMode() = 4;
    boolean isPhysicalGrabbed() = 5;
    long getReportCount() = 6;
    String getStatus() = 7;
    oneway void pushState(int slot, int buttons, int hatX, int hatY,
            int lx, int ly, int rx, int ry, int brake, int gas) = 8;
    void registerRumbleCallback(IRumbleCallback callback) = 9;
    String testVirtualRumble() = 10;
}
