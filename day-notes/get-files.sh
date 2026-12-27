#!/bin/bash
# Downloads what is too big for the repository. Usage: ./get-files.sh [libs|models|all]
#   libs:   engines needed to build the app (about 130 MB)
#   models: AI models copied to the phone by MODELS=1 ./install.sh (about 5.3 GB)
set -euo pipefail; cd "$(dirname "$0")"
K=https://github.com/k2-fsa/sherpa-onnx/releases/download; H=https://huggingface.co
get() { # url file size
  [ -f "$2" ] && [ "$(wc -c < "$2" | tr -d ' ')" = "$3" ] && return
  mkdir -p "$(dirname "$2")"; echo "downloading $2"; curl -fL --progress-bar -o "$2.part" "$1"
  [ "$(wc -c < "$2.part" | tr -d ' ')" = "$3" ] || { echo "$2: unexpected size"; exit 1; }
  mv "$2.part" "$2"
}
W=${1:-all}
if [ "$W" != models ]; then
  get $K/v2.0.4/sherpa-onnx-static-link-onnxruntime-2.0.4.aar app/libs/sherpa-onnx.aar 42076452
  L=llama-b13583; J=app/src/main/jniLibs/arm64-v8a
  get https://github.com/ggml-org/llama.cpp/releases/download/b13583/$L-bin-android-arm64.tar.gz build/$L.tar.gz 88831356
  mkdir -p $J; tar -xzf build/$L.tar.gz -C build
  for f in libggml-base libggml libggml-cpu-android_armv8.0_1 libggml-cpu-android_armv8.2_1 libggml-cpu-android_armv8.2_2 libllama libllama-common libllama-completion-impl libmtmd; do cp build/$L/$f.so $J/; done
  cp build/$L/llama-completion $J/libllama-completion.so # Android only runs programs that are packed as libraries
fi
if [ "$W" != libs ]; then
  M=models/phone
  get $K/asr-models/silero_vad.onnx $M/silero_vad.onnx 643854
  get $K/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx $M/voice.onnx 28281165
  R=$H/meetsync/indic-conformer-onnx-sherpa/resolve/main
  get $R/model.int8.onnx $M/Fast/model.onnx 196977855; get $R/tokens.txt $M/Fast/tokens.txt 73238
  R=$H/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/2bda32ec70b097a55adaa07d9a7173915b43cc78 # the version this app was tested with
  get $R/encoder.int8.onnx $M/English/encoder.onnx 652184281; get $R/decoder.int8.onnx $M/English/decoder.onnx 11845275; get $R/joiner.int8.onnx $M/English/joiner.onnx 6355277; get $R/tokens.txt $M/English/tokens.txt 93939
  R=$H/daxpatel235/sherpa-onnx-whisper-hindi2hinglish-apex-int8/resolve/main
  get $R/encoder.int8.onnx $M/Accurate/encoder.onnx 674622347; get $R/decoder.int8.onnx $M/Accurate/decoder.onnx 361070805; get $R/tokens.txt $M/Accurate/tokens.txt 866987
  get $H/google/gemma-4-E2B-it-qat-q4_0-gguf/resolve/main/gemma-4-E2B_q4_0-it.gguf $M/Notes/model.gguf 3349516256
fi
echo done
