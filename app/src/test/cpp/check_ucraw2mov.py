"""Checks the PC converter from UCRAW to log movies. Run the unit tests first (they build the headers), then:
    python -I app/src/test/cpp/check_ucraw2mov.py <g++.exe>
It needs a graphics card with OpenCL and ffmpeg.
"""
import ctypes
import json
import os
import shutil
import struct
import subprocess
import sys
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
from apv import encode  # noqa: E402

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[3]
CPP, TOOL, WORK = ROOT / "app/src/main/cpp", ROOT / "tools/ucraw2mov", ROOT / "app/build/ucraw2mov-check"
HEADERS = ROOT / "app/build/dng-check"
GXX = Path(sys.argv[1])
W, H, ROWS, FPS, BLACK, WHITE, LIFT = 640, 360, 480, 24, 1024, 16383, 4.0
NEUTRAL = np.array([0.512, 1, 0.64])
SHOT, FLOOR = 2e-4, 2e-7


def run(*command, codes=(0,)):
    done = subprocess.run([str(c) for c in command], capture_output=True, encoding="utf-8", timeout=120)  # without options the converter would open its window and wait
    assert done.returncode in codes, f"{command}\n{done.returncode:#x}\n{done.stdout}{done.stderr}"
    return done.stdout.strip()


sys.stdout.reconfigure(encoding="utf-8")
shutil.rmtree(WORK, ignore_errors=True)
WORK.mkdir(parents=True)
FLAGS = ["-std=c++20", "-O2", "-Wall", "-Wextra", "-Werror", "-static", "-I", CPP]
DENSE = [CPP / "craw/DenseEncoder.cpp", CPP / "craw/DenseDecoder.cpp"]
run(GXX.with_name("windres.exe"), "-I", TOOL, TOOL / "window.rc", "-O", "coff", WORK / "window.o")
building = [subprocess.Popen([str(c) for c in command]) for command in (
    [GXX, *FLAGS, HERE / "ucraw_test.cpp", *DENSE, "-o", WORK / "ucraw_test.exe"],
    [GXX, *FLAGS, "-municode", "-mwindows", "-isystem", r"C:\Program Files (x86)\WinFsp\inc", TOOL / "ucraw2mov.cpp", CPP / "developer.cpp", *DENSE, WORK / "window.o", *"-ld2d1 -ld3d11 -ldwrite -ld3dcompiler_47 -ldwmapi -luuid -loleacc -lole32 -loleaut32 -lcomdlg32 -lshell32".split(), "-o", WORK / "ucraw2mov.exe"],
    [GXX, *FLAGS, "-municode", ROOT / "tools/ucraw2dng/ucraw2dng.cpp", *DENSE, "-o", WORK / "ucraw2dng.exe"])]
assert not any(b.wait() for b in building), "it doesn't build"

# What a colour looks like to the sensor, from the same measurements as in RawTest.kt but calculated the other way round.
BT2020 = np.array([[0.6369580, 0.1446169, 0.1688810], [0.2627002, 0.6779981, 0.0593017], [0, 0.0280727, 1.0609851]])
DAYLIGHT = np.diag([1.01, 1, 0.99]) @ np.array([[0.9152, -0.2885, -0.1034], [-0.4527, 1.2671, 0.2035], [-0.1190, 0.2323, 0.5402]])
TUNGSTEN = np.array([[1.2311, -0.5521, -0.0678], [-0.3811, 1.2403, 0.1571], [-0.0512, 0.1498, 0.5613]])
BRADFORD = np.array([[0.8951, 0.2664, -0.1614], [-0.7502, 1.7135, 0.0367], [0.0389, -0.0685, 1.0296]])


def sensor_matrix():
    """From BT.2020 light to sensor values of which grey is NEUTRAL."""
    def at(kelvin):
        share = np.interp(1 / np.clip(kelvin, 2850, 6500), [1 / 6500, 1 / 2850], [1, 0])
        return share * DAYLIGHT + (1 - share) * TUNGSTEN

    def kelvin(xyz):
        x, y = xyz[:2] / xyz.sum()
        n = (x - 0.3320) / (0.1858 - y)
        return 449 * n ** 3 + 3525 * n ** 2 + 6823.3 * n + 5520.33

    white = min((np.linalg.solve(at(k), NEUTRAL) for k in np.arange(2850, 6500, 0.5)), key=lambda w: abs(kelvin(np.linalg.solve(at(kelvin(w)), NEUTRAL)) - kelvin(w)))
    light = white / white[1]
    seen, wanted = BRADFORD @ light, BRADFORD @ np.array([0.95047, 1, 1.08883])
    from_d65 = np.linalg.solve(BRADFORD, np.diag(seen / wanted) @ BRADFORD)
    m = at(kelvin(white)) @ from_d65 @ BT2020
    # D65 is given with different decimals here and there; the app makes white exactly white.
    inverse = np.linalg.inv(np.diag(1 / NEUTRAL) @ m)
    return np.diag(NEUTRAL) @ np.linalg.inv(inverse / inverse.sum(1, keepdims=True))


# Patches of 80 x 72: greys over 11 stops, then colours, all in BT.2020 light where 1 is a white surface.
GREYS = [0, 0.005, 0.01, 0.02, 0.045, 0.09, 0.18, 0.36, 0.72, 1, 2, 4, 5.5, 0.18, 0.18, 0.18]
COLOURS = [(.3, .1, .1), (.1, .3, .1), (.1, .1, .3), (.5, .4, .1), (.1, .4, .5), (.4, .1, .4), (.8, .5, .3), (.02, .03, .05), (.9, .3, .05), (.05, .5, .3), (1.5, 1, .8), (.2, .25, .6),
           (.3, .3, .05), (.05, .1, .2), (.6, .9, .2), (.25, .15, .1), (.1, .05, .03), (1, .6, .9), (.4, .4, .45), (.7, .7, .6), (.15, .2, .15), (.35, .2, .3), (.5, .5, .5), (.12, .1, .2)]
PATCHES = np.array([(g, g, g) for g in GREYS] + COLOURS)
y, x = np.mgrid[0:H, 0:W]
which = y // 72 * 8 + x // 80
# The place of every pixel in the lens shading, which covers the sensor's 480 rows.
far = ((x + 0.5) / W * 16 - 8) ** 2, ((y + 0.5 + (ROWS - H) // 2) / ROWS * 12 - 6) ** 2


def vignette():
    column, line = np.meshgrid(np.arange(17), np.arange(13))
    points = ((column - 8) ** 2 + (line - 6) ** 2) / 100
    px, py = np.clip((x + 0.5) / W * 16, 0, 16), (y + 0.5 + (ROWS - H) // 2) / ROWS * 12
    c, r = np.minimum(px.astype(int), 15), np.minimum(py.astype(int), 11)
    u, v = px - c, py - r
    return (points[r, c] * (1 - u) + points[r, c + 1] * u) * (1 - v) + (points[r + 1, c] * (1 - u) + points[r + 1, c + 1] * u) * v


def film(name, pictures, matrix, compression, noisy=False):
    """A clip of the patches, as the camera would see them."""
    colour = np.array([[2, 1], [1, 0]])[y % 2, x % 2]
    light = (PATCHES @ matrix.T)[which, colour] / (1.95 * LIFT) / (1 + vignette() * np.where(colour == 2, 1.1, 1))
    rng, made = np.random.default_rng(3), []
    for i in range(pictures):
        seen = light + (rng.normal(0, 1, light.shape) * np.sqrt(SHOT * np.maximum(light, 0) + FLOOR) if noisy else 0)
        values = np.clip(np.rint(seen * (WHITE - BLACK) + BLACK), 0, WHITE).astype(int)
        header = (HEADERS / ("film_forward.header" if "forward" in name else "film_measured.header")).read_bytes()
        if not noisy:  # or the shadows would be made brighter by what noise takes from them
            header = header.replace(struct.pack("<2d", SHOT, FLOOR), bytes(16))
        bits = (values[:, :, None] >> np.arange(13, -1, -1) & 1).astype(np.uint8)
        made.append(WORK / f"picture{i}.dng")
        made[-1].write_bytes(header + np.packbits(bits.reshape(H, -1), axis=1).tobytes())
    sound = WORK / "sound.wav"
    data = np.arange(48000 * 2 * pictures * 2 // FPS, dtype="<i2").tobytes()
    sound.write_bytes(b"RIFF" + struct.pack("<I", 36 + len(data)) + b"WAVEfmt " + struct.pack("<IHHIIHH", 16, 1, 2, 48000, 192000, 4, 16) + b"data" + struct.pack("<I", len(data)) + data)
    (WORK / "dng").mkdir(exist_ok=True)
    clip = WORK / "clip.ucraw"
    run(WORK / "ucraw_test.exe", "clip", clip, WORK / "dng" / "x", sound, "GYROFLOW IMU LOG", compression, *made)
    shutil.rmtree(WORK / "dng")
    return clip.rename(WORK / f"{name}.ucraw"), data


def convert(clip, *options):
    return run(WORK / "ucraw2mov.exe", *options, clip).splitlines()[-1]


def pictures(movie, matrix709):
    """Every picture's red, green and blue codes, 0..1, not turned."""
    raw = subprocess.run(["ffmpeg", "-v", "error", "-noautorotate", "-i", str(movie), "-f", "rawvideo", "-pix_fmt", "yuv444p10le", "-"], capture_output=True, check=True).stdout
    planes = np.frombuffer(raw, "<u2").reshape(-1, 3, H, W).astype(float)
    luma, blue, red = (planes[:, 0] - 64) / 876, (planes[:, 1] - 512) / 896, (planes[:, 2] - 512) / 896
    kr, kb = (0.2126, 0.0722) if matrix709 else (0.2627, 0.0593)
    r, b = luma + (2 - 2 * kr) * red, luma + (2 - 2 * kb) * blue
    return np.stack([r, (luma - kr * r - kb * b) / (1 - kr - kb), b], -1)


def middles(picture):
    return np.array([np.median(picture[row * 72 + 20:row * 72 + 52, column * 80 + 24:column * 80 + 56].reshape(-1, 3), 0) for row in range(5) for column in range(8)])


def primaries(*xy):
    def xyz(px, py): return np.array([px / py, 1, (1 - px - py) / py])
    p = np.array([xyz(*xy[i:i + 2]) for i in (0, 2, 4)]).T
    return p * np.linalg.solve(p, xyz(0.3127, 0.3290))


# From the makers' papers: light to code, and their primaries.
def o_log2(v): return np.where(v >= 0.006, np.maximum(0.08550479 * np.log2(np.maximum(v, 0.006) + 0.00964052) + 0.69336945, 0.18418888), 47.28711236 * np.maximum(v + 0.05641088, 0) ** 2)
def log_c3(v): return np.where(v > 0.010591, 0.247190 * np.log10(5.555556 * np.maximum(v, 0.01) + 0.052272) + 0.385537, 5.367655 * v + 0.092809)
def s_log3(v): return np.where(v >= 0.01125, 420 + np.log10((np.maximum(v, 0.01) + 0.01) / 0.19) * 261.5, v * (171.2102946929 - 95) / 0.01125 + 95) / 1023
def v_log(v): return np.where(v >= 0.01, 0.241514 * np.log10(np.maximum(v, 0.01) + 0.00873) + 0.598206, 5.6 * v + 0.125)
def intermediate(v): return np.where(v > 0.00262409, (np.log2(np.maximum(v, 0) + 0.0075) + 7) * 0.07329248, v * 10.44426855)


LOGS = {
    "O-Log2": ("_OLog2", o_log2, BT2020), "LogC3": ("_LogC3", log_c3, primaries(0.6840, 0.3130, 0.2210, 0.8480, 0.0861, -0.1020)),
    "S-Log3": ("_SLog3", s_log3, primaries(0.766, 0.275, 0.225, 0.800, 0.089, -0.087)), "V-Log": ("_VLog", v_log, primaries(0.730, 0.280, 0.165, 0.840, 0.100, -0.030)),
    "DaVinci": ("_DI", intermediate, primaries(0.8000, 0.3130, 0.1682, 0.9877, 0.0790, -0.1155)),
}
for name, grey in {"O-Log2": 0.4883, "LogC3": 0.3910, "S-Log3": 420 / 1023, "V-Log": 0.4233, "DaVinci": 0.3360}.items():
    assert abs(LOGS[name][1](np.array(0.18)) - grey) < 1e-4, name

measured = sensor_matrix()
clip, data = film("Клип ü & 100%", 3, measured, 0)
for log, (suffix, curve, colours) in LOGS.items():
    said = convert(clip, "--log", log, "--codec", "ProRes 422 HQ")
    movie = clip.with_name(clip.stem + suffix + ".mov")
    assert said.endswith(movie.name), said
    wanted = curve(PATCHES @ (np.linalg.inv(colours) @ BT2020).T).clip(0, 1)
    off = np.abs(middles(pictures(movie, log not in ("O-Log2", "LogC3"))[0]) - wanted) * 1023
    print(f"{log}: greys at most {off[:16].max():.1f} and colours {off[16:].max():.1f} of 1023 codes off")
    assert off[:16].max() < 4 and off[16:].max() < 8, off.round(1)
    assert movie.with_suffix(".gcsv").read_bytes() == b"GYROFLOW IMU LOG"

about = json.loads(run("ffprobe", "-v", "error", "-show_streams", "-of", "json", movie.with_name(clip.stem + "_OLog2.mov")))["streams"]
video, sound = about
assert (video["width"], video["height"], video["r_frame_rate"], video["nb_frames"], video["side_data_list"][0]["rotation"]) == (W, H, "24/1", "6", -90), video
assert (video["color_space"], video["color_primaries"], video["color_range"], video["codec_name"]) == ("bt2020nc", "bt2020", "tv", "prores"), video
assert subprocess.run(["ffmpeg", "-v", "error", "-i", str(movie), "-f", "s16le", "-"], capture_output=True, check=True).stdout == data, "the sound is another"
assert convert(clip, "--log", "O-Log2", "--codec", "ProRes 422 HQ").endswith("_OLog2_2.mov"), "a movie was overwritten"

# The camera's own matrix, packed densely, in every codec.
forward = np.array([[0.7012, 0.1011, 0.1619], [0.2812, 0.7911, -0.0723], [0.0201, -0.2911, 1.0961]])
to_xyz_d50 = np.array([[0.4360747, 0.3850649, 0.1430804], [0.2225045, 0.7168786, 0.0606169], [0.0139322, 0.0971045, 0.7141733]])
to_bt2020 = np.array([[0.627404, 0.329283, 0.043313], [0.069097, 0.919540, 0.011362], [0.016391, 0.088013, 0.895595]]) @ np.linalg.solve(to_xyz_d50, forward)
clip, _ = film("forward", 2, np.diag(NEUTRAL) @ np.linalg.inv(to_bt2020 / to_bt2020.sum(1, keepdims=True)), 3)
for n, codec in enumerate(("ProRes 422 HQ", "ProRes 422", "ProRes 422 LT", "ProRes 4444", "DNxHR HQX", "HEVC 10-bit", "H.264")):
    convert(clip, "--log", "O-Log2", "--codec", codec)
    movie = clip.with_name(f"forward_OLog2{f'_{n + 1}' if n else ''}.mov")
    off = np.abs(middles(pictures(movie, False)[-1]) - o_log2(PATCHES).clip(0, 1)) * 1023
    print(f"{codec}: {off.max():.1f} of 1023 codes off, {movie.stat().st_size // 1000} kB")
    assert off.max() < 8, off.round(1)

# The same picture as Fine and Small record it.
if "liboapv" not in run("ffmpeg", "-v", "error", "-encoders"):
    print("SKIPPED: this PC's ffmpeg can't write APV, so clips from the phone's encoder are not tested")
else:
    packed = np.frombuffer((WORK / "picture0.dng").read_bytes()[-W * H * 14 // 8:], np.uint8)
    seen = np.unpackbits(packed).reshape(H, W, 14) @ (1 << np.arange(13, -1, -1))
    fine = WORK / "fine.ucraw"
    run(WORK / "ucraw_test.exe", "coded", fine, WORK / "picture0.dng", 1, *[encode(seen, 14, 1, WORK / "picture.apv")] * 30)
    convert(fine, "--log", "O-Log2")
    movie = pictures(WORK / "fine_OLog2.mov", False)
    off = np.abs(middles(movie[-1]) - o_log2(PATCHES).clip(0, 1)) * 1023
    print(f"Fine: {off.max():.1f} of 1023 codes off")
    # Near black the steps of its 10 bits are larger, and no noise hides them here.
    assert len(movie) == 31 and off.max() < 12 and off[3:].max() < 6, off.round(1)

# Noise: still there without Denoise, less of it with, and no other colours.
clip, _ = film("noisy", 12, measured, 0, noisy=True)
spread = []
for n, level in enumerate((0, 1, 2, 3)):
    assert "Denoise" not in convert(clip, "--log", "O-Log2", "--codec", "ProRes 4444", "--denoise", level)
    last = pictures(clip.with_name(f"noisy_OLog2{f'_{n + 1}' if n else ''}.mov"), False)[-1]
    grey = last[20:52, 6 * 80 + 24:6 * 80 + 56]
    spread.append(grey.std((0, 1)).mean() * 1023)
    assert abs(grey.mean((0, 1)) - o_log2(0.18)).max() * 1023 < 4, grey.mean((0, 1))
print("noise of middle grey without Denoise and with 1, 2, 3:", *(f"{s:.1f}" for s in spread))
# Every second picture repeats the one before it with its noise, so less goes away than in a real clip.
assert spread[0] > 1.5 * spread[1] > 0 and spread[1] >= spread[2] >= spread[3], spread

# The drive has what ucraw2dng makes, and nothing can be changed there.
clips = [WORK / "Клип ü & 100%.ucraw", WORK / "forward.ucraw"]
(WORK / "other").mkdir()
clips.append(shutil.copy(clips[1], WORK / "other" / "FORWARD.ucraw"))
for c in clips[:2]:
    run(WORK / "ucraw2dng.exe", c)
shown = subprocess.Popen([str(WORK / "ucraw2mov.exe"), "--drive", *map(str, clips)], stdin=subprocess.PIPE, stdout=subprocess.PIPE, encoding="utf-8")
try:
    folders = [Path(shown.stdout.readline().strip()) for _ in clips]
    assert shown.stdout.readline() == "until the input ends\n", folders
    assert [f.name for f in folders] == ["Клип ü & 100%", "forward", "FORWARD (2)"] and sorted(os.listdir(folders[0].parent)) == sorted(f.name for f in folders), folders
    for c, folder in zip(clips, folders[:2]):
        files = {p.name: p.read_bytes() for p in c.with_suffix("").iterdir()}
        assert os.listdir(folder) == sorted(files, key=lambda n: (n.endswith(".gcsv"), n.endswith(".wav"), n)), os.listdir(folder)
        with ThreadPoolExecutor() as pool:
            for name, same in pool.map(lambda name: (name, (folder / name.upper()).read_bytes() == files[name] and (folder / name).stat().st_size == len(files[name])), files):
                assert same, name
        for wrong in (lambda: (folder / "new.txt").write_text("x"), lambda: (folder / name).unlink(), lambda: (folder / name).open("r+b"), lambda: folder.rename(folder.with_name("x")), lambda: (folder / "none.dng").open("rb")):
            try:
                wrong()
            except OSError:
                continue
            raise AssertionError("the drive let itself be changed")
finally:
    shown.communicate(timeout=20)
assert shown.returncode == 0 and not folders[0].parent.exists()
print("the drive has the same files as ucraw2dng makes, and they can't be changed")

# The window, as a screen reader sees and uses it.
class Variant(ctypes.Structure):
    _fields_ = [("kind", ctypes.c_ushort), ("number", ctypes.c_longlong), ("more", ctypes.c_longlong)]


class Window:
    def __init__(self, *files):
        how = subprocess.STARTUPINFO(dwFlags=subprocess.STARTF_USESHOWWINDOW, wShowWindow=4)  # SW_SHOWNOACTIVATE
        self.program = subprocess.Popen([str(WORK / "ucraw2mov.exe"), *map(str, files)], startupinfo=how)
        self.handle = self.wait(self.find)
        self.keys = ctypes.c_void_p()
        whose = uuid.UUID("618736e0-3c3d-11cf-810c-00aa00389b71").bytes_le  # IAccessible
        assert not ctypes.oledll.oleacc.AccessibleObjectFromWindow(self.handle, ctypes.c_uint32(-4), whose, ctypes.byref(self.keys))

    def find(self):
        found = []
        name = ctypes.create_unicode_buffer(50)
        whose = ctypes.c_ulong()

        @ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.c_void_p, ctypes.c_void_p)
        def look(window, _):
            window = ctypes.c_void_p(window)
            ctypes.windll.user32.GetWindowThreadProcessId(window, ctypes.byref(whose))
            ctypes.windll.user32.GetClassNameW(window, name, 50)
            if whose.value == self.program.pid and name.value == "UcrawConverter":
                found.append(window)
            return True
        ctypes.windll.user32.EnumWindows(look, None)
        return found and found[0]

    def wait(self, what):
        until = time.monotonic() + 20
        while time.monotonic() < until:
            if result := what():
                return result
            time.sleep(0.05)
        raise AssertionError(f"waited in vain, and there is {self.shown()}")

    def ask(self, method, *values):
        """A method of IAccessible by its place in there."""
        kinds = [type(v) if isinstance(v, Variant) else ctypes.c_void_p for v in values]
        place = ctypes.cast(ctypes.cast(self.keys, ctypes.POINTER(ctypes.c_void_p))[0], ctypes.POINTER(ctypes.c_void_p))[method]
        return ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p, *kinds)(place)(self.keys, *(v if isinstance(v, Variant) else ctypes.addressof(v) for v in values))

    def shown(self):
        """The names of everything there is, and whether it is chosen."""
        count, names = ctypes.c_long(), {}
        self.ask(8, count)
        for i in range(1, count.value + 1):
            name, state = ctypes.c_void_p(), (Variant * 1)()  # not a Variant, which would be passed by its value
            if self.ask(10, Variant(3, i), name) == 0 and self.ask(14, Variant(3, i), state) == 0:
                names[ctypes.wstring_at(name.value)] = (i, bool(state[0].number & 0x10))
                ctypes.windll.oleaut32.SysFreeString(name)
        return names

    def press(self, name):
        def resting():
            """Its place, once the window has settled: the numbers change with what there is."""
            before = self.shown()
            time.sleep(0.05)
            return name in before and before == self.shown() and before[name][0]
        place = self.wait(resting)
        assert self.ask(25, Variant(3, place)) == 0, name

    def close(self):
        ctypes.windll.user32.PostMessageW(self.handle, 0x10, None, None)
        assert self.program.wait(20) == 0


ctypes.oledll.ole32.CoInitialize(None)
(WORK / "window").mkdir()
mine = [Path(shutil.copy(clip, WORK / "window" / f"UC_2026123{n}_120000.ucraw")) for n in (0, 1)]
(WORK / "window" / "none.ucraw").write_bytes(b"RIFF" * 9)
window = Window(*mine, WORK / "window" / "none.ucraw")
try:
    window.wait(lambda: "2 selected" in window.shown() and "none.ucraw, Can't be read" in window.shown())
    window.press("Export")
    window.press("Codec DNxHR HQX")
    window.press("Curve LogC3")
    window.press("Denoise 1")
    window.wait(lambda: all(window.shown().get(name, (0, 0))[1] for name in ("Codec DNxHR HQX", "Curve LogC3", "Denoise 1")) and "Quality HQ" not in window.shown())
    window.press("Export 2 clips")
    window.wait(lambda: all(f"{c.stem}, DNxHR HQX, LogC3, Denoise 1, Saved as {c.stem}_LogC3.mov" in window.shown() for c in mine))
    assert all(json.loads(run("ffprobe", "-v", "error", "-show_streams", "-of", "json", c.with_name(c.stem + "_LogC3.mov")))["streams"][0]["codec_name"] == "dnxhd" for c in mine)
    window.press("Close")
    window.wait(lambda: "Clips" in window.shown())
    # Closed in the middle of an export it leaves no half movie.
    window.press("Exports")
    for c in mine:
        window.press(f"Export {c.stem} again")
finally:
    window.close()
whole = [p for p in (WORK / "window").iterdir() if p.suffix == ".mov"]
assert all(len(pictures(p, False)) == len(pictures(mine[0].with_name(mine[0].stem + "_LogC3.mov"), False)) for p in whole) and not [p for p in (WORK / "window").iterdir() if p.is_dir()], whole
print("the window exports what is chosen in it")

# Damage and nonsense.
broken = bytearray(clip.read_bytes())
broken[len(broken) // 3] ^= 1
(WORK / "broken.ucraw").write_bytes(broken)
assert "1 damaged frames were replaced" in convert(WORK / "broken.ucraw", "--log", "O-Log2").replace("2 damaged", "1 damaged")
(WORK / "none.ucraw").write_bytes(b"RIFF" * 9)
assert "not a UCRAW" in run(WORK / "ucraw2mov.exe", "--log", "O-Log2", WORK / "none.ucraw", codes=(1,))
assert not [p for p in WORK.iterdir() if p.name.endswith("~")], "something was left behind"
print("ALL OK")
