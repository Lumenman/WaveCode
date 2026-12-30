"""Новый код: звук -> картинка -> фото -> звук. Прототип алгоритмов приложения.

    python -I tools/ppcode.py encode in.wav out.png            # длиннее 30 с - out_1of2.png, out_2of2.png
    python -I tools/ppcode.py read photo.jpg out.wav [--printer inkjet|laser|none]

Анализ и синтез - пара: строка кода = модуль БПФ с тем же окном Ханна N, с которым синтез подбирает фазы
(разные окна дают дребезг и потерю голоса). Сверху и снизу кода - толстые полосы: по ним код находится на снимке.
Звук разрезан на три части, у их краёв - четыре прерывистые линии: сама линия показывает высоту, разрывы - время.
Слева под кодом - образцы серого, первый чёрный: он задаёт, где низ.
"""

import argparse
import sys
import wave
from pathlib import Path

import numpy as np
import scipy.fft as sf
from PIL import Image, ImageDraw, ImageFont, ImageOps
from scipy.ndimage import find_objects, gaussian_filter, gaussian_filter1d, label, map_coordinates, uniform_filter, uniform_filter1d
from scipy.optimize import least_squares

SR, ROWS, LOW, N, K = 44100, 600, 65.40625, 1472, 72
F = LOW * 2 ** (np.arange(ROWS) / 75)  # частоты строк, 8 октав
BOOST = 10 ** (6 * np.log2(np.clip(F, 120, 4000) / 120) / 20)[:, None]  # подъём верхов 6 дБ/окт: тихие согласные выше шума бумаги
INK0 = 0.09  # запись начинается с мёртвой зоны принтера
MAX_S = 30  # больше на один лист не помещается без потери качества
MIN_PART = 6  # последняя из нескольких дополняется тишиной: на снимке листа, рассчитанного на 30 с, полосы короче не найти
# Кадр, px картинки. Область звука без разрезов 16:9 = 10 с.
AREA, GAP, THICK, SIDE, TOP = 1200, 20, 88, 150, 70
COLS = AREA * 16 / 9 / 10  # столбцов в секунду
PART, LAP = AREA // 3, 8  # часть звука; LAP у разреза напечатано на обеих частях: край части на снимке размыт
LINE, WHITE = 10, 8  # линия и белое по сторонам от неё
SEAM = LINE + 2 * WHITE + 2 * LAP  # на столько раздвинуты части
STEP = COLS / 2  # разрывы линий шириной LINE - каждые полсекунды от начала
A0 = TOP + THICK + GAP + LINE  # верх области звука
A1 = A0 + AREA + 2 * SEAM  # и низ
GUIDES = np.array([A0 - LINE / 2, A0 + PART + SEAM / 2, A0 + 2 * PART + 1.5 * SEAM, A1 + LINE / 2])  # середины линий
END = A1 + LINE + GAP + THICK  # низ нижней полосы
C1, C2 = TOP + THICK / 2, END - THICK / 2  # середины толстых полос
SQ = END + THICK  # верх образцов серого
GRAYS = (1, 1 / 2, 1 / 4, 1 / 8)
BAR = 50, 1.3  # процентиль, по которому берётся толщина полосы, и во сколько раз полоса местами толще (зубцы - в teeth.py)
# «видно камере» для записанной темноты 0, 1/8 .. 1: снимки листа калибровки 2026-10-31
SEEN = {"inkjet": [0, .05, .14, .26, .43, .62, .81, .96, 1], "laser": [0, .03, .14, .25, .35, .57, .70, .77, 1],
        "none": np.linspace(0, 1, 9)}


def read_wav(path):
    with wave.open(str(path)) as w:
        assert w.getsampwidth() == 2 and w.getframerate() == SR, "нужен WAV 16 бит, 44100 Гц"
        return np.frombuffer(w.readframes(w.getnframes()), "<i2").reshape(-1, w.getnchannels()).mean(1)


def write_wav(path, x):
    with wave.open(str(path), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(SR)
        w.writeframes((x / max(np.abs(x).max(), 1e-9) * 0.9 * 32767).astype("<i2").tobytes())


def analyze(x):
    """-> ROWS x столбцы: модуль БПФ с окном Ханна N точно на частотах строк."""
    cols = max(2, round(len(x) / SR * COLS))
    m = sf.next_fast_len(len(x) + 2 * SR, real=True)  # по 1 с тишины с краёв: огибающая циклическая
    spec, hz = sf.rfft(np.pad(x, (SR, m - len(x) - SR))), m / SR
    out = np.zeros((ROWS, cols), np.float32)
    for i, f in enumerate(F):
        lo, hi = max(1, int((f - 8 * SR / N) * hz)), min(int((f + 8 * SR / N) * hz), len(spec) - 1)
        d = (np.arange(lo, hi) / hz - f) * N / SR
        with np.errstate(divide="ignore", invalid="ignore"):  # спектр окна Ханна
            h = np.where(np.abs(np.abs(d) - 1) < 1e-6, 0.5, np.sinc(d) / (1 - d * d))
        size = sf.next_fast_len(max(2 * (hi - lo), int(3 * cols * m / len(x))))
        env = np.abs(sf.ifft(spec[lo:hi] * h, size)) * size
        out[i] = np.interp((SR + (np.arange(cols) + 0.5) * len(x) / cols) * size / m, np.arange(size), env)
    return out


def cuts(x, part=MAX_S):
    """Границы частей, отсчёты: ровно по part секунд, остаток не короче MIN_PART - тогда последняя граница дальше конца звука."""
    full = (len(x) - 1) // (part * SR)  # целых частей перед последней
    return [i * part * SR for i in range(full + 1)] + [max(len(x), (full * part + MIN_PART) * SR) if full else len(x)]


def encode(x, png, seconds=MAX_S):
    b, files = cuts(x, seconds), []
    a = analyze(np.pad(x, (0, b[-1] - len(x)))) * BOOST
    v = np.log1p(K * a / max(a.max(), 1e-9)) / np.log1p(K)  # максимум общий: громкость частей не прыгает
    at = [round(s / SR * COLS) for s in b]
    sheet = int(max(np.diff(at)))  # одна ширина - один масштаб на бумаге; полосы и линии кончаются вместе со звуком
    for i, (s, e) in enumerate(zip(at[:-1], at[1:])):
        part = v[::-1, s:min(e, v.shape[1])]
        w = part.shape[1]
        ink = np.where(part > 0.02, INK0 + (1 - INK0) * part, 0)
        img = Image.new("L", (sheet + 2 * SIDE, SQ + THICK + TOP), 255)
        g = ImageDraw.Draw(img)
        sound = Image.fromarray(np.round(255 * (1 - ink)).astype(np.uint8)).resize((w, AREA), Image.BILINEAR)
        for k in range(3):
            top, bottom = (k * PART - LAP if k else WHITE), ((k + 1) * PART + LAP if k < 2 else AREA - WHITE)
            img.paste(sound.crop((0, top, w, bottom)), (SIDE, A0 + top + k * SEAM))
        for y in (C1, C2):
            g.rectangle([SIDE, y - THICK / 2, SIDE + w - 1, y + THICK / 2 - 1], fill=0)
        for y in GUIDES - LINE / 2:
            g.rectangle([SIDE, y, SIDE + w - 1, y + LINE - 1], fill=0)
            for m in np.arange(STEP, w - 2 * LINE, STEP):
                a = SIDE + round(m) - LINE // 2
                g.rectangle([a, y, a + LINE - 1, y + LINE - 1], fill=255)
        for k, v1 in enumerate(GRAYS):
            g.rectangle([SIDE + k * THICK, SQ, SIDE + (k + 1) * THICK - 1, SQ + THICK - 1], fill=round(255 * (1 - v1)))
        g.text((SIDE + (len(GRAYS) + 1) * THICK, SQ + THICK // 2), f"{Path(png).stem}   {i + 1}/{len(b) - 1}   {w / COLS:.1f} с", fill=0,
               font=ImageFont.truetype("arial.ttf", 64), anchor="lm")
        f = Path(png) if len(b) == 2 else Path(png).with_stem(f"{Path(png).stem}_{i + 1}of{len(b) - 1}")
        img.save(f, dpi=(620, 620))  # 30 с = 27 см: альбомный A4
        files.append(f)
    return files


# --- чтение ---

def thick_bars(g):
    """Две толстые полосы меток -> [(левый конец, правый конец середины)] x 2, порядок концов и полос не определён."""
    dark = g < uniform_filter(g, max(g.shape) // 10) * 0.65
    lab, _ = label(dark)
    bars = []
    for i, sl in enumerate(find_objects(lab), 1):
        if np.hypot(sl[0].stop - sl[0].start, sl[1].stop - sl[1].start) < 0.12 * max(g.shape):
            continue
        y, x = np.nonzero(lab[sl] == i)
        p = np.stack([x + sl[1].start, y + sl[0].start], 1).astype(float)
        c = p.mean(0)
        d = np.linalg.svd(np.cov((p - c).T))[0][:, 0]
        s, t = (p - c) @ d, (p - c) @ np.array([-d[1], d[0]])
        s0 = s.min()
        cnt = np.bincount((s - s0).astype(int))
        thick = np.percentile(cnt, BAR[0])
        on = np.flatnonzero(cnt > thick / 2)
        a, b = on[0] + s0, on[-1] + 1 + s0
        if b - a < 8 * thick / 2 or np.percentile(cnt, 90) > BAR[1] * thick or np.percentile(cnt, 10) < 0.7 * thick:
            continue  # не ровная полоса
        ends = [c + d * e + np.array([-d[1], d[0]]) * np.median(t[np.abs(s - e) < 0.03 * (b - a)]) + 0.5 for e in (a, b)]
        bars.append((c, d, b - a, thick, ends))
    best = None
    for i, p in enumerate(bars):
        for q in bars[i + 1:]:
            sep = np.linalg.norm(p[0] - q[0])
            th, r = (p[3] + q[3]) / 2, (C2 - C1) / THICK
            if (max(p[2], q[2]) < 1.3 * min(p[2], q[2]) and max(p[3], q[3]) < 1.6 * min(p[3], q[3])
                    and abs(p[1] @ q[1]) > 0.97 and abs((q[0] - p[0]) @ p[1]) < 0.3 * p[2] and 0.7 * r < sep / th < 1.4 * r):
                if best is None or th * p[2] > best[0]:
                    best = (th * p[2], p[4], q[4])
    assert best, "метки не найдены"
    return best[1:]


def homography(src, dst):
    a = []
    for (x, y), (u, v) in zip(src, dst):
        a += [[x, y, 1, 0, 0, 0, -u * x, -u * y], [0, 0, 0, x, y, 1, -v * x, -v * y]]
    return np.append(np.linalg.solve(np.array(a, float), np.array(dst, float).ravel()), 1).reshape(3, 3)


class Pose:
    """Код на снимке: четыре конца толстых полос (без искажений) и warp: два числа, % - сдвиг точек
    от центра кадра (объектив), два, px картинки - прогиб полос вбок. Остальное показывают линии внутри кода."""

    def __init__(self, g, k, corners, warp=np.zeros(4)):
        self.g, self.k, self.corners, self.warp = g, k, np.reshape(corners, (4, 2)), warp
        self.h = homography([(0, 0), (1, 0), (0, 1), (1, 1)], self.corners)
        c = np.linalg.inv(k) @ self.h
        self.w = np.linalg.norm(c[:, 0]) / np.linalg.norm(c[:, 1]) * (C2 - C1)  # ширина кода, px картинки

    def photo(self, u, y):
        """(доля ширины кода, y картинки) -> точка снимка."""
        u, y = np.ravel(u), np.ravel(y)
        a = 2 * u - 1
        y = y + (1 - a * a) * (self.warp[2] + self.warp[3] * a)
        q = self.h @ np.stack([u, (y - C1) / (C2 - C1), np.ones(len(u))])
        c = self.k[:2, 2:]
        q = q[:2] / q[2] - c
        r = (q * q).sum(0) / (c * c).sum()
        return c + q * (1 + self.warp[:2] / 100 @ np.stack([r, r * r]))

    def sample(self, x, y):
        q = self.photo(x / self.w, y)
        return map_coordinates(self.g, [q[1] - 0.5, q[0] - 0.5], order=1, mode="nearest").reshape(np.shape(x))

    def mean(self, x0, x1, y0, y1):
        return self.sample(*np.meshgrid(np.linspace(x0, x1, 9), np.linspace(y0, y1, 9))).mean()


def traces(pose, n=48):
    """Где на снимке на самом деле лежат толстые полосы и их концы: (u, y, точка снимка, направление замера, вес)."""
    u, out = (np.arange(n) + 0.5) / n, []
    h = THICK
    for y in (C1, C2):
        dy = np.linspace(-h / 2 - 10, h / 2 + 10, 61)
        s = np.mean([pose.sample(*np.meshgrid((u + d / n) * pose.w, y + dy)) for d in np.linspace(-0.4, 0.4, 5)], 0)
        hi, lo = s.max(0), s.min(0)
        d = np.maximum(hi * 0.6 + lo * 0.4 - s, 0)
        off = (d * dy[:, None]).sum(0) / np.maximum(d.sum(0), 1e-6)
        out.append((u, u * 0 + y, pose.photo(u, y + off), pose.photo(u, u * 0 + y + 5) - pose.photo(u, u * 0 + y - 5), hi - lo))
        for end, sign in ((0, 1), (1, -1)):  # от белого внутрь полосы
            dx = np.linspace(-30, 30, 121)
            s = pose.sample(*np.meshgrid(end * pose.w + sign * dx, np.linspace(y - 0.2 * h, y + 0.2 * h, 5))).mean(0)
            t = (s.max() + s.min()) / 2
            i = int(np.argmax(s < t))
            e = end + sign * ((i - (t - s[i]) / (s[i - 1] - s[i])) * 0.5 - 30) / pose.w if i else end
            y1, step = np.array([y]), 5 / pose.w
            out.append((np.array([end]), y1, pose.photo(e, y1), pose.photo(end + step, y1) - pose.photo(end - step, y1), np.ptp(s, keepdims=True)))
    u, y, p, d, c = (np.concatenate(q, -1) for q in zip(*out))
    return u, y, p, d / np.linalg.norm(d, axis=0), c > 0.4 * np.median(c)  # закрытое и вышедшее за кадр не в счёт


# Насколько неохотно меняется warp: иначе погрешность замера разводит верх и низ по времени (слышно как лязг).
STIFF = np.full(4, 0.3)
SCALES = np.append(1, np.linspace(0.9, 1.1, 401))  # во сколько раз может ошибиться ширина из пропорций


def straighten(pose):
    """Подбор Pose так, чтобы обе полосы и их концы встали на свои места."""
    for _ in range(3):
        u, y, p, d, ok = traces(pose)
        make = lambda q: Pose(pose.g, pose.k, q[:8], q[8:])
        miss = lambda q: np.append(((make(q).photo(u, y) - p) * d).sum(0) * ok, STIFF * q[8:])
        pose = make(least_squares(miss, np.append(pose.corners, pose.warp), loss="soft_l1", f_scale=1.5).x)
    return pose


def blend(m, off, x, sigma):
    """Сдвиги off, измеренные в местах m, -> сдвиги в x: среднее ближайших."""
    g = np.exp(-0.5 * ((np.asarray(x, float) - m[:, None]) / sigma) ** 2)
    return (g * off[:, None]).sum(0) / np.maximum(g.sum(0), 1e-300)


def guides(rows, dark, w, x):
    """Линии внутри кода -> (сдвиги по времени, сдвиги по высоте: 4 линии x столбцы, px картинки; настоящая ширина кода).
    rows(y) - яркость строк снимка, dark(яркость, y) - темнота 0..1, x - столбцы от 0 до w."""
    col = w / len(x)
    dy = np.arange(-24, 25)
    up, light = [], []
    for y in GUIDES:
        s = dark(rows(y + dy), y + dy)
        # линия чёрная по всей длине, звук рядом - нет
        k = gaussian_filter1d(uniform_filter1d(s, LINE + 1, axis=0), STEP / col, axis=1, mode="nearest")[8:-8].argmax(0) - 16
        d = np.maximum(s - 0.5, 0) * (np.abs(dy[:, None] - k) <= LINE / 2 + WHITE)
        a, b = (gaussian_filter1d(v, max(len(x) / 100, LINE / col), mode="nearest") for v in ((d * dy[:, None]).sum(0), d.sum(0)))
        up.append(np.where(b > 1e-3, a / np.maximum(b, 1e-3), k))
        light.append(1 - dark(rows(y + up[-1] + np.arange(-3, 4)[:, None]), y + np.arange(-3, 4)).mean(0))
    up, light = np.array(up), np.array(light)
    # ширина из пропорций неточна: берём ту, при которой разрывы встают через STEP
    comb = gaussian_filter1d(light.mean(0), 12 / col, mode="nearest")
    marks = lambda width: np.arange(STEP, width - 2 * LINE, STEP)
    fit = [np.interp(marks(w * r) / r, x, comb).mean() if w * r > STEP + 2 * LINE else 0 for r in SCALES]
    r = SCALES[int(np.argmax(fit))] if max(fit) > 0 else 1
    m, side, width = marks(w * r), [], w * r
    x = x * r
    for t in light:
        near = np.abs(x - m[:, None]) < STEP / 3
        d = np.maximum(t - 0.5 * (t * near).max(1, initial=0)[:, None], 0) * near
        ok = (t * near).max(1, initial=0) > 0.3
        off = (d * (x - m[:, None])).sum(1) / np.maximum(d.sum(1), 1e-6)
        side.append((m[ok], off[ok]))
    at = lambda x: np.array([blend(m, off, x, STEP) for m, off in side])  # сдвиг по времени
    end = width - at(np.array([width])).mean()
    new = (np.arange(len(x)) + 0.5) * end / len(x)
    shift = at(new)
    return shift, np.array([np.interp(new + a, x, b) for a, b in zip(shift, up)]), width, end


def focal(img):
    """Фокусное расстояние, px: нужно, чтобы по четырём углам узнать пропорции кода (длительность)."""
    f35 = img.getexif().get_ifd(0x8769).get(0xA405) or 26  # EXIF FocalLengthIn35mmFilm; 26 мм - обычная камера телефона
    return float(f35) / 43.27 * np.hypot(*img.size)


def read_code(path, printer="inkjet"):
    """Фото -> (ROWS x столбцы 0..1, секунды, сведения)."""
    img = Image.open(path)
    f = focal(img)
    g = np.asarray(ImageOps.exif_transpose(img).convert("L"), np.float32)
    k = np.array([[f, 0, g.shape[1] / 2], [0, f, g.shape[0] / 2], [0, 0, 1]])
    one, two = thick_bars(g)
    poses = []
    for t, b in ((one, two), (two, one)):  # какая полоса верхняя
        down = np.mean(b, 0) - np.mean(t, 0)
        right = np.array([down[1], -down[0]])
        corners = [p for e in (t, b) for p in sorted(e, key=lambda p: p @ right)]
        pose = Pose(g, k, corners)
        paper, ink = pose.mean(0, THICK, END + 25, SQ - 25), pose.mean(0.3 * pose.w, 0.7 * pose.w, C2 - 20, C2 + 20)
        square = (paper - pose.mean(20, THICK - 20, SQ + 20, SQ + THICK - 20)) / (paper - ink)
        poses.append((square > 0.5, down[1], pose))
    marked, _, pose = max(poses, key=lambda p: p[:2])  # без квадрата - верх там, где он на снимке
    pose = straighten(pose)
    w, sample = pose.w, pose.sample
    px = max(np.linalg.norm(one[0] - one[1]), np.linalg.norm(two[0] - two[1]))
    assert w <= 1.3 * MAX_S * COLS, "длиннее листа: это не код"
    cols = int(min(px, w))
    x = (np.arange(cols) + 0.5) * w / cols
    # изгиб листа: насколько середины толстых полос ушли от прямой, по столбцам
    dy = np.linspace(-THICK / 2 - 10, THICK / 2 + 10, 41)
    bend = []
    for c in (C1, C2):
        s = sample(*np.meshgrid(x, c + dy))
        s = np.maximum(s.max(0) * 0.6 + s.min(0) * 0.4 - s, 0)
        bend.append(gaussian_filter1d((s * dy[:, None]).sum(0) / np.maximum(s.sum(0), 1e-6), cols / 100, mode="nearest"))

    def rows(y, x=x):
        y = np.asarray(y, float).reshape(len(y), -1)
        return sample(*np.broadcast_arrays(x, y + bend[0] + (bend[1] - bend[0]) * (y - C1) / (C2 - C1)))

    level = lambda y0, y1: gaussian_filter1d(rows(np.linspace(y0, y1, 9)).mean(0), cols / 60, mode="nearest")
    paper = level(TOP - 45, TOP - 20), level(END + 20, SQ - 20)
    ink = level(C1 - 25, C1 + 25), level(C2 - 25, C2 + 25)

    def dark(s, y):  # свет неровный: уровни между верхом и низом
        u = (np.asarray(y, float)[:, None] - C1) / (C2 - C1)
        p, q = paper[0] * (1 - u) + paper[1] * u, ink[0] * (1 - u) + ink[1] * u
        return (p - s) / np.maximum(p - q, 1)

    side, up, pose.w, w = guides(rows, dark, w, x)
    x = (np.arange(cols) + 0.5) * w / cols
    sub = max(1, int(np.ceil(px / w * AREA / ROWS)))  # пикселей снимка на строку
    y = (np.arange(ROWS * sub) + 0.5) * AREA / (ROWS * sub)
    y += A0 + y // PART * SEAM
    near = np.array([np.prod([(y - b) / (a - b) for b in GUIDES if b != a], 0) for a in GUIDES]).T  # между линиями - кубическая кривая
    seen = dark(rows(y[:, None] + near @ up, x + near @ side), y).reshape(ROWS, sub, cols).mean(1)
    v = (np.interp(seen, SEEN[printer], np.linspace(0, 1, 9)) - INK0 - 0.04) / (1 - INK0 - 0.04)
    v[:4] = v[-4:] = 0  # белое у меток и его размытый край
    info = dict(sec=round(float(w / COLS), 2), px=round(px), square=bool(marked), side=round(float(np.ptp(side)), 1), up=round(float(np.ptp(up)), 1), contrast=round(float(np.mean(paper) - np.mean(ink))))
    return np.clip(v, 0, 1)[::-1], w / COLS, info


def synth(v, seconds, iters=10):
    """Строки кода -> звук: фазы ведутся по пикам спектра, затем уточняются (быстрый Гриффин-Лим)."""
    a = (np.expm1(v * np.log1p(K)) / K / BOOST).astype(np.float32)
    size, hop, win = round(seconds * SR), N // 8, np.hanning(N).astype(np.float32)
    frames = size // hop + 1
    t = np.clip(np.arange(frames) * hop * a.shape[1] / size - 0.5, 0, a.shape[1] - 1.001)
    i = t.astype(int)
    a = a[:, i] * (1 - (t - i)) + a[:, i + 1] * (t - i)
    r = 75 * np.log2(np.maximum(np.arange(N // 2 + 1), 0.5) * SR / N / LOW)
    ok = (r >= 0) & (r <= ROWS - 1)
    j = np.minimum(r[ok].astype(int), ROWS - 2)
    u = (r[ok] - j)[:, None]
    m = np.zeros((frames, N // 2 + 1), np.float32)
    m[:, ok] = (a[j] * (1 - u) + a[j + 1] * u).T
    bins, ph, phases = np.arange(m.shape[1]), np.random.default_rng(1).random(m.shape[1]) * 2 * np.pi, np.zeros(m.shape)
    for s, c in enumerate(m):
        p = np.flatnonzero((c[1:-1] > c[:-2]) & (c[1:-1] >= c[2:])) + 1
        if len(p):
            off = 0.5 * (c[p - 1] - c[p + 1]) / (c[p - 1] - 2 * c[p] + c[p + 1] - 1e-12)
            near = np.searchsorted((p[1:] + p[:-1]) / 2, bins)
            ph = ((ph[p] + 2 * np.pi * hop * (p + off) / N)[near] + np.pi * (bins - p[near])) % (2 * np.pi)
        phases[s] = ph
    ww = (win * win).reshape(8, hop)

    def istft(z):
        fr, o, d = (sf.irfft(z, N, axis=1) * win).reshape(frames, 8, hop), *np.zeros((2, frames + 8, hop), np.float32)
        for b in range(8):
            o[b:b + frames] += fr[:, b]
            d[b:b + frames] += ww[b]
        return (o / np.maximum(d, 1e-3)).ravel()[N // 2:N // 2 + size]

    z, last = m * np.exp(1j * phases).astype(np.complex64), 0
    for _ in range(iters):
        y = np.pad(istft(z), (N // 2, N))
        y = sf.rfft(np.lib.stride_tricks.sliding_window_view(y, N)[::hop][:frames] * win, axis=1)
        e, last = y + 0.99 * (y - last), y
        z = m * e / np.maximum(np.abs(e), 1e-9)
    y, edge = istft(z), SR * 3 // 1000  # спад по краям, 3 мс: иначе части, разрезанные посреди звука, щёлкают на стыке
    k = (np.arange(size) + 0.5) / edge
    return y * np.minimum(1, np.minimum(k, k[::-1]))


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("cmd", choices=["encode", "read"])
    ap.add_argument("src")
    ap.add_argument("out")
    ap.add_argument("--printer", choices=SEEN, default="inkjet")
    a = ap.parse_args()
    if a.cmd == "encode":
        print(*encode(read_wav(a.src), a.out), sep="\n")
    else:
        v, seconds, info = read_code(a.src, a.printer)
        write_wav(a.out, synth(v, seconds))
        print(a.out, info)


if __name__ == "__main__":
    main()
