# Day Notes

An Android app that turns the conversations around you into text, summaries and a to-do list. **All the AI runs on the phone.** The app does not have internet permission, so nothing it hears can be uploaded.

Made for Hindi, English and Hinglish.

## What it does

- **Live transcription.** Tap record once and talk. Speech becomes text in the background, screen on or off.
- **Hindi, Hinglish or English.** The app works out which one was spoken, sentence by sentence. Hindi is written in Hindi letters, Hinglish and English in English letters.
- **Always listening.** With the wireless mic paired, recording starts when the mic is in range and starts again after a break or a restart. The round button saves the recording and starts a new one. **Pause** switches it off.
- **Recordings.** Every recording is listed, with a bar to move through it. You can reduce noise in playback and save a copy as a WAV file.
- **Me and Others.** Teach it your voice in about 20 seconds and every line is marked Me or Others.
- **Summaries.** One card per conversation: the names heard, what you said, what others said.
- **To-dos.** "Kal bhej dunga" goes on your list. "Aap bhej dijiye" goes under Waiting on others.
- **Fast.** Conversations are written up while you talk. In a test with a made-up meeting on a OnePlus Nord CE 2, the summary was ready 51 seconds after Stop.
- **Private.** Transcripts and summaries are encrypted on the phone, and screenshots are blocked.
- **Check by ear.** Tap Play on a line or a to-do to hear what was really said. The audio stays on the phone, encrypted, and is deleted after 48 hours. You can choose 24 or 72 hours, keep it until you delete it, or have it deleted as soon as it is text (**⋯ → Keep audio**). If the phone has less than 2 GB free, the oldest audio is deleted.
- **Bookmarks.** Tap Bookmark in the app or its notification, and what was said at that moment stands at the top of the summary.
- **Any mic.** The phone's own, a 3.5 mm clip-on, USB, or the optional wireless mic below.

> Ask people before you record them. In many places the law requires it.

## What you need

- A 64-bit Android phone, Android 10 or newer, with 8 GB of memory and about 7 GB free. Only tested on a OnePlus Nord CE 2 with Android 13.
- To build: a Mac or Linux computer with JDK 17, the Android SDK (platform 35) and `adb`.

## Install

Turn on USB debugging on the phone and connect it, then:

```bash
git clone https://github.com/shyamukumawat/ai-pendant.git
cd ai-pendant/day-notes
export ANDROID_HOME=/path/to/android/sdk
./get-files.sh                       # engines and AI models, about 5.4 GB
./gradlew assembleDebug assembleRelease
MODELS=1 ./install.sh                # first time: installs the app and copies the models
```

For later updates, `./install.sh` is enough. Android only accepts an update signed with the same key as the app already on the phone.

### Signing key

To give the app to other people, sign it with the release key: copy `keystore.properties.example` to `keystore.properties` and fill it in, or set the `DAYNOTES_…` environment variables listed there. Never commit the key or its passwords.

Without a release key, the build uses the debug key of your computer and says so. That is fine for your own phone, as long as you keep updating from the same computer. Changing the key, including from debug to release, means uninstalling first, which deletes your notes.

In the app: tap **⋯ → Teach it my voice**, then the record button.

## Optional wireless mic

> This app uses its own mic software in `firmware/`. It does not connect to the `ble_pendant_v2` firmware in the main folder yet, because the Bluetooth IDs, packet header and pairing are different.

A [Seeed Studio XIAO nRF52840 Sense](https://wiki.seeedstudio.com/XIAO_BLE/) can act as a Bluetooth mic. It needs USB power or a battery.

```bash
# once: install arduino-cli, then the board package
arduino-cli core install Seeeduino:nrf52 --additional-urls https://files.seeedstudio.com/arduino/package_seeeduino_boards_index.json
./firmware/flash.sh                  # loads the board and prints its pairing PIN
```

Then in the app: **⋯ → Connect wireless mic**. The board only sends sound to a phone paired with the PIN. Its mic is off unless that phone is recording, and a blue light shows when it is on. It only sends while someone is speaking. While a wireless mic is paired, the app never uses the phone's own mic. Out of range, the board keeps up to about 15 minutes of speech and sends it when the phone is back; this is not tested on a real walk yet. **⋯ → Wireless mic log** shows when it was connected. Needs Android 12 or newer.

To bookmark from the mic itself, connect a push button between pin D1 and GND. A short green flash confirms it. This is optional.

Update the app before the mic: older versions of the app take silence for a lost connection.

The speech detector can be tested without a board, see `firmware/test/vad_test.cpp`.

## Good to know

- Every line is Me or Others. There is no "unsure" label, so an unclear voice counts as Others. The limits (in `Voice.kt`) are not yet tuned on real recordings from the wireless mic.
- Summaries are prepared during recording only while the phone is cool and is charging or above 25% battery. Otherwise they are written after Stop.
- Names, amounts and who-said-what can be wrong. Tap a card to check the transcript.
- Android silences other apps' use of the phone's mic during calls, so calls made on the same phone are not captured by it.
- Notes are not backed up. Uninstalling the app deletes them.
- There is no app lock. Anyone holding the unlocked phone can open the app.

## Built with

| Part | Used for | License |
|---|---|---|
| [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) | running the speech and voice models | Apache 2.0 |
| [llama.cpp](https://github.com/ggml-org/llama.cpp) | running the summary model | MIT |
| [IndicConformer](https://huggingface.co/meetsync/indic-conformer-onnx-sherpa) by AI4Bharat | fast speech to text | MIT |
| [Parakeet TDT 0.6B v3](https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8) by NVIDIA | English speech to text | CC BY 4.0 |
| [Opus](https://opus-codec.org) | speech kept on the wireless mic | BSD |
| [Whisper Hindi2Hinglish Apex](https://huggingface.co/daxpatel235/sherpa-onnx-whisper-hindi2hinglish-apex-int8) by Oriserve | accurate speech to text | Apache 2.0 |
| [Gemma 4 E2B](https://huggingface.co/google/gemma-4-E2B-it-qat-q4_0-gguf) by Google | summaries and to-dos | see model page |
| [Silero VAD](https://github.com/snakers4/silero-vad), [3D-Speaker CAM++](https://github.com/modelscope/3D-Speaker) | finding speech, telling voices apart | see project pages |

The models are downloaded from their own pages and are not part of this repository.
