package dev.joycon2.bridge.uinput;

oneway interface IRumbleCallback {
    void onRumble(int source, int strongMagnitude, int weakMagnitude, int durationMs);
}
