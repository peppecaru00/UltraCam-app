"""Lets FFmpeg read what prores.h and movie.h write, and compares pictures and size with FFmpeg's own encoder. Then compares what player.h shows with it.
   python check_prores.py [folder for the movies]"""
import json, math, os, subprocess, sys, tempfile
from concurrent.futures import ThreadPoolExecutor
import numpy as np

here = os.path.dirname(os.path.abspath(__file__))
FLAGS = ["-hide_banner", "-loglevel", "error", "-y"]


def run(*command, **more):
    done = subprocess.run([str(c) for c in command], capture_output=True, **more)
    if done.returncode or done.stderr.strip(): sys.exit(f"{command[0]} failed: {done.stderr.decode(errors='replace')[:800]}")
    return done.stdout


def psnr(a, b, white=1023):
    return 10 * math.log10(white * white / max(np.mean((a.astype(np.float64) - b) ** 2), 1e-9))


# A width that isn't a whole number of macroblocks or parts is what most often goes wrong.
KINDS = ((0, "LT", "lt", 1920, 1080, 510000), (1, "422", "standard", 1928, 1080, 735000), (2, "HQ", "hq", 3840, 2160, 2950000), (3, "4444", "4444", 1954, 1086, 1650000))


def main(folder):
    tool = os.path.join(folder, "prores_test.exe")
    with ThreadPoolExecutor(2) as pool:
        for job in [pool.submit(run, "g++", "-std=c++20", "-O2", "-static", "-I", os.path.join(here, "..", "..", "main", "cpp"), os.path.join(here, f"{name}_test.cpp"), "-o", os.path.join(folder, f"{name}_test.exe")) for name in ("prores", "player")]: job.result()
    np.random.default_rng(1).integers(-3000, 3000, 48000 * 2 // 5, np.int16).tofile(os.path.join(folder, "sound.raw"))
    with ThreadPoolExecutor(5) as pool:
        jobs = [pool.submit(developed, folder, tool, *kind) for kind in KINDS] + [pool.submit(undeveloped, folder, tool)]
        results = [job.result() for job in jobs]
    for text, _ in results: print(text)
    sys.exit(not all(good for _, good in results))


def shown(folder, name, frame):
    """What the app's player makes of a picture, and what it says about the movie."""
    picture = os.path.join(folder, f"{name}-shown.ppm")
    about = run(os.path.join(folder, "player_test.exe"), os.path.join(folder, f"{name}.mov"), picture, frame).decode().strip()
    with open(picture, "rb") as file:
        width, height = map(int, file.readline().split()[1:3])
        return np.frombuffer(file.read(), np.uint8).reshape(height, width, 3), about


def developed(folder, tool, kind, name, profile, width, height, target):
    file = lambda f: os.path.join(folder, f"{name}-{f}" if f.startswith(("in", "theirs")) else f)
    text = []
    full = kind == 3
    layout = "yuv444p10le" if full else "yuv422p10le"
    # A moving test picture with fine noise, like a camera's.
    run("ffmpeg", *FLAGS, "-f", "lavfi", "-i", f"testsrc2=s={width}x{height}:r=30,format={layout},noise=alls=6:allf=t", "-frames:v", 4, "-pix_fmt", layout, "-f", "rawvideo", file("in.yuv"))
    plain = np.fromfile(file("in.yuv"), np.uint16)
    (plain << 6).tofile(file("in16.yuv"))
    text.append(name + ' ' + run(tool, kind, width, height, 30, 90, file("in16.yuv"), file("sound.raw"), file(f"{name}.mov"), target).decode().strip())
    back = np.frombuffer(run("ffmpeg", *FLAGS, "-noautorotate", "-i", file(f"{name}.mov"), "-fps_mode", "passthrough", "-pix_fmt", layout, "-f", "rawvideo", "-"), np.uint16)
    if back.size != plain.size: sys.exit(f"{name}: {back.size} values instead of {plain.size}")
    run("ffmpeg", *FLAGS, "-f", "rawvideo", "-pix_fmt", layout, "-s", f"{width}x{height}", "-r", 30, "-i", file("in.yuv"), "-c:v", "prores_ks", "-profile:v", profile, "-bits_per_mb", int(target * 8 / math.ceil(width / 16) / math.ceil(height / 16)), file("theirs.mov"))
    theirs = np.frombuffer(run("ffmpeg", *FLAGS, "-i", file("theirs.mov"), "-pix_fmt", layout, "-f", "rawvideo", "-"), np.uint16)
    size = lambda f: sum(int(s) for s in run("ffprobe", "-v", "error", "-select_streams", "v", "-show_entries", "packet=size", "-of", "csv=p=0", file(f)).decode().replace(",", " ").split()) / 4
    ours_db, theirs_db = psnr(back, plain), psnr(theirs, plain)
    text.append(f"  {size(name + '.mov') / target:.2f} of the target, {ours_db:.1f} dB; FFmpeg {size('theirs.mov') / target:.2f}, {theirs_db:.1f} dB")
    about = json.loads(run("ffprobe", "-v", "error", "-show_streams", "-show_format", "-of", "json", file(f"{name}.mov")))
    video, sound = about["streams"]
    text.append(" ".join(map(str, ("  ", video["codec_name"], video["profile"], video["pix_fmt"], video["color_space"], video["color_primaries"], "turned", video["side_data_list"][0].get("rotation"), video["duration"], "s;", sound["codec_name"], sound["duration"], "s"))))
    picture, about = shown(folder, name, 3)
    size = f"{picture.shape[1]}:{picture.shape[0]}" if picture.shape[1] > picture.shape[0] else f"{picture.shape[0]}:{picture.shape[1]}"
    # FFmpeg's quick way doubles the colours' pixels instead of smoothing them.
    wanted = np.frombuffer(run("ffmpeg", *FLAGS, "-noautorotate", "-i", file(f"{name}.mov"), "-vf", f"select=eq(n\\,3),zscale=f=bilinear:cin=left,format=gbrp10le,scale={size}:flags=area,transpose=1,format=rgb24", "-frames:v", 1, "-f", "rawvideo", "-"), np.uint8)
    shown_db = psnr(picture.reshape(-1), wanted, 255)
    text.append(f"   the player: {about}, {shown_db:.1f} dB from FFmpeg")
    # In full size and not turned, as exports take it. Of 4:4:4 every second colour is left, smoothed.
    values = np.fromfile(file(f"{name}-shown.ppm.values"), np.uint16).reshape(2, height, width) / 64
    theirs = back.reshape(4, -1)[3].astype(np.float64)
    light, colours = theirs[:width * height].reshape(height, width), theirs[width * height:].reshape(2, height, -1)
    if full: colours = (np.roll(colours, 1, 2) + 2 * colours + np.roll(colours, -1, 2))[:, :, ::2] / 4
    # The clip has more bits than FFmpeg gives here. At its parts' edges the smoothing leaves out what is beyond.
    off = [np.abs(values[0] - light), np.abs(np.stack([values[1][:, ::2], values[1][:, 1::2]]) - colours)]
    if full: off[1] = np.delete(off[1], np.arange(0, colours.shape[2], 8), 2)
    worst = max(o.max() for o in off)
    text.append(f"   its values: off by {off[0].mean():.2f} and {off[1].mean():.2f} of 1023 on average, {worst:.2f} at most")
    return "\n".join(text), ours_db > 39.5 and shown_db > 34 and max(o.mean() for o in off) < 0.5 and worst < 8


def undeveloped(folder, tool):
    file = lambda name: os.path.join(folder, name)
    text, good = [], True
    # RAW: a smooth picture with sensor noise, from the darkest to the brightest value.
    width, height, target = 4096, 2304, 2900000 # FFmpeg before 2026 can only read tiles of 16 blocks
    y, x = np.mgrid[0:height, 0:width]
    light = 60000 * (x / width) ** 3 * (0.6 + 0.4 * np.sin(y / 50.0))
    light *= np.where(y % 2 == 0, np.where(x % 2 == 0, 0.5, 1), np.where(x % 2 == 0, 1, 0.65))
    # As strong as a phone's sensor has it; prores_test tells the packer the same.
    noise = 65279 * np.sqrt(1e-4 * light / 65279 + 1e-6)
    rng = np.random.default_rng(2)
    raw = np.stack([np.clip(256 + light + rng.normal(size=light.shape) * noise, 0, 65535) for _ in range(3)]).astype(np.uint16)
    raw.tofile(file("in.raw"))
    text.append("RAW " + run(tool, 4, width, height, 30, 0, file("in.raw"), file("sound.raw"), file("RAW.mov"), target).decode().strip())
    back = np.frombuffer(run("ffmpeg", *FLAGS, "-i", file("RAW.mov"), "-fps_mode", "passthrough", "-pix_fmt", "bayer_rggb16le", "-f", "rawvideo", "-"), np.uint16)
    if back.size != raw.size: sys.exit(f"RAW: {back.size} values instead of {raw.size}")
    back = back.reshape(raw.shape)
    # FFmpeg before 2026 leaves out the last step, the curve that makes the values linear.
    linear = np.interp(back, np.arange(9) * 8192, [0, 512, 1024, 2048, 4096, 8192, 16384, 32768, 65536])
    if abs(linear - raw).mean() < abs(back.astype(np.float64) - raw).mean(): back = linear
    back = back.astype(np.float64)
    for low, high in ((0, 512), (512, 2000), (2000, 8000), (8000, 65536)):
        part = (light + 256 >= low) & (light + 256 < high)
        difference = (back - raw)[:, part].astype(np.float64)
        own = np.sqrt(np.mean(noise[part] ** 2))
        # The average is off in FFmpeg before 2026, which adds one step.
        text.append(f"  {low} to {high}: off by {difference.std():.1f}, on average {difference.mean():+.2f}, where the noise is {own:.1f}")
        if difference.std() > 0.5 * own: good = False
    # prores_test says that red has to be 2 times and blue 1.5 times as bright, and that the camera's colours are XYZ. player_test's curve is a square root.
    picture, about = shown(folder, "RAW", 1)
    part = lambda y, x: (back[1, y::2, x::2] - 256) / 65279
    xyz = np.stack([np.minimum(part(0, 0) * 2, 1), (part(0, 1) + part(1, 0)) / 2, np.minimum(part(1, 1) * 1.5, 1)], -1)
    wanted = np.sqrt(np.clip(xyz @ np.linalg.inv([[0.636958, 0.144617, 0.168881], [0.262700, 0.677998, 0.059302], [0, 0.028073, 1.060985]]).T, 0, 1)) * 255
    # Every pixel has its own values in the file. The square root makes much of small differences next to black.
    difference = np.percentile(np.abs(picture - wanted)[wanted.min(-1) > 40], 99.9)
    text.append(f"   the player: {about}, 99.9 % are off by less than {difference:.1f} of 255")
    if difference > 4: good = False
    return "\n".join(text), good


if __name__ == "__main__":
    if len(sys.argv) > 1: main(sys.argv[1])
    else:
        with tempfile.TemporaryDirectory() as folder: main(folder)
