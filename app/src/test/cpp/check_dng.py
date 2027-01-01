"""Checks the RAW writer on the PC, pixel by pixel. Run the unit tests first (they build the headers), then:
    python -I app/src/test/cpp/check_dng.py <g++.exe> <exiftool.exe>
"""
import json
import struct
import subprocess
import sys
from pathlib import Path

import numpy as np
import rawpy
import tifffile

HERE = Path(__file__).resolve().parent
WORK = HERE.parents[2] / "build" / "dng-check"
GXX, EXIFTOOL = sys.argv[1:3]

BGGR, GBRG = [[2, 1], [1, 0]], [[1, 2], [0, 1]]
# name: width, sensor height, first row, rows, colours, bits when not 10
CASES = {
    "small_full": (100, 60, 0, 60, BGGR),
    "small_crop": (100, 60, 8, 42, BGGR),
    "front_crop": (100, 60, 8, 42, GBRG),
    "bare_full": (100, 60, 0, 60, BGGR),
    "sensor_full": (4096, 3072, 0, 3072, BGGR),
    "sensor_crop": (4096, 3072, 384, 2304, BGGR),
    "small_12": (100, 60, 8, 42, BGGR, 12),
    "sensor_12": (4080, 2552, 132, 2288, BGGR, 12),
    "small_14": (100, 60, 8, 42, BGGR, 14),
    "sensor_14": (4096, 2560, 128, 2304, BGGR, 14),
}


def run(*command):
    done = subprocess.run([str(c) for c in command], capture_output=True, text=True)
    assert done.returncode == 0, f"{command}\n{done.stdout}{done.stderr}"
    return done.stdout.strip()


def build(name, *flags):
    exe = WORK / f"{name}.exe"
    run(GXX, "-std=c++17", "-O2", "-Wall", "-Wextra", "-Werror", "-static", *flags,
        "-I", HERE.parents[1] / "main" / "cpp", HERE / "dng_writer_test.cpp", "-o", exe)
    print(run(exe))
    return exe


build("portable")
tool = build("neon", "-D__ARM_NEON", "-I", HERE)

for name, (width, full, top, rows, colours, *deep) in CASES.items():
    depth = deep[0] if deep else 10
    dng = WORK / f"{name}.dng"
    dng.unlink(missing_ok=True)
    run(tool, WORK / f"{name}.header", dng, width, full, top, rows, depth)

    # Same formula as dng_writer_test.cpp.
    y, x = np.mgrid[top:top + rows, 0:width]
    expected = (x * 7 + y * 131 + x * y % 251) & ((1 << depth) - 1)
    bare = name.startswith("bare")

    with tifffile.TiffFile(dng) as tiff:
        page = tiff.pages[0]
        assert len(tiff.pages) == 1
        # tifffile needs another package to unpack these bits, so it only finds the pixels and numpy unpacks them.
        strip = np.fromfile(dng, np.uint8, page.databytecounts[0], offset=page.dataoffsets[0])
        bits = np.unpackbits(strip).reshape(rows, width, depth)
        assert np.array_equal(bits @ (1 << np.arange(depth - 1, -1, -1)), expected), f"{name}: wrong pixels in the strip"
        tags = {tag.code: tag.value for tag in page.tags}
        assert list(tags) == sorted(tags), f"{name}: tags are out of order"
        assert tags[258] == depth and tags[259] == 1 and tags[262] == 32803
        assert tuple(tags[50829]) == (0, 0, rows, width) and tuple(tags[50720]) == (width, rows)
        assert bytes(tags[33422]) == bytes(sum(colours, []))
        assert dng.stat().st_size == page.dataoffsets[0] + page.databytecounts[0]
        if not bare:
            assert (tags[50778], tags[50779]) == (17, 21), f"{name}: illuminants"
            assert tags[50721][0] == 12311 and tags[50722][0] == 9152, f"{name}: matrices are not with their illuminant"
            assert tags[50723][0] == 10000 and tags[50724][0] == 10100
            assert tags[50964][0] == tags[50965][0] == 7012
            # Every pixel's gain from the four maps, calculated as the DNG specification says, against the map the test made.
            opcodes, gains = tags[51009], np.zeros((rows, width))
            count, at = struct.unpack_from(">I", opcodes)[0], 4
            assert count == 4
            for _ in range(count):
                number, version, flags, size = struct.unpack_from(">4I", opcodes, at)
                assert (number, version, flags) == (9, 0x01030000, 1)
                t, l, b, r, plane, planes, down, right, v, h, dv, dh, v0, h0, layers = struct.unpack_from(">10I4dI", opcodes, at + 16)
                assert (b, r, plane, planes, layers) == (rows, width, 0, 1, 1) and size == 76 + v * h * 4
                points = np.frombuffer(opcodes, ">f4", v * h, at + 16 + 76).reshape(v, h)
                yy = np.clip(((np.arange(t, b, down) + 0.5) / rows - v0) / dv, 0, v - 1)
                xx = np.clip(((np.arange(l, r, right) + 0.5) / width - h0) / dh, 0, h - 1)
                between = np.array([np.interp(xx, np.arange(h), line) for line in points])
                gains[t:b:down, l:r:right] = np.array([np.interp(yy, np.arange(v), column) for column in between.T]).T
                at += 16 + size
            assert at == len(opcodes)
            channel = np.array([[{0: 0, 1: 1 + y, 2: 3}[c] for c in line] for y, line in enumerate(colours)])
            wanted = 1 + ((y + 0.5) / full * 12 * 17 + (x + 0.5) / width * 16) / 100 + np.tile(channel, (rows // 2, width // 2))
            assert np.abs(gains - wanted).max() < 1e-4, f"{name}: lens shading"
            assert tags[274] == 6 and tuple(tags[51044]) == (60, 1)
            assert bytes(tags[51043]) == bytes([0x00, 0x81, 0, 0, 0, 0, 0, 0])  # frame 61 at 60 fps

    with rawpy.imread(str(dng)) as raw:
        assert np.array_equal(raw.raw_image, expected), f"{name}: rawpy reads other pixels"
        # LibRaw calls the second green of each 2x2 block colour 3.
        seen = np.where(raw.raw_colors == 3, 1, raw.raw_colors)
        assert np.array_equal(seen, np.tile(colours, (rows // 2, width // 2))), f"{name}: rawpy sees other colours"
        assert raw.white_level == 1023 << depth - 10
        if not bare:
            assert raw.sizes.flip == 6
            wb = np.array(raw.camera_whitebalance[:3])
            assert np.allclose(wb / wb[1], [1 / 0.512, 1, 1 / 0.640], rtol=1e-3), f"{name}: white balance {wb}"
        assert raw.postprocess(half_size=True, use_camera_wb=True).size

    info = json.loads(run(EXIFTOOL, "-j", "-validate", "-warning", "-a", "-u", dng))[0]
    if not bare:
        shown = json.loads(run(EXIFTOOL, "-j", "-G1", "-n", dng))[0]
        shot = {k.split(":")[1]: v for k, v in shown.items() if k.startswith("ExifIFD:")}
        assert abs(shot["ExposureTime"] - 1 / 120) < 1e-6 and shot["ISO"] == 400
        assert shot["FNumber"] == 1.65 and shot["FocalLength"] == 6.86
        assert shown["IFD0:BlackLevel"] == "64 64.25 64.5 64.75", shown["IFD0:BlackLevel"]
    print(f"{name}: {width * rows} pixels, colours and tags match; exiftool says {info['Validate']}",
          info.get("Warning", ""))
print("ALL OK")
