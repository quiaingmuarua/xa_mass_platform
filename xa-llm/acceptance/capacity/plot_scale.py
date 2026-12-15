"""Render the scale report off line. Use only aggregate values, never a private trace."""

import math
import json
from pathlib import Path
import sys
from xml.sax.saxutils import escape

BLUE, TEAL, GOLD, PURPLE = "#185FC2", "#007766", "#BC541A", "#7750AA"
INK, FAINT = "#172E46", "#4C6176"


class Chart:
    def __init__(self, height, title, subtitle):
        self.svg = [
            f'<svg xmlns="http://www.w3.org/2000/svg" width="1100" height="{height}" viewBox="0 0 1100 {height}" role="img">',
            f'<title>{escape(title)}</title><rect width="100%" height="100%" fill="#f8fafc"/>',
            '<g font-family="Segoe UI, Arial, sans-serif" fill="#172E46">',
        ]
        self.text(36, 35, "XA LLM    /    SHORT-STREAM-V1", 13, TEAL, bold=True)
        self.text(36, 75, title, 29, bold=True)
        self.text(36, 104, subtitle, 16, FAINT)

    def text(self, x, y, label, size=14, color=INK, anchor="start", bold=False):
        self.svg.append(
            f'<text x="{x:.1f}" y="{y:.1f}" font-size="{size}" fill="{color}" '
            f'text-anchor="{anchor}" font-weight="{600 if bold else 400}">{escape(str(label))}</text>'
        )

    def line(self, x, y, x1, y1, color="#dce5ee", width=1):
        self.svg.append(
            f'<line x1="{x:.1f}" y1="{y:.1f}" x2="{x1:.1f}" y2="{y1:.1f}" '
            f'stroke="{color}" stroke-width="{width}"/>'
        )

    def dot(self, x, y, color, label):
        self.svg.append(
            f'<circle cx="{x:.1f}" cy="{y:.1f}" r="5.5" fill="{color}" '
            f'stroke="white" stroke-width="1.3"><title>{escape(label)}</title></circle>'
        )

    def save(self, path):
        path.write_text("\n".join(self.svg + ["</g></svg>"]) + "\n", encoding="utf-8")


def nice(value):
    power = 10 ** math.floor(math.log10(max(0.001, value)))
    return math.ceil(value / power * 2) * power / 2


def panel(chart, top, height, label, ymax):
    chart.text(36, top - 13, label, 16, bold=True)
    for step in range(5):
        y = top + height * (1 - step / 4)
        chart.line(96, y, 1050, y)
        chart.text(83, y + 5, f"{ymax*step/4:g}", 13, FAINT, "end")
    return lambda v: top + height * (1 - v / ymax)


def trends(path, rows, supply):
    ids = ["A4", *(f"B{i}" for i in range(1, 11))] if supply else [f"A{i}" for i in range(5)]
    fields = (
        [("verifiedQps", "Verified completions / second", 260)]
        if supply
        else [
            ("verifiedQps", "Verified completions / second", 180),
            ("rejectRate", "Rejected offers (%)", 135),
            ("p99Ms", "p99 of successful calls (ms)", 155),
        ]
    )
    chart = Chart(
        602 if supply else 888,
        "Worker supply and inventory" if supply else "Admission and successful execution",
        (
            "512 sessions. Dots in orange show the 1,000-item dispatch batch control."
            if supply
            else "64 Workers, 32 candidates. A0 uses 200 HTTP threads. A1–A4 use 640."
        ),
    )
    x = lambda idx: 124 + 898 * idx / (len(ids) - 1)
    series = [1000, 2000] if supply else [500, 1000]
    for j, (rate, color) in enumerate(zip(series, (BLUE, TEAL))):
        chart.line(36 + j * 220, 136, 66 + j * 220, 136, color, 3)
        chart.text(76 + j * 220, 141, f"{rate:,} offers/s", 15, color, bold=True)
    top = 190
    for field, label, height in fields:

        def value(key):
            row = rows.get(key)
            if not row or row[field] is None:
                return None
            return row[field] * (100 if field == "rejectRate" else 1)

        vals = [value((point, rate)) for point in ids + (["C1", "C3"] if supply else []) for rate in series]
        limit = 100 if field == "rejectRate" else nice(max([v for v in vals if v is not None] + [1]) * 1.08)
        y = panel(chart, top, height, label, limit)
        for rate, color in zip(series, (BLUE, TEAL)):
            prev = None
            for i, point in enumerate(ids):
                v = value((point, rate))
                if v is None:
                    prev = None
                    continue
                if prev:
                    chart.line(*prev, x(i), y(v), color, 2.5)
                chart.dot(x(i), y(v), color, f"{point} @ {rate}: {v:.2f}")
                prev = x(i), y(v)
                if supply and point in ("B5", "B10"):
                    alt = "C1" if point == "B5" else "C3"
                    a = value((alt, rate))
                    if a is not None:
                        chart.line(x(i), y(v), x(i) + 12, y(a), GOLD, 1.6)
                        chart.dot(x(i) + 12, y(a), GOLD, f"{alt} @ {rate}: {a:.2f}")
        top += height + 59
    for i, point in enumerate(ids):
        s = next((r["settings"] for (p, _), r in rows.items() if p == point), None)
        chart.text(x(i), top - 34, "B0" if supply and i == 0 else point, 14, INK, "middle", True)
        if not s:
            continue
        if supply:
            for n, k in enumerate(("workers", "hosts", "candidates")):
                chart.text(x(i), top - 10 + n * 20, s[k], 14, FAINT, "middle")
        else:
            chart.text(x(i), top - 12, f"{s['sessions']} sessions", 14, FAINT, "middle")
    if supply:
        for n, k in enumerate(("Workers", "Hosts", "Inventory")):
            chart.text(20, top - 10 + n * 20, k, 13, FAINT)
    chart.text(
        36,
        582 if supply else 864,
        "Local source scan • one window per point • invalid measurements omitted",
        13,
        FAINT,
    )
    chart.save(path / ("supply.svg" if supply else "admission.svg"))


def efficiency(path, groups):
    chart = Chart(
        760,
        "Cost of verified execution",
        "Three-window confirmation • horizontal axes show verified completions per second.",
    )
    rows = [r for r in groups if r["phase"] == "confirmation" and r["verifiedQps"] is not None]
    palette = dict(zip(sorted({r["point"] for r in rows}), (BLUE, TEAL, GOLD, PURPLE, "#B2265F")))
    for i, (name, color) in enumerate(palette.items()):
        chart.dot(44 + 140 * i, 135, color, name)
        chart.text(58 + 140 * i, 140, name, 15, color, bold=True)
    xmax = nice(max([r["verifiedQps"] for r in rows] + [1]) * 1.03)
    x = lambda value: 96 + 954 * value / xmax
    for j, (field, title) in enumerate(
        (("cpuMs", "Runtime and Host CPU ms / success"), ("redisPerSuccess", "Redis commands / success"))
    ):
        top = 190 + 275 * j
        y = panel(chart, top, 190, title, nice(max([r[field] or 0 for r in rows] + [1]) * 1.1))
        for i in range(6):
            chart.text(x(xmax * i / 5), top + 212, f"{xmax*i/5:g}", 13, FAINT, "middle")
        for name, color in palette.items():
            prev = None
            for row in sorted(
                (r for r in rows if r["point"] == name and r[field] is not None), key=lambda r: r["target"]
            ):
                px, py = x(row["verifiedQps"]), y(row[field])
                if prev:
                    chart.line(*prev, px, py, color, 1.8)
                chart.dot(
                    px, py, color, f"{name} @ {row['target']}: {row['verifiedQps']:.2f}/s, {row[field]:.2f}"
                )
                prev = px, py
    chart.text(
        36,
        727,
        "Follow each series in offered-load order (500 → 1,000 → 1,500 → 2,000/s). Costs include failed work.",
        15,
        FAINT,
    )
    chart.save(path / "efficiency.svg")


def render(path):
    groups = json.loads((path / "summary.json").read_text())["groups"]
    rows = {(r["point"], r["target"]): r for r in groups if r["phase"] == "scan"}
    if any(p.startswith("A") for p, _ in rows):
        trends(path, rows, False)
    if any(p.startswith("B") for p, _ in rows):
        trends(path, rows, True)
    if any(r["phase"] == "confirmation" for r in groups):
        efficiency(path, groups)


if __name__ == "__main__":
    render(Path(sys.argv[1]))
