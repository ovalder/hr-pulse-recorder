# HR Pulse Recorder (Android Companion App)

A lightweight native Kotlin Android app built to record **all 4 heart rate sensors simultaneously with your screen completely OFF** (using an Android `connectedDevice` Foreground Service + `PARTIAL_WAKE_LOCK`) and upload real-data CSVs directly to **https://hr-pulse-lab.pages.dev**.

## Supported Sensors
- **Polar H10** — BLE `0x180D` (BPM + R-R intervals) + optional **130 Hz Raw ECG** (`PMD` service)
- **Otozabu R6 Pro** — Classic Bluetooth SPP (`0x1101`) using the verified AB-Mate commands (`0x27` unlock, `0x63` start, `0x91` poll, `0x62` live BPM)
- **Pixel Watch 4** — BLE `0x180D`
- **Garmin Venu 2** — BLE `0x180D`

## Build APK Automatically (GitHub Actions — Zero Local Install)
1. Create an empty GitHub repository named `hr-pulse-recorder` (private or public).
2. Push this folder:
   ```powershell
   git remote add origin https://github.com/<your-username>/hr-pulse-recorder.git
   git push -u origin main
   ```
3. Open the **Actions** tab in your GitHub repo → click the finished **Build Android APK** run → download **`HRPulseRecorder-apk`**.
4. Unzip and install `app-debug.apk` on your Pixel phone!
