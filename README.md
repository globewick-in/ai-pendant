# AI Pendant (Zero-Cloud)

An open-source, **zero-cloud** wearable AI audio pendant built on the **Seeed XIAO nRF52840 Sense** with a fully offline **Android** companion app (no `INTERNET` permission, `allowBackup="false"`).

Records conversations continuously with adaptive VAD over BLE, identifies consistent speakers (`Speaker 1..10` / `Me`), and transcribes **real-time offline** with **Roman Hinglish (`A–Z`)** output (`hatana padega` instead of Devanagari or broken translation) — all on your own device.

> **Privacy by construction:** The Android app does **not** even declare `android.permission.INTERNET`. Audio never leaves your hardware.

---

## Architecture

See [docs/architecture.excalidraw](docs/architecture.excalidraw) (open in Excalidraw / ExcalidrawZ).

```text
XIAO nRF52840 Sense (PDM Mic, 16 kHz)
  └─ 100 Hz HPF + Adaptive VAD + 160 ms Pre-Roll + 1.5 s Hangover
  └─ 4:1 IMA-ADPCM (8 KB/s) -> 165-byte self-syncing BLE notifications
        ↓  (BLE 5, MTU 247, auto-reconnect)
Android Companion App (Kotlin + Compose, NO INTERNET permission)
  ├─ Foreground BLE Service -> saves local 16 kHz PCM16 .wav files
  ├─ LiveTranscriber (real-time): WeSpeaker ResNet34-LM + Whisper Small INT8
  ├─ LocalAiEngine (post-meeting): Pyannote Seg 3.0 + WeSpeaker + Whisper
  └─ HinglishTransliterator: Devanagari -> natural Roman Hinglish (A-Z)
```

---

## Repository Layout

| Path | What it is |
|---|---|
| `ble_pendant_v2/` | Always-on BLE pendant firmware (adaptive VAD, pre-roll, paced flush, bookmarks, heartbeat) |
| `ble_mic/` | Minimal BLE ADPCM streaming firmware (v1) |
| `mic_test/` | USB serial 16 kHz PDM mic sanity-check firmware |
| `android-app/` | Kotlin + Jetpack Compose zero-cloud Android app (`sherpa-onnx v2.0.4`) |
| `day-notes/` | Second Android app: Me/Others labels, on-device LLM summaries and to-dos, encrypted storage (own mic firmware, see its README) |
| `pendant_listener.py` | Mac/Linux always-on BLE test receiver (`bleak`) |
| `capture_ble.py` | Single-clip BLE test recorder (v1) |
| `capture_wav.py` | USB serial `.wav` recorder (for `mic_test/`) |
| `speaker_engine.py` | Reference 2-pass consistent `Me + Speaker 1..10` clustering engine (`--selftest`) |
| `scripts/setup_models.sh` | Downloads `sherpa-onnx` AAR + quantized offline models |
| `docs/architecture.excalidraw` | Editable Excalidraw system diagram |

---

## Hardware

**Working prototype (no soldering needed to test):**
* **Seeed XIAO nRF52840 Sense** (onboard PDM mic `MSM261D3526H1CPM`, IMU, BLE 5, BQ25101 LiPo charger)
* USB-C data cable

**Standalone neck pendant additions:**
* **3.7V 300–500 mAh 1S LiPo with built-in PCM protection** (e.g., `502030` or `WLY752530`) → solder **Red → `BAT+`**, **Black → `BAT-`** *(check polarity!)*
* **Mini SPDT slide switch** (in series with `BAT+` for physical ON/OFF)
* **Kapton tape** (insulate battery from board pads)
* *(Planned V2)* 3.3V microSD breakout (offline buffer when away from phone) + 3D-printed shell

---

## Quick Start

### 1. Flash pendant firmware (macOS example)
```bash
brew install arduino-cli
arduino-cli config init
arduino-cli config set board_manager.additional_urls https://files.seeedstudio.com/arduino/package_seeeduino_boards_index.json
arduino-cli core update-index && arduino-cli core install Seeeduino:mbed
arduino-cli lib install ArduinoBLE

arduino-cli compile --fqbn Seeeduino:mbed:xiaonRF52840Sense --export-binaries ble_pendant_v2
```
If `arduino-cli upload` races the bootloader on macOS, send a single 1200-bps reset first (or double-tap the board's `RST` button) and flash `ble_pendant_v2/build/.../ble_pendant_v2.ino.zip` with `adafruit-nrfutil --singlebank`.

### 2. Test wirelessly from Mac/Linux
```bash
python3 -m venv .venv && .venv/bin/pip install bleak pyserial
.venv/bin/python pendant_listener.py -m A -d 25
```
*(Note: `AI-Pendant` is a BLE GATT peripheral — connect via the app or `nRF Connect`, not OS Bluetooth Settings.)*

### 3. Download offline AI models & build the Android app
```bash
./scripts/setup_models.sh
```
Build with Gradle 8.10.2 + OpenJDK 17 + Android SDK 35 (or open `android-app/` in Android Studio):
```bash
cd android-app
gradle assembleDebug --no-daemon
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
Push models into **app-owned internal storage** (required on Android 15 scoped storage):
```bash
adb shell "run-as com.local.aipendant mkdir -p files/models"
for f in pyannote-seg.onnx small-encoder.int8.onnx small-decoder.int8.onnx small-tokens.txt speaker-embed.onnx; do
  adb push "models/$f" "/data/local/tmp/$f"
  adb shell "cat /data/local/tmp/$f | run-as com.local.aipendant sh -c 'cat > files/models/$f' && rm /data/local/tmp/$f"
done
```
Launch the app, allow **Nearby devices** and **Notifications**, and it auto-connects to `AI-Pendant`.

### 4. Run the speaker-consistency self-test
```bash
python3 speaker_engine.py --selftest
```

---

## BLE Protocol (`ble_pendant_v2`)

* **Advertised name:** `AI-Pendant`
* **Service UUID:** `19b10000-e8f2-537e-4f6c-d104768a1214`

| Characteristic | UUID | Properties | Format |
|---|---|---|---|
| Audio | `19b10001-...` | Read, Notify | `165 B` = `[seq:1][pred:i16LE:2][step:1][flags:1][adpcm:160]` (20 ms @ 16 kHz) |
| Control | `19b10002-...` | Read, Write | `'A'` Auto-VAD, `'F'` Continuous, `'P'` Pause, `'B'` Bookmark |
| Status | `19b10003-...` | Read, Notify | `8 B` heartbeat every 5 s (`state`, `mode`, `hbSeq`, `pktSeq`, `noiseFloor u16LE`) |

**Audio packet flags:** `0x01` Speech, `0x02` Hangover, `0x04` Bookmark, `0x08` Continuous.

---

## Roadmap
- [ ] BLE / at-rest AES-256-GCM encryption with Android Keystore
- [ ] Test stronger Hinglish ASR models (`whisper-large-v3-turbo` INT8 / Indic-tuned ONNX)
- [ ] Selective overlap speech separation (`TIGER` on flagged crosstalk segments)
- [ ] `Me` voiceprint enrollment + cross-meeting speaker memory
- [ ] On-device LLM for summaries, todos & timed reminders
- [ ] 3.3V microSD offline ring buffer + Zephyr RTOS port for multi-day battery

## License

[MIT](LICENSE)
