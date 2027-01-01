"""Checks the UCRAW format and its converter on the PC:
    python -I app/src/test/cpp/check_ucraw.py <g++.exe> [uncompressed DNG files from the app]
"""
import os
import random
import shutil
import struct
import subprocess
import sys
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[3]
WORK = ROOT / "app" / "build" / "ucraw-check"
GXX, *SAMPLES = sys.argv[1:]
SAMPLES = [Path(s).resolve() for s in SAMPLES]
sys.stdout.reconfigure(encoding="utf-8")


def run(*command, codes=(0,)):
    done = subprocess.run([str(c) for c in command], capture_output=True, encoding="utf-8")
    assert done.returncode in codes, f"{command}\n{done.returncode:#x}\n{done.stdout}{done.stderr}"
    return done.stdout.strip()


def run_without_ffmpeg(clip):
    """Whether the converter says what is missing."""
    system = os.environ["SystemRoot"]
    done = subprocess.run([str(CONVERTER), str(clip)], capture_output=True, encoding="utf-8", env={"SystemRoot": system, "PATH": rf"{system}\System32", "ComSpec": rf"{system}\System32\cmd.exe"})
    return done.returncode == 1 and "needs ffmpeg" in done.stdout and not clip.with_suffix("").exists()


def make_dng(name, width, height, bits):
    """Just enough of a DNG file for ucraw_test: a gradient with noise."""
    y, x = np.mgrid[0:height, 0:width]
    values = (x // 3 + y // 5 + np.random.default_rng(bits).integers(0, 30, x.shape)) & ((1 << bits) - 1)
    tags = [(256, 4, width), (257, 4, height), (258, 3, bits), (273, 4, 1024)]
    header = b"II*\0" + struct.pack("<IH", 8, len(tags)) + b"".join(struct.pack("<HHII", t, kind, 1, v) for t, kind, v in tags)
    pixels = (values[:, :, None] >> np.arange(bits - 1, -1, -1) & 1).astype(np.uint8)
    path = WORK / name
    path.write_bytes(header.ljust(1024, b"\0") + np.packbits(pixels.reshape(height, -1), axis=1).tobytes())
    return path


def content(folder):
    return {p.name: p.read_bytes() for p in folder.iterdir()}


shutil.rmtree(WORK, ignore_errors=True)
WORK.mkdir(parents=True)
FLAGS = ["-std=c++17", "-O3", "-Wall", "-Wextra", "-Werror", "-static", "-I", ROOT / "app" / "src" / "main" / "cpp"]
TEST, CONVERTER = WORK / "ucraw_test.exe", WORK / "ucraw2dng.exe"
run(GXX, *FLAGS, HERE / "ucraw_test.cpp", "-o", TEST)
run(GXX, *FLAGS, "-municode", ROOT / "tools" / "ucraw2dng" / "ucraw2dng.cpp", "-o", CONVERTER)
print(run(TEST))

wav = WORK / "sound.wav"
wav.write_bytes(b"RIFF" + random.Random(1).randbytes(2_500_001))
small = [make_dng(f"small_{bits}.dng", 100, 42, bits) for bits in (10, 12, 14)]
large = [make_dng("wide.dng", 4096, 300, 12), *SAMPLES]


def record(name, pictures):
    """The clip, and the files the CinemaDNG recording would have made."""
    (WORK / "expected").mkdir()
    clip = WORK / "clip.ucraw"
    run(TEST, "clip", clip, WORK / "expected" / "x", wav, *pictures)
    expected = {name + key[1:]: value for key, value in content(WORK / "expected").items()} | {name + ".wav": wav.read_bytes()}
    shutil.rmtree(WORK / "expected")
    return clip.rename(WORK / f"{name}.ucraw"), expected


# A name that needs Unicode, and a point that is not the start of the extension.
for name, pictures in (("Клип ü 日本 1.5", small), ("large", large)):
    clip, expected = record(name, pictures)
    print(run(CONVERTER, clip).splitlines()[-1])
    assert content(WORK / name) == expected, "the converter made other files than the app"
    said = run(CONVERTER, clip, codes=(1,))
    assert "exists already" in said and content(WORK / name) == expected
print("the converter makes exactly the files that writeDng makes")

data = (WORK / "Клип ü 日本 1.5.ucraw").read_bytes()
_, expected = record("small", small)
frames = []  # where each frame's chunk ends
at = 16
while data[at:at + 4] == b"FRAM":
    at += 24 + (struct.unpack_from("<Q", data, at + 8)[0] + 7 & ~7) + 8
    frames.append(at)
assert len(frames) == 2 * len(small)


def convert_changed(changed):
    clip, folder = WORK / "changed.ucraw", WORK / "changed"
    shutil.rmtree(folder, ignore_errors=True)
    clip.write_bytes(changed)
    said = run(CONVERTER, clip, codes=(0, 1))
    return said, {"small" + key[7:]: value for key, value in content(folder).items()} if folder.exists() else {}


chance = random.Random(2)
ends = frames + [f - 1 for f in frames] + [f + 1 for f in frames] + [0, 1, 15, 16, 17, len(data) - 1] + [chance.randrange(len(data)) for _ in range(60)]
for end in ends:
    said, made = convert_changed(data[:end])
    whole = sum(f <= end for f in frames)
    names = {f"small_{n:06}.dng" for n in range(whole)}
    assert {k for k in made if k.endswith(".dng")} == names and all(made[n] == expected[n] for n in names), (end, said)
    assert whole == 0 or "cut off" in said, (end, said)
print(f"{len(ends)} files cut off anywhere give every complete frame")

lost = 0
for turn in range(300):
    changed = bytearray(data)
    for _ in range(chance.choice((1, 1, 3, 20))):
        # Half of the damage goes where the numbers are.
        near = chance.choice([16, *frames])
        place = near + chance.randrange(-16, 64) if turn % 2 else chance.randrange(len(data))
        if place < len(data):
            changed[place] = chance.choice((0, 0xFF, 0x7F, chance.randrange(256)))
    said, made = convert_changed(bytes(changed))
    if bytes(changed) != data:
        for key, value in made.items():
            assert value == expected.get(key) or key.endswith(".wav") and "sound is damaged" in said, (turn, key, said)
        missing = sum(k not in made for k in expected)
        assert missing == 0 or len(said.splitlines()) > 1 or not made, (turn, said)
        lost += missing
print(f"300 damaged files: no crash, no wrong frame, {lost} of {300 * len(expected)} files lost")



def codes(raw, bits):
    """The noise curve of ucraw.h."""
    light = raw / 2 ** (bits - 10) - 64
    return np.rint((np.sign(light) * (np.sqrt(np.abs(light) + 1) - 1) + 65 ** 0.5 - 1) * 1023 / (29 + 65 ** 0.5)).clip(0, 1023).astype("<u2")


def values(code, bits):
    root = code * (29 + 65 ** 0.5) / 1023 - (65 ** 0.5 - 1)
    return np.floor((np.sign(root) * ((np.abs(root) + 1) ** 2 - 1) + 64) * 2 ** (bits - 10) + 0.5).clip(0, 2 ** bits - 1).astype(int)


def spread(raw, green):
    """The layout of ucraw.h's Coded: brightness, first and second colour."""
    height, width = raw.shape
    luma, others = np.empty((2, height, width // 2), "<u2")
    for y in range(height):
        luma[y], others[y] = raw[y, (y + green) % 2::2], raw[y, (y + green + 1) % 2::2]
    down, right = -(height // 2) % 16, -(width // 2) % 16
    colours = [np.vstack([np.pad(half, ((0, down), (0, right // 2)), "edge") for half in np.hsplit(others[y::2], 2)]) for y in (0, 1)]
    return [np.pad(luma, ((0, 2 * down), (0, right)), "edge"), *colours]


def gather(picture, width, height, green):
    coded_width, half = -(-width // 32) * 16, -(-height // 32) * 16
    size = coded_width * half * 2
    luma = picture[:size].reshape(half * 2, -1)
    raw = np.empty((height, width), int)
    for i in (0, 1):
        colour = picture[size + i * size // 2:][:size // 2].reshape(half * 2, -1)
        raw[i::2, (i + green) % 2::2] = luma[i:height:2, :width // 2]
        raw[i::2, (i + green + 1) % 2::2] = np.hstack([colour[:height // 2, :width // 4], colour[half:half + height // 2, :width // 4]])
    return raw


if "liboapv" not in run("ffmpeg", "-v", "error", "-encoders"):
    print("SKIPPED: this PC's ffmpeg can't write APV, so clips from the phone's encoder are not tested")
else:
    for bits, green in ((10, 0), (12, 1), (14, 1)):
        width, height = 208, 100  # neither fits APV's blocks
        y, x = np.mgrid[0:height, 0:width]
        pictures = [((x * 5 + y * 3 + np.random.default_rng(i).integers(0, 9, x.shape)) % (900 - 90 * i) + 60) << (bits - 10) for i in range(10)] * 5
        like, coded, decoded = make_dng("like.dng", width, height, bits), [], []
        for i, raw in enumerate(pictures[:10]):
            planes = spread(codes(raw, bits), green)
            (WORK / "picture.yuv").write_bytes(b"".join(p.tobytes() for p in planes))
            coded.append(WORK / f"picture{i}.apv")
            size = f"{planes[0].shape[1]}x{planes[0].shape[0]}"
            run("ffmpeg", "-v", "error", "-y", "-f", "rawvideo", "-pix_fmt", "yuv422p10le", "-s", size, "-i", WORK / "picture.yuv", "-c:v", "liboapv", "-qp", 6, "-f", "apv", coded[-1])
            run("ffmpeg", "-v", "error", "-y", "-i", coded[-1], "-f", "rawvideo", "-pix_fmt", "yuv422p10le", WORK / "picture.yuv")
            decoded.append(gather(np.fromfile(WORK / "picture.yuv", "<u2"), width, height, green))
        clip = WORK / f"apv {bits} & 100%PATH%.ucraw"
        run(TEST, "coded", clip, like, green, *coded * 5)
        run(CONVERTER, clip)
        made = content(clip.with_suffix(""))
        assert len(made) == len(pictures) + 1, sorted(made)
        for i, name in enumerate(sorted(made)):
            assert made[name][:1024] == like.read_bytes()[:1024], name
            rows = np.unpackbits(np.frombuffer(made[name][1024:], np.uint8)).reshape(-1, bits)
            pixels = (rows @ (1 << np.arange(bits - 1, -1, -1))).reshape(height, width)
            n = min(i, len(pictures) - 1)
            assert (pixels == values(decoded[n % 10], bits)).all(), f"{name} has other pixels than ffmpeg decoded"
            assert abs(codes(pictures[n], bits).astype(int) - decoded[n % 10]).max() < 12, f"{name} doesn't look like the picture"
        damaged = bytearray(clip.read_bytes())
        damaged[len(damaged) // 2] ^= 1
        clip = WORK / f"damaged apv {bits}.ucraw"
        clip.write_bytes(damaged)
        said = run(CONVERTER, clip, codes=(1,))
        assert "damaged" in said and content(clip.with_suffix("")).items() <= {k.replace("apv", "damaged apv", 1).replace(" & 100%PATH%", ""): v for k, v in made.items()}.items(), said
        assert run_without_ffmpeg(clip.rename(WORK / f"none {bits}.ucraw"))
    print("clips of APV pictures give the pixels that ffmpeg decodes, in the right places")

newer = bytearray(data)
newer[8] = 2
assert "newer version" in convert_changed(bytes(newer))[0] and "not a UCRAW" in convert_changed(b"RIFF" * 9)[0]
assert "Drop" in run(CONVERTER, codes=(1,))
print("ALL OK")
