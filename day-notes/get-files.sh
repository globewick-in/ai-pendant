#!/bin/bash
# Downloads what is too big for the repository. Usage: ./get-files.sh [libs|models|all]
#   libs:   engines needed to build the app (about 130 MB)
#   models: AI models copied to the phone by MODELS=1 ./install.sh (about 5.3 GB)
set -euo pipefail; cd "$(dirname "$0")"
K=https://github.com/k2-fsa/sherpa-onnx/releases/download; H=https://huggingface.co
sum() { if command -v sha256sum >/dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1; }
get() { # url file sha256
  [ -f "$2" ] && [ "$(sum "$2")" = "$3" ] && return
  mkdir -p "$(dirname "$2")"; echo "downloading $2"; curl -fL --progress-bar -o "$2.part" "$1"
  [ "$(sum "$2.part")" = "$3" ] || { echo "$2: this is not the file we expect (wrong checksum), so it was not kept"; rm -f "$2.part"; exit 1; }
  mv "$2.part" "$2"
}
W=${1:-all}
if [ "$W" != models ]; then
  get $K/v2.0.4/sherpa-onnx-static-link-onnxruntime-2.0.4.aar app/libs/sherpa-onnx.aar 0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087
  L=llama-b13583; J=app/src/main/jniLibs/arm64-v8a
  get https://github.com/ggml-org/llama.cpp/releases/download/b13583/$L-bin-android-arm64.tar.gz build/$L.tar.gz 6f925bd647fa3c6ab11fba8c48a6786c3c5f949684913c3844d9b903b6c445ef
  mkdir -p $J; tar -xzf build/$L.tar.gz -C build
  for f in libggml-base libggml libggml-cpu-android_armv8.0_1 libggml-cpu-android_armv8.2_1 libggml-cpu-android_armv8.2_2 libllama libllama-common libllama-completion-impl libmtmd; do cp build/$L/$f.so $J/; done
  cp build/$L/llama-completion $J/libllama-completion.so # Android only runs programs that are packed as libraries
fi
if [ "$W" != libs ]; then
  M=models/phone
  get $K/asr-models/silero_vad.onnx $M/silero_vad.onnx 9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6
  get $K/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx $M/voice.onnx 53cab20ba8f2eb2f6e2d89ecc18e88ef3222169b61b4419cbc13666744a4574b
  R=$H/meetsync/indic-conformer-onnx-sherpa/resolve/main
  get $R/model.int8.onnx $M/Fast/model.onnx b99a01834cd1a72cd9be682a0b9543df6b152ef7dfceba88d3dbf59fbb77075d; get $R/tokens.txt $M/Fast/tokens.txt 743aeb755c4489bc734a6705578552b072ffb45055aeeb5db19ae7761a424882
  R=$H/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/2bda32ec70b097a55adaa07d9a7173915b43cc78 # the version this app was tested with
  get $R/encoder.int8.onnx $M/English/encoder.onnx acfc2b4456377e15d04f0243af540b7fe7c992f8d898d751cf134c3a55fd2247; get $R/decoder.int8.onnx $M/English/decoder.onnx 179e50c43d1a9de79c8a24149a2f9bac6eb5981823f2a2ed88d655b24248db4e
  get $R/joiner.int8.onnx $M/English/joiner.onnx 3164c13fc2821009440d20fcb5fdc78bff28b4db2f8d0f0b329101719c0948b3; get $R/tokens.txt $M/English/tokens.txt d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d
  R=$H/daxpatel235/sherpa-onnx-whisper-hindi2hinglish-apex-int8/resolve/main
  get $R/encoder.int8.onnx $M/Accurate/encoder.onnx 10b2367b4b2322af17d514f0fe4e3478ea961430c8f7e4abeee8fef8467f5117; get $R/decoder.int8.onnx $M/Accurate/decoder.onnx 0027d77940755df96a66dfdca0b15626c6c9772ca5fc48a37dd6b48bdd044065; get $R/tokens.txt $M/Accurate/tokens.txt febeed8e568f92d9ca984580bc2e6b605b867dc5ba4486f9646de381b44a8226
  get $H/google/gemma-4-E2B-it-qat-q4_0-gguf/resolve/main/gemma-4-E2B_q4_0-it.gguf $M/Notes/model.gguf fa401b55b07ee70a54c6dae3903c783a6e65064312529ea57175cb5f8dec6634
fi
echo done
