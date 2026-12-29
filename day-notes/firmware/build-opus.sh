#!/bin/bash
# Usage: ./build-opus.sh   gets the Opus sound compressor and builds it for the mic (and for this computer, for tests)
set -euo pipefail; cd "$(dirname "$0")"; V=opus-1.6.1
SUM=6ffcb593207be92584df15b32466ed64bbec99109f007c82205f0194572411a1
D="$PWD/../build/opus-dl"; O="$PWD/../build/opus"; mkdir -p "$D" "$O"
[ -f "$D/$V.tar.gz" ] || curl -fsSL -o "$D/$V.tar.gz" "https://ftp.osuosl.org/pub/xiph/releases/opus/$V.tar.gz"
sum() { if command -v sha256sum >/dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1; }
[ "$(sum "$D/$V.tar.gz")" = "$SUM" ] || { echo "$V.tar.gz: this is not the file we expect (wrong checksum), so it was not kept"; rm -f "$D/$V.tar.gz"; exit 1; }
[ -d "$D/src/silk" ] || { mkdir -p "$D/src"; tar xzf "$D/$V.tar.gz" -C "$D/src" --strip-components 1; }
S="$D/src"
list() { sed -e ':a' -e '/\\$/N; s/\\\n/ /; ta' "$S/$1" | awk -v k="$2" '$1==k {for(i=3;i<=NF;i++) print $i}'; }
FILES=$( { list silk_sources.mk SILK_SOURCES; list silk_sources.mk SILK_SOURCES_FIXED; list celt_sources.mk CELT_SOURCES; list opus_sources.mk OPUS_SOURCES; } )
DEF="-DOPUS_BUILD -DFIXED_POINT=1 -DDISABLE_FLOAT_API -DVAR_ARRAYS -DHAVE_LRINTF -DPACKAGE_VERSION=\"1.6.1\""
INC="-I$S/include -I$S/celt -I$S/silk -I$S/silk/fixed -I$S/src -I$S"
build() { # name, compiler, archiver, flags
  local o="$O/$1"; rm -rf "$o"; mkdir -p "$o"
  printf '%s\n' $FILES | xargs -P 4 -I{} sh -c 'f="{}"; "$0" $1 -c "'"$S"'/$f" -o "'"$o"'/$(echo "$f" | tr / _).o"' "$2" "$4 $DEF $INC -w"
  "$3" rcs "$O/lib$1.a" "$o"/*.o; rm -rf "$o"; ls -la "$O/lib$1.a"
}
# The compiler that came with the Seeed board package: macOS, then Linux
T=
for a in "${ARDUINO_DIRECTORIES_DATA:-}" ~/Library/Arduino15 ~/.arduino15; do
  for t in "$a"/packages/Seeeduino/tools/arm-none-eabi-gcc/*/bin; do [ -x "$t/arm-none-eabi-gcc" ] && T=$t; done
  [ -z "$T" ] || break
done
[ -n "$T" ] || { echo "The Seeeduino board package is missing. Install it first, see README.md"; exit 1; }
build opus-mic "$T/arm-none-eabi-gcc" "$T/arm-none-eabi-ar" "-mcpu=cortex-m4 -mthumb -mfloat-abi=hard -mfpu=fpv4-sp-d16 -O2 -ffunction-sections -fdata-sections -DOPUS_ARM_ASM -DOPUS_ARM_INLINE_ASM -DOPUS_ARM_INLINE_EDSP -DOPUS_ARM_INLINE_MEDIA"
build opus-host cc ar "-O2"
cp -R "$S/include" "$O/"
