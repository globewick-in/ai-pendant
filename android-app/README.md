# AI Pendant — Android App (Zero-Cloud)

Kotlin + Jetpack Compose app that connects to your **XIAO nRF52840 Sense (`AI-Pendant`)** over BLE, stays alive in the background via a Foreground Service, and saves audio **100% locally** on your phone.

> **Hard privacy guarantee:** `AndroidManifest.xml` does **not** request `android.permission.INTERNET` and sets `android:allowBackup="false"` — the OS prevents audio from ever leaving the device.

## Features included
* **`PendantBleService`** — Always-on Foreground BLE service (`connectedDevice`), auto-scans for `19b10000-...`, auto-reconnects with exponential backoff, handles `Auto-VAD (A)` / `Continuous (F)` / `Pause (P)` / `Bookmark (B)`, receives 5 s heartbeats, decodes 4:1 IMA-ADPCM locally into `files/recordings/pendant_*.wav`.
* **`SpeakerRegistry`** — Consistent **`Me` + `Speaker 1..Speaker 10`** engine (immutable IDs `spk_me`, `spk_01..spk_10`, `Me` voiceprint locked first, overlap exclusion, short-clip smoothing, global Pass-2 merge, one-tap rename/merge).
* **`MainActivity`** — Jetpack Compose UI showing live status, packet/drop counts, bookmark counter, mode buttons, and local recordings list.

## Build & install on your Android phone
1. Install **Android Studio** (includes Android SDK 35 + Gradle + `adb`).
2. Open `~/code/ai-pendant/android-app/`.
3. Plug in your Android phone (USB Debugging ON) and click **Run**.

## Next step: Enable offline on-device transcription + 10-speaker diarization
Drop the **`sherpa-onnx` Android AAR** into `app/libs/` and offline models into app storage:
* **Speaker segmentation:** `pyannote-segmentation-3.0` (ONNX)
* **Speaker embedding:** `wespeaker_en_voxceleb_resnet34` / `3dspeaker_speech_campplus` (ONNX)
* **ASR (Hinglish):** `whisper-small` / `whisper-turbo` quantized (or Indic-tuned ONNX model)

Feed each extracted segment embedding directly into `SpeakerRegistry.assign(...)` and call `SpeakerRegistry.globalMergePass()` at the end of a session.
