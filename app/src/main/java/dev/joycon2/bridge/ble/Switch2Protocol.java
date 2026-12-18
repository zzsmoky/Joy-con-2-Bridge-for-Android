package dev.joycon2.bridge.ble;

import java.util.Locale;
import java.util.UUID;

/**
 * Nintendo Switch 2 (Joy-Con 2 / Pro Controller 2 / compatible Switch 2 BLE controllers)
 * native BLE GATT protocol encoder, zero-allocation report parser, and virtual gamepad mapper.
 *
 * <p>Implements the Switch 2 BLE GATT interface:
 * <ul>
 *   <li>Session control service {@code 00c5af5d-1964-4e30-8f51-1956f96bd280} ({@code 01 00} unlock).</li>
 *   <li>Nintendo Switch 2 service {@code ab7de9be-89fe-49ad-828f-118f09df7fd0} with native
 *       side-specific input reports ({@code 0x07} Left, {@code 0x08} Right, {@code 0x09} Pro 2)
 *       and common report {@code 0x05}.</li>
 *   <li>Report-rate descriptor {@code 679d5510-5a24-4dee-9557-95df80486ecb} ({@code 85 00}).</li>
 *   <li>Command sequence ({@code 0x07 0x01} init, {@code 0x09 0x07} solid Player LED to prevent
 *       pairing sleep timeout, {@code 0x0C 0x02/0x04} feature enable, {@code 0x0A 0x02} vibration).</li>
 * </ul>
 */
public final class Switch2Protocol {
    public static final int SIDE_LEFT = 1;
    public static final int SIDE_RIGHT = 2;

    // Virtual uinput button bits matching kVirtualButtonCodes in joycon2_uinput.cpp.
    public static final int VBTN_A = 1 << 0;
    public static final int VBTN_B = 1 << 1;
    public static final int VBTN_C = 1 << 2;
    public static final int VBTN_X = 1 << 3;
    public static final int VBTN_Y = 1 << 4;
    public static final int VBTN_Z = 1 << 5;
    public static final int VBTN_L1 = 1 << 6;
    public static final int VBTN_R1 = 1 << 7;
    public static final int VBTN_L2 = 1 << 8;
    public static final int VBTN_R2 = 1 << 9;
    public static final int VBTN_SELECT = 1 << 10;
    public static final int VBTN_START = 1 << 11;
    public static final int VBTN_MODE = 1 << 12;
    public static final int VBTN_THUMBL = 1 << 13;
    public static final int VBTN_THUMBR = 1 << 14;

    public static final int STICK_OUT_MAX = 32767;

    public static final UUID CCCD_UUID =
            UUID.fromString("00002902-0000-1000-8000-00805F9B34FB");

    public static final UUID SESSION_CONTROL_SERVICE_UUID =
            UUID.fromString("00c5af5d-1964-4e30-8f51-1956f96bd280");
    public static final UUID SESSION_CONTROL_WRITE_UUID =
            UUID.fromString("00c5af5d-1964-4e30-8f51-1956f96bd282");

    public static final UUID NINTENDO_SERVICE_UUID =
            UUID.fromString("ab7de9be-89fe-49ad-828f-118f09df7fd0");
    public static final UUID INPUT_REPORT_UUID =
            UUID.fromString("ab7de9be-89fe-49ad-828f-118f09df7fd2"); // Report 0x05 (Common)
    public static final UUID INPUT_REPORT_LEFT_UUID =
            UUID.fromString("cc1bbbb5-7354-4d32-a716-a81cb241a32a"); // Report 0x07 (JC2 L)
    public static final UUID INPUT_REPORT_RIGHT_UUID =
            UUID.fromString("d5a9e01e-2ffc-4cca-b20c-8b67142bf442"); // Report 0x08 (JC2 R)
    public static final UUID INPUT_REPORT_PRO2_UUID =
            UUID.fromString("7492866c-ec3e-4619-8258-32755ffcc0f8"); // Report 0x09 (Pro 2)

    public static final UUID REPORT_RATE_DESCRIPTOR_UUID =
            UUID.fromString("679d5510-5a24-4dee-9557-95df80486ecb");

    public static final UUID WRITE_COMMAND_UUID =
            UUID.fromString("649d4ac9-8eb7-4e6c-af44-1ea54fe5f005");
    public static final UUID CMD_RESPONSE_UUID =
            UUID.fromString("c765a961-d9d8-4d36-a20a-5315b111836a");
    public static final UUID CMD_RESPONSE_LEFT_UUID =
            UUID.fromString("63a3810f-aec7-474b-9010-3d52403cb996");
    public static final UUID CMD_RESPONSE_RIGHT_UUID =
            UUID.fromString("640ca58e-0e88-410c-a7f3-426faf2b690b");

    public static final UUID OUTPUT_LEFT_UUID =
            UUID.fromString("289326cb-a471-485d-a8f4-240c14f18241");
    public static final UUID OUTPUT_RIGHT_UUID =
            UUID.fromString("fa19b0fb-cd1f-46a7-84a1-bbb09e00c149");
    public static final UUID VIBRATION_LEFT_UUID =
            UUID.fromString("ce49a830-dced-48ae-931e-c8cf88aadbea");
    public static final UUID VIBRATION_RIGHT_UUID =
            UUID.fromString("65a724b3-f1e7-4a61-8078-a342376b27ff");

    public static final UUID DEVICE_INFO_SERVICE_UUID =
            UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb");
    public static final UUID PNP_ID_UUID =
            UUID.fromString("00002a50-0000-1000-8000-00805f9b34fb");

    public static final int NINTENDO_COMPANY_ID = 0x0553;
    public static final int BLE_REPORT_LENGTH = 62;
    public static final int SENTINEL_STICK_VALUE = 0x7FF;

    // Feature flags for Command 0x0C (Buttons | Analog Sticks | Rumble = 0x23).
    public static final int FEATURE_BUTTONS = 0x01;
    public static final int FEATURE_STICKS = 0x02;
    public static final int FEATURE_IMU = 0x04;
    public static final int FEATURE_MOUSE = 0x10;
    public static final int FEATURE_RUMBLE = 0x20;
    public static final int FEATURE_MASK_LOW_LATENCY =
            FEATURE_BUTTONS | FEATURE_STICKS | FEATURE_RUMBLE;

    // Player LED bitmasks for Command 0x09 Subcommand 0x07 (4 horizontal LEDs).
    public static final int PLAYER_LED_1 = 0x01; // [1 0 0 0] Player 1
    public static final int PLAYER_LED_2 = 0x03; // [1 1 0 0] Player 2

    // Vibration sample IDs for Command 0x0A Subcommand 0x02.
    public static final int VIB_SAMPLE_STOP = 0x00;
    public static final int VIB_SAMPLE_LOW_BUZZ = 0x01;
    public static final int VIB_SAMPLE_CONNECT_CLICK = 0x03;
    public static final int VIB_SAMPLE_STRONG_CLICK = 0x05;

    // Full 12-bit Switch 2 analog stick range (0 .. 2048 .. 4095).
    public static final int STICK_MIN = 0;
    public static final int STICK_CENTER = 2048;
    public static final int STICK_MAX = 4095;
    public static final float DEFAULT_STICK_DEAD_ZONE = 0.035f;

    // Unified 32-bit Switch 2 button bitmask (matches Report 0x05 bit layout).
    public static final long BTN_Y = 1L << 0;
    public static final long BTN_X = 1L << 1;
    public static final long BTN_B = 1L << 2;
    public static final long BTN_A = 1L << 3;
    public static final long BTN_RIGHT_SR = 1L << 4;
    public static final long BTN_RIGHT_SL = 1L << 5;
    public static final long BTN_R = 1L << 6;
    public static final long BTN_ZR = 1L << 7;
    public static final long BTN_MINUS = 1L << 8;
    public static final long BTN_PLUS = 1L << 9;
    public static final long BTN_RIGHT_STICK = 1L << 10;
    public static final long BTN_LEFT_STICK = 1L << 11;
    public static final long BTN_HOME = 1L << 12;
    public static final long BTN_CAPTURE = 1L << 13;
    public static final long BTN_C = 1L << 14;
    public static final long BTN_DPAD_DOWN = 1L << 16;
    public static final long BTN_DPAD_UP = 1L << 17;
    public static final long BTN_DPAD_RIGHT = 1L << 18;
    public static final long BTN_DPAD_LEFT = 1L << 19;
    public static final long BTN_LEFT_SR = 1L << 20;
    public static final long BTN_LEFT_SL = 1L << 21;
    public static final long BTN_L = 1L << 22;
    public static final long BTN_ZL = 1L << 23;
    public static final long BTN_GRIP_RIGHT = 1L << 24;
    public static final long BTN_GRIP_LEFT = 1L << 25;

    private static final long LEFT_EXCLUSIVE_BITS =
            BTN_DPAD_DOWN | BTN_DPAD_UP | BTN_DPAD_RIGHT | BTN_DPAD_LEFT
                    | BTN_LEFT_SR | BTN_LEFT_SL | BTN_L | BTN_ZL
                    | BTN_MINUS | BTN_LEFT_STICK | BTN_CAPTURE | BTN_GRIP_LEFT;

    private static final long RIGHT_EXCLUSIVE_BITS =
            BTN_Y | BTN_X | BTN_B | BTN_A
                    | BTN_RIGHT_SR | BTN_RIGHT_SL | BTN_R | BTN_ZR
                    | BTN_PLUS | BTN_RIGHT_STICK | BTN_HOME | BTN_C | BTN_GRIP_RIGHT;

    /** Zero-allocation output frame matching joycon2_uinput.cpp VirtualState. */
    public static final class VirtualOutput {
        public int buttons;
        public int hatX;
        public int hatY;
        public int lx;
        public int ly;
        public int rx;
        public int ry;
        public int brake;
        public int gas;

        public void reset() {
            buttons = 0;
            hatX = 0;
            hatY = 0;
            lx = 0;
            ly = 0;
            rx = 0;
            ry = 0;
            brake = 0;
            gas = 0;
        }
    }

    /** Zero-allocation Switch 2 input frame reused per BLE session. */
    public static final class MutableInputFrame {
        public long buttons;
        public int rawLeftX;
        public int rawLeftY;
        public int rawRightX;
        public int rawRightY;
        public int leftX = STICK_CENTER;
        public int leftY = STICK_CENTER;
        public int rightX = STICK_CENTER;
        public int rightY = STICK_CENTER;
        public int batteryLevel = -1;

        public void reset() {
            buttons = 0L;
            rawLeftX = 0;
            rawLeftY = 0;
            rawRightX = 0;
            rawRightY = 0;
            leftX = STICK_CENTER;
            leftY = STICK_CENTER;
            rightX = STICK_CENTER;
            rightY = STICK_CENTER;
            batteryLevel = -1;
        }

        public void copyFrom(MutableInputFrame other) {
            buttons = other.buttons;
            rawLeftX = other.rawLeftX;
            rawLeftY = other.rawLeftY;
            rawRightX = other.rawRightX;
            rawRightY = other.rawRightY;
            leftX = other.leftX;
            leftY = other.leftY;
            rightX = other.rightX;
            rightY = other.rightY;
            batteryLevel = other.batteryLevel;
        }
    }

    private Switch2Protocol() {
    }

    public static byte[] buildSessionControlEnable() {
        return new byte[]{0x01, 0x00};
    }

    public static byte[] buildReportRateConfig() {
        return new byte[]{(byte) 0x85, 0x00};
    }

    /** Command {@code 0x07 0x01}: first handshake command sent during official Switch 2 init. */
    public static byte[] buildInitHandshake() {
        return new byte[]{0x07, (byte) 0x91, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00};
    }

    /** Returns the Nintendo Switch 2 player LED bitmask: 1P (0x01) in Combined, 1P/2P (0x01/0x03) in Dual. */
    public static int playerLedMaskFor(int side, boolean dualMode) {
        return (dualMode && side == SIDE_RIGHT) ? PLAYER_LED_2 : PLAYER_LED_1;
    }

    /** Command {@code 0x09 0x07}: sets solid player LED bitmask (prevents pairing sleep timeout). */
    public static byte[] buildSetPlayerLed(int ledMask) {
        return new byte[]{
                0x09, (byte) 0x91, 0x01, 0x07,
                0x00, 0x08, 0x00, 0x00,
                (byte) (ledMask & 0x0F), 0x00, 0x00, 0x00,
                0x00, 0x00, 0x00, 0x00
        };
    }

    /** Command {@code 0x0C 0x02}: sets active feature mask before enabling features. */
    public static byte[] buildSetFeatureMask(int featureFlags) {
        return new byte[]{
                0x0C, (byte) 0x91, 0x01, 0x02,
                0x00, 0x04, 0x00, 0x00,
                (byte) (featureFlags & 0xFF), 0x00, 0x00, 0x00
        };
    }

    /** Command {@code 0x0C 0x04}: enables features selected in {@link #buildSetFeatureMask(int)}. */
    public static byte[] buildEnableFeatures(int featureFlags) {
        return new byte[]{
                0x0C, (byte) 0x91, 0x01, 0x04,
                0x00, 0x04, 0x00, 0x00,
                (byte) (featureFlags & 0xFF), 0x00, 0x00, 0x00
        };
    }

    /** Command {@code 0x0A 0x02}: plays predefined Switch 2 haptic sample (0=stop, 1=buzz, 3=click, 5=strong). */
    public static byte[] buildPlayVibrationSample(int sampleId) {
        return new byte[]{
                0x0A, (byte) 0x91, 0x01, 0x02,
                0x00, 0x04, 0x00, 0x00,
                (byte) (sampleId & 0xFF), 0x00, 0x00, 0x00
        };
    }

    public static boolean isSwitch2InputUuid(UUID uuid) {
        return INPUT_REPORT_UUID.equals(uuid)
                || INPUT_REPORT_LEFT_UUID.equals(uuid)
                || INPUT_REPORT_RIGHT_UUID.equals(uuid)
                || INPUT_REPORT_PRO2_UUID.equals(uuid);
    }

    public static boolean isSwitch2Name(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        String normalized = name.toLowerCase(Locale.ROOT)
                .replace('\u2011', '-')
                .replace('\u2013', '-');
        return normalized.contains("joy-con 2")
                || normalized.contains("joycon 2")
                || normalized.contains("joy con 2")
                || normalized.contains("pro controller 2")
                || normalized.contains("nintendo switch 2");
    }

    public static int inferSideFromName(String name) {
        if (name == null || name.isEmpty()) {
            return 0;
        }
        String upper = name.toUpperCase(Locale.US).trim();
        if (upper.contains("(L)")
                || upper.contains("LEFT")
                || upper.endsWith("_L")
                || upper.endsWith("-L")
                || upper.endsWith(" L")) {
            return SIDE_LEFT;
        }
        if (upper.contains("(R)")
                || upper.contains("RIGHT")
                || upper.endsWith("_R")
                || upper.endsWith("-R")
                || upper.endsWith(" R")) {
            return SIDE_RIGHT;
        }
        return 0;
    }

    /** Nintendo Switch 2 BLE manufacturer data begins with {@code 01 00 03 7E}. */
    public static boolean looksLikeSwitch2ManufacturerData(byte[] data) {
        return data != null
                && data.length >= 6
                && (data[0] & 0xFF) == 0x01
                && (data[1] & 0xFF) == 0x00
                && (data[2] & 0xFF) == 0x03
                && (data[3] & 0xFF) == 0x7E;
    }

    /**
     * Checks whether a Switch 2 controller advertisement carries the {@code 0x81} "Wake Console"
     * flag (offset 9 after Company ID {@code 0x0553}).
     */
    public static boolean isWakeConsoleAdvertisement(byte[] data) {
        return looksLikeSwitch2ManufacturerData(data)
                && data.length >= 10
                && (data[9] & 0xFF) == 0x81;
    }

    /**
     * Builds the 12-byte Nintendo {@code 0x0553} Manufacturer Data payload sent by a Switch 2
     * console in {@code ADV_NONCONN_IND} to search for and wake a sleeping controller:
     * {@code 03 00 01 00 80 <6-byte controller MAC reversed> 01}.
     */
    public static byte[] buildWakeControllerManufacturerData(String macAddress) {
        if (macAddress == null) {
            return null;
        }
        String[] parts = macAddress.trim().split(":");
        if (parts.length != 6) {
            return null;
        }
        byte[] out = new byte[12];
        out[0] = 0x03;
        out[1] = 0x00;
        out[2] = 0x01;
        out[3] = 0x00;
        out[4] = (byte) 0x80;
        try {
            for (int i = 0; i < 6; i++) {
                out[5 + i] = (byte) Integer.parseInt(parts[5 - i], 16);
            }
        } catch (NumberFormatException error) {
            return null;
        }
        out[11] = 0x01;
        return out;
    }

    /**
     * Parses controller side from Switch 2 Nintendo BLE manufacturer data.
     *
     * <p>Observed live payload on Switch 2 hardware:
     * {@code 01 00 03 7E 05 67 20 ...} where bytes {@code [3..4] = 0x057E} (VID LE)
     * and bytes {@code [5..6] = 0x2067} (Joy-Con 2 Left PID LE) or {@code 0x2066} (Right PID LE).
     */
    public static int sideFromManufacturerData(byte[] data) {
        if (!looksLikeSwitch2ManufacturerData(data)) {
            return 0;
        }
        if (data.length >= 7) {
            int pidLe = (data[5] & 0xFF) | ((data[6] & 0xFF) << 8);
            int side = sideFromProductId(pidLe);
            if (side != 0) {
                return side;
            }
            int pidBe = ((data[5] & 0xFF) << 8) | (data[6] & 0xFF);
            side = sideFromProductId(pidBe);
            if (side != 0) {
                return side;
            }
        }
        int byte5 = data[5] & 0xFF;
        if (byte5 == 0x67) return SIDE_LEFT;
        if (byte5 == 0x66) return SIDE_RIGHT;
        int legacyLe = (data[4] & 0xFF) | (byte5 << 8);
        return sideFromProductId(legacyLe);
    }

    /**
     * Switch 2 PIDs are inverted relative to Switch 1:
     * Joy-Con 2 (L) = {@code 0x2067}, Joy-Con 2 (R) = {@code 0x2066}.
     */
    public static int sideFromProductId(int productId) {
        return switch (productId & 0xFFFF) {
            case 0x2067, 0x6720, 0x6705, 0x2006, 0x0620 -> SIDE_LEFT;
            case 0x2066, 0x6620, 0x6605, 0x2007, 0x0720 -> SIDE_RIGHT;
            default -> 0;
        };
    }

    /** Dispatches decoding to the exact Switch 2 HID report layout matching {@code charUuid}. */
    public static boolean parseInputReport(UUID charUuid, byte[] report, MutableInputFrame out) {
        if (INPUT_REPORT_LEFT_UUID.equals(charUuid)) {
            return parseReport07Left(report, out);
        }
        if (INPUT_REPORT_RIGHT_UUID.equals(charUuid)) {
            return parseReport08Right(report, out);
        }
        if (INPUT_REPORT_PRO2_UUID.equals(charUuid)) {
            return parseReport09Pro2(report, out);
        }
        return parseReport05Common(report, out);
    }

    /** Parses Switch 2 Common Input Report {@code 0x05} ({@code ab7de9be-...7fd2}). */
    public static boolean parseReport05Common(byte[] report, MutableInputFrame out) {
        if (report == null || out == null || report.length < 8) {
            return false;
        }
        boolean hasAttPrefix = report.length == BLE_REPORT_LENGTH + 1
                && (report[0] & 0xFF) == 0xA1;
        int offset = hasAttPrefix ? 1 : 0;
        if (report.length < offset + 8) {
            return false;
        }
        if ((report[offset] & 0xFF) == 0x21) {
            return false;
        }

        out.buttons = (report[offset + 4] & 0xFFL)
                | ((report[offset + 5] & 0xFFL) << 8)
                | ((report[offset + 6] & 0xFFL) << 16)
                | ((report[offset + 7] & 0xFFL) << 24);
        out.batteryLevel = -1;

        if (report.length >= offset + 16) {
            out.rawLeftX = unpackX(report, offset + 10);
            out.rawLeftY = unpackY(report, offset + 10);
            out.rawRightX = unpackX(report, offset + 13);
            out.rawRightY = unpackY(report, offset + 13);
            out.leftX = neutralizeMissingAxis(out.rawLeftX);
            out.leftY = neutralizeMissingAxis(out.rawLeftY);
            out.rightX = neutralizeMissingAxis(out.rawRightX);
            out.rightY = neutralizeMissingAxis(out.rawRightY);
        } else {
            clearSticks(out);
        }
        return true;
    }

    /**
     * Parses Joy-Con 2 (L) Input Report {@code 0x07} ({@code cc1bbbb5-7354-4d32-a716-a81cb241a32a}).
     *
     * <p>Layout: {@code [0]=counter, [1]=power, [2..3]=left buttons, [5..7]=left 12-bit stick}.
     */
    public static boolean parseReport07Left(byte[] report, MutableInputFrame out) {
        if (report == null || out == null || report.length < 8) {
            return false;
        }
        out.batteryLevel = (report[1] >> 2) & 0x0F;
        int b0 = report[2] & 0xFF;
        int b1 = report[3] & 0xFF;
        long mask = 0L;
        if ((b0 & 0x01) != 0) mask |= BTN_DPAD_DOWN;
        if ((b0 & 0x02) != 0) mask |= BTN_DPAD_RIGHT;
        if ((b0 & 0x04) != 0) mask |= BTN_DPAD_LEFT;
        if ((b0 & 0x08) != 0) mask |= BTN_DPAD_UP;
        if ((b0 & 0x10) != 0) mask |= BTN_L;
        if ((b0 & 0x20) != 0) mask |= BTN_ZL;
        if ((b0 & 0x40) != 0) mask |= BTN_MINUS;
        if ((b0 & 0x80) != 0) mask |= BTN_LEFT_STICK;
        if ((b1 & 0x01) != 0) mask |= BTN_CAPTURE;
        if ((b1 & 0x40) != 0) mask |= BTN_LEFT_SR;
        if ((b1 & 0x80) != 0) mask |= BTN_LEFT_SL;
        out.buttons = mask;

        out.rawLeftX = unpackX(report, 5);
        out.rawLeftY = unpackY(report, 5);
        out.rawRightX = 0;
        out.rawRightY = 0;
        // Report 0x07 carries only the real Left stick; 0x000 and 0x7FF are valid stick positions.
        out.leftX = out.rawLeftX;
        out.leftY = out.rawLeftY;
        out.rightX = STICK_CENTER;
        out.rightY = STICK_CENTER;
        return true;
    }

    /**
     * Parses Joy-Con 2 (R) Input Report {@code 0x08} ({@code d5a9e01e-2ffc-4cca-b20c-8b67142bf442}).
     *
     * <p>Layout: {@code [0]=counter, [1]=power, [2..3]=right buttons, [5..7]=right 12-bit stick}.
     */
    public static boolean parseReport08Right(byte[] report, MutableInputFrame out) {
        if (report == null || out == null || report.length < 8) {
            return false;
        }
        out.batteryLevel = (report[1] >> 2) & 0x0F;
        int b0 = report[2] & 0xFF;
        int b1 = report[3] & 0xFF;
        long mask = 0L;
        if ((b0 & 0x01) != 0) mask |= BTN_B;
        if ((b0 & 0x02) != 0) mask |= BTN_A;
        if ((b0 & 0x04) != 0) mask |= BTN_Y;
        if ((b0 & 0x08) != 0) mask |= BTN_X;
        if ((b0 & 0x10) != 0) mask |= BTN_R;
        if ((b0 & 0x20) != 0) mask |= BTN_ZR;
        if ((b0 & 0x40) != 0) mask |= BTN_PLUS;
        if ((b0 & 0x80) != 0) mask |= BTN_RIGHT_STICK;
        if ((b1 & 0x01) != 0) mask |= BTN_HOME;
        if ((b1 & 0x10) != 0) mask |= BTN_C;
        if ((b1 & 0x40) != 0) mask |= BTN_RIGHT_SR;
        if ((b1 & 0x80) != 0) mask |= BTN_RIGHT_SL;
        out.buttons = mask;

        out.rawLeftX = 0;
        out.rawLeftY = 0;
        out.rawRightX = unpackX(report, 5);
        out.rawRightY = unpackY(report, 5);
        out.leftX = STICK_CENTER;
        out.leftY = STICK_CENTER;
        // Report 0x08 carries only the real Right stick; 0x000 and 0x7FF are valid stick positions.
        out.rightX = out.rawRightX;
        out.rightY = out.rawRightY;
        return true;
    }

    /**
     * Parses Pro Controller 2 Input Report {@code 0x09} ({@code 7492866c-ec3e-4619-8258-32755ffcc0f8}).
     *
     * <p>Layout: {@code [0]=counter, [1]=power, [2..4]=24-bit buttons, [5..7]=L stick, [8..10]=R stick}.
     */
    public static boolean parseReport09Pro2(byte[] report, MutableInputFrame out) {
        if (report == null || out == null || report.length < 11) {
            return false;
        }
        out.batteryLevel = (report[1] >> 2) & 0x0F;
        int b0 = report[2] & 0xFF;
        int b1 = report[3] & 0xFF;
        int b2 = report[4] & 0xFF;
        long mask = 0L;
        if ((b0 & 0x01) != 0) mask |= BTN_B;
        if ((b0 & 0x02) != 0) mask |= BTN_A;
        if ((b0 & 0x04) != 0) mask |= BTN_Y;
        if ((b0 & 0x08) != 0) mask |= BTN_X;
        if ((b0 & 0x10) != 0) mask |= BTN_R;
        if ((b0 & 0x20) != 0) mask |= BTN_ZR;
        if ((b0 & 0x40) != 0) mask |= BTN_PLUS;
        if ((b0 & 0x80) != 0) mask |= BTN_RIGHT_STICK;
        if ((b1 & 0x01) != 0) mask |= BTN_DPAD_DOWN;
        if ((b1 & 0x02) != 0) mask |= BTN_DPAD_RIGHT;
        if ((b1 & 0x04) != 0) mask |= BTN_DPAD_LEFT;
        if ((b1 & 0x08) != 0) mask |= BTN_DPAD_UP;
        if ((b1 & 0x10) != 0) mask |= BTN_L;
        if ((b1 & 0x20) != 0) mask |= BTN_ZL;
        if ((b1 & 0x40) != 0) mask |= BTN_MINUS;
        if ((b1 & 0x80) != 0) mask |= BTN_LEFT_STICK;
        if ((b2 & 0x01) != 0) mask |= BTN_HOME;
        if ((b2 & 0x02) != 0) mask |= BTN_CAPTURE;
        if ((b2 & 0x04) != 0) mask |= BTN_GRIP_RIGHT;
        if ((b2 & 0x08) != 0) mask |= BTN_GRIP_LEFT;
        if ((b2 & 0x10) != 0) mask |= BTN_C;
        out.buttons = mask;

        out.rawLeftX = unpackX(report, 5);
        out.rawLeftY = unpackY(report, 5);
        out.rawRightX = unpackX(report, 8);
        out.rawRightY = unpackY(report, 8);
        out.leftX = out.rawLeftX;
        out.leftY = out.rawLeftY;
        out.rightX = out.rawRightX;
        out.rightY = out.rawRightY;
        return true;
    }

    public static int inferSideFromFrame(MutableInputFrame frame) {
        if (frame == null) {
            return 0;
        }
        boolean leftBtn = (frame.buttons & LEFT_EXCLUSIVE_BITS) != 0L;
        boolean rightBtn = (frame.buttons & RIGHT_EXCLUSIVE_BITS) != 0L;
        if (leftBtn && !rightBtn) {
            return SIDE_LEFT;
        }
        if (rightBtn && !leftBtn) {
            return SIDE_RIGHT;
        }
        boolean leftStick = axisPresent(frame.rawLeftX) || axisPresent(frame.rawLeftY);
        boolean rightStick = axisPresent(frame.rawRightX) || axisPresent(frame.rawRightY);
        if (leftStick && !rightStick) {
            return SIDE_LEFT;
        }
        if (rightStick && !leftStick) {
            return SIDE_RIGHT;
        }
        return 0;
    }

    public static float normalizeStick12(int raw) {
        return normalizeStick12(raw, DEFAULT_STICK_DEAD_ZONE);
    }

    public static float normalizeStick12(int raw, float deadzone) {
        int delta = raw - STICK_CENTER;
        float normalized = delta >= 0
                ? delta / (float) (STICK_MAX - STICK_CENTER)
                : delta / (float) (STICK_CENTER - STICK_MIN);
        normalized = Math.max(-1f, Math.min(1f, normalized));
        float dz = Math.max(0f, Math.min(0.20f, deadzone));
        if (dz <= 0f) {
            return normalized;
        }
        float magnitude = Math.abs(normalized);
        if (magnitude <= dz) {
            return 0f;
        }
        float rescaled = (magnitude - dz) / (1f - dz);
        return Math.copySign(Math.min(1f, rescaled), normalized);
    }

    public static int scaleStickAxis(float normalized) {
        float clamped = Math.max(-1f, Math.min(1f, normalized));
        return Math.max(-STICK_OUT_MAX, Math.min(STICK_OUT_MAX, Math.round(clamped * STICK_OUT_MAX)));
    }

    public static void mapCombined(
            MutableInputFrame left,
            boolean leftConnected,
            MutableInputFrame right,
            boolean rightConnected,
            boolean swapAB,
            boolean swapXY,
            VirtualOutput out
    ) {
        mapCombined(left, leftConnected, right, rightConnected, swapAB, swapXY, DEFAULT_STICK_DEAD_ZONE, out);
    }

    public static void mapCombined(
            MutableInputFrame left,
            boolean leftConnected,
            MutableInputFrame right,
            boolean rightConnected,
            boolean swapAB,
            boolean swapXY,
            float stickDeadzone,
            VirtualOutput out
    ) {
        out.reset();
        long keys = 0L;
        if (leftConnected && left != null) {
            keys |= left.buttons;
        }
        if (rightConnected && right != null) {
            keys |= right.buttons;
        }

        int lxRaw = STICK_CENTER;
        int lyRaw = STICK_CENTER;
        int rxRaw = STICK_CENTER;
        int ryRaw = STICK_CENTER;

        if (leftConnected && left != null) {
            lxRaw = left.leftX;
            lyRaw = left.leftY;
            if (!rightConnected && (axisPresent(left.rawRightX) || axisPresent(left.rawRightY))) {
                rxRaw = left.rightX;
                ryRaw = left.rightY;
            }
        }
        if (rightConnected && right != null) {
            rxRaw = right.rightX;
            ryRaw = right.rightY;
            if (!leftConnected && (axisPresent(right.rawLeftX) || axisPresent(right.rawLeftY))) {
                lxRaw = right.leftX;
                lyRaw = right.leftY;
            }
        }

        int buttons = 0;
        if ((keys & (swapAB ? BTN_B : BTN_A)) != 0L) buttons |= VBTN_A;
        if ((keys & (swapAB ? BTN_A : BTN_B)) != 0L) buttons |= VBTN_B;
        if ((keys & (swapXY ? BTN_Y : BTN_X)) != 0L) buttons |= VBTN_X;
        if ((keys & (swapXY ? BTN_X : BTN_Y)) != 0L) buttons |= VBTN_Y;
        if ((keys & BTN_L) != 0L) buttons |= VBTN_L1;
        if ((keys & BTN_R) != 0L) buttons |= VBTN_R1;
        if ((keys & BTN_ZL) != 0L) buttons |= VBTN_L2;
        if ((keys & BTN_ZR) != 0L) buttons |= VBTN_R2;
        if ((keys & BTN_MINUS) != 0L) buttons |= VBTN_SELECT;
        if ((keys & BTN_PLUS) != 0L) buttons |= VBTN_START;
        if ((keys & BTN_HOME) != 0L) buttons |= VBTN_MODE;
        if ((keys & BTN_CAPTURE) != 0L) buttons |= VBTN_Z;
        if ((keys & BTN_C) != 0L) buttons |= VBTN_C;
        if ((keys & BTN_LEFT_STICK) != 0L) buttons |= VBTN_THUMBL;
        if ((keys & BTN_RIGHT_STICK) != 0L) buttons |= VBTN_THUMBR;

        out.buttons = buttons;
        out.hatX = ((keys & BTN_DPAD_RIGHT) != 0L ? 1 : 0) - ((keys & BTN_DPAD_LEFT) != 0L ? 1 : 0);
        out.hatY = ((keys & BTN_DPAD_DOWN) != 0L ? 1 : 0) - ((keys & BTN_DPAD_UP) != 0L ? 1 : 0);
        // Nintendo 12-bit stick Y grows upward; Android / uinput ABS_Y grows downward.
        out.lx = scaleStickAxis(normalizeStick12(lxRaw, stickDeadzone));
        out.ly = scaleStickAxis(-normalizeStick12(lyRaw, stickDeadzone));
        out.rx = scaleStickAxis(normalizeStick12(rxRaw, stickDeadzone));
        out.ry = scaleStickAxis(-normalizeStick12(ryRaw, stickDeadzone));
        out.brake = (keys & BTN_ZL) != 0L ? 255 : 0;
        out.gas = (keys & BTN_ZR) != 0L ? 255 : 0;
    }

    public static void mapSidewaysLeft(
            MutableInputFrame left,
            boolean swapAB,
            boolean swapXY,
            VirtualOutput out
    ) {
        mapSidewaysLeft(left, swapAB, swapXY, DEFAULT_STICK_DEAD_ZONE, out);
    }

    public static void mapSidewaysLeft(
            MutableInputFrame left,
            boolean swapAB,
            boolean swapXY,
            float stickDeadzone,
            VirtualOutput out
    ) {
        out.reset();
        if (left == null) {
            return;
        }
        long keys = left.buttons;
        int buttons = 0;
        if ((keys & (swapAB ? BTN_DPAD_LEFT : BTN_DPAD_DOWN)) != 0L) buttons |= VBTN_A;
        if ((keys & (swapAB ? BTN_DPAD_DOWN : BTN_DPAD_LEFT)) != 0L) buttons |= VBTN_B;
        if ((keys & (swapXY ? BTN_DPAD_UP : BTN_DPAD_RIGHT)) != 0L) buttons |= VBTN_X;
        if ((keys & (swapXY ? BTN_DPAD_RIGHT : BTN_DPAD_UP)) != 0L) buttons |= VBTN_Y;
        if ((keys & BTN_LEFT_SL) != 0L) buttons |= VBTN_L1;
        if ((keys & BTN_LEFT_SR) != 0L) buttons |= VBTN_R1;
        if ((keys & BTN_L) != 0L) buttons |= VBTN_L2;
        if ((keys & BTN_ZL) != 0L) buttons |= VBTN_R2;
        if ((keys & BTN_MINUS) != 0L) buttons |= VBTN_SELECT;
        if ((keys & BTN_CAPTURE) != 0L) buttons |= VBTN_MODE;
        if ((keys & BTN_LEFT_STICK) != 0L) buttons |= VBTN_THUMBL;

        float x = normalizeStick12(left.leftX, stickDeadzone);
        float yDown = -normalizeStick12(left.leftY, stickDeadzone);
        out.buttons = buttons;
        out.lx = scaleStickAxis(yDown);
        out.ly = scaleStickAxis(-x);
        out.brake = (keys & BTN_L) != 0L ? 255 : 0;
        out.gas = (keys & BTN_ZL) != 0L ? 255 : 0;
    }

    public static void mapSidewaysRight(
            MutableInputFrame right,
            boolean swapAB,
            boolean swapXY,
            VirtualOutput out
    ) {
        mapSidewaysRight(right, swapAB, swapXY, DEFAULT_STICK_DEAD_ZONE, out);
    }

    public static void mapSidewaysRight(
            MutableInputFrame right,
            boolean swapAB,
            boolean swapXY,
            float stickDeadzone,
            VirtualOutput out
    ) {
        out.reset();
        if (right == null) {
            return;
        }
        long keys = right.buttons;
        int buttons = 0;
        if ((keys & (swapAB ? BTN_A : BTN_X)) != 0L) buttons |= VBTN_A;
        if ((keys & (swapAB ? BTN_X : BTN_A)) != 0L) buttons |= VBTN_B;
        if ((keys & (swapXY ? BTN_B : BTN_Y)) != 0L) buttons |= VBTN_X;
        if ((keys & (swapXY ? BTN_Y : BTN_B)) != 0L) buttons |= VBTN_Y;
        if ((keys & BTN_RIGHT_SL) != 0L) buttons |= VBTN_L1;
        if ((keys & BTN_RIGHT_SR) != 0L) buttons |= VBTN_R1;
        if ((keys & BTN_R) != 0L) buttons |= VBTN_L2;
        if ((keys & BTN_ZR) != 0L) buttons |= VBTN_R2;
        if ((keys & BTN_PLUS) != 0L) buttons |= VBTN_START;
        if ((keys & BTN_HOME) != 0L) buttons |= VBTN_MODE;
        if ((keys & BTN_RIGHT_STICK) != 0L) buttons |= VBTN_THUMBL;

        float x = normalizeStick12(right.rightX, stickDeadzone);
        float yDown = -normalizeStick12(right.rightY, stickDeadzone);
        out.buttons = buttons;
        out.lx = scaleStickAxis(-yDown);
        out.ly = scaleStickAxis(x);
        out.brake = (keys & BTN_R) != 0L ? 255 : 0;
        out.gas = (keys & BTN_ZR) != 0L ? 255 : 0;
    }

    public static String toHex(byte[] data, int maxLen) {
        if (data == null || data.length == 0) {
            return "";
        }
        int len = Math.min(data.length, maxLen);
        StringBuilder sb = new StringBuilder(len * 3);
        for (int i = 0; i < len; i++) {
            if (i > 0) sb.append(' ');
            int b = data[i] & 0xFF;
            if (b < 0x10) sb.append('0');
            sb.append(Integer.toHexString(b).toUpperCase(Locale.US));
        }
        return sb.toString();
    }

    private static void clearSticks(MutableInputFrame out) {
        out.rawLeftX = 0;
        out.rawLeftY = 0;
        out.rawRightX = 0;
        out.rawRightY = 0;
        out.leftX = STICK_CENTER;
        out.leftY = STICK_CENTER;
        out.rightX = STICK_CENTER;
        out.rightY = STICK_CENTER;
    }

    private static int unpackX(byte[] report, int start) {
        return (report[start] & 0xFF) | ((report[start + 1] & 0x0F) << 8);
    }

    private static int unpackY(byte[] report, int start) {
        return ((report[start + 1] & 0xFF) >> 4) | ((report[start + 2] & 0xFF) << 4);
    }

    private static int neutralizeMissingAxis(int value) {
        if (value == 0 || value == SENTINEL_STICK_VALUE) {
            return STICK_CENTER;
        }
        return value;
    }

    private static boolean axisPresent(int rawValue) {
        return rawValue != 0 && rawValue != SENTINEL_STICK_VALUE;
    }
}
