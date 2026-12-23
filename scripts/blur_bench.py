#!/usr/bin/env python3
"""Runs the app's own Virtual Aperture shaders on a computer: seconds instead of minutes on the emulator.

Draws a sharp sheet whose outline lies more and more behind the focus, before a dark room, and measures how straight
the outline stays, and whether a rounded rim is smeared into the room. Needs OpenGL 4.3 and: pip install moderngl numpy pillow

  scripts/blur_bench.py                     the shaders of this checkout
  scripts/blur_bench.py --shaders old new   compares folders holding the ap_*.comp files
  scripts/blur_bench.py --save edges.png    also saves the outlines as a picture
"""
import argparse
import math
import pathlib
import sys

import moderngl
import numpy as np
from PIL import Image

HERE = pathlib.Path(__file__).resolve().parent.parent / "app/src/main/assets/shaders"
W, H = 3200, 640            # the photo
DW, DH = 518, 392           # the depth map
FOCUS = .8
OFFSETS = (.1, .12, .16, .2, .24, .3)
SMEAR = .03                 # brightness, 0 to 1
WANDER, STEP = 1.5, .3      # px of the photo, as in ApertureEngineInstrumentedTest

ctx = moderngl.create_context(standalone=True, backend="egl", require=430)


def texture(w, h, data=None, dtype="f2", channels=4, smooth=True):
    t = ctx.texture((w, h), channels, None if data is None else data.tobytes(), dtype=dtype)
    t.filter = (moderngl.LINEAR if smooth else moderngl.NEAREST,) * 2
    t.repeat_x = t.repeat_y = False
    return t


class Shaders:
    def __init__(self, folder):
        self.folder, self.programs = pathlib.Path(folder), {}

    def run(self, name, out, inputs, groups=None, **uniforms):
        if name not in self.programs:
            self.programs[name] = ctx.compute_shader((self.folder / f"{name}.comp").read_text())
        p = self.programs[name]
        for i, t in enumerate(inputs):
            t.use(i)
        out.bind_to_image(0, read=False, write=True)
        for k, v in uniforms.items():
            if k in p:
                p[k] = v
        p.run(*(groups or ((out.width + 7) // 8, (out.height + 7) // 8)), 1)
        ctx.memory_barrier()
        ctx.finish()


def round_mask(n=128):
    y, x = np.mgrid[0:n * 4, 0:n * 4]
    inside = ((x + .5) / (n * 2) - 1) ** 2 + ((y + .5) / (n * 2) - 1) ** 2 <= 1
    return inside.astype(np.float32).reshape(n, 4, n, 4).mean((1, 3))


def render(s, photo, depth, f_stop=1.2, taps=600.):
    """The steps of ApertureEngine.bokeh() and the composite, without grain and sunstars."""
    h, w = photo.shape[:2]
    k = min(.5, 2048 / max(w, h))
    bw, bh = round(w * k), round(h * k)
    src = texture(w, h, np.dstack([photo, np.ones((h, w))]).astype(np.float16))
    dt = texture(DW, DH, depth.astype(np.float32), "f4", 1, smooth=False)
    black = texture(1, 1, np.zeros(4, np.uint8), "f1")
    disc = round_mask()
    mask = texture(128, 128, (np.dstack([disc] * 4) * 255).astype(np.uint8), "f1")
    half = lambda t: texture((t.width + 1) // 2, (t.height + 1) // 2)
    guide, steady, prepared, l0 = texture(DW, DH), texture(DW, DH), texture(bw, bh), texture(bw, bh)
    l1 = half(l0)
    l2 = half(l1)
    t0, t1 = (texture((bw + 15) // 16, (bh + 15) // 16) for _ in range(2))
    blurred, out = texture(bw, bh), texture(w, h)
    s.run("ap_guide", guide, [src, dt])
    s.run("ap_steady", steady, [guide])
    s.run("ap_prepare", prepared, [src, guide, black, black, steady], uFocus=FOCUS, uDeadZone=.08, uFullAt=.5,
          uMaxRadius=.027 * (1.4 / f_stop - 1.4 / 16) * max(bw, bh), uPersonLock=0., uHighlight=9.)
    s.run("ap_clean", l0, [prepared])
    s.run("ap_reduce", l1, [l0])
    s.run("ap_reduce", l2, [l1])
    s.run("ap_tiles", t0, [l2])
    s.run("ap_dilate", t1, [t0])
    for y in range(0, bh, 128):
        s.run("ap_gather", blurred, [l0, l1, l2, t1, mask], ((bw + 7) // 8, 16), uRowOffset=y, uTaps=taps,
              uMaskMean=float(disc.mean() * 4 / math.pi), uCatEye=0., uAspect=w / h)
    s.run("ap_composite", out, [src, blurred, black], uFullSize=(w, h), uRowOffset=0, uHighlight=9., uRayStrength=0.,
          uGrain=0., uSeed=0., uHasBokeh=1)
    result = np.frombuffer(out.read(), np.float16).reshape(h, w, 4)[..., :3].astype(np.float32)
    for t in (src, dt, black, mask, guide, steady, prepared, l0, l1, l2, t0, t1, blurred, out):
        t.release()
    return result


def line(y):
    return 1700 + .6 * y


def sheet(behind):
    """The photo and its depth: in focus on the left, [behind] further away at the outline."""
    y, x = np.mgrid[0:H, 0:W] + .5
    photo = np.where((x < line(y))[..., None], .85, .05) * np.ones(3)
    v, u = np.mgrid[0:DH, 0:DW] + .5
    x, y = u / DW * W, v / DH * H
    inside = np.clip((line(y) - x) * DW / W + .5, 0, 1)
    return photo, inside * np.clip(FOCUS - behind * (x - 500) / 500, FOCUS - behind, FOCUS)


def outline(picture):
    """Distance of the outline from the straight line in every row."""
    found = []
    for y in range(100, H - 100):
        row = picture[y, :, 1]
        x = np.where(row[:int(line(y + .5)) + 40] > .45)[0][-1]
        found.append(x + (row[x] - .45) / (row[x] - row[x + 1]) - line(y + .5))
    return np.array(found)


def rim():
    """A sheet in focus whose rounded rim the depth map draws as a long slope towards the background."""
    photo, _ = sheet(0)
    v, u = np.mgrid[0:DH, 0:DW] + .5
    inward = (line(v / DH * H) - u / DW * W) * DW / W
    return photo, np.where(inward > 0, FOCUS * (.55 + .45 * np.clip(inward / 9, 0, 1)), 0)


def smear(picture):
    """How much light of the sheet lies on the dark room beside it, and how much its rim lost."""
    y = np.arange(100, H - 100)
    at = lambda d: picture[y, (line(y + .5) + d).astype(int), 1].mean()
    return at(20) - .05, .85 - at(-12)


def main():
    a = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    a.add_argument("--shaders", nargs="+", default=[HERE], help="folders with the ap_*.comp files")
    a.add_argument("--save", help="picture of the outlines, one row per folder")
    o = a.parse_args()
    rows, good = [], True
    for folder in o.shaders:
        s, crops = Shaders(folder), []
        print(folder)
        for behind in OFFSETS:
            picture = render(s, *sheet(behind))
            at = outline(picture)
            wander, step = np.ptp(at), np.abs(np.diff(at)).max()
            ok = wander < WANDER and step < STEP
            good = good and ok
            print(f"  outline {behind:.2f} behind the focus: wanders {wander:5.2f} px, largest step {step:.2f} px{'' if ok else '   UNEVEN'}")
            crops.append(picture[150:510, 1700:2060])
        picture = render(s, *rim())
        beside, lost = smear(picture)
        ok = beside < SMEAR and lost < SMEAR
        good = good and ok
        print(f"  rounded rim: {beside:.3f} of its light beside it, {lost:.3f} lost{'' if ok else '   SMEARED'}")
        crops.append(picture[150:510, 1700:2060])
        rows.append(np.hstack(crops))
    if o.save:
        Image.fromarray((np.clip(np.vstack(rows), 0, 1) * 255 + .5).astype(np.uint8)).save(o.save)
    return 0 if good else 1


if __name__ == "__main__":
    sys.exit(main())
