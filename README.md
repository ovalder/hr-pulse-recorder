# HR Pulse Recorder (Android Companion App)

A lightweight native Kotlin Android app built to record **all 5 sensors simultaneously with your screen completely OFF** (using an Android `connectedDevice` Foreground Service + `PARTIAL_WAKE_LOCK`), stream live breathing data to **https://hr-pulse-lab.pages.dev**, and upload real-data CSVs to Cloudflare KV.

## Supported Sensors
- **Polar H10** — BLE `0x180D` (BPM + beat-to-beat R-R intervals) + **130 Hz Raw ECG** (`PMD` service with `INDICATE` control + `NOTIFY` data)
- **Otozabu R6 Pro** — Classic Bluetooth SPP (`0x1101`) using the verified AB-Mate commands (`0x27` unlock, `0x63` start, `0x91` poll, `0x62` live BPM)
- **Pixel Watch 4** — BLE `0x180D`
- **Garmin Venu 2** — BLE `0x180D`
- **Pico Plus Breath (`PicoBreath`)** — Pimoroni Pico Plus 2W + Adafruit Conductive Rubber Cord (#519) over BLE **Nordic UART Service** (`6E400001-...`), streaming **50 Hz** raw resistance (`R,...\n`) and dynamic breath-cycle summaries (`brpm,inhale_s,pause_in_s,exhale_s,pause_out_s[,raw]\n`) — see [PICO_PLUS_BLE_HANDOVER.md](PICO_PLUS_BLE_HANDOVER.md)

## Live Breathing Features
- **Live Relative Stretch Chart:** Displays relative chest expansion (`ΔR` around an auto-tracking baseline — pure increase ↑ inhale vs. decrease ↓ exhale, with no raw Ohm clutter).
- **Multi-Method BRPM Comparison:** Overlays direct **PicoBreath BRPM** against 3 Polar H10 R-R-derived estimators (**RSA Peak-to-Peak**, **Zero-Crossing**, and **Autocorrelation**).
- **Live Web Monitor:** Automatically pushes ~1 Hz updates to `https://hr-pulse-lab.pages.dev/api/live` whenever `PicoBreath` or `Polar H10` is connected.

## How to Download & Install the Latest APK
1. Open the **Actions** tab on [github.com/ovalder/hr-pulse-recorder/actions](https://github.com/ovalder/hr-pulse-recorder/actions).
2. Click the latest green **Build Android APK** run.
3. Scroll down to **Artifacts** → download **`HRPulseRecorder-apk`**.
4. Unzip and install `app-debug.apk` on your Android phone (you can install it directly over a previous version).

## For Contributors / Rebuilding via GitHub Actions
Every push to `main` automatically runs `.github/workflows/build-apk.yml` and produces a fresh `HRPulseRecorder-apk` artifact — no local Android Studio required.
