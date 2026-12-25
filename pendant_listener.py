#!/usr/bin/env python3
"""
Always-on BLE listener for AI-Pendant v2 (XIAO nRF52840 Sense).
- Auto-connects and auto-reconnects forever
- Receives adaptive-VAD IMA-ADPCM packets + 5s heartbeats + bookmarks
- Splits clean speech into timestamped local WAV files under ~/code/ai-pendant/recordings/
- Zero cloud
"""

import argparse
import asyncio
import datetime
import json
import os
import struct
import sys
import wave

from bleak import BleakClient, BleakScanner

SVC_UUID    = "19b10000-e8f2-537e-4f6c-d104768a1214"
AUDIO_UUID  = "19b10001-e8f2-537e-4f6c-d104768a1214"
CTRL_UUID   = "19b10002-e8f2-537e-4f6c-d104768a1214"
STATUS_UUID = "19b10003-e8f2-537e-4f6c-d104768a1214"

SAMPLE_RATE = 16000
HEADER_BYTES = 5
PKT_BYTES = HEADER_BYTES + 160
FLAG_SPEECH = 0x01
FLAG_HANGOVER = 0x02
FLAG_BOOKMARK = 0x04
FLAG_CONTINUOUS = 0x08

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
STATE_NAMES = {"L": "Listening (VAD)", "S": "Speech active", "C": "Continuous", "P": "Paused"}


def decode_packet(pkt: bytes) -> tuple[int, int, bytes]:
    seq = pkt[0]
    pred = struct.unpack_from("<h", pkt, 1)[0]
    index = min(pkt[3], 88)
    flags = pkt[4]
    out = bytearray()
    for b in pkt[HEADER_BYTES:]:
        for shift in (0, 4):
            nibble = (b >> shift) & 0x0F
            step = STEP_TABLE[index]
            vpdiff = step >> 3
            if nibble & 4:
                vpdiff += step
            if nibble & 2:
                vpdiff += step >> 1
            if nibble & 1:
                vpdiff += step >> 2
            pred = pred - vpdiff if (nibble & 8) else pred + vpdiff
            if pred > 32767:
                pred = 32767
            elif pred < -32768:
                pred = -32768
            index = max(0, min(88, index + INDEX_TABLE[nibble]))
            out.extend(struct.pack("<h", pred))
    return seq, flags, bytes(out)


class SessionWriter:
    def __init__(self, out_dir: str):
        self.out_dir = out_dir
        os.makedirs(out_dir, exist_ok=True)
        ts = datetime.datetime.now().strftime("%Y-%m-%d_%H-%M-%S")
        self.wav_path = os.path.join(out_dir, f"session_{ts}.wav")
        self.meta_path = os.path.join(out_dir, f"session_{ts}.json")
        self.wf = wave.open(self.wav_path, "wb")
        self.wf.setnchannels(1)
        self.wf.setsampwidth(2)
        self.wf.setframerate(SAMPLE_RATE)
        self.packets = 0
        self.dropped = 0
        self.bookmarks: list[dict] = []
        self.last_seq: int | None = None

    def write(self, pkt: bytes) -> None:
        seq, flags, pcm = decode_packet(pkt)
        if self.last_seq is not None:
            gap = (seq - self.last_seq) & 0xFF
            if gap > 1:
                self.dropped += gap - 1
        self.last_seq = seq
        self.wf.writeframes(pcm)
        self.packets += 1
        if flags & FLAG_BOOKMARK:
            t_sec = round(self.packets * 0.02, 2)
            self.bookmarks.append({"time_sec": t_sec, "packet": self.packets})
            print(f"  [BOOKMARK] @ {t_sec:.2f}s")

    def close(self) -> None:
        self.wf.close()
        meta = {
            "wav": self.wav_path,
            "duration_sec": round(self.packets * 0.02, 2),
            "packets": self.packets,
            "dropped": self.dropped,
            "bookmarks": self.bookmarks,
        }
        with open(self.meta_path, "w", encoding="utf-8") as f:
            json.dump(meta, f, indent=2)
        print(f"Saved {self.wav_path} ({meta['duration_sec']}s, {self.packets} pkts, {self.dropped} dropped)")


async def run_forever(out_dir: str, mode: str, duration: float | None) -> None:
    deadline = (asyncio.get_event_loop().time() + duration) if duration else None
    while True:
        if deadline and asyncio.get_event_loop().time() >= deadline:
            break
        print("Scanning for AI-Pendant...")
        device = await BleakScanner.find_device_by_filter(
            lambda d, adv: (d.name == "AI-Pendant") or (SVC_UUID.lower() in [u.lower() for u in (adv.service_uuids or [])]),
            timeout=10.0,
        )
        if not device:
            continue

        session = SessionWriter(out_dir)
        disconnected = asyncio.Event()

        def on_disc(_client) -> None:
            disconnected.set()

        def on_audio(_h, data: bytearray) -> None:
            if len(data) == PKT_BYTES:
                session.write(bytes(data))

        def on_status(_h, data: bytearray) -> None:
            if len(data) >= 6:
                st = STATE_NAMES.get(chr(data[0]), chr(data[0]))
                nf = struct.unpack_from("<H", data, 4)[0]
                print(f"  [STATUS] {st} | noise_floor={nf} | pkts={session.packets} dropped={session.dropped}")

        try:
            async with BleakClient(device, disconnected_callback=on_disc) as client:
                print(f"Connected to {device.name} (MTU={client.mtu_size}) -> mode={mode}")
                await client.start_notify(AUDIO_UUID, on_audio)
                await client.start_notify(STATUS_UUID, on_status)
                await client.write_gatt_char(CTRL_UUID, mode.encode("ascii"), response=True)

                while not disconnected.is_set():
                    if deadline and asyncio.get_event_loop().time() >= deadline:
                        break
                    await asyncio.sleep(0.2)

                if client.is_connected:
                    await client.stop_notify(AUDIO_UUID)
                    await client.stop_notify(STATUS_UUID)
        except Exception as e:
            print(f"BLE error: {e} (will auto-reconnect)")
        finally:
            session.close()


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("-o", "--out-dir", default=os.path.expanduser("~/code/ai-pendant/recordings"))
    parser.add_argument("-m", "--mode", choices=["A", "F"], default="A", help="A=Auto-VAD (default), F=Continuous")
    parser.add_argument("-d", "--duration", type=float, default=None, help="Optional seconds before exiting")
    args = parser.parse_args()
    try:
        asyncio.run(run_forever(args.out_dir, args.mode, args.duration))
    except KeyboardInterrupt:
        print("\nStopped cleanly.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
