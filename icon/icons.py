"""Broadcast Tools icon family: the SI emblem (tilted gradient tile, speed streaks,
flash dot, white glyph with soft shadow) with one accent pair + one glyph per tool.
Writes SVGs (full + small) for every tool into OUT."""
import os, sys, math

OUT = sys.argv[1] if len(sys.argv) > 1 else "out"

TOOLS = [
    # key, name, (first word, second word, joined), accent, accent2, glyph, blurb
    ("streamscope", "SI StreamScope", ("SI", "STREAMSCOPE", False), "#38c6ff", "#3a6bff", "scope", "Stream player and analyzer"),
    ("makito-helper", "SI Makito Helper", ("SI", "MAKITO HELPER", False), "#ffe15a", "#ffad1f", "power", "Encoder and decoder access"),
    ("si-caption-studio", "SI Caption Studio", ("SI", "CAPTION STUDIO", False), "#ff5fb4", "#ff8a6a", "cc", "Closed captions"),
    ("telemetry", "SI Telemetry", ("SI", "TELEMETRY", False), "#ff9a3d", "#ff5a2a", "tv", "Linear TV channel scheduler"),
    ("si-upscaler", "SI Upscaler", ("SI", "UPSCALER", False), "#a46bff", "#5b5cff", "upscale", "SDR to 4K HDR10"),
    ("si-vst-plugins", "SI VST Plugins", ("SI", "VST PLUGINS", False), "#5cf2a6", "#1fbfb8", "knob", "Audio plugins"),
    ("si-srt-streamer", "SI SRT Streamer", ("SI", "SRT STREAMER", False), "#ff4d6a", "#d42a5c", "srt", "Screen capture to SRT"),
    ("si-camera", "SI Camera", ("SI", "CAMERA", False), "#ff5edb", "#7b4dff", "camera", "Highest-quality phone video"),
    ("si-filescope", "SI FileScope", ("SI", "FILESCOPE", False), "#c8f53a", "#2fb85a", "filescope", "Whole-file video quality report"),
]


def lighter(h, t):
    h = h.lstrip("#"); c = [int(h[i:i + 2], 16) for i in (0, 2, 4)]
    return "#%02x%02x%02x" % tuple(int(v + (255 - v) * t) for v in c)


def glyph(kind, col, accent):
    """Glyph in a -50..50 box, drawn in `col`."""
    S = f'stroke="{col}" fill="none" stroke-linecap="round" stroke-linejoin="round"'
    F = f'fill="{col}"'
    if kind == "scope":   # scope ring with a bright arc, play button inside
        return (f'<circle r="38" {S} stroke-width="9" stroke-opacity=".38"/>'
                f'<path d="M0 -38 A38 38 0 0 1 35.7 13" {S} stroke-width="9"/>'
                f'<path d="M-12 -21 L21 0 L-12 21 Z" {F} stroke="{col}" stroke-width="7" stroke-linejoin="round"/>')
    if kind == "power":   # power symbol
        a0, a1 = math.radians(-58), math.radians(238)
        r = 33
        x0, y0 = r * math.sin(a0), -r * math.cos(a0)
        x1, y1 = r * math.sin(a1), -r * math.cos(a1)
        return (f'<path d="M{x0:.1f} {y0+4:.1f} A{r} {r} 0 1 1 {x1:.1f} {y1+4:.1f}" {S} stroke-width="10"/>'
                f'<path d="M0 -42 L0 -4" {S} stroke-width="10"/>')
    if kind == "cc":      # caption box with CC
        def c(cx):
            r = 12; a = math.radians(48)
            return f'<path d="M{cx + r*math.cos(a):.1f} {-r*math.sin(a):.1f} A{r} {r} 0 1 0 {cx + r*math.cos(a):.1f} {r*math.sin(a):.1f}" {S} stroke-width="8"/>'
        return (f'<rect x="-44" y="-31" width="88" height="62" rx="14" {S} stroke-width="8"/>' + c(-12) + c(18))
    if kind == "tv":      # TV set with rabbit ears and a play button: a channel on air
        return (f'<rect x="-44" y="-22" width="88" height="62" rx="12" {S} stroke-width="8"/>'
                f'<path d="M-20 -46 L0 -24 L20 -46" {S} stroke-width="7"/>'
                f'<path d="M-9 -3 L15 9 L-9 21 Z" {F} stroke="{col}" stroke-width="6" stroke-linejoin="round"/>')
    if kind == "upscale": # frame corners growing, arrow up
        cs = (f'<path d="M-44 -22 V-44 H-22 M22 -44 H44 V-22 M44 22 V44 H22 M-22 44 H-44 V22" {S} stroke-width="8"/>')
        return cs + (f'<path d="M0 26 V-22 M-16 -6 L0 -23 L16 -6" {S} stroke-width="9"/>')
    if kind == "knob":    # a plugin knob: scale arc, cap and pointer
        r = 42; a0, a1 = math.radians(225), math.radians(-45)
        p0 = (r * math.cos(a0), -r * math.sin(a0)); p1 = (r * math.cos(a1), -r * math.sin(a1))
        return (f'<path d="M{p0[0]:.1f} {p0[1]:.1f} A{r} {r} 0 1 1 {p1[0]:.1f} {p1[1]:.1f}" {S} stroke-width="6" stroke-opacity=".45"/>'
                f'<path d="M{p0[0]:.1f} {p0[1]:.1f} A{r} {r} 0 0 1 {r*math.cos(math.radians(60)):.1f} {-r*math.sin(math.radians(60)):.1f}" {S} stroke-width="6"/>'
                f'<circle r="24" {F}/>'
                f'<path d="M0 0 L11 -19" stroke="{accent}" stroke-width="7" stroke-linecap="round" fill="none"/>')
    if kind == "srt":     # monitor sending a signal out
        return (f'<rect x="-46" y="-26" width="70" height="50" rx="8" {S} stroke-width="8"/>'
                f'<path d="M-11 24 V36 M-28 38 H6" {S} stroke-width="8"/>'
                f'<path d="M30 -30 A16 16 0 0 1 46 -14 M30 -46 A32 32 0 0 1 62 -14" {S} stroke-width="7"/>'
                f'<circle cx="32" cy="-12" r="5.5" {F}/>')
    if kind == "filescope":  # a film frame under a magnifier: checking a file
        holes = "".join(f'<rect x="{x}" y="-27" width="8" height="7" rx="2" {F}/><rect x="{x}" y="15" width="8" height="7" rx="2" {F}/>' for x in (-38, -24, -10))
        return (f'<rect x="-48" y="-36" width="70" height="66" rx="9" {S} stroke-width="8"/>' + holes +
                f'<circle cx="16" cy="6" r="21" fill="{accent}" stroke="{col}" stroke-width="8"/>'
                f'<path d="M8 -2 A11 11 0 0 1 22 -6" {S} stroke-width="5" stroke-opacity=".8"/>'
                f'<path d="M31 22 L46 38" {S} stroke-width="11"/>')
    if kind == "camera":  # a video camera body with a big lens and a record dot
        return (f'<rect x="-46" y="-30" width="92" height="64" rx="14" {S} stroke-width="8"/>'
                f'<path d="M-24 -30 L-16 -42 H16 L24 -30" {S} stroke-width="8"/>'
                f'<circle cx="0" cy="2" r="19" {S} stroke-width="8"/>'
                f'<circle cx="0" cy="2" r="7" {F}/>'
                f'<circle cx="32" cy="-16" r="5.5" fill="#ff4d6a" stroke="{col}" stroke-width="2.5"/>')
    raise KeyError(kind)


def tile(key, a1, a2, kind, x, y, w, h, r, rot, gscale, gid):
    cx, cy = x + w / 2, y + h / 2
    gx, gy = cx + w * 0.03, cy + 1
    s = gscale
    return f'''
  <g transform="rotate({rot} {cx} {cy})">
    <rect x="{x}" y="{y + h*0.05}" width="{w}" height="{h}" rx="{r}" fill="#000" opacity=".35" filter="url(#{gid}blur)"/>
    <rect x="{x}" y="{y}" width="{w}" height="{h}" rx="{r}" fill="url(#{gid}bg)"/>
    <rect x="{x+2}" y="{y+2}" width="{w-4}" height="{h*0.48}" rx="{r*0.8}" fill="url(#{gid}gloss)"/>
    <rect x="{x+1}" y="{y+1}" width="{w-2}" height="{h-2}" rx="{r}" fill="none" stroke="url(#{gid}bevel)" stroke-width="2"/>
    <circle cx="{x + h*0.21}" cy="{y + h*0.2}" r="{h*0.07}" fill="{lighter(a1, .5)}" opacity=".95"/>
    <g transform="translate({gx + 2.5} {gy + 3.5}) scale({s})" opacity=".28">{glyph(kind, "#000", "#000")}</g>
    <g transform="translate({gx} {gy}) scale({s})">{glyph(kind, "#fff", a2)}</g>
  </g>'''


def defs(gid, a1, a2, x, y, w, h):
    return f'''<defs>
    <linearGradient id="{gid}bg" gradientUnits="userSpaceOnUse" x1="{x}" y1="{y}" x2="{x+w}" y2="{y+h*0.6}"><stop offset="0" stop-color="{a1}"/><stop offset="1" stop-color="{a2}"/></linearGradient>
    <linearGradient id="{gid}gloss" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#fff" stop-opacity=".34"/><stop offset="1" stop-color="#fff" stop-opacity=".02"/></linearGradient>
    <linearGradient id="{gid}bevel" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#fff" stop-opacity=".55"/><stop offset="1" stop-color="#000" stop-opacity=".35"/></linearGradient>
    <linearGradient id="{gid}streak" x1="0" y1="0" x2="1" y2="0"><stop offset="0" stop-color="{a1}" stop-opacity="0"/><stop offset="1" stop-color="{a1}" stop-opacity="1"/></linearGradient>
    <filter id="{gid}blur" x="-30%" y="-30%" width="160%" height="160%"><feGaussianBlur stdDeviation="7"/></filter>
  </defs>'''


def full_svg(t):
    """256x256 app icon: streaks + tilted tile (the plugin emblem)."""
    key, _, _, a1, a2, kind, _ = t
    gid = key.replace("-", "") + "F"
    h = 150; w = h * 1.12; x = 256 - w - 10; y = (256 - h) / 2
    streaks = ""
    for dy, ln, sw, al in ((-0.30, 0.50, 0.085, .95), (-0.06, 0.70, 0.10, 1), (0.18, 0.56, 0.085, .9), (0.38, 0.36, 0.07, .7)):
        yy = 128 + dy * h; x1 = x + w * 0.2; x0 = max(14, x1 - ln * h)
        th = sw * h
        streaks += f'<rect x="{x0:.1f}" y="{yy-th/2:.1f}" width="{x1-x0:.1f}" height="{th:.1f}" rx="{th/2:.1f}" fill="url(#{gid}streak)" opacity="{al}"/>'
    streaks += f'<circle cx="{x - 0.30*h + 8:.1f}" cy="{128 + 0.40*h:.1f}" r="{0.045*h:.1f}" fill="{a1}" opacity=".8"/>'
    return (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 256 256" width="256" height="256">{defs(gid, a1, a2, x, y, w, h)}'
            f'{streaks}{tile(key, a1, a2, kind, x, y, w, h, h*0.26, -3.5, h*0.70/100, gid)}</svg>')


def small_svg(t):
    """Same tile without streaks or tilt, filling the square: for 16-48 px."""
    key, _, _, a1, a2, kind, _ = t
    gid = key.replace("-", "") + "S"
    x = y = 8; w = h = 240
    return (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 256 256" width="256" height="256">{defs(gid, a1, a2, x, y, w, h)}'
            f'{tile(key, a1, a2, kind, x, y, w, h, 56, 0, 1.7, gid)}</svg>').replace('opacity=".95"/>', 'opacity="0"/>', 1)


def ios_svg(t):
    """Full-bleed square for the iOS app icon (iOS rounds the corners itself)."""
    key, _, _, a1, a2, kind, _ = t
    gid = key.replace("-", "") + "I"
    body = tile(key, a1, a2, kind, -40, -40, 336, 336, 0, 0, 1.75, gid)
    body = body.replace('opacity=".95"/>', 'opacity="0"/>', 1)
    return (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 256 256" width="256" height="256">{defs(gid, a1, a2, 0, 0, 256, 256)}'
            f'<rect width="256" height="256" fill="url(#{gid}bg)"/>{body}</svg>')


if __name__ == "__main__":
    os.makedirs(OUT, exist_ok=True)
    for t in TOOLS:
        open(os.path.join(OUT, f"{t[0]}.svg"), "w").write(full_svg(t))
        open(os.path.join(OUT, f"{t[0]}-small.svg"), "w").write(small_svg(t))
    print("ok", len(TOOLS))
