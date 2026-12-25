#!/usr/bin/env python3
"""Capture raw 16 kHz mono PCM16 audio from XIAO nRF52840 Sense over USB serial."""

import argparse
import math
import struct
import sys
import time
import wave

import serial
from serial.tools import list_ports


def find_xiao_port() -> str | None:
    for p in list_ports.comports():
        desc = f"{p.description} {p.manufacturer} {p.device}".lower()
        if "xiao" in desc or "usbmodem" in desc or "seeed" in desc:
            return p.device
    return None


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("-p", "--port", default=None, help="Serial port (auto-detected if omitted)")
    parser.add_argument("-d", "--duration", type=float, default=10.0, help="Recording seconds")
    parser.add_argument("-o", "--output", default="test_recording.wav", help="Output WAV path")
    args = parser.parse_args()

    port = args.port or find_xiao_port()
    if not port:
        print("Could not find XIAO nRF52840 Sense serial port.", file=sys.stderr)
        return 1

    sample_rate = 16000
    target_bytes = int(sample_rate * args.duration) * 2  # 16-bit mono

    print(f"Opening {port}...")
    with serial.Serial(port, 921600, timeout=2.0) as ser:
        time.sleep(0.3)
        ser.reset_input_buffer()

        # Quick ping check
        ser.write(b"P")
        resp = ser.read(4)
        if resp != b"PONG":
            print(f"Warning: expected PONG, got {resp!r} (continuing)")

        print(f"Recording {args.duration:.1f}s... speak near the pendant now!")
        ser.reset_input_buffer()
        ser.write(b"R")

        marker = ser.read(4)
        if marker != b"SYNC":
            print(f"Failed to start recording, got {marker!r}", file=sys.stderr)
            ser.write(b"S")
            return 1

        data = bytearray()
        t_start = time.monotonic()
        hard_deadline = t_start + args.duration + 5.0
        while len(data) < target_bytes and time.monotonic() < hard_deadline:
            chunk = ser.read(min(4096, target_bytes - len(data)))
            if chunk:
                data.extend(chunk)

        ser.write(b"S")

    # Trim to even byte count for 16-bit samples
    if len(data) % 2 == 1:
        data = data[:-1]

    samples = struct.unpack(f"<{len(data)//2}h", data) if data else ()
    elapsed = len(samples) / sample_rate
    peak = max((abs(s) for s in samples), default=0)
    rms = math.sqrt(sum(s * s for s in samples) / len(samples)) if samples else 0.0

    with wave.open(args.output, "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(sample_rate)
        wf.writeframes(data)

    print(f"Saved {args.output} ({elapsed:.2f}s, {len(data)} bytes)")
    print(f"Signal check -> peak: {peak}/32767 ({peak/32767*100:.1f}%), rms: {rms:.1f}")
    print(f"Play it with: afplay {args.output}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
