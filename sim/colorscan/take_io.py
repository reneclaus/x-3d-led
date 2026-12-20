"""Reader and quick summary for raw scan recordings (Scan tab, "Keep raw recording").

Usage:
    python -m sim.colorscan.take_io <take_dir> [<take_dir> ...]

A take directory holds meta.json, blobs.bin, wled.bin, capture.csv, imu.csv and events.csv.
Binary layouts mirror android/core/.../colorscan/TakeIo.kt; takes from the 2026-12-09 capture
lab use the same layouts.
"""

from __future__ import annotations

import csv
import json
import struct
import sys
from dataclasses import dataclass
from pathlib import Path

import numpy as np

BLOB_MAGIC = b"X3DLBLB1"
WLED_MAGIC = b"X3DLWLD1"
PATTERNS = [
    "OFF",
    "STATIC_WHITE",
    "STATIC_RGB",
    "STRIP_TIMING",
    "CODE_RGB",
    "CODE_RGBK",
    "CODE_BINARY",
]


@dataclass
class BlobFrame:
    t_ns: int
    seq: int
    n_detected: int
    flags: int
    proc_ms: float
    blobs: np.ndarray  # (n, fields)


@dataclass
class Blobs:
    width: int
    height: int
    fields: list[str]
    frames: list[BlobFrame]


@dataclass
class Wled:
    led_count: int
    send_start_ns: np.ndarray
    send_end_ns: np.ndarray
    step: np.ndarray
    segment: np.ndarray
    pattern: np.ndarray
    step_hz: np.ndarray
    active_fraction: np.ndarray
    rgb: np.ndarray  # (n, led_count, 3) uint8


def read_blobs(path: Path, fields: list[str] | None = None) -> Blobs:
    data = path.read_bytes()
    if data[:8] != BLOB_MAGIC:
        raise ValueError(f"{path}: bad magic {data[:8]!r}")
    _ver, width, height, fpb = struct.unpack_from("<4i", data, 8)
    off = 24
    frames: list[BlobFrame] = []
    while off + 28 <= len(data):
        t_ns, seq, n, n_det, flags, proc_ms = struct.unpack_from("<q4if", data, off)
        off += 28
        nbytes = n * fpb * 4
        if off + nbytes > len(data):
            break
        arr = np.frombuffer(data, dtype="<f4", count=n * fpb, offset=off).reshape(n, fpb)
        off += nbytes
        frames.append(BlobFrame(t_ns, seq, n_det, flags, proc_ms, arr))
    names = fields or [
        "u",
        "v",
        "peak",
        "blurPeak",
        "bg",
        "r",
        "g",
        "b",
        "area",
        "satCount",
        "hr",
        "hg",
        "hb",
    ]
    return Blobs(width, height, names[:fpb], frames)


def read_wled(path: Path) -> Wled:
    data = path.read_bytes()
    if data[:8] != WLED_MAGIC:
        raise ValueError(f"{path}: bad magic {data[:8]!r}")
    _ver, led_count = struct.unpack_from("<2i", data, 8)
    rec = 40 + led_count * 3
    n = (len(data) - 16) // rec
    head = np.zeros(
        n,
        dtype=[
            ("s0", "<i8"),
            ("s1", "<i8"),
            ("step", "<i8"),
            ("seg", "<i4"),
            ("pat", "<i4"),
            ("hz", "<f4"),
            ("frac", "<f4"),
        ],
    )
    rgb = np.zeros((n, led_count, 3), dtype=np.uint8)
    for i in range(n):
        o = 16 + i * rec
        head[i] = struct.unpack_from("<3q2i2f", data, o)
        rgb[i] = np.frombuffer(data, dtype=np.uint8, count=led_count * 3, offset=o + 40).reshape(
            led_count, 3
        )
    return Wled(
        led_count,
        head["s0"],
        head["s1"],
        head["step"],
        head["seg"],
        head["pat"],
        head["hz"],
        head["frac"],
        rgb,
    )


def read_csv(path: Path) -> list[dict[str, str]]:
    if not path.exists():
        return []
    with path.open(newline="") as f:
        return list(csv.DictReader(f))


def classify_color(blobs: np.ndarray, idx: dict[str, int]) -> np.ndarray:
    """0 = red, 1 = green, 2 = blue, 3 = white/ambiguous, by dominant-channel share."""
    rgb = blobs[:, [idx["r"], idx["g"], idx["b"]]].astype(np.float64)
    tot = rgb.sum(axis=1) + 1e-6
    share = rgb / tot[:, None]
    cls = np.argmax(share, axis=1)
    cls[share.max(axis=1) < 0.5] = 3
    return cls


def summarize(rec_dir: Path) -> dict:
    meta = json.loads((rec_dir / "meta.json").read_text())
    out: dict = {"name": meta.get("name", rec_dir.name)}
    preset = meta.get("settings", {}).get("presetId")  # lab takes only
    if preset:
        out["preset"] = preset
    summ = meta.get("summary", {})
    out["duration_s"] = summ.get("durationSec")
    cam = meta.get("camera", {})
    out["camera"] = f"{cam.get('streamWidth')}x{cam.get('streamHeight')} @ {cam.get('fps')} fps"

    cap = read_csv(rec_dir / "capture.csv")
    if cap:
        t = np.array([int(r["tNs"]) for r in cap], dtype=np.int64)
        dt = np.diff(t) / 1e6
        exp = np.array([float(r["exposureNs"] or 0) for r in cap]) / 1e3
        iso = np.array([float(r["iso"] or 0) for r in cap])
        out["capture_frames"] = len(cap)
        out["capture_fps"] = round(1000.0 / np.median(dt), 2) if len(dt) else None
        out["capture_gaps_gt_1.5x"] = int((dt > 1.5 * np.median(dt)).sum()) if len(dt) else 0
        out["exposure_us_median"] = float(np.median(exp))
        out["iso_median"] = float(np.median(iso))
        out["ois_modes"] = sorted({r["oisMode"] for r in cap})
        out["focus_diopters"] = sorted({r["focusDiopters"] for r in cap})[:5]

    bpath = rec_dir / "blobs.bin"
    if bpath.exists():
        b = read_blobs(bpath, meta.get("files", {}).get("blobFields"))
        idx = {n: i for i, n in enumerate(b.fields)}
        nb = np.array([f.blobs.shape[0] for f in b.frames])
        proc = np.array([f.proc_ms for f in b.frames])
        out["processed_frames"] = len(b.frames)
        if b.frames:
            ts = np.array([f.t_ns for f in b.frames])
            pdt = np.diff(ts) / 1e6
            out["processed_fps"] = round(1000.0 / np.median(pdt), 2) if len(pdt) else None
            out["processed_gaps_gt_1.5x"] = (
                int((pdt > 1.5 * np.median(pdt)).sum()) if len(pdt) else 0
            )
            out["blobs_per_frame_p10_50_90"] = [int(x) for x in np.percentile(nb, [10, 50, 90])]
            out["proc_ms_median_p95"] = [round(float(x), 2) for x in np.percentile(proc, [50, 95])]
            allb = np.concatenate([f.blobs for f in b.frames if len(f.blobs)]) if nb.sum() else None
            if allb is not None:
                bright = allb[allb[:, idx["peak"]] > 80]
                if len(bright):
                    cls = classify_color(bright, idx)
                    out["bright_blob_color_share_RGBW"] = [
                        round(float((cls == k).mean()), 3) for k in range(4)
                    ]
                    out["bright_blob_saturated_share"] = round(
                        float((bright[:, idx["satCount"]] > 0).mean()), 3
                    )

    wpath = rec_dir / "wled.bin"
    if wpath.exists():
        w = read_wled(wpath)
        out["led_steps"] = len(w.step)
        if len(w.step) > 1:
            per_seg = []
            for seg in np.unique(w.segment):
                m = w.segment == seg
                d = np.diff(w.send_start_ns[m]) / 1e6
                if len(d):
                    per_seg.append(
                        {
                            "segment": int(seg),
                            "pattern": PATTERNS[int(w.pattern[m][0])],
                            "hz": float(w.step_hz[m][0]),
                            "steps": int(m.sum()),
                            "interval_ms_median": round(float(np.median(d)), 3),
                            "interval_ms_p1_p99": [
                                round(float(x), 3) for x in np.percentile(d, [1, 99])
                            ],
                            "send_ms_median": round(
                                float(np.median((w.send_end_ns[m] - w.send_start_ns[m]) / 1e6)), 3
                            ),
                        }
                    )
            out["led_segments"] = per_seg

    imu = read_csv(rec_dir / "imu.csv")
    if imu:
        rates = {}
        for name in sorted({r["sensor"] for r in imu}):
            t = np.array([int(r["tNs"]) for r in imu if r["sensor"] == name])
            if len(t) > 1:
                rates[name] = round(1e9 / float(np.median(np.diff(t))), 1)
        out["imu_hz"] = rates

    ev = read_csv(rec_dir / "events.csv")
    out["events"] = [
        f"{(int(e['tNs']) - meta.get('startElapsedNs', 0)) / 1e9:7.2f}s {e['type']}: {e['detail']}"
        for e in ev
    ]
    for k in ("ledError", "cameraError", "pipelineError"):
        if summ.get(k) not in (None, ""):
            out[k] = summ[k]
    return out


def main(argv: list[str]) -> int:
    if not argv:
        print(__doc__)
        return 2
    for d in argv:
        s = summarize(Path(d))
        print(json.dumps(s, indent=2, default=str))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
