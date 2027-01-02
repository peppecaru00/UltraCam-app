"""RAW pictures coded as the phone's APV encoder does it for Fine and Small, for check_ucraw.py and check_ucraw2mov.py."""
import subprocess

import numpy as np


def codes(raw, bits):
    """The noise curve of ucraw.h."""
    light = raw / 2 ** (bits - 10) - 64
    return np.rint((np.sign(light) * (np.sqrt(np.abs(light) + 1) - 1) + 65 ** 0.5 - 1) * 1023 / (29 + 65 ** 0.5)).clip(0, 1023).astype("<u2")


def spread(raw, green):
    """The layout of ucraw.h's Coded: brightness, first and second colour."""
    height, width = raw.shape
    luma, others = np.empty((2, height, width // 2), "<u2")
    for y in range(height):
        luma[y], others[y] = raw[y, (y + green) % 2::2], raw[y, (y + green + 1) % 2::2]
    down, right = -(height // 2) % 16, -(width // 2) % 16
    colours = [np.vstack([np.pad(half, ((0, down), (0, right // 2)), "edge") for half in np.hsplit(others[y::2], 2)]) for y in (0, 1)]
    return [np.pad(luma, ((0, 2 * down), (0, right)), "edge"), *colours]


def encode(raw, bits, green, file):
    planes = spread(codes(raw, bits), green)
    size = f"{planes[0].shape[1]}x{planes[0].shape[0]}"
    subprocess.run(["ffmpeg", "-v", "error", "-y", "-f", "rawvideo", "-pix_fmt", "yuv422p10le", "-s", size, "-i", "-", "-c:v", "liboapv", "-qp", "6", "-f", "apv", str(file)], input=b"".join(p.tobytes() for p in planes), check=True)
    return file
