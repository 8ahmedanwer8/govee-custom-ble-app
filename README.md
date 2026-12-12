# Govee Custom BLE (Unofficial)

A lightweight, 100% offline Android app for controlling the **Govee H6008** (Matter / Encrypted BLE edition) smart bulb directly over Bluetooth Low Energy — **no Govee app, no cloud account, no Wi-Fi, and no smart home hub required.**

## Features
- **Works with Phone Wi-Fi OFF:** Communicates directly with the bulb over Bluetooth Low Energy (BLE). No Android system Bluetooth pairing/bonding is needed.
- **Full Light Control:**
  - Instant **Turn ON / Turn OFF**
  - **Brightness** slider (1–100%)
  - **Warm-to-Cool White** slider + presets (2700K Warm, 4000K Neutral, 6500K Daylight)
  - **Touch-draggable HSV Color Wheel** (drag around the rim for vivid colors, toward the center for pastel/white mixing) + quick color presets
- **Reliable OS-Level Daily Timers:**
  - Uses Android’s `AlarmManager.setAlarmClock(...)` (bypasses Doze mode) + a short-lived `connectedDevice` foreground service with 3x automatic BLE retries.
  - Survives app swipes and phone reboots (`BOOT_COMPLETED` receiver re-arms all enabled schedules).
  - Includes a one-tap **Allow Background Timers** prompt for OnePlus / OxygenOS battery optimization.

## Protocol & Encryption Notes (Govee H6008 / H600B)
Newer Matter-enabled Govee H6008 bulbs reject legacy plaintext BLE commands (`33 01 ...`). This app implements Govee’s local BLE session handshake automatically (and falls back to plaintext on older unencrypted bulbs):
1. **GATT Service:** `00010203-0405-0607-0809-0a0b0c0d1910`
   - Write (TX): `00010203-0405-0607-0809-0a0b0c0d2b11`
   - Notify (RX): `00010203-0405-0607-0809-0a0b0c0d2b10` (CCCD `01 00` enabled first)
2. **Session Handshake (`e701` / `e702`):**
   - Encrypted with the static 16-byte PSK (`MakingLifeSmarte`) using **AES-128-ECB** on bytes `0..15` and **RC4** on bytes `16..19`.
   - The bulb replies with a 16-byte dynamic **Session Key** in decrypted bytes `2..17`.
3. **20-Byte Commands (XOR checksum at byte 19, encrypted with Session Key):**
   - Power: `33 01 01 ...` (ON) / `33 01 00 ...` (OFF)
   - Brightness: `33 04 <0x00..0x64> ...`
   - RGB / White Tint: `33 05 0D <R> <G> <B> ...`

## Build the APK via GitHub Actions (No Local Android SDK Needed)
1. Push any change to `main` (or manually trigger **Build Govee Custom BLE APK** in the **Actions** tab).
2. Wait ~1–2 minutes for the build to complete.
3. Open the run → **Artifacts** → download **`govee-custom-ble-debug-apk`**.
4. Unzip and install `app-debug.apk` on your Android phone.

*(Or build locally if you have the Android SDK installed: `gradle assembleDebug`)*

## First-Time Setup & Tips
1. Install `app-debug.apk` (allow *Install unknown apps* if prompted; tap *More details → Install anyway* if Play Protect flags an unsigned debug build).
2. Grant **Nearby devices (Bluetooth)** and **Notifications** permissions.
3. Tap **Allow Background Timers** to disable battery optimization (especially important on OnePlus / OxygenOS).
4. Tap **Scan** and select your bulb (e.g. `GVH6008...`). Note: the bulb does **not** need to appear in Android’s system Bluetooth paired-devices list.
5. **Recommended:** Uninstall (or force-stop) the official Govee Home app once everything works — BLE bulbs only accept one Bluetooth connection at a time, and staying off Govee Home also keeps your bulb’s firmware frozen so it won’t change protocols later.
6. Keep **Bluetooth ON** overnight (Wi-Fi can stay OFF) so your morning timers fire on time.

## Troubleshooting
- **Bulb won’t respond:** Make sure the official Govee Home app isn’t holding the Bluetooth connection in the background, and confirm Bluetooth is turned on.
- **Timer didn’t fire overnight:** Verify battery optimization is disabled for **Govee Custom BLE** in Android App Info → Battery → *Unrestricted*, and that Bluetooth remained on.
- **Live debugging over USB:** Run `adb logcat -s GoveeBleManager:V TimerService:V` to inspect the BLE handshake and decrypted bulb acknowledgments in real time.

## Disclaimer
Unofficial personal project, not affiliated with Govee. The Govee H6008 bulb has no built-in microphone or speaker (music sync in the official app uses the phone’s microphone).
