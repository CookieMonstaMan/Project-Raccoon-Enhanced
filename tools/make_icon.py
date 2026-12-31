#!/usr/bin/env python3
"""Generate Project Raccoon Enhanced launcher badges without external dependencies."""
import math, os, struct, sys, zlib

def write_png(path, w, h, rgba):
    def chunk(tag, data):
        return struct.pack('>I', len(data)) + tag + data + struct.pack('>I', zlib.crc32(tag + data) & 0xFFFFFFFF)
    raw = bytearray()
    row = w * 4
    for y in range(h):
        raw.append(0)
        raw.extend(rgba[y * row:(y + 1) * row])
    png = b'\x89PNG\r\n\x1a\n'
    png += chunk(b'IHDR', struct.pack('>IIBBBBB', w, h, 8, 6, 0, 0, 0))
    png += chunk(b'IDAT', zlib.compress(bytes(raw), 9))
    png += chunk(b'IEND', b'')
    os.makedirs(os.path.dirname(path) or '.', exist_ok=True)
    with open(path, 'wb') as f:
        f.write(png)

# Coordinates in the same design space as LauncherView.drawEmblem.
INK, SILVER, WHITE, RED = 0x07090c, 0xabb9c5, 0xeeeeeb, 0xf13b45

def shapes():
    def arc(r, start, end):
        return [(r*math.cos(math.radians(a)), r*math.sin(math.radians(a)))
                for a in range(start, end+1)]
    for a in range(0, 360, 90):
        yield SILVER, arc(157,a+4,a+86) + arc(152,a+4,a+86)[::-1]
    yield RED, arc(146,224,316) + arc(137,224,316)[::-1]
    for side in (-1, 1):
        for color, points in [
            (WHITE, [(0,-89),(39,-82),(76,-106),(81,-56),(115,-14),(49,9),(0,27)]),
            (INK, [(5,-12),(31,-59),(68,-66),(105,-20),(49,-3)]),
            (RED, [(27,-34),(72,-43),(54,-25),(36,-24)])]:
            yield color, [(x*side,y) for x,y in points]
    yield INK, [(x,8+y*.58) for x,y in arc(13,0,360)]
    for x in (-75,-22):
        yield WHITE, [(x+u,38+v) for u,v in
            [(0,0),(34,0),(45,11),(45,32),(34,43),(13,43),(13,68),(0,68)]]
        yield INK, [(x+13,50),(x+32,50),(x+32,69),(x+13,69)]
    yield WHITE, [(-5,78),(10,78),(27,106),(11,106)]
    yield RED, [(34,38),(76,38),(76,50),(47,50),(47,66),(70,66),
                (70,78),(47,78),(47,94),(76,94),(76,106),(34,106)]

def render(size, adaptive=False):
    # Four samples per axis. The adaptive badge fits Android's 66dp safe circle.
    n = size*4
    scale = n/(520 if adaptive else 344)
    pixels = [0 if adaptive else INK]*(n*n)
    for color, polygon in shapes():
        points = [(n/2+x*scale,n/2+y*scale) for x,y in polygon]
        edges = list(zip(points, points[1:]+points[:1]))
        for row in range(n):
            y = row+.5
            hits = sorted(x1+(y-y1)*(x2-x1)/(y2-y1)
                          for (x1,y1),(x2,y2) in edges if (y1>y)!=(y2>y))
            for left,right in zip(hits[::2],hits[1::2]):
                a,b = round(left),round(right)
                pixels[row*n+a:row*n+b] = [color]*(b-a)
    out = bytearray()
    for y in range(0,n,4):
        for x in range(0,n,4):
            samples = [v for i in range(y*n+x,(y+4)*n+x,n) for v in pixels[i:i+4] if v]
            count = len(samples)
            out.extend(sum((v>>shift)&255 for v in samples)//max(1,count) for shift in (16,8,0))
            out.append(round(255*count/16))
    return out

def main():
    res = sys.argv[1]
    sizes = {'mdpi': 48, 'hdpi': 72, 'xhdpi': 96, 'xxhdpi': 144, 'xxxhdpi': 192}
    for k, sz in sizes.items():
        write_png(f'{res}/mipmap-{k}/ic_launcher.png', sz, sz, render(sz))
    write_png(f'{res}/drawable-xxxhdpi/pre_foreground.png', 432, 432, render(432, True))
    write_png('docs/icon_512.png', 512, 512, render(512))

if __name__ == '__main__':
    main()
