#!/usr/bin/env python3
"""
Generate an HLG -> display preview 3D LUT from a Dolby Vision target-display cfg
(the dolby_vision.cfg found on the device, e.g. /vendor/persist/display/dolby_vision.cfg).

This is an APPROXIMATION of Dolby Vision display management, not Dolby DM itself:
  1. Input  : HLG BT.2020 R'G'B', full range (what the preview shader feeds the LUT)
  2. Luma   : BT.2100 HLG reference EOTF for a display with Lw = Tmax, Lb = Tmin
              (system gamma 1.2 + 0.42*log10(Lw/1000), display-light black offset Lb, as in BT.2100-0/-1)
  3. Gamut  : colours outside the target panel's primaries (TPrimaries) are pulled in with
              the ACES reference gamut compression (smooth distance compression, hue kept)
  4. Output : PQ (SMPTE ST 2084) BT.2020 R'G'B'  -> render into an EGL_GL_COLORSPACE_BT2020_PQ_EXT
              surface; the platform maps that to the panel.

Pure Python, no dependencies.

  adb pull /vendor/persist/display/dolby_vision.cfg      # per-panel TPrimaries (vendor/etc copy has BT.2020 placeholders)
  python gen_dv_preview_cube.py <dolby_vision.cfg> <out.cube> [--size 33] [--threshold 0.90] [--no-gamut]

With --no-gamut and /vendor/etc/dolby_vision.cfg the output reproduces the device's own
/vendor/etc/dolby_vision_preview_lut.cube to 1e-8.
"""
import argparse
import math
import re

# ---------------------------------------------------------------- transfer functions
_M1, _M2 = 2610 / 16384, 2523 / 4096 * 128
_C1, _C2, _C3 = 3424 / 4096, 2413 / 4096 * 32, 2392 / 4096 * 32


def pq_oetf(nits):
    y = max(nits, 0.0) / 10000.0
    p = y ** _M1
    return ((_C1 + _C2 * p) / (1 + _C3 * p)) ** _M2


_HA, _HB, _HC = 0.17883277, 0.28466892, 0.55991073


def hlg_inv_oetf(e):
    """HLG signal -> normalised scene linear light [0, 1]."""
    e = max(e, 0.0)
    return e * e / 3.0 if e <= 0.5 else (math.exp((e - _HC) / _HA) + _HB) / 12.0


BT2020_LUMA = (0.2627, 0.6780, 0.0593)


def hlg_eotf(rgb, lw, lb):
    """
    BT.2100-0/-1 HLG reference EOTF -> display light in nits (BT.2020 primaries):
    F = (Lw - Lb) * Ys^(gamma-1) * E + Lb. This display-light black offset (rather than the
    BT.2100-2 signal-domain beta lift) is what the device's own dolby_vision_preview_lut.cube uses.
    """
    gamma = 1.2 + 0.42 * math.log10(lw / 1000.0)
    scene = [hlg_inv_oetf(c) for c in rgb]
    ys = sum(k * c for k, c in zip(BT2020_LUMA, scene))
    gain = (lw - lb) * ys ** (gamma - 1.0) if ys > 0 else 0.0
    return [gain * c + lb for c in scene]


# ---------------------------------------------------------------- colour matrices
def _inv3(m):
    a, b, c = m[0]
    d, e, f = m[1]
    g, h, i = m[2]
    det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
    return [[(e * i - f * h) / det, (c * h - b * i) / det, (b * f - c * e) / det],
            [(f * g - d * i) / det, (a * i - c * g) / det, (c * d - a * f) / det],
            [(d * h - e * g) / det, (b * g - a * h) / det, (a * e - b * d) / det]]


def _mul(m, v):
    return [sum(m[r][k] * v[k] for k in range(3)) for r in range(3)]


def _matmul(a, b):
    return [[sum(a[r][k] * b[k][c] for k in range(3)) for c in range(3)] for r in range(3)]


def rgb_to_xyz(prim):
    """prim = [xr, yr, xg, yg, xb, yb, xw, yw] -> RGB->XYZ matrix (white Y = 1)."""
    xr, yr, xg, yg, xb, yb, xw, yw = prim
    cols = [[x / y, 1.0, (1 - x - y) / y] for x, y in ((xr, yr), (xg, yg), (xb, yb))]
    m = [[cols[c][r] for c in range(3)] for r in range(3)]
    w = [xw / yw, 1.0, (1 - xw - yw) / yw]
    s = _mul(_inv3(m), w)
    return [[m[r][c] * s[c] for c in range(3)] for r in range(3)]


BT2020 = [0.708, 0.292, 0.170, 0.797, 0.131, 0.046, 0.3127, 0.3290]


# ---------------------------------------------------------------- gamut compression (ACES RGC)
def _compress(d, lim, thr, pwr=1.2):
    if d < thr or lim <= thr:
        return d
    s = (lim - thr) / (((1.0 - thr) / (lim - thr)) ** (-pwr) - 1.0) ** (1.0 / pwr)
    x = (d - thr) / s
    return thr + s * x / (1.0 + x ** pwr) ** (1.0 / pwr)


class GamutCompressor:
    """Pulls BT.2020 colours into the panel gamut. Works in the panel's RGB, maps back to BT.2020."""

    def __init__(self, panel_prim, black_nits, threshold=0.90):
        # Absolute colorimetric: both spaces share XYZ, so the panel white point is honoured.
        to_panel = _matmul(_inv3(rgb_to_xyz(panel_prim)), rgb_to_xyz(BT2020))
        self.to_panel = to_panel
        self.to_2020 = _inv3(to_panel)
        self.black = black_nits
        self.threshold = threshold  # distances below this (in-gamut core) are untouched
        # Limits = how far outside the panel the BT.2020 gamut boundary reaches, per channel.
        # A channel whose limit is <= 1 never leaves the panel gamut and is left alone.
        corners = [(1, 0, 0), (0, 1, 0), (0, 0, 1), (1, 1, 0), (0, 1, 1), (1, 0, 1)]
        self.limits = [1.0] * 3
        for c in corners:
            d = self._dist(_mul(to_panel, list(c)))
            self.limits = [max(l, x) for l, x in zip(self.limits, d)]
        self.limits = [l * 1.02 if l > 1.0 + 1e-6 else 0.0 for l in self.limits]  # 2% headroom

    @staticmethod
    def _dist(rgb):
        ach = max(rgb)
        return [0.0] * 3 if ach <= 0 else [(ach - c) / ach for c in rgb]

    def apply(self, rgb2020_lin):
        """Compresses the signal part only; the display black offset is removed first and added back."""
        p = _mul(self.to_panel, [c - self.black for c in rgb2020_lin])
        ach = max(p)
        if ach <= 0:
            return rgb2020_lin, False
        d = self._dist(p)
        dc = [_compress(x, l, self.threshold) if l > 0 else x for x, l in zip(d, self.limits)]
        outside = any(c < -1e-9 * ach for c in p)
        if all(abs(a - b) < 1e-12 for a, b in zip(d, dc)):
            return rgb2020_lin, outside
        p2 = [ach - x * ach for x in dc]
        return [c + self.black for c in _mul(self.to_2020, p2)], outside


# ---------------------------------------------------------------- cfg + main
def parse_cfg(path):
    """[Global] keys of a Dolby Vision target cfg."""
    out, section = {}, None
    for raw in open(path, encoding="utf-8", errors="replace"):
        line = raw.strip()
        m = re.match(r"^\[(.+)\]$", line)
        if m:
            section = m.group(1)
            continue
        if section == "Global" and "=" in line and not line.startswith("#"):
            k, v = (s.strip() for s in line.split("=", 1))
            out[k] = v
    return out


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("cfg")
    ap.add_argument("out")
    ap.add_argument("--size", type=int, default=33)
    ap.add_argument("--threshold", type=float, default=0.90, help="gamut compression threshold (0..1); higher keeps more of the panel gamut untouched")
    ap.add_argument("--no-gamut", action="store_true", help="skip panel gamut compression (pure BT.2100 HLG EOTF)")
    a = ap.parse_args()

    cfg = parse_cfg(a.cfg)
    lw, lb = float(cfg["Tmax"]), float(cfg["Tmin"])
    prim = [float(x) for x in cfg["TPrimaries"].split()]
    gc = None if a.no_gamut else GamutCompressor(prim, lb, a.threshold)

    n, lines, outside = a.size, [], 0
    for b in range(n):          # .cube order: R fastest, then G, then B
        for g in range(n):
            for r in range(n):
                lin = hlg_eotf([r / (n - 1), g / (n - 1), b / (n - 1)], lw, lb)
                if gc:
                    lin, was_outside = gc.apply(lin)
                    outside += was_outside
                lin = [max(c, 0.0) for c in lin]
                lines.append("%.10f %.10f %.10f" % tuple(pq_oetf(c) for c in lin))

    with open(a.out, "w", newline="\n") as f:
        f.write("# Generated by MyCamera tools/gen_dv_preview_cube.py (approximation, not Dolby DM)\n")
        f.write("# Source cfg: %s (DeviceModelName=%s)\n" % (a.cfg.replace("\\", "/").split("/")[-1], cfg.get("DeviceModelName", "?")))
        f.write("# Tmax=%g Tmin=%g Tgamma=%s\n" % (lw, lb, cfg.get("Tgamma", "?")))
        f.write("# TPrimaries=%s\n" % cfg["TPrimaries"])
        f.write("# Gamut: %s\n" % ("none (BT.2020 passthrough)" if gc is None else
                                   "ACES RGC into TPrimaries, threshold %.2f, limits %s"
                                   % (gc.threshold, " ".join("%.3f" % l for l in gc.limits))))
        f.write("# Input: HLG BT.2020 R'G'B' full range\n")
        f.write("# Output: PQ (ST 2084) BT.2020 R'G'B' -> EGL_GL_COLORSPACE_BT2020_PQ_EXT\n")
        f.write("#output_transfer pq\n\n")
        f.write("LUT_3D_SIZE %d\nDOMAIN_MIN 0.0 0.0 0.0\nDOMAIN_MAX 1.0 1.0 1.0\n\n#LUT data points\n" % n)
        f.write("\n".join(lines) + "\n")
    print("wrote %s: %d^3, Lw=%g Lb=%g, lattice points outside panel gamut: %d" % (a.out, n, lw, lb, outside))


if __name__ == "__main__":
    main()
