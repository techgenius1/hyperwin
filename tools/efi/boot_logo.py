#!/usr/bin/env python3
"""The boot logo for GOP.EFI (docs/BOOT-LOGO-PLAN.md):
- HyperwinLogo: the app's full-colour launcher icon (224x224 RGB, rows top first).
- GoogleGLogoRle: RLE-encoded 224x224 RGB Google 'G' OEM logo on pure black (shown on Pixel hosts).
  boot_logo.py <res dir> <out.h> [--from-gop GOP.EFI] [--preview-png out.png]"""
import argparse, math, os, struct, subprocess, tempfile, zlib
import xml.etree.ElementTree as ET

SIZE = 224
A = "{http://schemas.android.com/apk/res/android}"

def color(c):   # #AARRGGBB -> (rgb, opacity)
    c = c.lstrip("#")
    if len(c) == 6: c = "FF" + c
    return "#" + c[2:], int(c[:2], 16) / 255

def layer(path, gid):
    out, defs = [], []
    for i, p in enumerate(ET.parse(path).getroot().iter("path")):
        d = p.get(A + "pathData")
        g = p.find(".//gradient")
        if g is None:
            rgb, op = color(p.get(A + "fillColor", "#FF000000"))
            out.append(f'<path d="{d}" fill="{rgb}" fill-opacity="{op}"/>')
            continue
        stops = "".join('<stop offset="{}" stop-color="{}" stop-opacity="{}"/>'.format(s.get(A + "offset"), *color(s.get(A + "color")))
                        for s in g.findall("item"))
        n = f"{gid}{i}"
        if g.get(A + "type") == "radial":
            defs.append(f'<radialGradient id="{n}" gradientUnits="userSpaceOnUse" cx="{g.get(A + "centerX")}" cy="{g.get(A + "centerY")}" '
                        f'r="{g.get(A + "gradientRadius")}">{stops}</radialGradient>')
        else:
            defs.append(f'<linearGradient id="{n}" gradientUnits="userSpaceOnUse" x1="{g.get(A + "startX")}" y1="{g.get(A + "startY")}" '
                        f'x2="{g.get(A + "endX")}" y2="{g.get(A + "endY")}">{stops}</linearGradient>')
        out.append(f'<path d="{d}" fill="url(#{n})"/>')
    return "".join(defs), "".join(out)

def png_rgb(data):
    """8-bit RGBA PNG (what rsvg-convert writes) -> RGB over black."""
    pos, w, h, idat = 8, 0, 0, b""
    while pos < len(data):
        n, kind = struct.unpack(">I4s", data[pos:pos + 8])
        body = data[pos + 8:pos + 8 + n]
        if kind == b"IHDR":
            w, h, depth, ctype = struct.unpack(">IIBB", body[:10])
            assert depth == 8 and ctype == 6, "rsvg-convert writes RGBA8"
        elif kind == b"IDAT":
            idat += body
        pos += 12 + n
    raw, bpp, stride = zlib.decompress(idat), 4, w * 4
    rows, prev, i = [], bytearray(stride), 0
    for _ in range(h):
        f, line = raw[i], bytearray(raw[i + 1:i + 1 + stride])
        i += 1 + stride
        for x in range(stride):
            a = line[x - bpp] if x >= bpp else 0
            b = prev[x]
            c = prev[x - bpp] if x >= bpp else 0
            if f == 1: line[x] = (line[x] + a) & 255
            elif f == 2: line[x] = (line[x] + b) & 255
            elif f == 3: line[x] = (line[x] + (a + b) // 2) & 255
            elif f == 4:
                p = a + b - c
                pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                line[x] = (line[x] + (a if pa <= pb and pa <= pc else b if pb <= pc else c)) & 255
        rows.append(line)
        prev = line
    out = bytearray()
    for line in rows:
        for x in range(w):
            r, g, b, al = line[4 * x:4 * x + 4]
            out += bytes((r * al // 255, g * al // 255, b * al // 255))
    return w, h, bytes(out)

def extract_hyperwin_from_gop(gop_path):
    """Extract the embedded 224x224x3 HyperwinLogo array from an existing GOP.EFI PE32+ image."""
    with open(gop_path, "rb") as f:
        gop = f.read()
    pe_off = struct.unpack_from("<I", gop, 0x3C)[0]
    assert gop[pe_off:pe_off + 4] == b"PE\0\0", "invalid PE header in GOP.EFI"
    num_sec = struct.unpack_from("<H", gop, pe_off + 6)[0]
    opt_sz = struct.unpack_from("<H", gop, pe_off + 20)[0]
    sec_off = pe_off + 24 + opt_sz
    rdata = None
    for i in range(num_sec):
        s = sec_off + i * 40
        name = gop[s:s + 8].rstrip(b"\0").decode("ascii", errors="replace")
        _, _, rsize, rptr = struct.unpack_from("<IIII", gop, s + 8)
        if name == ".rdata":
            rdata = gop[rptr:rptr + rsize]
            break
    assert rdata is not None, ".rdata section not found in GOP.EFI"
    logo_bytes = SIZE * SIZE * 3
    row_bytes = SIZE * 3
    for off in range(0, len(rdata) - logo_bytes + 1, 4):
        top = rdata[off:off + row_bytes]
        bot = rdata[off + (SIZE - 1) * row_bytes:off + SIZE * row_bytes]
        mid_px = rdata[off + (SIZE // 2 * SIZE + SIZE // 2) * 3:off + (SIZE // 2 * SIZE + SIZE // 2) * 3 + 3]
        top_mid = top[(SIZE // 2) * 3:(SIZE // 2) * 3 + 3]
        bot_mid = bot[(SIZE // 2) * 3:(SIZE // 2) * 3 + 3]
        if (top[:30] == b"\0" * 30 and top[-30:] == b"\0" * 30 and any(top_mid)
                and bot[:30] == b"\0" * 30 and bot[-30:] == b"\0" * 30 and any(bot_mid)
                and any(mid_px)):
            return rdata[off:off + logo_bytes]
    raise SystemExit(f"HyperwinLogo ({logo_bytes} bytes) not found in {gop_path}")

def render_google_g_rgb():
    """Render an antialiased 224x224 smooth-gradient Google 'G' logo on pure black (4x4 supersampled)."""
    BLUE = (49, 134, 255)    # #3186FF
    BLACK = (0, 0, 0)

    # Clockwise stops in degrees (0=top, 90=right, 180=bottom, 270=left).
    stops = (
        (0.0,   (244, 67, 54)),    # #F44336 Red
        (55.0,  (255, 70, 65)),    # #FF4641 Bright Red
        (70.0,  (49, 134, 255)),   # #3186FF Blue (crossbar join)
        (124.0, (49, 134, 255)),   # #3186FF Blue
        (150.0, (0, 181, 137)),    # #00B589 Teal-Green bridge
        (175.0, (14, 188, 95)),    # #0EBC5F Green
        (210.0, (36, 196, 88)),    # #24C458 Bright Green
        (235.0, (132, 208, 8)),    # #84D008 Lime bridge
        (260.0, (255, 196, 0)),    # #FFC400 Yellow
        (288.0, (255, 179, 0)),    # #FFB300 Amber Yellow
        (316.0, (255, 109, 26)),   # #FF6D1A Vivid Orange bridge
        (342.0, (255, 70, 65)),    # #FF4641 Bright Red
        (360.0, (244, 67, 54)),    # #F44336 Red (wrap)
    )

    def conic_color(cw_deg):
        for i in range(len(stops) - 1):
            a0, c0 = stops[i]
            a1, c1 = stops[i + 1]
            if a0 <= cw_deg <= a1:
                t = (cw_deg - a0) / (a1 - a0)
                t = t * t * (3.0 - 2.0 * t)
                return (
                    int(round(c0[0] + (c1[0] - c0[0]) * t)),
                    int(round(c0[1] + (c1[1] - c0[1]) * t)),
                    int(round(c0[2] + (c1[2] - c0[2]) * t)),
                )
        return stops[0][1]

    cx = (SIZE - 1) * 0.5
    cy = (SIZE - 1) * 0.5
    r_out = 94.0
    r_in = 53.5
    bar_half = 18.5
    bar_left = -1.5
    gap_top_deg = 42.0

    def sample_sub(x, y):
        dx = x - cx
        dy = y - cy
        r2 = dx * dx + dy * dy
        if r2 > r_out * r_out:
            return BLACK
        cw = math.degrees(math.atan2(dx, -dy)) % 360.0
        if dx >= bar_left and -bar_half <= dy <= bar_half:
            if dx <= r_in or dy <= 0.0:
                return BLUE
            r = math.sqrt(r2)
            t = max(0.0, min(1.0, (r - r_in) / (r_out - r_in)))
            t = t * t * (3.0 - 2.0 * t)
            cc = conic_color(cw)
            return (
                int(round(BLUE[0] + (cc[0] - BLUE[0]) * t)),
                int(round(BLUE[1] + (cc[1] - BLUE[1]) * t)),
                int(round(BLUE[2] + (cc[2] - BLUE[2]) * t)),
            )
        if r2 < r_in * r_in:
            return BLACK
        deg = math.degrees(math.atan2(-dy, dx))
        if dx >= 0.0 and dy < -bar_half and deg < gap_top_deg:
            return BLACK
        return conic_color(cw)

    out = bytearray(SIZE * SIZE * 3)
    sub = (0.125, 0.375, 0.625, 0.875)
    pos = 0
    for py in range(SIZE):
        for px in range(SIZE):
            sr = sg = sb = 0
            for oy in sub:
                for ox in sub:
                    c = sample_sub(px + ox - 0.5, py + oy - 0.5)
                    sr += c[0]
                    sg += c[1]
                    sb += c[2]
            out[pos] = (sr + 8) // 16
            out[pos + 1] = (sg + 8) // 16
            out[pos + 2] = (sb + 8) // 16
            pos += 3
    return bytes(out)

def rle_encode_rgb(rgb):
    """Encode RGB pixel stream as (count:1..255, R, G, B) runs."""
    out = bytearray()
    n = len(rgb) // 3
    i = 0
    while i < n:
        r, g, b = rgb[i * 3], rgb[i * 3 + 1], rgb[i * 3 + 2]
        run = 1
        while i + run < n and run < 255:
            j = (i + run) * 3
            if rgb[j] != r or rgb[j + 1] != g or rgb[j + 2] != b:
                break
            run += 1
        out.extend((run, r, g, b))
        i += run
    return bytes(out)

def write_png(path, w, h, rgb):
    raw = bytearray()
    for y in range(h):
        raw.append(0)
        raw.extend(rgb[y * w * 3:(y + 1) * w * 3])
    def chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data) & 0xffffffff)
    png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)) + chunk(b"IDAT", zlib.compress(bytes(raw))) + chunk(b"IEND", b"")
    with open(path, "wb") as f:
        f.write(png)

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("res")
    parser.add_argument("out_h")
    parser.add_argument("--from-gop", dest="from_gop", default=None)
    parser.add_argument("--preview-png", dest="preview_png", default=None)
    args = parser.parse_args()

    if args.from_gop:
        rgb = extract_hyperwin_from_gop(args.from_gop)
    else:
        bd, bp = layer(os.path.join(args.res, "drawable/ic_launcher_background.xml"), "b")
        fd, fp = layer(os.path.join(args.res, "drawable/ic_launcher_foreground.xml"), "f")
        svg = (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="18 18 72 72"><defs>{bd}{fd}'
               '<clipPath id="icon"><rect x="18" y="18" width="72" height="72" rx="16"/></clipPath></defs>'
               f'<g clip-path="url(#icon)">{bp}{fp}</g></svg>')
        with tempfile.TemporaryDirectory() as t:
            s, p = os.path.join(t, "logo.svg"), os.path.join(t, "logo.png")
            open(s, "w").write(svg)
            subprocess.run(["rsvg-convert", "-w", str(SIZE), "-h", str(SIZE), s, "-o", p], check=True)
            w, h, rgb = png_rgb(open(p, "rb").read())
        assert (w, h) == (SIZE, SIZE)

    g_rgb = render_google_g_rgb()
    g_rle = rle_encode_rgb(g_rgb)
    if args.preview_png:
        write_png(args.preview_png, SIZE, SIZE, g_rgb)

    os.makedirs(os.path.dirname(os.path.abspath(args.out_h)), exist_ok=True)
    with open(args.out_h, "w") as f:
        f.write(f"/* tools/efi/boot_logo.py: the launcher icon and Pixel Google G logo, {SIZE}x{SIZE} RGB, rows top first */\n")
        f.write(f"#define HYPERWIN_LOGO_SIZE {SIZE}u\nstatic const unsigned char HyperwinLogo[{len(rgb)}] = {{\n")
        for i in range(0, len(rgb), 24):
            f.write(",".join(str(x) for x in rgb[i:i + 24]) + ",\n")
        f.write("};\n")
        f.write(f"#define GOOGLE_G_LOGO_RLE_SIZE {len(g_rle)}u\nstatic const unsigned char GoogleGLogoRle[{len(g_rle)}] = {{\n")
        for i in range(0, len(g_rle), 24):
            f.write(",".join(str(x) for x in g_rle[i:i + 24]) + ",\n")
        f.write("};\n")

if __name__ == "__main__":
    main()
