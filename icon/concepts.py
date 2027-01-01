"""Icon concepts in Apple's Icon Composer style.  python concepts.py NAME OUT.png [size=1024] [frame=1]
frame=1.5 adds the margin Android adaptive icons need. Everything is drawn in display colour, y up, icon = -1..1."""
import sys, numpy as np
from PIL import Image
from scipy.ndimage import gaussian_filter, map_coordinates

NAME, OUT = sys.argv[1:3]
SIZE = int(sys.argv[3]) if len(sys.argv) > 3 else 1024
FRAME = float(sys.argv[4]) if len(sys.argv) > 4 else 1.0
SS = 2; N = SIZE * SS; PX = 2 * FRAME / N
ax = (np.arange(N, dtype=np.float32) + .5) * PX - FRAME
X, Y = np.meshgrid(ax, -ax)
COL, ROW = np.meshgrid(np.arange(N, dtype=np.float32), np.arange(N, dtype=np.float32))
def zoom(s, x=0., y=0.):
    """Scale everything drawn from here on, and move its centre to x, y."""
    global X, Y, PX; X, Y, PX = (X - x) / s, (Y - y) / s, PX / s
def drop_shadow(k, spread, down):
    n = max(1, int(down / PX)); sh = blur(k, spread); return np.pad(sh, ((n, 0), (0, 0)))[:-n]

def rgb(h): return np.array([int(h[i:i + 2], 16) for i in (0, 2, 4)], np.float32) / 255
def smooth(a, b, v): t = np.clip((v - a) / (b - a), 0, 1); return t * t * (3 - 2 * t)
def blur(im, s): s /= PX; return gaussian_filter(im, (s, s, 0) if im.ndim == 3 else s, mode="nearest")
def grad(top, bottom, y0=1., y1=-1., v=None):
    t = np.clip(((Y if v is None else v) - y1) / (y0 - y1), 0, 1)[..., None]
    return rgb(bottom) * (1 - t) + rgb(top) * t
def cover(sd): return np.clip(.5 - sd / PX, 0, 1)[..., None]
def over(img, col, a): a = a if np.ndim(a) == 3 else a[..., None]; return img * (1 - a) + col * a

# signed distances, negative inside
def disc(r, x=0, y=0): return np.hypot(X - x, Y - y) - r
def box(w, h, r, x=0, y=0):
    qx, qy = np.abs(X - x) - w + r, np.abs(Y - y) - h + r
    return np.hypot(np.maximum(qx, 0), np.maximum(qy, 0)) + np.minimum(np.maximum(qx, qy), 0) - r
def join(a, b, k=.06): h = np.clip(.5 + .5 * (b - a) / k, 0, 1); return b * (1 - h) + a * h - k * h * (1 - h)
def meet(a, b, k=.06): return -join(-a, -b, k)

def normal(sd):
    gy, gx = np.gradient(sd, PX); m = np.maximum(np.hypot(gx, gy), 1e-6); return gx / m, -gy / m
def refract(img, sd, amount, edge):
    nx, ny = normal(sd); b = -amount * np.clip(1 + sd / edge, 0, 1) ** 2
    at = (ROW - ny * b / PX, COL + nx * b / PX)
    return np.stack([map_coordinates(img[..., c], at, order=1, mode="nearest") for c in range(3)], -1)

def glass(img, sd, fill, alpha=1., mode="normal", bend=.0, edge=.10, shadow="000000", drop=.25, spread=.05, hair=.55, glow=.10, frost=0.):
    """One Icon Composer layer: coloured shadow, refraction, tint, soft inner light, hairline lit from straight above."""
    k = cover(sd); sh = drop_shadow(k[..., 0], spread, spread * .8)
    out = over(img, rgb(shadow), sh * drop)
    seen = refract(img, sd, bend, edge) if bend else img
    if frost: seen = blur(seen, frost)
    if mode == "multiply": body = seen * (1 - alpha + alpha * fill)
    elif mode == "screen": body = 1 - (1 - seen) * (1 - alpha * fill)
    else: body = seen * (1 - alpha) + fill * alpha
    nx, ny = normal(sd); d = np.maximum(-sd, 0)
    body = over(body, 1., glow * np.exp(-d / .05) * (.35 + .65 * np.clip(-ny, 0, 1)))
    line = np.exp(-((d - .0045) / .0042) ** 2) * (.25 + .75 * np.abs(ny) ** 1.5) * hair
    body = over(body, 1., line)
    return out * (1 - k) + body * k

def lens(img, r, base=("23233f", "07070d"), a="5aa2ff", b="ff9a62", mid="e9e6ff", x=0, y=0, uv=None):
    """Classic camera lens: dark barrel, element rings, coloured coating reflections above and below."""
    u, v = uv if uv else ((X - x) / r, (Y - y) / r); q = np.hypot(u, v)
    g = rgb(base[1]) + (rgb(base[0]) - rgb(base[1])) * smooth(.35, 1, q)[..., None] * (.55 + .45 * smooth(1, -1, v))[..., None]
    for rr, s in ((.93, .10), (.80, .07), (.70, .12), (.575, .10)):            # element edges
        g = over(g, rgb(mid), np.exp(-((q - rr) / .006) ** 2) * s * (.4 + .6 * np.abs(v)))
        g = over(g, 0., np.exp(-((q - rr + .02) / .02) ** 2) * .35)
    def coat(t, flip):                                                          # a -> white -> b across the width
        t = -t if flip else t; w = .85 * np.exp(-np.abs(t / .46) ** 1.6)[..., None]
        side = smooth(-.7, .7, t)[..., None]
        return (rgb(a) * side + rgb(b) * (1 - side)) * (1 - w) + rgb(mid) * w
    inside = smooth(.665, .650, q)
    top = inside * smooth(.12, .60, v + .16 * np.cos(u * 4)) * smooth(.64, .16, np.abs(u))
    g = 1 - (1 - g) * (1 - coat(u / .55, False) * top[..., None])
    q2 = np.hypot(u, v - .06); low = smooth(.585, .565, q2) * smooth(-.16, -.50, v) * smooth(.58, .10, np.abs(u))
    g = 1 - (1 - g) * (1 - coat(u / .5, True) * low[..., None] * .95)
    rim = smooth(.60, .615, q) * smooth(.70, .685, q) * smooth(-.15, -.6, v)
    g = 1 - (1 - g) * (1 - coat(u / .6, True) * rim[..., None] * .75)
    g = over(g, 1., np.exp(-(np.hypot(u, v - .36) / .085) ** 4) * .92)          # the lamp
    g = over(g, rgb(mid), np.exp(-(np.hypot(u + .02, v + .13) / .07) ** 2) * .10)
    return over(img, g, cover(screen(q - 1) if uv else (q - 1) * r))

# --- isometric: shapes live on a tilted plane, given by its two axes as seen on screen
C30 = float(np.cos(np.pi / 6))
FLOOR, LEFT, RIGHT = ((C30, .5), (-C30, .5)), ((C30, -.5), (0, 1)), ((C30, .5), (0, 1))
def plane(axes, at):
    (a, b), (c, d) = axes; k = a * d - b * c; x, y = X - at[0], Y - at[1]
    return (d * x - c * y) / k, (a * y - b * x) / k
def screen(f):
    """Any smooth function that is zero on the outline -> distance on screen."""
    gy, gx = np.gradient(f, PX); return f / np.maximum(np.hypot(gx, gy), .25 * np.percentile(np.hypot(gx, gy), 50))
def round_(r): return lambda u, v: np.hypot(u, v) - r
def tile(h, r): return lambda u, v: np.hypot(np.maximum(np.abs(u) - h + r, 0), np.maximum(np.abs(v) - h + r, 0)) + np.minimum(np.maximum(np.abs(u), np.abs(v)) - h + r, 0) - r

def slab(img, axes, at, shape, thick, top, deep, alpha=.30, shadow="1c2a55", drop=.20, spread=.06, bend=.10):
    """A glass plate: face at `at`, body running along the screen vector `thick` behind it."""
    face = screen(shape(*plane(axes, at)))
    body = np.minimum.reduce([screen(shape(*plane(axes, (at[0] + thick[0] * t, at[1] + thick[1] * t)))) for t in np.linspace(0, 1, 14)])
    k = cover(body); sh = drop_shadow(k[..., 0], spread, spread * 1.1)
    out = over(img, rgb(shadow), sh * drop)
    def tint(seen, col, a): return col * (1 - (1 - a) * .62 * (1 - seen))      # a filter that keeps some of its own light: overlaps stay vivid
    side = tint(refract(img, body, bend * 1.6, .10), deep, min(1, alpha + .15))
    d = np.maximum(-body, 0); _, ny = normal(body)
    side = over(side, 1., np.exp(-((d - .010) / .010) ** 2) * .38 + np.exp(-((d - .003) / .003) ** 2) * .30 * np.abs(ny))
    out = out * (1 - k) + side * k
    f = tint(refract(img, face, bend, .12), top, alpha); d = np.maximum(-face, 0); _, ny = normal(face)
    if alpha < 1:                                                               # back edge and a sheen, both seen through the face
        back = screen(shape(*plane(axes, (at[0] + thick[0], at[1] + thick[1]))))
        f = over(f, 1., np.exp(-(back / .005) ** 2) * .38)
        f = over(f, deep, smooth(-.004, .012, back) * .30)
        u, v = X - at[0], Y - at[1]
        f = over(f, 1., smooth(-.10, .45, v - u * .45) * .30)
    f = over(f, 1., np.exp(-d / .06) * .16 * (.4 + .6 * np.clip(ny, 0, 1)))
    f = over(f, 1., np.exp(-((d - .004) / .004) ** 2) * (.45 + .4 * np.abs(ny)))
    return over(out, f, cover(face))

def iso_lens(img, axes, at, r, thick, uv=None, **kw):
    """The camera lens of concept 8 on a tilted plane: dark barrel, glass front."""
    img = slab(img, axes, at, round_(r), thick, grad("4a4b55", "1a1a20", at[1] + r, at[1] - r), grad("2c2d35", "08080b", at[1] + r, at[1] - r), alpha=1, drop=.30)
    u, v = uv or plane(axes, at)
    img = lens(img, r, uv=(u / (r * .86), v / (r * .86)), **kw)
    return over(img, 1., np.exp(-((screen(np.hypot(u, v) - r * .86) + .004) / .004) ** 2) * .35)

def blades(n, ap, r, turn=0., k=.05):
    """Iris: each blade is the disc cut by a line; neighbours overlap and leave an n-sided opening."""
    for i in range(n):
        t = turn + 2 * np.pi * i / n
        yield i, meet(disc(r), ap - (X * np.cos(t) + Y * np.sin(t)), k)

# ---------------------------------------------------------------- concepts
def silver():
    im = grad("f1f1f3", "c4c5ca")
    im = glass(im, disc(.76), grad("8d8e93", "4a4b50", .76, -.76), drop=.38, spread=.07, hair=.35, glow=.05)
    im = glass(im, disc(.685), grad("050506", "1c1c20", .7, -.7), drop=0, hair=.10, glow=0)
    im = glass(im, disc(.668), grad("3fd0ff", "0a6cff", .66, -.66), drop=0, hair=.5, glow=.05)
    im = lens(im, .640, ("14303c", "04090c"), a="2ff0c0", b="8f7bff", mid="e6fffa")
    return glass(im, disc(.640), 0, 0, drop=0, hair=.30, glow=.05)

def amber():
    im = grad("37373b", "161618")
    im = glass(im, disc(.77), grad("2b2b2f", "0c0c0e", .77, -.77), drop=.6, spread=.07, hair=.40, glow=.05)
    im = glass(im, disc(.700), grad("ffb52e", "ff6a00", .7, -.7), drop=0, hair=.55, glow=.05)
    im = glass(im, disc(.662), grad("050506", "151518", .7, -.7), drop=0, hair=0, glow=0)
    im = lens(im, .640, ("3a1a3c", "0a0509"), a="ff4fa0", b="ffa31f", mid="fff0dc")
    return glass(im, disc(.640), 0, 0, drop=0, hair=.30, glow=.05)

def coral():
    im = grad("ff7a59", "f5264f")
    for r, a in ((.78, .20), (.575, .30)):
        im = glass(im, disc(r), rgb("ffffff"), a, shadow="8a0025", drop=.22, hair=.5, glow=.12)
    im = glass(im, disc(.37), grad("ffffff", "ffe3e4", .37, -.37), 1, shadow="8a0025", drop=.30, hair=.9, glow=0)
    im = lens(im, .290, ("5a1030", "16040c"), a="ff6fae", b="ffb45a", mid="fff0ea")
    return glass(im, disc(.290), 0, 0, drop=0, hair=.35, glow=.05)

def iris():
    im = grad("ffffff", "eceef3")
    cols = "00c2ff 0a9bff 2f6bff 5b4bff 2f6bff 0a9bff".split()
    for i, sd in blades(6, .20, .77, np.radians(12)):
        im = glass(im, sd, rgb(cols[i]), .80, "multiply", shadow="0a4dff", drop=.09, spread=.06, hair=.50, glow=.10, bend=.03, edge=.06)
    return im

def sunset():
    im = grad("2c2c31", "121214")
    im = glass(im, disc(.77), grad("fffdf2", "ffe9d6", .3, -.3), 1, shadow="000000", drop=.55, spread=.07, hair=0, glow=0)
    cols = "ff9f0a ffc21a ff7a2e ff3b5c d63bd6 ff3b5c ff7a2e".split()
    for i, sd in blades(7, .215, .77, np.radians(38)):                          # light glows through the opening
        im = glass(im, sd, rgb(cols[i]), .84, "multiply", shadow="7a1030", drop=.10, spread=.05, hair=.50, glow=.12, bend=.03, edge=.06)
    return over(im, rgb("fff6e0"), np.exp(-(np.hypot(X, Y) / .27) ** 2) * .55)

def camera():
    im = grad("ffdf3d", "ff9d0a")
    body = join(box(.76, .50, .22, 0, -.07), box(.29, .20, .12, 0, .42), .10)
    im = glass(im, body, grad("ffffff", "fff0cf", .6, -.55), .94, shadow="a04a00", drop=.32, spread=.06, hair=.9, glow=0)
    im = glass(im, disc(.052, .56, .23), rgb("ff9d0a"), 1, drop=0, hair=.3, glow=0)
    im = glass(im, disc(.40, 0, -.07), grad("3b3b42", "17171a", .33, -.47), 1, shadow="a04a00", drop=.30, hair=.45, glow=.05)
    im = lens(im, .325, ("27306a", "080a16"), a="35d0ff", b="ff7ac8", mid="eaf4ff", y=-.07)
    return glass(im, disc(.325, 0, -.07), 0, 0, drop=0, hair=.30, glow=.05)

def monogram():
    im = grad("6a5cff", "3a1fd0"); cy = -.07
    r, w = .600, .125                                                           # U outside, C nested in its bowl, lens in the middle
    u = np.where(Y < cy, np.abs(np.hypot(X, Y - cy) - r), np.hypot(np.abs(X) - r, Y - np.clip(Y, cy, .60))) - w
    a = np.radians(42); q = np.hypot(X, Y - cy); t = np.abs(np.arctan2(Y - cy, X)); rc = .325; wc = .092
    c = np.where(t > a, np.abs(q - rc), np.hypot(X - rc * np.cos(a), np.abs(Y - cy) - rc * np.sin(a))) - wc
    im = glass(im, u, grad("ffffff", "cfc8ff", .7, -.8), .95, shadow="12005e", drop=.35, hair=.9, glow=0)
    im = glass(im, c, grad("c9f3ff", "58c8ff", .35, -.5), .95, shadow="12005e", drop=.35, hair=.8, glow=.05)
    return glass(im, disc(.115, 0, cy), grad("ffffff", "e2dcff", .1, -.2), 1, shadow="12005e", drop=.35, hair=.9, glow=0)

def spectrum():
    im = grad("ffffff", "f0f0f3"); s = X * .80 + Y * .60                         # colour chart seen through a clear lens
    for i, col in enumerate("ff375f ff9f0a ffd60a 30d158 32ade6 5e5ce6".split()):
        lo = -1.44 + i * .48; im = over(im, rgb(col), np.clip(.5 + (s - lo) / PX, 0, 1))
    im = over(im, 1., np.broadcast_to(smooth(-1, 1, Y) * .10, X.shape))
    im = glass(im, disc(.74), rgb("ffffff"), .20, bend=1.0, edge=.20, drop=.34, spread=.07, hair=1., glow=.45)
    im = glass(im, disc(.465), grad("3a3a40", "101013", .46, -.46), 1, drop=.35, spread=.05, hair=.5, glow=.05)
    im = lens(im, .415, ("25304f", "07080e"), a="4fd6ff", b="ff8ad0", mid="f2f4ff")
    return glass(im, disc(.415), 0, 0, drop=0, hair=.30, glow=.05)

WHITE = lambda: grad("ffffff", "eff0f4")
COAT = dict(base=("25304f", "07080e"), a="4fd6ff", b="ff8ad0", mid="f2f4ff")
def flat(at): return (X - at[0]) / 1.2247, (Y - at[1]) / .7071                   # upright picture on the floor plane

PINK, SUN, SKY, IRIS = ((("ff8aa3", "ff3d68"), ("ff4a72", "d6174a")), (("ffe45c", "ffc60a"), ("ffcb2e", "f59f00")),
                        (("7adcff", "21a9f5"), ("36b0f5", "0b74d1")), (("a7a2ff", "6a63f0"), ("6d67f0", "3d39c4")))

MINT = (("86efb0", "2fd06a"), ("3fd878", "12a84a"))                           # neighbours in hue, or overlaps turn muddy

def iso_stack():
    """Lens elements floating above each other."""
    im = WHITE(); zoom(.88, 0, .105); r = .56
    for y, (top, deep) in ((-.57, SKY), (-.27, MINT), (.03, SUN), (.33, PINK)):
        im = slab(im, FLOOR, (0, y), round_(r), (0, -.085), grad(*top, y + .4, y - .4), grad(*deep, y, y - .5), bend=.12)
    return iso_lens(im, FLOOR, (0, .56), .37, (0, -.13), flat((0, .56)), **COAT)

def iso_axis():
    """The same elements lined up along the optical axis, lens in front."""
    im = WHITE(); zoom(.80, -.015, .0); d = np.array((C30, .5))
    for t, r, (top, deep) in ((.80, .44, SKY), (.47, .48, MINT), (.14, .52, SUN), (-.19, .56, PINK)):
        at = d * t; im = slab(im, LEFT, at, round_(r), d * .085, grad(*top, at[1] + .6, at[1] - .6), grad(*deep, at[1] + .6, at[1] - .6), bend=.12)
    return iso_lens(im, LEFT, d * -.62, .44, d * .17, **COAT)

def iso_tiles():
    """Rounded glass plates with the lens on top."""
    im = WHITE(); zoom(.90, 0, .03); s = tile(.50, .17)
    for y, (top, deep) in ((-.42, SKY), (-.10, IRIS), (.22, PINK)):
        im = slab(im, FLOOR, (0, y), s, (0, -.09), grad(*top, y + .5, y - .5), grad(*deep, y, y - .6), bend=.12)
    return iso_lens(im, FLOOR, (0, .39), .335, (0, -.14), flat((0, .39)), **COAT)

def iso_cube():
    """A glass camera cube, one colour per side."""
    im = WHITE(); zoom(.98, .03, -.01); h = .43; s = tile(h - .005, .09); c = -.02
    im = slab(im, FLOOR, (0, c - h), s, (0, -.045), grad(*IRIS[0], 0, -.9), grad(*IRIS[1], 0, -.9), drop=.30, spread=.10)
    L, R, T = (-C30 * h, c - .5 * h), (C30 * h, c - .5 * h), (0, c + h)
    im = slab(im, RIGHT, R, s, (-.05, .03), grad(*SKY[0], .3, -.8), grad(*SKY[1], .3, -.8), drop=0)
    im = slab(im, LEFT, L, s, (.05, .03), grad(*PINK[0], .3, -.8), grad(*PINK[1], .3, -.8), drop=0)
    im = slab(im, FLOOR, T, s, (0, -.05), grad(*SUN[0], .8, .0), grad(*SUN[1], .5, .0), alpha=.45, drop=0)
    im = slab(im, FLOOR, (T[0] + .19, T[1] + .05), round_(.085), (0, -.05), grad("ff8aa3", "ff3d68", .5, .3), grad("ff4a72", "d6174a", .5, .3), alpha=.8, drop=.18, spread=.03)
    return iso_lens(im, LEFT, (L[0] - .075, L[1] - .043), .285, (.075, .043), **COAT)

# ---------------------------------------------------------------- simple shapes: RGB pixels and lenses
RED, GREEN, BLUE = ("ff6170", "ff1f3d"), ("5fe886", "1fc655"), ("4fa8ff", "0a6cff")
DARK = lambda: grad("2e2e33", "131315")

def light():
    """Red, green and blue light meeting in white."""
    im = DARK()
    for col, t in (("ff2a3c", 90), ("14d94a", 210), ("1a55ff", 330)):
        t = np.radians(t); sd = disc(.455, .30 * np.cos(t), .30 * np.sin(t) - .04)
        im = glass(im, sd, rgb(col), 1, "screen", drop=0, hair=.60, glow=.08)
    return im

def subpixels():
    """One screen pixel: three upright bars."""
    im = DARK()
    for x, c in ((-.47, RED), (0, GREEN), (.47, BLUE)):
        im = glass(im, box(.185, .62, .185, x), grad(*c, .62, -.62), 1, shadow=c[1], drop=.38, spread=.09, hair=.8, glow=.22)
    return im

def quad():
    """A camera lens and three pixels: one round shape, four times."""
    im = grad("ffffff", "eceef3"); d = .375; r = .315
    for x, y, c in ((d, d, RED), (-d, -d, GREEN), (d, -d, BLUE)):
        im = glass(im, disc(r, x, y), grad(*c, y + r, y - r), 1, shadow=c[1], drop=.34, spread=.06, hair=.75, glow=.20)
    im = glass(im, disc(r, -d, d), grad("4a4a52", "141418", d + r, d - r), 1, shadow="1c2a55", drop=.34, spread=.06, hair=.5, glow=.05)
    im = lens(im, r * .86, ("25304f", "07080e"), a="4fd6ff", b="ff8ad0", mid="f2f4ff", x=-d, y=d)
    return glass(im, disc(r * .86, -d, d), 0, 0, drop=0, hair=.3, glow=.05)

def rgb_camera():
    """A camera whose body is one RGB pixel."""
    im = grad("ffffff", "eceef3"); body = box(.74, .52, .20); w = .74 * 2 / 3
    for i, c in enumerate((RED, GREEN, BLUE)):
        x = (i - 1) * w; im = glass(im, meet(body, np.abs(X - x) - w / 2 + .014, .03), grad(*c, .52, -.52), 1, shadow=c[1], drop=.34, spread=.07, hair=.7, glow=.16)
    im = glass(im, disc(.375), grad("ffffff", "e6e9f2", .37, -.37), 1, shadow="101430", drop=.38, spread=.05, hair=.9, glow=0)
    im = lens(im, .300, ("25304f", "07080e"), a="4fd6ff", b="ff8ad0", mid="f2f4ff")
    return glass(im, disc(.300), 0, 0, drop=0, hair=.3, glow=.05)

def arcs():
    """A lens ring in three colours."""
    im = grad("ffffff", "eceef3"); r, w = .575, .135; q = np.hypot(X, Y)
    for c, t in ((RED, 90), (BLUE, 330), (GREEN, 210)):
        t = np.radians(t); half = np.radians(41); a = np.abs(np.angle(np.exp(1j * (np.arctan2(Y, X) - t))))
        ends = np.minimum(np.hypot(X - r * np.cos(t - half), Y - r * np.sin(t - half)), np.hypot(X - r * np.cos(t + half), Y - r * np.sin(t + half)))
        im = glass(im, np.where(a < half, np.abs(q - r), ends) - w, grad(*c, *((.7, .2) if c is RED else (.3, -.7))), 1, shadow=c[1], drop=.32, spread=.06, hair=.7, glow=.16)
    im = glass(im, disc(.265), grad("4a4a52", "17171b", .26, -.26), 1, drop=.32, spread=.05, hair=.6, glow=.08)
    return glass(im, disc(.062, .085, .095), rgb("ffffff"), .95, drop=0, hair=0, glow=0)

def pixel_lens():
    """A lens drawn with pixels: red to blue across a round grid."""
    im = DARK(); n = 5; p = .285
    for i in range(n):
        for j in range(n):
            x, y = (i - 2) * p, (j - 2) * p; d = np.hypot(i - 2, j - 2)
            if d > 2.5: continue
            c = rgb("ffffff") if d == 0 else [rgb(k) for k in ("ff2f45", "ff9f0a", "2fd060", "20b8ff", "4a5cff")][i]
            im = glass(im, box(.118, .118, .045, x, y), c, 1, shadow="000000", drop=.25, spread=.03, hair=.55, glow=.18)
    return im

def simple_lens():
    """The plainest lens: ring, dark glass, one highlight."""
    im = grad("35a2ff", "0a4df0")
    im = glass(im, disc(.70), grad("ffffff", "dce9ff", .7, -.7), 1, shadow="001a6e", drop=.38, spread=.07, hair=.9, glow=0)
    im = glass(im, disc(.505), grad("16225c", "050a24", .5, -.5), 1, shadow="001a6e", drop=.10, hair=.35, glow=.05)
    im = glass(im, disc(.315), grad("3fb4ff", "1a4dff", .3, -.3), 1, shadow="000000", drop=.35, spread=.05, hair=.6, glow=.30)
    return glass(im, disc(.085, .135, .15), rgb("ffffff"), .95, drop=0, hair=0, glow=0)

def pixel_in_lens():
    """One RGB pixel glowing inside a dark lens."""
    im = grad("ffffff", "e6e8ee")
    im = glass(im, disc(.75), grad("4c4c54", "1d1d22", .75, -.75), 1, shadow="1c2a55", drop=.36, spread=.07, hair=.5, glow=.05)
    im = glass(im, disc(.645), grad("0a0a0d", "1d1d26", .64, -.64), 1, drop=0, hair=.30, glow=.05)
    for x, c in ((-.265, RED), (0, GREEN), (.265, BLUE)):
        im = glass(im, box(.098, .33, .098, x), grad(*c, .33, -.33), 1, shadow=c[1], drop=.60, spread=.08, hair=.8, glow=.22)
    sheen = smooth(.02, -.02, disc(.60)) * smooth(-.02, .02, disc(.72, 0, -.30)) * smooth(.15, .60, Y)       # soft reflection on the front glass
    return over(im, 1., sheen * .20)

# ---------------------------------------------------------------- from UltraCam's own interface
YELLOW, REC = ("ffe45c", "ffc800"), ("ff6a6c", "f0282c")                          # what is chosen, and the record key
FALSE = "7b3fbf 2f6be0 3fae4a e58aae f0d030 e03a2e".split()                       # FALSE_COLOURS in ViewPanel.kt
INK = lambda: grad("2c2c30", "0f0f11")

def seg(x0, y0, x1, y1, x=None, y=None):
    x, y = X if x is None else x, Y if y is None else y; dx, dy = x1 - x0, y1 - y0
    t = np.clip(((x - x0) * dx + (y - y0) * dy) / (dx * dx + dy * dy), 0, 1); return np.hypot(x - x0 - t * dx, y - y0 - t * dy)
def squircle(r, power=4.4): return screen((np.abs(X / r) ** power + np.abs(Y / r) ** power) ** (1 / power) - 1)
def corners(size, half):
    """The four rounded corners of gl_focus_*.xml, on its 24 grid."""
    k = size / 8.5; x, y = np.abs(X) / k, np.abs(Y) / k
    arc = np.where((x > 4.5) & (y > 4.5), np.abs(np.hypot(x - 4.5, y - 4.5) - 4), 99)
    return np.minimum.reduce([arc, seg(3.3, 8.5, 4.5, 8.5, x, y), seg(8.5, 3.3, 8.5, 4.5, x, y)]) * k - half
def clear(im, sd, r, x=0, y=0, power=.70, tint=.05, **kw):
    """Clear glass that enlarges what lies below it; r is half its height."""
    q = np.clip(1 + sd / r, 0, 1); k = power + (1.2 - power) * q ** 5; u, v = X - x, Y - y
    at = (ROW - v * (k - 1) / PX, COL + u * (k - 1) / PX)
    big = np.stack([map_coordinates(im[..., c], at, order=1, mode="nearest") for c in range(3)], -1)
    return glass(over(im, big, cover(sd)), sd, rgb("ffffff"), tint, **{**dict(drop=.45, spread=.06, hair=1., glow=.40), **kw})

def dial():
    """The value dial: a wheel whose marks bunch up and blur where it turns away, a yellow needle in the middle."""
    im = grad("ffffff", "e8eaef"); R = .80; body = box(.80, .42, .20)
    im = glass(im, body, grad("3a3a41", "0e0e10", .42, -.42), 1, shadow="1c2030", drop=.42, spread=.08, hair=.4, glow=.04)
    wheel = im = over(im, rgb("6b6b76"), (np.sqrt(np.clip(1 - (X / R) ** 2, 0, 1)) ** 2 * .42)[..., None] * cover(body))      # lit like something round
    for i in range(-6, 7):
        a = i * .24
        if i: wheel = over(wheel, rgb("34d65c" if i in (-2, 3) else "f4f5f8"), cover(box(.030 * np.cos(a) + .008, .235, .03, R * np.sin(a))) * np.cos(a))
    side = smooth(.40, .78, np.abs(X))[..., None] * cover(body + .02)
    im = wheel * (1 - side) + gaussian_filter(wheel, (.008 / PX, .024 / PX, 0)) * side
    return glass(im, box(.058, .52, .058), grad(*YELLOW, .5, -.5), 1, shadow="6b4a00", drop=.45, spread=.05, hair=.8, glow=.15)

def false_colour():
    """False colour as a lens: its six steps from dark to bright, from the rim to the middle."""
    im = INK()
    for i, c in enumerate(FALSE):
        r = .76 - i * .118
        im = glass(im, disc(r), over(np.broadcast_to(rgb(c), im.shape), 1., smooth(-r, r, Y) * .16), 1, shadow="000000", drop=.30, spread=.045, hair=.65, glow=.14)
    return glass(im, disc(.052, .055, .06), rgb("ffffff"), .92, drop=0, hair=0, glow=0)

def focus():
    """Focus corners around a lens, on the app's yellow."""
    im = grad("ffe14a", "ffba00")
    im = glass(im, corners(.62, .082), grad("ffffff", "fff6d8", .7, -.7), 1, shadow="8a5a00", drop=.38, spread=.05, hair=.9, glow=0)
    im = glass(im, disc(.335), grad("3c3c44", "121216", .33, -.33), 1, shadow="8a5a00", drop=.40, spread=.06, hair=.5, glow=.05)
    im = lens(im, .285, ("2a2438", "08070c"), a="ffd23a", b="ff6fa0", mid="fff6e6")
    return glass(im, disc(.285), 0, 0, drop=0, hair=.3, glow=.05)

def record():
    """The record key: a red disc in a ring of clear glass."""
    im = INK(); im = over(im, rgb("ff3034"), np.exp(-(np.hypot(X, Y + .10) / .75) ** 2) * .20)
    im = glass(im, disc(.74), rgb("ffffff"), .15, drop=.45, spread=.07, hair=1., glow=.42)
    im = glass(im, disc(.60), rgb("000000"), .30, drop=0, hair=.25, glow=0)
    return glass(im, disc(.53), grad(*REC, .53, -.53), 1, shadow="ff2a2e", drop=.55, spread=.09, hair=.8, glow=.24)

def tally():
    """The red line that runs around the display while it records."""
    im = grad("ffffff", "e9ebf0"); s = squircle(.74)
    im = glass(im, s, grad("33333a", "0b0b0d", .74, -.74), 1, shadow="1c2030", drop=.40, spread=.07, hair=.4, glow=.04)
    line = np.abs(s + .085) - .034
    im = 1 - (1 - im) * (1 - rgb("ff2a26") * (np.exp(-np.maximum(line, 0) / .06) * .60)[..., None] * cover(s))
    im = glass(im, line, grad("ff7a72", "ff2f2a", .7, -.7), 1, drop=0, hair=.35, glow=.05)
    im = lens(im, .40, ("33232b", "0a0709"), a="ff8a5c", b="ff5c8a", mid="fff0ec")
    return glass(im, disc(.40), 0, 0, drop=0, hair=.3, glow=.05)

def drop():
    """The lens row: a drop of glass lifts the chosen one."""
    im = grad("ffd94a", "ffb300")
    im = glass(im, box(.80, .27, .27), grad("3a3a40", "19191c", .27, -.27), 1, shadow="8a5a00", drop=.42, spread=.07, hair=.35, glow=.04)
    for x in (-.57, .57): im = over(im, rgb("ffffff"), cover(disc(.095, x)) * .9)
    im = over(im, rgb("ffd60a"), cover(disc(.150)))
    return clear(im, disc(.40), .40, power=.72, shadow="5a3a00", drop=.50, spread=.07, glow=.45)

def exposure():
    """The tap mark with its sun slider, over a bright sky."""
    im = grad("2f8bff", "9adcff"); x0 = -.17
    mark = np.abs(box(.47, .47, .19, x0)) - .058
    im = glass(im, mark, grad(*YELLOW, .5, -.5), 1, shadow="003a8a", drop=.35, spread=.05, hair=.8, glow=.08)
    im = glass(im, np.minimum(seg(.62, .40, .62, .62), seg(.62, -.62, .62, -.16)) - .030, rgb("ffffff"), .92, shadow="003a8a", drop=.25, spread=.04, hair=.5, glow=0)
    t = np.arctan2(X - .62, Y - .12); t -= np.round(t / (np.pi / 4)) * np.pi / 4; q = np.hypot(X - .62, Y - .12)
    sun = np.minimum(q - .098, seg(0, .158, 0, .185, q * np.sin(t), q * np.cos(t)) - .026)
    return glass(im, sun, grad(*YELLOW, .3, -.1), 1, shadow="003a8a", drop=.35, spread=.05, hair=.6, glow=.05)

def ring():
    """The dial bent round the record key: marks, yellow index, red centre."""
    im = INK(); n = 32; q = np.hypot(X, Y); a = np.arctan2(X, Y)
    near = np.round(a / (2 * np.pi / n)); t = a - near * 2 * np.pi / n; u, v = q * np.sin(t), q * np.cos(t)
    big = near % 4 == 0; marks = seg(0, .65, 0, .76, u, v) - .021
    marks = np.where(big, seg(0, .60, 0, .76, u, v) - .026, marks); marks = np.where(np.abs(near) < 1, 9, marks)
    im = over(im, rgb("f2f3f7"), cover(marks) * np.where(big, 1, .62)[..., None])
    im = glass(im, seg(0, .575, 0, .775) - .046, grad(*YELLOW, .82, .5), 1, shadow="ffc800", drop=.45, spread=.06, hair=.8, glow=.12)
    im = glass(im, disc(.475), rgb("ffffff"), .13, drop=.35, spread=.06, hair=1., glow=.38)
    return glass(im, disc(.375), grad(*REC, .37, -.37), 1, shadow="ff2a2e", drop=.50, spread=.08, hair=.8, glow=.24)

img = np.clip(globals()[NAME](), 0, 1).reshape(SIZE, SS, SIZE, SS, 3).mean((1, 3)) * 255
img += np.random.default_rng(0).uniform(-.5, .5, img.shape)                      # dither against banding
Image.fromarray(np.clip(img + .5, 0, 255).astype(np.uint8)).save(OUT)
