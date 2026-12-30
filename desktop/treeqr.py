"""The pairing code as a little autumn tree: leaves grow only above the dark squares of the QR code, so when the camera
swings overhead they line up into the code. Nothing here is needed for pairing; the end state is a plain, crisp QR code.

How it is drawn: the tree is a stack of flat, horizontal pictures ("slices"). Seen at an angle each slice is shifted up a
little more than the one below, seen from above they all lie on top of each other. Android has the same in TreeQrView.kt.
"""
import functools
import math
import random
import sys
import time

from PySide6.QtCore import QPointF, QRectF, Qt, QTimer
from PySide6.QtGui import QColor, QImage, QPainter, QPixmap, QPolygonF, QTransform
from PySide6.QtWidgets import QStyle, QWidget

CARD = "#fdf8f0"                                                       # light on purpose, also in the dark theme: scanners need it
LEAVES = ("#f08a3c", "#f59d4a", "#f7ae52", "#e8743b", "#f9c25c")        # the tree
GRASS = ("#c9a02e", "#b8942a", "#d6b044", "#a39a35")
CODE_LEAF = ("#a83c10", "#b54a12", "#96330f", "#a85a10")                # the code: dark enough for every scanner
CODE_GRASS = ("#7a6414", "#6b6a1c", "#86600f", "#5f6b22")
STONE, STONE_DARK, SIDE_L, SIDE_R = "#ddd8ce", "#c6c0b6", "#aca59b", "#958e85"
BARK = ("#5b3a29", "#6d4733", "#4a2e20")
PX = 4                 # picture points per QR square in a slice
SLICES = 44
QUIET = 4              # empty border around the code, in squares
YAW, PITCH = math.radians(45), math.radians(33)
GROW, HOLD, SWING = 0.7, 0.8, 0.95      # s


@functools.lru_cache(maxsize=2000)
def tint(name, darker):
    return QColor(name).darker(darker)


def smooth(t):
    t = min(1.0, max(0.0, t))
    return t * t * (3 - 2 * t)


class Tree:
    """The pictures, made once per code. The same code always grows the same tree."""

    def __init__(self, rows, seed):
        rnd = random.Random(seed)
        self.n = n = len(rows)
        self.height = 1.22 * n                                         # in squares
        size, mid = n * PX, (n - 1) / 2
        self.floor = QImage(size, size, QImage.Format.Format_ARGB32_Premultiplied)
        self.floor.fill(QColor(STONE))
        self.slices = []
        for _ in range(SLICES):
            im = QImage(size, size, QImage.Format.Format_ARGB32_Premultiplied)
            im.fill(Qt.GlobalColor.transparent)
            self.slices.append(im)
        self.wood = [QImage(im) for im in self.slices]
        self.code = {}                                                 # (x, y) -> colour in the finished code

        # the crown: overlapping balls of leaves, in squares from the centre / height 0..1
        balls = [(0, 0, .60, .26), (0, 0, .80, .17), (0, 0, .91, .09)]
        for i in range(7):
            a = i * math.tau / 7 + rnd.uniform(-.25, .25)
            d = rnd.uniform(.24, .29)
            balls.append((d * math.cos(a), d * math.sin(a), rnd.uniform(.40, .53), rnd.uniform(.135, .175)))
        for i in range(5):
            a = i * math.tau / 5 + rnd.uniform(-.3, .3)
            balls.append((.16 * math.cos(a), .16 * math.sin(a), rnd.uniform(.64, .75), rnd.uniform(.12, .16)))

        paint = [QPainter(im) for im in self.slices]
        floor = QPainter(self.floor)
        for y, row in enumerate(rows):
            for x, dark in enumerate(row):
                if not dark:
                    continue
                floor.fillRect(x * PX, y * PX, PX, PX, QColor(STONE_DARK))
                u, v, column = (x - mid) / n, (y - mid) / n, {}        # slice -> how deep inside the crown, 0..1
                for a, b, c, r in balls:
                    flat = (u - a) ** 2 + (v - b) ** 2
                    if flat < r * r:
                        half = math.sqrt(r * r - flat)
                        for k in range(max(0, math.ceil((c - half) * SLICES - .5)), min(SLICES, int((c + half) * SLICES + .5))):
                            deep = 1 - math.sqrt(flat + ((k + .5) / SLICES - c) ** 2) / r
                            column[k] = max(deep, column.get(k, 0))
                for k, deep in column.items():
                    if rnd.random() < (.85 if deep < .4 else .4):      # the inside is hidden anyway
                        w, l = rnd.choice(((4, 3), (3, 4), (3, 3), (4, 2), (2, 4)))
                        shade = int(126 - 26 * k / SLICES - 12 * rnd.random() + 14 * deep)
                        paint[k].fillRect(x * PX + rnd.randint(0, PX - w), y * PX + rnd.randint(0, PX - l), w, l,
                                          tint(rnd.choice(LEAVES), shade))
                leafy = bool(column)
                if not leafy:
                    paint[0].fillRect(x * PX, y * PX, PX, PX, tint(rnd.choice(GRASS), 122))
                    for _ in range(4):                                 # blades of grass
                        gx, gy, c = x * PX + rnd.randrange(PX), y * PX + rnd.randrange(PX), rnd.choice(GRASS)
                        for k in range(rnd.randint(1, 3)):
                            paint[k].fillRect(gx, gy, 1, 1, tint(c, 112 - 6 * k))
                self.code[x, y] = QColor(rnd.choice(CODE_LEAF if leafy else CODE_GRASS))
        for p in paint:
            p.end()
        for _ in range(26):                                            # fallen leaves
            a, d = rnd.uniform(0, math.tau), rnd.uniform(.05, .4) * size
            floor.fillRect(int(size / 2 + d * math.cos(a)), int(size / 2 + d * math.sin(a)), 3, 2, QColor(rnd.choice(LEAVES)))
        floor.end()
        self.flat = QImage(n + 2, n + 2, QImage.Format.Format_ARGB32_Premultiplied)      # the code, one point per square
        self.flat.fill(QColor(CARD))
        for (x, y), colour in self.code.items():
            self.flat.setPixelColor(x + 1, y + 1, colour)

        # trunk and branches: they stand above light squares too, so they fade out on the way to the code
        boughs = [(a, b, c) for a, b, c, r in balls[3:]]
        for k, im in enumerate(self.wood):
            h, p = (k + .5) / SLICES, QPainter(im)
            p.setPen(Qt.PenStyle.NoPen)
            spots = [(0, 0, .034 - .024 * h + .02 * max(0, .08 - h) / .08)] if h < .5 else []
            for a, b, c in boughs:
                start = c - .24
                if start < h < c:
                    t = (h - start) / (c - start)
                    spots.append((a * t, b * t, .013 - .007 * t))
            for a, b, r in spots:
                r = max(1.0, r * size)
                cx, cy = size / 2 + a * size, size / 2 + b * size
                p.setBrush(QColor(BARK[0]))
                p.drawEllipse(QPointF(cx, cy), r, r)
                p.setBrush(QColor(BARK[1]))
                p.drawEllipse(QPointF(cx + r * .35, cy - r * .35), r * .6, r * .6)
            p.end()


class TreeQr(QWidget):
    """Shows a code: the tree grows, then turns into the QR code by itself. A click goes back and forth."""

    def __init__(self, side=306, animate=None):
        super().__init__()
        if animate is None:                                            # Windows: Settings > Accessibility > Animation effects
            animate = sys.platform != "win32" or self.style().styleHint(QStyle.StyleHint.SH_Widget_Animation_Duration) > 0
        self.setFixedSize(side, side)
        self.setCursor(Qt.CursorShape.PointingHandCursor)
        self.animate, self.tree, self.still = animate, None, None
        self.view, self.grown = 1.0, 1.0                               # view: 0 = tree, 1 = code
        self.goal, self.turned = 1, 0.0
        self.timer = QTimer(self, interval=16, timeout=self._tick)

    def show_code(self, rows, seed):
        """rows: the QR code without a border, True = dark."""
        self.tree, self.still = Tree(rows, seed), None
        self.setAccessibleName("QR code for pairing")
        self.setToolTip("Click: tree or code")
        if self.animate:
            self.view, self.grown, self.goal, self.turned = 0.0, 0.0, 1, time.monotonic() + GROW + HOLD
            self.born = time.monotonic()
            self.timer.start()
        else:
            self.view, self.grown, self.goal = 1.0, 1.0, 1
        self.update()

    def clear(self):
        self.tree = None
        self.timer.stop()
        self.update()

    def mousePressEvent(self, e):
        if self.tree and e.button() == Qt.MouseButton.LeftButton:
            self.flip()

    def flip(self):
        self.goal = 1 - self.goal
        if not self.animate:
            self.view = float(self.goal)
            return self.update()
        now = time.monotonic()
        self.grown, self.born = 1.0, now - GROW
        done = self.view if self.goal else 1 - self.view               # turning back halfway starts from there
        self.turned = now - self._time_of(done) * SWING
        self.timer.start()

    @staticmethod
    def _time_of(v):
        lo, hi = 0.0, 1.0
        for _ in range(20):
            m = (lo + hi) / 2
            lo, hi = (m, hi) if smooth(m) < v else (lo, m)
        return lo

    def hideEvent(self, e):
        self.timer.stop()
        super().hideEvent(e)

    def showEvent(self, e):
        if self.tree and self.animate:
            self.timer.start()
        super().showEvent(e)

    def _tick(self):
        now = time.monotonic()
        self.grown = smooth((now - self.born) / GROW)
        t = smooth((now - self.turned) / SWING)
        self.view = t if self.goal else 1 - t
        if self.view == 1 and self.goal:
            self.timer.stop()                                          # the code stands still
        self.timer.setInterval(33 if self.view == 0 and self.grown == 1 else 16)
        self.update()

    # ---- drawing
    def paintEvent(self, _):
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        if not self.tree:
            return
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(QColor(CARD))
        p.drawRoundedRect(self.rect(), 12, 12)
        if self.view < 1:
            if self.view == 0 and self.grown == 1:                     # the tree at rest is drawn once, only leaves move
                if not self.still:
                    r = self.devicePixelRatioF()
                    self.still = QPixmap(self.size() * r)
                    self.still.setDevicePixelRatio(r)
                    self.still.fill(Qt.GlobalColor.transparent)
                    q = QPainter(self.still)
                    q.setRenderHint(QPainter.RenderHint.Antialiasing)
                    self._scene(q, 0.0, 1.0)
                    q.end()
                p.drawPixmap(0, 0, self.still)
                self._falling(p)
            else:
                self._scene(p, self.view, self.grown)
        else:
            self._code(p)

    def camera(self, v):
        """squares -> widget: (yaw, pitch, scale, y of the ground's centre)"""
        n, side = self.tree.n, self.width()
        yaw, pitch = YAW * (1 - v), PITCH + (math.pi / 2 - PITCH) * v
        flat = math.floor(side * self.devicePixelRatioF() / (n + 2 * QUIET)) / self.devicePixelRatioF()
        tall = side * .94 / max(n * math.sqrt(2), n * math.sqrt(2) * math.sin(PITCH) + self.tree.height * math.cos(PITCH) * .78)
        ground = side * .985 - n / math.sqrt(2) * math.sin(PITCH) * tall - tall
        near = 1 - .1 * math.sin(math.pi * v)                          # a step back in between: the corners stay inside
        return yaw, pitch, (tall + (flat - tall) * v) * near, ground + (side / 2 - ground) * v

    def _scene(self, p, v, grown):
        tree, (yaw, pitch, s, gy) = self.tree, self.camera(v)
        n, cx, c, d, squash, lift = tree.n, self.width() / 2, math.cos(yaw), math.sin(yaw), math.sin(pitch), math.cos(pitch)

        def at(x, y, z=0.0):
            return QPointF(cx + (x * c - y * d) * s, gy + (x * d + y * c) * squash * s - z * lift * s)
        p.setPen(Qt.PenStyle.NoPen)
        # the slab's two visible sides
        a, z = n / 2, -n * .035
        for ends, colour in ((((-a, a), (a, a)), SIDE_L), (((a, a), (a, -a)), SIDE_R)):
            (x1, y1), (x2, y2) = ends
            p.setBrush(QColor(colour))
            p.drawPolygon(QPolygonF([at(x1, y1), at(x2, y2), at(x2, y2, z), at(x1, y1, z)]))
        base, k = p.transform(), s / PX
        step = tree.height / SLICES * grown * (1 - smooth((v - .4) / .5))      # it sinks while nobody can see it: from above

        def put(im, z, a=a, k=k):
            o = at(-a, -a, z)
            p.setTransform(QTransform(c * k, d * squash * k, -d * k, c * squash * k, o.x(), o.y()) * base)
            p.drawImage(0, 0, im)
        put(tree.floor, 0)
        wood = 1 - smooth(v / .7)
        for i in range(SLICES):
            if wood > 0:
                p.setOpacity(wood)
                put(tree.wood[i], i * step)
                p.setOpacity(1)
            put(tree.slices[i], i * step)
        over = smooth((v - .55) / .4)
        if over > 0:
            p.setOpacity(over)
            put(tree.flat, 0, a + 1, s)
            p.setOpacity(1)
        p.setTransform(base)

    def _code(self, p):
        """The plain code on whole screen points, as sharp as it gets."""
        n, r = self.tree.n, self.devicePixelRatioF()
        m = math.floor(self.width() * r / (n + 2 * QUIET))
        o = round((self.width() * r - n * m) / 2)
        p.setRenderHint(QPainter.RenderHint.Antialiasing, False)
        q = m / r
        p.fillRect(QRectF(o / r - q, o / r - q, (n + 2) * q, (n + 2) * q), QColor(CARD))
        for (x, y), colour in self.tree.code.items():
            p.fillRect(QRectF((o + x * m) / r, (o + y * m) / r, q, q), colour)

    def _falling(self, p):
        n, (yaw, pitch, s, gy), now = self.tree.n, self.camera(0), time.monotonic()
        for i in range(7):
            t = (now / (4.5 + i * .37) + i * .391) % 1
            turn = int(now / (4.5 + i * .37) + i * .391) * 7 + i
            x = self.width() / 2 + (((turn * 47) % 100) / 100 - .5) * n * .7 * s + math.sin(t * 9 + i) * 5
            y = gy - (1 - t) * self.tree.height * .5 * math.cos(pitch) * s + ((turn * 31) % 20 - 10) / 100 * n * s
            colour = QColor(LEAVES[i % len(LEAVES)])
            colour.setAlphaF(min(1, t * 6, (1 - t) * 6))
            p.save()
            p.translate(x, y)
            p.rotate(math.sin(t * 11 + i) * 60)
            p.fillRect(QRectF(-2.4, -1.5, 4.8, 3), colour)
            p.restore()
