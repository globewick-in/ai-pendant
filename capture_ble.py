#!/usr/bin/env python3
"""Wirelessly receive IMA-ADPCM audio from AI-Pendant (XIAO nRF52840 Sense) over BLE and save locally as WAV."""

import argparse
import asyncio
import math
import struct
import sys
import time
import wave

from bleak import BleakClient, BleakScanner

SVC_UUID   = "19b10000-e8f2-537e-4f6c-d104768a1214"
AUDIO_UUID = "19b10001-e8f2-537e-4f6c-d104768a1214"
CTRL_UUID  = "19b10002-e8f2-537e-4f6c-d104768a1214"

SAMPLE_RATE = 16000
HEADER_BYTES = 5
ADPCM_BYTES = 160
PKT_BYTES = HEADER_BYTES + ADPCM_BYTES

STEP_TABLE = (
    7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
    19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
    50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
    130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
    337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
    876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
    2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
    5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
    15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
)
INDEX_TABLE = (-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8)


def decode_nibble(nibble: int, pred: int, index: int) -> tuple[int, int, int]:
    step = STEP_TABLE[index]
    vpdiff = step >> 3
    if nibble & 4:
        vpdiff += step
    if nibble & 2:
        vpdiff += step >> 1
    if nibble & 1:
        vpdiff += step >> 2
    if nibble & 8:
        pred -= vpdiff
    else:
        pred += vpdiff
    if pred > 32767:
        pred = 32767
    elif pred < -32768:
        pred = -32768
    index += INDEX_TABLE[nibble]
    if index < 0:
        index = 0
    elif index > 88:
        index = 88
    return pred, pred, index


def decode_packet(pkt: bytes) -> tuple[int, list[int]]:
    seq = pkt[0]
    pred = struct.unpack_from("<h", pkt, 1)[0]
    index = min(pkt[3], 88)
    samples: list[int] = []
    for b in pkt[HEADER_BYTES:]:
        s0, pred, index = decode_nibble(b & 0x0F, pred, index)
        s1, pred, index = decode_nibble((b >> 4) & 0x0F, pred, index)
        samples.append(s0)
        samples.append(s1)
    return seq, samples


async def run(duration: float, output: str, timeout: float) -> int:
    print("Scanning for AI-Pendant over Bluetooth...")
    device = await BleakScanner.find_device_by_filter(
        lambda d, adv: (d.name == "AI-Pendant") or (SVC_UUID.lower() in [u.lower() for u in (adv.service_uuids or [])]),
        timeout=timeout,
    )
    if not device:
        print("AI-Pendant not found. Make sure it is powered on and not connected to another app.", file=sys.stderr)
        return 1

    print(f"Found {device.name} ({device.address}), connecting...")
    all_samples: list[int] = []
    packets = 0
    dropped = 0
    last_seq: int | None = None

    def on_notify(_handle, data: bytearray) -> None:
        nonlocal packets, dropped, last_seq
        if len(data) != PKT_BYTES:
            return
        seq, samples = decode_packet(bytes(data))
        if last_seq is not None:
            gap = (seq - last_seq) & 0xFF
            if gap > 1:
                dropped += gap - 1
        last_seq = seq
        packets += 1
        all_samples.extend(samples)

    async with BleakClient(device) as client:
        print(f"Connected! MTU={client.mtu_size}")
        await client.start_notify(AUDIO_UUID, on_notify)
        print(f"Recording {duration:.1f}s wirelessly over BLE... speak near the pendant!")
        await client.write_gatt_char(CTRL_UUID, b"R", response=True)
        await asyncio.sleep(duration)
        await client.write_gatt_char(CTRL_UUID, b"S", response=True)
        await asyncio.sleep(0.15)
        await client.stop_notify(AUDIO_UUID)

    if not all_samples:
        print("No audio packets received.", file=sys.stderr)
        return 1

    raw = struct.pack(f"<{len(all_samples)}h", *all_samples)
    with wave.open(output, "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(SAMPLE_RATE)
        wf.writeframes(raw)

    elapsed = len(all_samples) / SAMPLE_RATE
    peak = max(abs(s) for s in all_samples)
    rms = math.sqrt(sum(s * s for s in all_samples) / len(all_samples))
    print(f"Saved {output} ({elapsed:.2f}s, {packets} packets, {dropped} dropped)")
    print(f"Signal check -> peak: {peak}/32767 ({peak/32767*100:.1f}%), rms: {rms:.1f}")
    print(f"Play it with: afplay {output}")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("-d", "--duration", type=float, default=10.0, help="Recording seconds")
    parser.add_argument("-o", "--output", default="ble_recording.wav", help="Output WAV path")
    parser.add_argument("-t", "--timeout", type=float, default=15.0, help="BLE scan timeout")
    args = parser.parse_args()
    return asyncio.run(run(args.duration, args.output, args.timeout))


if __name__ == "__main__":
    raise SystemExit(main())
