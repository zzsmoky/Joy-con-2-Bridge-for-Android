package dev.joycon2.bridge.model;

/** High-level lifecycle stage of the Shizuku + uinput bridge backend. */
public enum BridgeStage {
    CONNECTING_SHIZUKU,
    SHIZUKU_STOPPED,
    PERMISSION_REQUIRED,
    ACTIVE,
    ERROR
}
