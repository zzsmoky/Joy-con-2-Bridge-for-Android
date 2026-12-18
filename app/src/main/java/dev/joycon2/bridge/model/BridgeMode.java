package dev.joycon2.bridge.model;

/** Supported virtual gamepad topologies. */
public enum BridgeMode {
    COMBINED(1),
    DUAL(2);

    private final int code;

    BridgeMode(int code) {
        this.code = code;
    }

    public int code() {
        return code;
    }

    public static BridgeMode fromCode(int code) {
        return code == DUAL.code ? DUAL : COMBINED;
    }
}
