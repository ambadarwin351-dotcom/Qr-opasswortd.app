#!/usr/bin/env python3
"""dentsu-qr — génère les icônes PNG (web + Android) sans dépendance externe.

Dessine un glyphe « QR » blanc sur un carré arrondi dégradé vert (ou un cercle, ou fond transparent
pour le foreground des icônes adaptatives). Rendu par supersampling pour un anticrénelage propre.

Usage : python3 scripts/make-icons.py
"""
import math
import os
import struct
import sys
import zlib

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
WWW = os.path.join(ROOT, 'www')
RES = os.path.join(ROOT, 'android', 'app', 'src', 'main', 'res')

# Motif 9x9 du glyphe (1 = module blanc)
PATTERN = [
    '111010111',
    '101000101',
    '111010111',
    '000101000',
    '101010101',
    '000101000',
    '111010111',
    '101000101',
    '111010111',
]


def png_write(path, w, h, rgba):
    raw = bytearray()
    stride = w * 4
    for y in range(h):
        raw.append(0)
        raw += rgba[y * stride:(y + 1) * stride]

    def chunk(tag, data):
        return struct.pack('>I', len(data)) + tag + data + struct.pack('>I', zlib.crc32(tag + data) & 0xffffffff)

    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, 'wb') as f:
        f.write(b'\x89PNG\r\n\x1a\n'
                + chunk(b'IHDR', struct.pack('>IIBBBBB', w, h, 8, 6, 0, 0, 0))
                + chunk(b'IDAT', zlib.compress(bytes(raw), 9))
                + chunk(b'IEND', b''))


def in_round_rect(x, y, inset, radius):
    """x, y dans [0,1]. Carré arrondi de [inset, 1-inset]² de rayon radius (fraction)."""
    x0, y0, x1, y1 = inset, inset, 1 - inset, 1 - inset
    if x < x0 or x > x1 or y < y0 or y > y1:
        return False
    r = radius
    cx = min(max(x, x0 + r), x1 - r)
    cy = min(max(y, y0 + r), y1 - r)
    return (x - cx) ** 2 + (y - cy) ** 2 <= r * r + 1e-9


def shade(v):
    """Dégradé : haut #63f2bd → bas #0c966a."""
    a = (0x63, 0xF2, 0xBD)
    b = (0x0C, 0x96, 0x6A)
    return tuple(int(round(a[i] + (b[i] - a[i]) * v)) for i in range(3))


def sample(x, y, kind, glyph_scale):
    """Retourne (r, g, b, a) pour un point (x, y) ∈ [0,1]², ou None si transparent."""
    tile = None
    if kind == 'round':
        tile = (x - 0.5) ** 2 + (y - 0.5) ** 2 <= 0.5 ** 2
    elif kind in ('full', 'maskable'):
        tile = in_round_rect(x, y, 0.0 if kind == 'full' else 0.0, 0.22 if kind == 'full' else 0.0)
    elif kind == 'fg':
        tile = True  # fond transparent : seul le glyphe est peint

    # Glyphe centré
    gs = glyph_scale
    gx = (x - (0.5 - gs / 2)) / gs
    gy = (y - (0.5 - gs / 2)) / gs
    on_glyph = False
    if 0 <= gx < 1 and 0 <= gy < 1:
        col = min(8, int(gx * 9))
        row = min(8, int(gy * 9))
        # fine marge entre modules pour que le glyphe reste lisible en tout petit
        fx = gx * 9 - col
        fy = gy * 9 - row
        if PATTERN[row][col] == '1' and 0.06 < fx < 0.94 and 0.06 < fy < 0.94:
            on_glyph = True

    if kind == 'fg':
        return (255, 255, 255, 255) if on_glyph else None

    if not tile:
        return None
    if on_glyph:
        return (255, 255, 255, 255)
    r, g, b = shade((y - 0.0) / 1.0)
    return (r, g, b, 255)


def render(size, kind, glyph_scale):
    ss = 3  # supersampling
    W = size * ss
    out = bytearray(size * size * 4)
    for py in range(size):
        for px in range(size):
            R = G = B = A = 0
            for sy in range(ss):
                for sx in range(ss):
                    x = (px * ss + sx + 0.5) / W
                    y = (py * ss + sy + 0.5) / W
                    s = sample(x, y, kind, glyph_scale)
                    if s:
                        R += s[0]; G += s[1]; B += s[2]; A += s[3]
            n = ss * ss
            a = A / n
            o = (py * size + px) * 4
            if a > 0:
                out[o] = int(round(R / n)); out[o + 1] = int(round(G / n)); out[o + 2] = int(round(B / n)); out[o + 3] = int(round(a))
            else:
                out[o:o + 4] = b'\x00\x00\x00\x00'
    return out


def make(path, size, kind, glyph_scale=0.62):
    png_write(path, size, size, render(size, kind, glyph_scale))
    print('  ', os.path.relpath(path, ROOT), size)


def main():
    print('Icônes web :')
    make(os.path.join(WWW, 'icons', 'icon-192.png'), 192, 'full', 0.64)
    make(os.path.join(WWW, 'icons', 'icon-512.png'), 512, 'full', 0.64)
    make(os.path.join(WWW, 'icons', 'icon-maskable-512.png'), 512, 'maskable', 0.56)

    if not os.path.isdir(RES):
        print('Android pas encore ajouté : icônes web seulement.')
        return

    print('Icônes Android :')
    dens = {'mdpi': 1, 'hdpi': 1.5, 'xhdpi': 2, 'xxhdpi': 3, 'xxxhdpi': 4}
    for name, mul in dens.items():
        d = os.path.join(RES, 'mipmap-' + name)
        make(os.path.join(d, 'ic_launcher.png'), int(48 * mul), 'full', 0.64)
        make(os.path.join(d, 'ic_launcher_round.png'), int(48 * mul), 'round', 0.60)
        # foreground adaptatif : 108dp, glyphe dans la zone sûre de 66dp
        make(os.path.join(d, 'ic_launcher_foreground.png'), int(108 * mul), 'fg', 0.46)

    # Icônes adaptatives (Android 8+)
    anydpi = os.path.join(RES, 'mipmap-anydpi-v26')
    os.makedirs(anydpi, exist_ok=True)
    xml = '''<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@color/ic_launcher_background"/>
    <foreground android:drawable="@mipmap/ic_launcher_foreground"/>
</adaptive-icon>
'''
    for f in ('ic_launcher.xml', 'ic_launcher_round.xml'):
        with open(os.path.join(anydpi, f), 'w', encoding='utf-8') as fh:
            fh.write(xml)
    colors = os.path.join(RES, 'values', 'ic_launcher_background.xml')
    with open(colors, 'w', encoding='utf-8') as fh:
        fh.write('''<?xml version="1.0" encoding="utf-8"?>
<resources>
    <color name="ic_launcher_background">#0F9D6E</color>
</resources>
''')
    print('OK')


if __name__ == '__main__':
    sys.exit(main())
