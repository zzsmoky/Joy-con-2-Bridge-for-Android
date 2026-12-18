# Joy-Con 2 Bridge for Android

A low-latency, no-root Android **BLE-to-`uinput` virtual gamepad bridge** for **Nintendo Switch 2 Joy-Con 2** (and Switch 2 BLE protocol-compatible controllers), powered by **Shizuku** and **LE 2M PHY**.

> Looking for the legacy Switch 1 Classic Bluetooth bridge? See the archived [Joy-con-Bridge-for-Android](https://github.com/zzsmoky/Joy-con-Bridge-for-Android) repository.

---

## Features

- **Native Switch 2 BLE GATT Protocol (`ab7de9be-...`)**
  - Discovers Switch 2 controllers via Nintendo Company ID `0x0553` (`01 00 03 7E`), Switch 2 GATT service UUID, or saved MAC address.
  - Performs the full Switch 2 initialization handshake (`00c5af5d` session unlock, `0x07 0x01` init, `0x09 0x07` solid Player LED to prevent the 15 s pairing sleep timeout, `0x0C 0x02/0x04` feature enable, and `679d5510` report-rate descriptor `85 00`).
  - Decodes native per-device reports (`0x07` Left Joy-Con 2, `0x08` Right Joy-Con 2, `0x09` Pro Controller 2) and common report `0x05` with full 12-bit stick precision (`0..4095`).
- **Low-Latency Dual-Link Engine (67 Hz / ~15 ms on Both Hands)**
  - Staggered `CONNECTION_PRIORITY_HIGH` negotiation + **LE 2M PHY** upgrade so Android's Bluetooth stack never drops concurrent connection-parameter requests.
  - Automatic 33 Hz rate-drop watchdog that re-kicks connection priority and LE 2M PHY if the radio briefly degrades.
  - Zero-allocation frame parsing, per-slot Binder IPC state deduplication, and `THREAD_PRIORITY_URGENT_DISPLAY` scheduling on GATT, BLE controller, and `uinput` hot threads.
  - Configurable stick deadzone (`0%`, `1%`, `2%`, `4%`, `6%`; default **`0%` raw** for Hall-effect sticks).
- **Combined & Dual Sideways Modes + Persistent Notification Controls**
  - **Combined Gamepad**: Merges Left + Right Joy-Con 2 into one full dual-stick virtual gamepad (`Joy-Con 2 Bridge Gamepad`) with optional A/B and X/Y swaps.
  - **Dual Sideways**: Splits Left and Right controllers into two independent horizontal gamepads (`Joy-Con 2 Bridge L`, `Joy-Con 2 Bridge R`) with rotated sticks, remapped face buttons, and SL/SR shoulders.
  - Persistent foreground notification bar with one-tap **Combined**, **Dual**, and **Exit** buttons.
- **BLE Haptic Rumble Forwarding**
  - Forwards Linux `uinput` force-feedback (`FF_RUMBLE`) events and built-in tester pulses back over Switch 2 BLE Command `0x0A 0x02`.
- **Two-Stage Screen-Off Sleep & BLE Wake**
  - **Immediate or Timed Deep Sleep**: Choose **Now** (disconnect immediately on screen-off so controllers power off right away), **3 / 5 / 10 min** (shallow `LOW_POWER` sleep first for instant 67 Hz resume, then disconnect), or **Never** (shallow sleep only).
  - Keeps a hardware-offloaded `ScanFilter` `LOW_POWER` standby listener active (auto-refreshed every 25 min to avoid Android's 30-min scan timeout).
  - **Controller → Android Wake**: Optional wake-on-button / wake-on-BLE-ad (`0x81`) to turn on the Android display and reconnect immediately.
  - **Android → Controller Wake Beacon**: Optional Switch 2 console-style `0x0553` `ADV_NONCONN_IND` wake beacon on screen-on, peer connect, or manual trigger.
- **Multi-Language UI & Built-in Offline Gamepad Tester**
  - Full **English** (default) and **Simplified Chinese** (`简体中文`) localization across the app, persistent notification bar, and offline tester — follows system language automatically with an in-app language picker and Android 13+ Per-App Language support.
  - Zero-dependency, 100% offline HTML5 tester with live polling rate (`Hz` / avg & peak `ms`), dual-stick circularity plots, trigger bars, button matrix, and direct BLE rumble tests.

---

## Requirements

- **Android 12+** (API 31+) with BLE peripheral/central support (tested on Android 16 / Lenovo Legion Y700).
- **[Shizuku](https://shizuku.rikka.app/)** installed and running (via Wireless Debugging or ADB — **no root required**).
- Nintendo Switch 2 **Joy-Con 2 (L/R)**, **Pro Controller 2**, or third-party controllers running native Switch 2 BLE protocol.

---

## Quick Start

1. Start **Shizuku** on your Android device (Wireless Debugging or `adb`).
2. Install the **Joy-Con 2 Bridge** APK and launch it.
3. Grant **Shizuku**, **Nearby Devices (Bluetooth Scan / Connect / Advertise)**, and **Notifications** permissions when prompted.
4. Put your Joy-Con 2 controller(s) into pairing/reconnect mode (press the Sync button or any button if previously paired).
5. Wait for both status indicators to turn green (`[S2·2M] 67 Hz · 15.0 ms`), then switch to the **Tester** tab or launch any game/emulator.
6. Use the persistent notification bar at any time to toggle **Combined**, **Dual**, or **Exit**.

---

## Low-Latency Wireless Tips

For the lowest possible jitter on Android tablets and phones:
- Use **5 GHz or 6 GHz Wi-Fi** (avoid 2.4 GHz Wi-Fi sharing the same antenna as BLE).
- Tap **Exempt** in the app's *Low-Latency & Wireless Tuning* card to disable Doze / battery restrictions (also exempt Shizuku).
- Disable **Bluetooth scanning** in Android Location settings (`ble_scan_always_enabled = 0`).
- Disconnect idle BLE audio devices while playing.

---

## Architecture

```text
Switch 2 Controllers (BLE GATT, LE 2M PHY, 67 Hz)
        │
        ▼
JoyCon2GattSession  ──►  Switch2Protocol (zero-alloc 12-bit report parser & mapper)
        │
        ▼
JoyCon2BleController (dual-link orchestrator, sleep/wake policy, rumble router)
        │  (oneway Binder IPC w/ per-slot frame deduplication)
        ▼
ShizukuUinputService (runs in Shizuku shell process, UID 2000)
        │  (JNI)
        ▼
libjoycon2_uinput.so ──► /dev/uinput (virtual gamepad + FF_RUMBLE feedback thread)
```

---

## Building from Source

### Prerequisites
- JDK 21
- Android SDK (`platforms;android-36`, `build-tools;36.0.0`)
- Android NDK (`ndk;21.4.7075529` or any installed NDK with Clang)
- Gradle 9.5+

### Commands

```bash
gradle --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

The debug APK is generated at `app/build/outputs/apk/debug/app-debug.apk`.

---

## License

MIT License — see [LICENSE](LICENSE) and [NOTICE.md](NOTICE.md).
