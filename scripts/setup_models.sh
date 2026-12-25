#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LIBS_DIR="$ROOT_DIR/android-app/app/libs"
MODELS_DIR="$ROOT_DIR/models"

mkdir -p "$LIBS_DIR" "$MODELS_DIR"

echo "==> Downloading sherpa-onnx v2.0.4 Android AAR (~55 MB)..."
curl -fL --retry 3 -o "$LIBS_DIR/sherpa-onnx-2.0.4.aar" \
  "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-2.0.4.aar"

echo "==> Downloading pyannote-segmentation-3-0 (~6 MB)..."
curl -fL --retry 3 -o "$MODELS_DIR/seg.tar.bz2" \
  "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-segmentation-models/sherpa-onnx-pyannote-segmentation-3-0.tar.bz2"
tar -xjf "$MODELS_DIR/seg.tar.bz2" -C "$MODELS_DIR"
cp "$MODELS_DIR/sherpa-onnx-pyannote-segmentation-3-0/model.onnx" "$MODELS_DIR/pyannote-seg.onnx"
rm -rf "$MODELS_DIR/seg.tar.bz2" "$MODELS_DIR/sherpa-onnx-pyannote-segmentation-3-0"

echo "==> Downloading WeSpeaker ResNet34-LM speaker embedding model (~25 MB)..."
curl -fL --retry 3 -o "$MODELS_DIR/speaker-embed.onnx" \
  "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/wespeaker_en_voxceleb_resnet34_LM.onnx"

echo "==> Downloading Whisper Small multilingual INT8 (~609 MB archive, keeping ~358 MB INT8 files)..."
curl -fL --retry 3 -o "$MODELS_DIR/whisper-small.tar.bz2" \
  "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-whisper-small.tar.bz2"
tar -xjf "$MODELS_DIR/whisper-small.tar.bz2" -C "$MODELS_DIR"
cp "$MODELS_DIR/sherpa-onnx-whisper-small/small-encoder.int8.onnx" "$MODELS_DIR/"
cp "$MODELS_DIR/sherpa-onnx-whisper-small/small-decoder.int8.onnx" "$MODELS_DIR/"
cp "$MODELS_DIR/sherpa-onnx-whisper-small/small-tokens.txt" "$MODELS_DIR/"
rm -rf "$MODELS_DIR/whisper-small.tar.bz2" "$MODELS_DIR/sherpa-onnx-whisper-small"

echo "==> Done! Models ready in $MODELS_DIR:"
ls -lh "$MODELS_DIR"
