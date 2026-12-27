#!/bin/bash
# Usage: [MODELS=1] ./install.sh [serial]
set -euo pipefail
cd "$(dirname "$0")"
A=(adb); [ $# -gt 0 ] && A=(adb -s "$1")
PK=in.globewick.daynotes; T=/data/local/tmp/daynotes
DBG=app/build/outputs/apk/debug/app-debug.apk; REL=app/build/outputs/apk/release/app-release.apk
# Everyday update: the secure build goes straight over itself and everything stored stays.
# Models can only be copied while the debug build is on, so pass MODELS=1 for a first install or to add models.
if [ "${MODELS:-0}" != 1 ]; then "${A[@]}" install -r $REL; exit; fi
"${A[@]}" install -r $DBG
trap '"${A[@]}" shell rm -rf $T; "${A[@]}" install -r $REL' EXIT   # always finish on the secure build
"${A[@]}" shell "run-as $PK mkdir -p files/models/Fast files/models/Accurate files/models/English files/models/Notes files/queue"
for f in silero_vad.onnx voice.onnx Fast/model.onnx Fast/tokens.txt English/encoder.onnx English/decoder.onnx English/joiner.onnx English/tokens.txt Accurate/encoder.onnx Accurate/decoder.onnx Accurate/tokens.txt Notes/model.gguf; do
  want=$(wc -c < "models/phone/$f" | tr -d ' ')
  have=$("${A[@]}" shell "run-as $PK stat -c %s files/models/$f 2>/dev/null || echo 0" | tr -d '\r')
  [ "$want" = "$have" ] && continue
  "${A[@]}" shell mkdir -p $T
  "${A[@]}" push "models/phone/$f" $T/m >/dev/null
  # Copy to a temp name first so the app never loads a half-copied model
  "${A[@]}" shell "chmod 644 $T/m && run-as $PK sh -c 'cp $T/m files/models/$f.part && mv files/models/$f.part files/models/$f' && rm $T/m"
  echo "copied $f"
done
"${A[@]}" shell "run-as $PK ls -l files/models/Fast files/models/Accurate"
