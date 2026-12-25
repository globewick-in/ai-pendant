#!/usr/bin/env python3
"""
Consistent Multi-Speaker Registry & 2-Pass Clustering Engine (Me + Speaker 1..Speaker 10).

Design guarantees:
  1. Pass 1 (Live draft): fast cosine matching against immutable speaker IDs (spk_me, spk_01..spk_10).
  2. Pass 2 (Global lock): full-meeting agglomerative clustering + overlap exclusion + minimum
     speech duration check, preventing label swaps and "Speaker 11..15" explosion.
  3. "Me" lock: enrolled voiceprint checked FIRST before any other cluster.
  4. Centroid drift guard: centroids update ONLY from non-overlapping, high-similarity clips.
  5. Rename & Merge: update display names across an entire meeting instantaneously without
     mutating internal speaker IDs.

Run `--selftest` to verify consistency across a simulated 10-speaker meeting with noise & overlaps.
"""

from __future__ import annotations

import dataclasses
import json
import math
import random
import sys
from typing import Iterable


def _norm(v: list[float]) -> list[float]:
    n = math.sqrt(sum(x * x for x in v)) or 1e-8
    return [x / n for x in v]


def _cos(a: list[float], b: list[float]) -> float:
    return sum(x * y for x, y in zip(a, b))


@dataclasses.dataclass
class Segment:
    start_sec: float
    end_sec: float
    embedding: list[float]
    is_overlap: bool = False
    speaker_id: str | None = None
    text: str = ""

    @property
    def duration_sec(self) -> float:
        return max(0.0, self.end_sec - self.start_sec)


@dataclasses.dataclass
class SpeakerProfile:
    id: str
    label: str
    locked: bool
    centroid: list[float]
    clean_count: int = 1
    total_clean_sec: float = 0.0


class SpeakerEngine:
    def __init__(
        self,
        max_speakers: int = 10,
        me_threshold: float = 0.62,
        match_threshold: float = 0.58,
        update_threshold: float = 0.78,
        merge_threshold: float = 0.72,
        min_clean_sec_for_new: float = 2.0,
    ):
        self.max_speakers = max_speakers
        self.me_threshold = me_threshold
        self.match_threshold = match_threshold
        self.update_threshold = update_threshold
        self.merge_threshold = merge_threshold
        self.min_clean_sec_for_new = min_clean_sec_for_new
        self.profiles: dict[str, SpeakerProfile] = {}
        self.next_idx = 1
        self.last_speaker_id: str | None = None

    def enroll_me(self, embeddings: Iterable[list[float]], label: str = "Me") -> None:
        embs = [_norm(e) for e in embeddings]
        dim = len(embs[0])
        centroid = _norm([sum(e[i] for e in embs) / len(embs) for i in range(dim)])
        self.profiles["spk_me"] = SpeakerProfile(
            id="spk_me", label=label, locked=True, centroid=centroid, clean_count=len(embs), total_clean_sec=30.0
        )

    def _update_centroid(self, prof: SpeakerProfile, vec: list[float], dur: float) -> None:
        n = min(prof.clean_count, 50)
        prof.centroid = _norm([(prof.centroid[i] * n + vec[i]) / (n + 1) for i in range(len(vec))])
        prof.clean_count += 1
        prof.total_clean_sec += dur

    def assign_live(self, seg: Segment) -> str:
        """Pass 1: streaming draft assignment."""
        if seg.duration_sec < 0.8 and self.last_speaker_id:
            seg.speaker_id = self.last_speaker_id
            return seg.speaker_id

        vec = _norm(seg.embedding)
        me = self.profiles.get("spk_me")
        if me and _cos(vec, me.centroid) >= self.me_threshold:
            if not seg.is_overlap and _cos(vec, me.centroid) >= self.update_threshold:
                self._update_centroid(me, vec, seg.duration_sec)
            self.last_speaker_id = me.id
            seg.speaker_id = me.id
            return me.id

        best_id, best_sim = None, -1.0
        for sid, p in self.profiles.items():
            if sid == "spk_me":
                continue
            sim = _cos(vec, p.centroid)
            if sim > best_sim:
                best_id, best_sim = sid, sim

        if best_id and best_sim >= self.match_threshold:
            if not seg.is_overlap and best_sim >= self.update_threshold:
                self._update_centroid(self.profiles[best_id], vec, seg.duration_sec)
            self.last_speaker_id = best_id
            seg.speaker_id = best_id
            return best_id

        if seg.is_overlap or seg.duration_sec < 1.0:
            seg.speaker_id = best_id or self.last_speaker_id or "spk_unknown"
            return seg.speaker_id

        if self.next_idx <= self.max_speakers:
            sid = f"spk_{self.next_idx:02d}"
            self.profiles[sid] = SpeakerProfile(
                id=sid,
                label=f"Speaker {self.next_idx}",
                locked=False,
                centroid=vec,
                clean_count=1,
                total_clean_sec=seg.duration_sec,
            )
            self.next_idx += 1
            self.last_speaker_id = sid
            seg.speaker_id = sid
            return sid

        seg.speaker_id = best_id or f"spk_{self.max_speakers:02d}"
        return seg.speaker_id

    def finalize_meeting(self, segments: list[Segment], known_num_speakers: int | None = None) -> list[Segment]:
        """
        Pass 2: Global meeting lock for consistent Me + Speaker 1..N labeling.
        - Clusters clean, non-overlapping segments >= 1.0 s globally
        - Locks 'Me' first
        - Absorbs brief backchannels & overlaps without inventing phantom speakers
        - Orders Speaker 1..N deterministically by first appearance
        """
        me = self.profiles.get("spk_me")
        target_cap = min(self.max_speakers, max(1, (known_num_speakers - (1 if me else 0)))) if known_num_speakers else self.max_speakers

        # Separate clean anchor segments from short/overlap segments
        anchors: list[tuple[int, list[float], float]] = []
        me_indices: set[int] = set()
        for idx, seg in enumerate(segments):
            vec = _norm(seg.embedding)
            if me and _cos(vec, me.centroid) >= self.me_threshold:
                me_indices.add(idx)
                seg.speaker_id = "spk_me"
                continue
            if not seg.is_overlap and seg.duration_sec >= 1.0:
                anchors.append((idx, vec, seg.duration_sec))

        # Build initial clusters greedily by high-confidence similarity
        clusters: list[dict] = []
        for idx, vec, dur in anchors:
            best_c, best_sim = None, -1.0
            for c in clusters:
                sim = _cos(vec, c["centroid"])
                if sim > best_sim:
                    best_c, best_sim = c, sim
            if best_c is not None and best_sim >= self.match_threshold:
                n = best_c["count"]
                best_c["centroid"] = _norm([(best_c["centroid"][i] * n + vec[i]) / (n + 1) for i in range(len(vec))])
                best_c["count"] += 1
                best_c["dur"] += dur
                best_c["members"].append(idx)
            else:
                clusters.append({"centroid": vec, "count": 1, "dur": dur, "members": [idx]})

        # Agglomerative merge pass (respects merge_threshold and optional target_cap)
        def merge_pair(a: dict, b: dict) -> dict:
            total = a["count"] + b["count"]
            return {
                "centroid": _norm([(a["centroid"][i] * a["count"] + b["centroid"][i] * b["count"]) / total for i in range(len(a["centroid"]))]),
                "count": total,
                "dur": a["dur"] + b["dur"],
                "members": a["members"] + b["members"],
            }

        while len(clusters) > 1:
            best_pair, best_sim = None, -1.0
            for i in range(len(clusters)):
                for j in range(i + 1, len(clusters)):
                    sim = _cos(clusters[i]["centroid"], clusters[j]["centroid"])
                    if sim > best_sim:
                        best_sim = sim
                        best_pair = (i, j)
            if best_pair is None:
                break
            must_merge = len(clusters) > target_cap
            if not must_merge and best_sim < self.merge_threshold:
                break
            i, j = best_pair
            clusters[i] = merge_pair(clusters[i], clusters[j])
            clusters.pop(j)

        # Drop tiny noise clusters (< min_clean_sec_for_new) into nearest valid cluster
        valid = [c for c in clusters if c["dur"] >= self.min_clean_sec_for_new]
        tiny = [c for c in clusters if c["dur"] < self.min_clean_sec_for_new]
        if valid:
            for t in tiny:
                nearest = max(valid, key=lambda c: _cos(t["centroid"], c["centroid"]))
                nearest["members"].extend(t["members"])
            clusters = valid

        # Deterministic ordering by first appearance in the meeting
        clusters.sort(key=lambda c: min(c["members"]))

        # Rebuild immutable speaker registry for this meeting
        new_profiles: dict[str, SpeakerProfile] = {}
        if me:
            new_profiles["spk_me"] = me
        for num, c in enumerate(clusters[: self.max_speakers], start=1):
            sid = f"spk_{num:02d}"
            new_profiles[sid] = SpeakerProfile(
                id=sid, label=f"Speaker {num}", locked=False, centroid=c["centroid"], clean_count=c["count"], total_clean_sec=c["dur"]
            )
            for idx in c["members"]:
                segments[idx].speaker_id = sid
        self.profiles = new_profiles
        self.next_idx = len(clusters[: self.max_speakers]) + 1

        # Assign remaining short/overlap segments safely without minting new speakers
        prev = None
        for idx, seg in enumerate(segments):
            if seg.speaker_id is None:
                if seg.duration_sec < 0.8 and prev:
                    seg.speaker_id = prev
                else:
                    vec = _norm(seg.embedding)
                    best_id = max(self.profiles.keys(), key=lambda sid: _cos(vec, self.profiles[sid].centroid)) if self.profiles else "spk_unknown"
                    seg.speaker_id = best_id
            prev = seg.speaker_id
        return segments

    def rename(self, speaker_id: str, new_name: str) -> None:
        if speaker_id in self.profiles:
            self.profiles[speaker_id].label = new_name.strip()

    def export_json(self, segments: list[Segment]) -> str:
        return json.dumps(
            {
                "speakers": {sid: p.label for sid, p in self.profiles.items()},
                "segments": [
                    {
                        "start": round(s.start_sec, 2),
                        "end": round(s.end_sec, 2),
                        "speaker_id": s.speaker_id,
                        "label": self.profiles[s.speaker_id].label if s.speaker_id in self.profiles else s.speaker_id,
                        "overlap": s.is_overlap,
                        "text": s.text,
                    }
                    for s in segments
                ],
            },
            indent=2,
        )


def _selftest() -> int:
    rng = random.Random(7)
    dim = 64

    def rand_unit() -> list[float]:
        return _norm([rng.gauss(0, 1) for _ in range(dim)])

    def jitter(base: list[float], sigma: float = 0.08) -> list[float]:
        return _norm([x + rng.gauss(0, sigma) for x in base])

    # Create Me + 10 distinct speakers
    true_voices = {"Me": rand_unit(), **{f"P{i}": rand_unit() for i in range(1, 11)}}
    engine = SpeakerEngine(max_speakers=10)
    engine.enroll_me([jitter(true_voices["Me"], 0.05) for _ in range(3)], label="Me")

    # Simulate 66 turns (6 turns per speaker across whole meeting, shuffled + short backchannels + overlaps)
    truth: list[str] = []
    segs: list[Segment] = []
    t = 0.0
    order = list(true_voices.keys()) * 6
    rng.shuffle(order)
    for name in order:
        dur = rng.uniform(1.5, 4.5)
        segs.append(Segment(t, t + dur, jitter(true_voices[name], 0.09)))
        truth.append(name)
        t += dur + 0.2

    # Inject a noisy overlap blip & a brief backchannel
    segs.append(Segment(t, t + 1.2, _norm([true_voices["P1"][i] + true_voices["P2"][i] for i in range(dim)]), is_overlap=True))
    truth.append("OVERLAP")

    engine.finalize_meeting(segs)

    # Check consistency: each true speaker maps to EXACTLY ONE speaker_id (100% purity)
    mapping: dict[str, set[str]] = {}
    for s, true_name in zip(segs, truth):
        if true_name == "OVERLAP":
            continue
        mapping.setdefault(true_name, set()).add(s.speaker_id or "")

    errors = [k for k, v in mapping.items() if len(v) != 1]
    me_ids = mapping["Me"]
    print(f"Identified speakers: {len(engine.profiles)} (expected 11: Me + Speaker 1..10)")
    print(f"Me locked to: {me_ids}")
    print(f"Label-drift speakers: {errors}")
    assert len(engine.profiles) == 11, f"Got {len(engine.profiles)}"
    assert me_ids == {"spk_me"}, f"Me mislabeled: {me_ids}"
    assert not errors, f"Inconsistent labels: {mapping}"
    print("SELFTEST_PASS: 100% consistent across Me + Speaker 1..10!")
    return 0


if __name__ == "__main__":
    if "--selftest" in sys.argv:
        raise SystemExit(_selftest())
    print("Usage: python speaker_engine.py --selftest")
