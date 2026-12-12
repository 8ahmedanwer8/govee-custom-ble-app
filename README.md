# Govee Custom BLE (Unofficial) — OnePlus 9 / Android

Lightweight, 100% local Bluetooth (BLE) Android app for the **Govee H6008** smart bulb — no Govee app, no cloud servers, no Wi-Fi required.

## Features
- **Direct Bluetooth (BLE) control:** On/Off, Brightness (1–100%), Warm-to-Cool White (2700K–6500K), and RGB Colors.
- **Works with Phone Wi-Fi OFF:** Only Bluetooth needs to stay on.
- **Reliable Daily Timers:** Uses Android's `AlarmManager.setAlarmClock` + a short-lived foreground BLE service with automatic retries and reboot recovery.
- **OnePlus / OxygenOS friendly:** Includes a 1-tap button to exempt the app from battery optimization.

## Build the APK for Free on GitHub Actions (No Local Android SDK Needed)

1. Create a new (private or public) repository on GitHub.
2. Push this folder to GitHub:
   ```bash
   cd /home/sahme/coding/govee-custom-ble-app
   git init
   git branch -M main
   git add .
   git commit -m "Initial Govee Custom BLE Android app"
   git remote add origin https://github.com/8ahmedanwer8/govee-custom-ble-app.git
   git push -u origin main
   ```
3. Open your repo on GitHub → click the **Actions** tab → click the latest **Build Govee Custom BLE APK** run (~1–2 minutes).
4. Scroll down to **Artifacts** and download **`govee-custom-ble-debug-apk`**.
5. Unzip and install `app-debug.apk` on your OnePlus 9.

## First-Time Setup on Your OnePlus 9
1. Open **Govee BLE** and allow the Bluetooth & Notification permissions.
2. Tap **Allow Background Timers** (disables OnePlus battery optimization so overnight timers fire on time).
3. Tap **Scan**, select your Govee H6008 bulb, and test **Turn ON / Turn OFF**.
4. Tap **+ Add** under **Daily Timers** to set your morning/night schedule.
5. Once everything works, you can uninstall the official Govee Home app!
