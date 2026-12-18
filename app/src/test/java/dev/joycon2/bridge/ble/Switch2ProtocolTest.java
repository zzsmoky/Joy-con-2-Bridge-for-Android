package dev.joycon2.bridge.ble;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class Switch2ProtocolTest {

    @Test
    public void manufacturerDataDetectsLeftAndRightSides() {
        byte[] leftLive = new byte[]{0x01, 0x00, 0x03, 0x7E, 0x05, 0x67, 0x20, 0x00};
        byte[] rightLive = new byte[]{0x01, 0x00, 0x03, 0x7E, 0x05, 0x66, 0x20, 0x00};
        byte[] leftTruncated = new byte[]{0x01, 0x00, 0x03, 0x7E, 0x05, 0x67};
        byte[] rightTruncated = new byte[]{0x01, 0x00, 0x03, 0x7E, 0x05, 0x66};
        byte[] noise = new byte[]{0x02, 0x00, 0x03, 0x7E, 0x05, 0x67, 0x20};

        assertTrue(Switch2Protocol.looksLikeSwitch2ManufacturerData(leftLive));
        assertEquals(Switch2Protocol.SIDE_LEFT, Switch2Protocol.sideFromManufacturerData(leftLive));
        assertEquals(Switch2Protocol.SIDE_RIGHT, Switch2Protocol.sideFromManufacturerData(rightLive));
        assertEquals(Switch2Protocol.SIDE_LEFT, Switch2Protocol.sideFromManufacturerData(leftTruncated));
        assertEquals(Switch2Protocol.SIDE_RIGHT, Switch2Protocol.sideFromManufacturerData(rightTruncated));
        assertFalse(Switch2Protocol.looksLikeSwitch2ManufacturerData(noise));

        assertEquals(Switch2Protocol.SIDE_LEFT, Switch2Protocol.inferSideFromName("Joy-Con 2 (L)"));
        assertEquals(Switch2Protocol.SIDE_RIGHT, Switch2Protocol.inferSideFromName("Joy-Con 2 (R)"));
        assertTrue(Switch2Protocol.isSwitch2Name("Joy-Con 2 (L)"));
        assertTrue(Switch2Protocol.isSwitch2Name("Pro Controller 2"));
    }

    @Test
    public void report07LeftAndReport08RightDecodeButtonsSticksAndBattery() {
        byte[] leftReport = new byte[16];
        leftReport[0] = 0x12;
        leftReport[1] = (byte) (8 << 2); // battery level 8
        leftReport[2] = (byte) (0x08 | 0x20 | 0x40); // Up + ZL + Minus
        leftReport[3] = (byte) (0x01 | 0x80); // Capture + SL
        packStick(leftReport, 5, 0, 4095); // full left (0x000 must NOT jump to center) & full up

        Switch2Protocol.MutableInputFrame left = new Switch2Protocol.MutableInputFrame();
        assertTrue(Switch2Protocol.parseInputReport(
                Switch2Protocol.INPUT_REPORT_LEFT_UUID, leftReport, left
        ));
        assertEquals(8, left.batteryLevel);
        assertEquals(
                Switch2Protocol.BTN_DPAD_UP | Switch2Protocol.BTN_ZL
                        | Switch2Protocol.BTN_MINUS | Switch2Protocol.BTN_CAPTURE
                        | Switch2Protocol.BTN_LEFT_SL,
                left.buttons
        );
        assertEquals(0, left.leftX);
        assertEquals(4095, left.leftY);

        byte[] rightReport = new byte[16];
        rightReport[0] = 0x34;
        rightReport[1] = (byte) (9 << 2); // battery level 9
        rightReport[2] = (byte) (0x02 | 0x20 | 0x40); // A + ZR + Plus
        rightReport[3] = (byte) (0x01 | 0x10 | 0x40); // Home + C + SR
        packStick(rightReport, 5, 4095, 0); // full right & full down (0x000 must NOT jump to center)

        Switch2Protocol.MutableInputFrame right = new Switch2Protocol.MutableInputFrame();
        assertTrue(Switch2Protocol.parseInputReport(
                Switch2Protocol.INPUT_REPORT_RIGHT_UUID, rightReport, right
        ));
        assertEquals(9, right.batteryLevel);
        assertEquals(
                Switch2Protocol.BTN_A | Switch2Protocol.BTN_ZR | Switch2Protocol.BTN_PLUS
                        | Switch2Protocol.BTN_HOME | Switch2Protocol.BTN_C
                        | Switch2Protocol.BTN_RIGHT_SR,
                right.buttons
        );
        assertEquals(4095, right.rightX);
        assertEquals(0, right.rightY);
    }

    @Test
    public void rollingA1FirstByteOn62ByteReport05DoesNotShiftOffset() {
        byte[] report = new byte[Switch2Protocol.BLE_REPORT_LENGTH];
        report[0] = (byte) 0xA1;
        long mask = Switch2Protocol.BTN_A | Switch2Protocol.BTN_ZR;
        putButtons(report, 4, mask);
        packStick(report, 10, 0x7FF, 0x7FF);
        packStick(report, 13, 4095, 4095);

        Switch2Protocol.MutableInputFrame frame = new Switch2Protocol.MutableInputFrame();
        assertTrue(Switch2Protocol.parseReport05Common(report, frame));
        assertEquals(mask, frame.buttons);
        assertEquals(Switch2Protocol.STICK_CENTER, frame.leftX);
        assertEquals(4095, frame.rightX);
        assertEquals(4095, frame.rightY);
        assertEquals(Switch2Protocol.SIDE_RIGHT, Switch2Protocol.inferSideFromFrame(frame));
    }

    @Test
    public void combinedMappingInvertsStickYAndSupportsFaceSwaps() {
        Switch2Protocol.MutableInputFrame left = new Switch2Protocol.MutableInputFrame();
        left.buttons = Switch2Protocol.BTN_DPAD_LEFT | Switch2Protocol.BTN_ZL | Switch2Protocol.BTN_L;
        left.leftX = 0;
        left.leftY = 4095;

        Switch2Protocol.MutableInputFrame right = new Switch2Protocol.MutableInputFrame();
        right.buttons = Switch2Protocol.BTN_A | Switch2Protocol.BTN_X | Switch2Protocol.BTN_ZR;
        right.rightX = 4095;
        right.rightY = 0;

        Switch2Protocol.VirtualOutput out = new Switch2Protocol.VirtualOutput();
        Switch2Protocol.mapCombined(left, true, right, true, false, false, out);

        assertEquals(-1, out.hatX);
        assertEquals(0, out.hatY);
        assertEquals(-32767, out.lx);
        assertEquals(-32767, out.ly);
        assertEquals(32767, out.rx);
        assertEquals(32767, out.ry);
        assertEquals(255, out.brake);
        assertEquals(255, out.gas);
        assertTrue((out.buttons & Switch2Protocol.VBTN_A) != 0);
        assertTrue((out.buttons & Switch2Protocol.VBTN_X) != 0);
        assertTrue((out.buttons & Switch2Protocol.VBTN_L1) != 0);

        Switch2Protocol.mapCombined(left, true, right, true, true, true, out);
        assertTrue((out.buttons & Switch2Protocol.VBTN_B) != 0);
        assertTrue((out.buttons & Switch2Protocol.VBTN_Y) != 0);
        assertEquals(0, out.buttons & Switch2Protocol.VBTN_A);
        assertEquals(0, out.buttons & Switch2Protocol.VBTN_X);
    }

    @Test
    public void sidewaysMappingRotatesSticksAndMapsSlSrToShoulders() {
        Switch2Protocol.MutableInputFrame left = new Switch2Protocol.MutableInputFrame();
        left.buttons = Switch2Protocol.BTN_DPAD_DOWN | Switch2Protocol.BTN_LEFT_SL | Switch2Protocol.BTN_LEFT_SR;
        left.leftX = 4095;
        left.leftY = Switch2Protocol.STICK_CENTER;

        Switch2Protocol.VirtualOutput out = new Switch2Protocol.VirtualOutput();
        Switch2Protocol.mapSidewaysLeft(left, false, false, out);
        assertTrue((out.buttons & Switch2Protocol.VBTN_A) != 0);
        assertTrue((out.buttons & Switch2Protocol.VBTN_L1) != 0);
        assertTrue((out.buttons & Switch2Protocol.VBTN_R1) != 0);
        assertEquals(0, out.lx);
        assertEquals(-32767, out.ly);

        Switch2Protocol.MutableInputFrame right = new Switch2Protocol.MutableInputFrame();
        right.buttons = Switch2Protocol.BTN_X | Switch2Protocol.BTN_RIGHT_SL | Switch2Protocol.BTN_RIGHT_SR;
        right.rightX = Switch2Protocol.STICK_CENTER;
        right.rightY = 4095;

        Switch2Protocol.mapSidewaysRight(right, false, false, out);
        assertTrue((out.buttons & Switch2Protocol.VBTN_A) != 0);
        assertTrue((out.buttons & Switch2Protocol.VBTN_L1) != 0);
        assertTrue((out.buttons & Switch2Protocol.VBTN_R1) != 0);
        assertEquals(32767, out.lx);
        assertEquals(0, out.ly);
    }

    @Test
    public void switch2InitAndVibrationCommandsMatchOfficialHeader() {
        byte[] led = Switch2Protocol.buildSetPlayerLed(Switch2Protocol.PLAYER_LED_1);
        assertEquals(16, led.length);
        assertEquals(0x09, led[0] & 0xFF);
        assertEquals(0x91, led[1] & 0xFF);
        assertEquals(0x01, led[2] & 0xFF);
        assertEquals(0x07, led[3] & 0xFF);
        assertEquals(0x01, led[8] & 0xFF);

        assertEquals(Switch2Protocol.PLAYER_LED_1,
                Switch2Protocol.playerLedMaskFor(Switch2Protocol.SIDE_LEFT, false));
        assertEquals(Switch2Protocol.PLAYER_LED_1,
                Switch2Protocol.playerLedMaskFor(Switch2Protocol.SIDE_RIGHT, false));
        assertEquals(Switch2Protocol.PLAYER_LED_1,
                Switch2Protocol.playerLedMaskFor(Switch2Protocol.SIDE_LEFT, true));
        assertEquals(Switch2Protocol.PLAYER_LED_2,
                Switch2Protocol.playerLedMaskFor(Switch2Protocol.SIDE_RIGHT, true));
        byte[] led2p = Switch2Protocol.buildSetPlayerLed(Switch2Protocol.PLAYER_LED_2);
        assertEquals(0x03, led2p[8] & 0xFF);

        byte[] feat = Switch2Protocol.buildEnableFeatures(Switch2Protocol.FEATURE_MASK_LOW_LATENCY);
        assertEquals(12, feat.length);
        assertEquals(0x0C, feat[0] & 0xFF);
        assertEquals(0x04, feat[3] & 0xFF);
        assertEquals(0x23, feat[8] & 0xFF);

        byte[] vib = Switch2Protocol.buildPlayVibrationSample(Switch2Protocol.VIB_SAMPLE_LOW_BUZZ);
        assertEquals(12, vib.length);
        assertEquals(0x0A, vib[0] & 0xFF);
        assertEquals(0x02, vib[3] & 0xFF);
        assertEquals(0x01, vib[8] & 0xFF);
    }

    @Test
    public void configurableStickDeadzoneSupportsZeroAndSmallSnap() {
        // 2032 is 16 counts below 2048 (~0.78% resting offset on a 12-bit Hall stick).
        assertTrue(Switch2Protocol.normalizeStick12(2032, 0.0f) < 0f);
        assertEquals(0f, Switch2Protocol.normalizeStick12(2032, 0.01f), 0.0001f);
        assertEquals(0f, Switch2Protocol.normalizeStick12(2048, 0.0f), 0.0001f);
        assertEquals(-1f, Switch2Protocol.normalizeStick12(0, 0.0f), 0.0001f);
        assertEquals(1f, Switch2Protocol.normalizeStick12(4095, 0.0f), 0.0001f);
    }

    @Test
    public void wakeBeaconReversesControllerMacAndDetectsWakeConsoleAd() {
        byte[] beacon = Switch2Protocol.buildWakeControllerManufacturerData("98:E2:55:C2:16:88");
        assertNotNull(beacon);
        assertEquals(12, beacon.length);
        assertEquals(0x03, beacon[0] & 0xFF);
        assertEquals(0x00, beacon[1] & 0xFF);
        assertEquals(0x01, beacon[2] & 0xFF);
        assertEquals(0x00, beacon[3] & 0xFF);
        assertEquals(0x80, beacon[4] & 0xFF);
        assertEquals(0x88, beacon[5] & 0xFF);
        assertEquals(0x16, beacon[6] & 0xFF);
        assertEquals(0xC2, beacon[7] & 0xFF);
        assertEquals(0x55, beacon[8] & 0xFF);
        assertEquals(0xE2, beacon[9] & 0xFF);
        assertEquals(0x98, beacon[10] & 0xFF);
        assertEquals(0x01, beacon[11] & 0xFF);

        byte[] wakeAd = new byte[]{
                0x01, 0x00, 0x03, 0x7E, 0x05, 0x67, 0x20, 0x00, 0x01, (byte) 0x81,
                0x00, 0x00, 0x00, 0x00, 0x00, 0x00
        };
        assertTrue(Switch2Protocol.isWakeConsoleAdvertisement(wakeAd));
        wakeAd[9] = 0x00;
        assertFalse(Switch2Protocol.isWakeConsoleAdvertisement(wakeAd));
    }

    private static void putButtons(byte[] report, int offset, long mask) {
        report[offset] = (byte) (mask & 0xFF);
        report[offset + 1] = (byte) ((mask >>> 8) & 0xFF);
        report[offset + 2] = (byte) ((mask >>> 16) & 0xFF);
        report[offset + 3] = (byte) ((mask >>> 24) & 0xFF);
    }

    private static void packStick(byte[] report, int start, int x, int y) {
        report[start] = (byte) (x & 0xFF);
        report[start + 1] = (byte) (((x >>> 8) & 0x0F) | ((y & 0x0F) << 4));
        report[start + 2] = (byte) ((y >>> 4) & 0xFF);
    }
}
