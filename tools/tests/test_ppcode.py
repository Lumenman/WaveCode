"""Код -> имитация фото (наклон, поворот, изгиб, тень, размытие, шум, струйная печать) -> звук.
    python -I tools/tests/test_ppcode.py"""

import sys
import tempfile
from multiprocessing import Pool
from pathlib import Path

import numpy as np
from PIL import Image
from scipy.ndimage import gaussian_filter, map_coordinates

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import ppcode as pc  # noqa: E402


def photo(png, jpg, tilt=(4, 3), spin=1.5, bend=6, size=(4000, 3000), fill=0.93, printer="inkjet",
          lens=0, curl=0, feed=0):
    """Снимок листа камерой 26 мм: tilt - наклоны листа, spin - поворот в кадре, градусы; bend - изгиб, px картинки;
    lens - на какую долю объектив сдвигает углы кадра; curl - приподнятая середина листа, feed - неровная подача принтера, px картинки."""
    code = np.asarray(Image.open(png), np.float32)
    seen = np.interp(1 - code / 255, np.linspace(0, 1, 9), pc.SEEN[printer])
    h, w = seen.shape
    f = 26 / 43.27 * np.hypot(*size)
    ax, ay, az = np.radians([*tilt, spin])
    rx = np.array([[1, 0, 0], [0, np.cos(ax), -np.sin(ax)], [0, np.sin(ax), np.cos(ax)]])
    ry = np.array([[np.cos(ay), 0, np.sin(ay)], [0, 1, 0], [-np.sin(ay), 0, np.cos(ay)]])
    rz = np.array([[np.cos(az), -np.sin(az), 0], [np.sin(az), np.cos(az), 0], [0, 0, 1]])
    r = rz @ ry @ rx
    scale = min(size[0] / w, size[1] / h) * fill  # px снимка на px картинки
    m = np.array([[f, 0, size[0] / 2], [0, f, size[1] / 2], [0, 0, 1]]) @ np.stack([r[:, 0], r[:, 1], [0, 0, f / scale]], 1)
    seen, inv, out = gaussian_filter(seen, 0.9 / scale), np.linalg.inv(m).astype(np.float32), []
    for top in range(0, size[1], 100):  # полосами: весь кадр сразу занимает больше гигабайта
        px, py = np.meshgrid(*(v.astype(np.float32) for v in (np.arange(size[0]) + 0.5 - size[0] / 2, np.arange(top, min(top + 100, size[1])) + 0.5 - size[1] / 2)))
        far = 1 + lens * (px * px + py * py) / (size[0] ** 2 + size[1] ** 2) * 4
        q = inv @ np.stack([(px * far).ravel() + size[0] / 2, (py * far).ravel() + size[1] / 2, np.ones(px.size, np.float32)])
        cx, cy = q[0] / q[2] + w / 2, q[1] / q[2] + h / 2
        mid = 1 - (2 * cy / h - 1) ** 2
        cx, cy = (cx + curl * mid * (2 * cx / w - 1) + feed * np.sin(cx / 300 + cy / 400),
                  cy + curl * mid + feed * np.sin(cy / 200) + bend * np.sin(np.pi * cx / w))
        out.append(map_coordinates(seen, [cy - 0.5, cx - 0.5], order=1, cval=0).reshape(px.shape))
    out = np.concatenate(out)
    x, y = np.arange(size[0]) + 0.5, np.arange(size[1])[:, None] + 0.5
    light = 215 - 45 * x / size[0] - 20 * y / size[1]
    noise = gaussian_filter(np.random.default_rng(3).normal(size=out.shape), 0.7)
    out = light * (1 - 0.85 * out) + noise / noise.std() * (1.3 + 3.5 * np.sin(np.pi * np.clip(out, 0, 1)))
    Image.fromarray(np.clip(out, 0, 255).astype(np.uint8)).save(jpg, quality=93)


CASES = (("прямо", dict(tilt=(0, 0), spin=0, bend=0)), ("наклон", {}), ("вверх ногами", dict(spin=178)),
         ("боком", dict(spin=91, size=(3000, 4000))), ("мятый лист", dict(lens=0.02, curl=8, feed=2)))


def case(name, kw):
    sec, t = 8, np.arange(8 * pc.SR) / pc.SR
    x = 8000 * np.sin(2 * np.pi * 440 * t) * (t < 5) + 8000 * np.sin(2 * np.pi * 3000 * t) * (t > 6)
    with tempfile.TemporaryDirectory() as d:
        d = Path(d)
        png, = pc.encode(x, d / "a.png")
        photo(png, d / "a.jpg", **kw)
        v, s, info = pc.read_code(d / "a.jpg")
    y = pc.synth(v, s)
    assert abs(s / sec - 1) < 0.003, (name, s)  # время задают разрывы линий
    for a, b, f in ((1, 4, 440), (6.5, 7.5, 3000)):
        seg = y[int(a * pc.SR):int(b * pc.SR)]
        got = np.argmax(np.abs(np.fft.rfft(seg * np.hanning(len(seg))))) / (b - a)
        assert abs(1200 * np.log2(got / f)) < 12, (name, f, got)
    e = [np.abs(y[int(a * pc.SR):int((a + .4) * pc.SR)]).mean() for a in (4, 5.3)]
    assert e[1] < 0.05 * e[0], (name, e)  # тишина осталась тишиной
    return name, info


def parts(name, kw):
    """Две части одной ширины: полосы кончаются вместе со звуком, пустое место за ними в звук не попадает."""
    t = np.arange(33 * pc.SR) / pc.SR
    x = 8000 * np.sin(2 * np.pi * np.where(t < 30, 440, 1000) * t)
    b, out = np.diff(pc.cuts(x)) / pc.SR, []
    with tempfile.TemporaryDirectory() as d:
        files = pc.encode(x, Path(d) / "a.png")
        assert len({Image.open(f).size for f in files}) == 1, name
        for f, sec in zip(files, b):
            photo(f, f.with_suffix(".jpg"), **kw)
            v, s, _ = pc.read_code(f.with_suffix(".jpg"))
            assert abs(s - sec) < 0.03, (name, s, sec)
            out.append(round(float(1000 * (s - sec)), 1))
    return name, "части, ошибка длины, мс:", *out


def test():
    with Pool(3) as pool:
        for r in [pool.starmap_async(case, CASES), pool.starmap_async(parts, CASES[1:3] + (("мятый лист, лазер", dict(lens=0.02, curl=8, feed=2, printer="laser")),))]:
            for line in r.get():
                print(*line)
    for sec, want in ((2, [2]), (30, [30]), (30.1, [30, 6]), (31.7, [30, 6]), (45, [30, 15]), (60, [30, 30]), (180, [30] * 6)):
        assert list(np.diff(pc.cuts(np.zeros(round(sec * pc.SR)))) / pc.SR) == want, sec
    assert list(np.diff(pc.cuts(np.zeros(23 * pc.SR), 10)) / pc.SR) == [10, 10, 6]
    print("ok")


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    test()
