#!/bin/bash
# Usage: ./flash.sh [test]   builds and loads the Day Notes Mic software onto the XIAO nRF52840 Sense over USB
set -euo pipefail; cd "$(dirname "$0")"
# Every mic gets its own pairing PIN
[ -f DayNotesMic/pin.h ] || python3 -c "import secrets;print('#define MIC_PIN \"%06d\"'%secrets.randbelow(10**6))" > DayNotesMic/pin.h
echo "Pairing PIN: $(grep -o '[0-9]\{6\}' DayNotesMic/pin.h)"
# The Seeed tools call "python"
mkdir -p ../build/bin; printf '#!/bin/sh\nexec python3 "$@"\n' > ../build/bin/python; chmod +x ../build/bin/python; export PATH="$PWD/../build/bin:$PATH"
[ -f ../build/opus/libopus-mic.a ] || ./build-opus.sh
X="-I$PWD/../build/opus/include"; [ "${1:-}" = test ] && X="$X -DUSB_TEST=1"
F=(--build-property "compiler.cpp.extra_flags=$X" --build-property "compiler.libraries.ldflags=$PWD/../build/opus/libopus-mic.a")
B=Seeeduino:nrf52:xiaonRF52840Sense
arduino-cli compile -b $B "${F[@]}" --output-dir ../build/mic DayNotesMic
P=$(ls /dev/cu.usbmodem* /dev/ttyACM* 2>/dev/null | head -1 || true) # macOS, Linux
[ -n "$P" ] || { echo "The board was not found. Connect it over USB."; exit 1; }
arduino-cli upload -b $B -p "$P" --input-dir ../build/mic DayNotesMic
