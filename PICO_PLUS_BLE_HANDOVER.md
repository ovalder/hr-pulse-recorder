# Pico Plus Breath Sensor ↔ HR Pulse Recorder BLE Handover

This document defines the exact **Bluetooth Low Energy (BLE)** interface that the **HR Pulse Recorder** Android app (`https://github.com/ovalder/hr-pulse-recorder`) expects from the **Raspberry Pi Pico Plus** rubber-cord breathing sensor.

---

## 1. BLE Service & Characteristic (Nordic UART Service — NUS)

Use the standard **Nordic UART Service (NUS)**:

| Item | UUID | Properties |
|---|---|---|
| **Service UUID** | `6E400001-B5A3-F393-E0A9-E50E24DCCA9E` | Primary Service |
| **TX Characteristic (Pico → Phone)** | `6E400003-B5A3-F393-E0A9-E50E24DCCA9E` | `Notify` (UTF-8 text lines) |

* **Recommended device name:** Something easy to spot in the Android picker, e.g., `PicoBreath` or `PicoPlus-BR`.
* **MTU:** Request/support at least `64–128 bytes` if possible (or keep each notification line ≤ `20–120 bytes`).

---

## 2. UTF-8 Packet Formats (Pico → Phone on `6E400003`)

Both message types are sent as plain **UTF-8 newline-terminated (`\n`) text lines** over the exact same `6E400003` notify characteristic. The Android app parses multiple lines per notification if bundled together.

### A. 50 Hz Raw Resistance Stream (Continuous)
Send **5–10 samples per BLE notification** (every `100–200 ms`) to stay BLE-friendly and avoid dropped packets:

```text
R,v1,v2,v3,v4,v5\n
```

* **Prefix:** Literal `R,` (case-insensitive)
* **Values:** Floating-point or integer values (ohms, raw ADC counts, or volts).
* **Example (5 samples at 50 Hz, sent every 100 ms):**
  ```text
  R,1245.3,1246.1,1247.8,1249.0,1250.2\n
  ```
* **How the Android app timestamps it:** The app assumes uniform `50 Hz` (`dt = 0.02 s`) spacing ending at the notification's arrival time, and writes a separate synced CSV file:
  * Filename: `<session_name>_pico_raw.csv`
  * Columns: `sample_index,elapsed_sec,iso_timestamp,resistance_value`

### B. Breath-Cycle Summary (Once per Completed Breath Cycle)
```text
brpm,inhale_s,pause_in_s,exhale_s,pause_out_s[,raw_adc]\n
```

* **Fields:**
  1. `brpm` — Breaths per minute (`0.0` to `80.0`)
  2. `inhale_s` — Duration of inhale phase in seconds
  3. `pause_in_s` — Duration of pause/hold after inhale in seconds (`0.0` if none)
  4. `exhale_s` — Duration of exhale phase in seconds
  5. `pause_out_s` — Duration of pause/hold after exhale in seconds (`0.0` if none)
  6. `raw_adc` *(optional)* — Representative rubber-cord reading (ohms / ADC / volts)
* **Example:**
  ```text
  12.0,2.00,0.50,2.50,0.00,1248.5\n
  ```
* **Backward compatibility:** The app also accepts shorter `brpm\n` or `brpm,raw_adc\n` lines.
* **How the Android app saves it:** Automatically appended to the main HR comparison CSV uploaded to Cloudflare (`https://hr-pulse-lab.pages.dev/api/sessions`):
  * Columns added when Pico breath data is present:
    `pico_breath_brpm,pico_inhale_s,pico_pause_in_s,pico_exhale_s,pico_pause_out_s,pico_breath_raw`

---

## 3. Recording Behavior in HR Pulse Recorder (Android)

* When the user taps **● Start Recording**, a startup dialog lets them toggle:
  * **☑ Record Polar H10 130 Hz Raw ECG** *(default ON)*
  * **☑ Record Pico Plus 50 Hz Raw Resistance** *(default ON)*
  * **Optional Session Name**
* All streams (`Polar H10`, `Otozabu R6 Pro`, `Pixel Watch 4`, `Garmin Venu 2`, `Pico Plus Breath`) share the exact same monotonic `elapsed_sec` and UTC `iso_timestamp` start clock inside a protected Android `connectedDevice` Foreground Service (safe with screen off).

---

## 4. Ecosystem Links

* **Android Recorder Repo:** `https://github.com/ovalder/hr-pulse-recorder`
* **Cloudflare Web Dashboard:** `https://hr-pulse-lab.pages.dev`
* **Cloud Sessions Upload API:** `POST https://hr-pulse-lab.pages.dev/api/sessions`
