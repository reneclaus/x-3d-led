import json
import struct

import numpy as np

from sim.colorscan.take_io import read_blobs, read_wled, summarize


def _write_recording(d):
    (d / "meta.json").write_text(
        json.dumps(
            {
                "schema": "x3dled-take-v1",
                "name": "scan_test",
                "startElapsedNs": 1_000_000_000,
                "settings": {"fps": 60, "exposureUs": 1000, "iso": 400, "stepHz": 30.0},
                "camera": {"streamWidth": 1920, "streamHeight": 1080, "fps": 60},
                "files": {
                    "blobFields": [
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
                },
                "summary": {"durationSec": 1.0},
            }
        )
    )
    blobs = bytearray(b"X3DLBLB1" + struct.pack("<4i", 1, 1920, 1080, 13))
    for k in range(3):
        n = 2
        blobs += struct.pack("<q4if", 1_000_000_000 + k * 16_666_667, k, n, n, 0, 2.5)
        for j in range(n):
            # one red-ish and one green-ish bright blob
            rgb = (200, 20, 10) if j == 0 else (10, 180, 30)
            blobs += struct.pack("<13f", 100 + j, 200, 220, 150, 5, *rgb, 12, 1, *rgb)
    (d / "blobs.bin").write_bytes(bytes(blobs))
    led = 4
    wled = bytearray(b"X3DLWLD1" + struct.pack("<2i", 1, led))
    for k in range(5):
        t = 1_000_000_000 + k * 33_333_333
        wled += struct.pack("<3q2i2f", t, t + 200_000, k, 0, 4, 30.0, 1.0)
        wled += bytes([k % 256] * (led * 3))
    (d / "wled.bin").write_bytes(bytes(wled))
    (d / "capture.csv").write_text(
        "tNs,frameNumber,exposureNs,iso,frameDurationNs,rollingShutterSkewNs,focusDiopters,"
        "oisMode,aeMode,aeState,afState,awbState,evComp,gainR,gainGe,gainGo,gainB,"
        "fx,fy,cx,cy,skew,cropX,cropY,cropW,cropH\n"
        + "".join(
            f"{1_000_000_000 + k * 16_666_667},{k},1000000,400,16666667,7000000,0.5,0,0,0,2,"
            f"2,-12,2,1,1,2,3287,3287,2300,1747,0,0,0,4624,3472\n"
            for k in range(4)
        )
    )
    (d / "imu.csv").write_text(
        "sensor,tNs,x,y,z,w\n"
        + "".join(f"gyro,{1_000_000_000 + k * 2_500_000},0,0,0,0\n" for k in range(10))
    )
    (d / "events.csv").write_text('tNs,type,detail\n1000000000,scan,"start scan_test"\n')


def test_reads_and_summarizes(tmp_path):
    _write_recording(tmp_path)
    b = read_blobs(tmp_path / "blobs.bin")
    assert len(b.frames) == 3 and b.frames[0].blobs.shape == (2, 13)
    assert b.frames[2].t_ns == 1_000_000_000 + 2 * 16_666_667
    w = read_wled(tmp_path / "wled.bin")
    assert w.rgb.shape == (5, 4, 3) and w.rgb[3, 2, 1] == 3
    s = summarize(tmp_path)
    assert s["capture_frames"] == 4
    assert abs(s["capture_fps"] - 60.0) < 0.1
    assert s["processed_frames"] == 3
    assert s["bright_blob_color_share_RGBW"][:2] == [0.5, 0.5]
    assert s["led_segments"][0]["pattern"] == "CODE_RGB"
    assert abs(s["led_segments"][0]["interval_ms_median"] - 33.333) < 0.01
    assert s["imu_hz"]["gyro"] == 400.0
    assert "start scan_test" in s["events"][0]
    assert np.isclose(s["exposure_us_median"], 1000.0)
