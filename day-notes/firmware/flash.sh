#!/bin/bash
# Usage: ./flash.sh [test]   builds and loads the Day Notes Mic software onto the XIAO nRF52840 Sense over USB
set -euo pipefail; cd "$(dirname "$0")"
# Every mic gets its own pairing PIN
[ -f DayNotesMic/pin.h ] || python3 -c "import secrets;print('#define MIC_PIN \"%06d\"'%secrets.randbelow(10**6))" > DayNotesMic/pin.h
echo "Pairing PIN: $(grep -o '[0-9]\{6\}' DayNotesMic/pin.h)"
# The Seeed tools call "python"
mkdir -p ../build/bin; printf '#!/bin/sh\nexec python3 "$@"\n' > ../build/bin/python; chmod +x ../build/bin/python; export PATH="$PWD/../build/bin:$PATH"
F=(); [ "${1:-}" = test ] && F=(--build-property "compiler.cpp.extra_flags=-DUSB_TEST=1")
B=Seeeduino:nrf52:xiaonRF52840Sense
arduino-cli compile -b $B ${F[@]+"${F[@]}"} --output-dir ../build/mic DayNotesMic
P=$(ls /dev/cu.usbmodem* | head -1)
arduino-cli upload -b $B -p "$P" --input-dir ../build/mic DayNotesMic
