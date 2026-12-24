#!/usr/bin/env python3
"""Generate the VirtualRoot launcher icon set (PIL only, no third-party assets)."""
import math
import os
from PIL import Image, ImageDraw, ImageFilter, ImageOps

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RES = os.path.join(ROOT, "app", "src", "main", "res")
SRC = os.path.join(ROOT, "icon-src")
S = 1024
SS = 2
W = S * SS


def sc(v):
    return v * W / 1024.0


def hex_rgb(h):
    h = h.lstrip("#")
    return tuple(int(h[i:i + 2], 16) for i in (0, 2, 4))


def linear_gradient(size, stops):
    """Vertical multi-stop gradient RGB image. stops = [(pos0..1, (r,g,b)), ...]"""
    w, h = size
    img = Image.new("RGB", (1, h))
    px = img.load()
    for y in range(h):
        t = y / max(1, h - 1)
        c0, c1, local = stops[0][1], stops[-1][1], 0.0
        for i in range(len(stops) - 1):
            a, b = stops[i], stops[i + 1]
            if a[0] <= t <= b[0]:
                c0, c1 = a[1], b[1]
                span = max(1e-6, b[0] - a[0])
                local = (t - a[0]) / span
                break
        px[0, y] = tuple(int(c0[k] + (c1[k] - c0[k]) * local) for k in range(3))
    return img.resize((w, h), Image.BILINEAR)


def radial_mask(diameter, power=1.6):
    """Soft radial falloff mask, 255 at center, 0 at edge."""
    d = max(2, int(diameter))
    g = ImageOps.invert(Image.radial_gradient("L").resize((d, d), Image.BICUBIC))
    if power != 1.0:
        g = g.point(lambda v: int(255 * ((v / 255.0) ** power)))
    return g


def add_glow(base, center, radius, color, strength):
    """Additive-ish soft light on an RGB image."""
    r = int(radius * 2)
    mask = radial_mask(r, 1.8).point(lambda v: int(v * strength))
    glow = Image.new("RGB", (r, r), color)
    layer = Image.new("RGB", base.size, (0, 0, 0))
    layer.paste(glow, (int(center[0] - r / 2), int(center[1] - r / 2)), mask)
    return Image.blend(base, Image.new("RGB", base.size, (255, 255, 255)), 0.0) if False else Image.composite(
        Image.new("RGB", base.size), base, Image.new("L", base.size, 0)
    ).point(lambda v: v) if False else _screen(base, layer)


def _screen(a, b):
    import operator
    return Image.eval(a, lambda v: v) if False else Image.merge("RGB", [
        Image.eval(Image.merge("L", [ca]), lambda v: v) for ca in a.split()
    ]) if False else _screen_impl(a, b)


def _screen_impl(a, b):
    # PIL has ImageChops.screen; use it.
    from PIL import ImageChops
    return ImageChops.screen(a, b)


def make_background(size=W):
    base = linear_gradient((size, size), [
        (0.0, hex_rgb("#070B1E")),
        (0.45, hex_rgb("#101736")),
        (1.0, hex_rgb("#2A1B5E")),
    ])
    base = add_glow(base, (size * 0.22, size * 0.16), size * 0.55, (24, 86, 160), 0.55)
    base = add_glow(base, (size * 0.82, size * 0.86), size * 0.60, (110, 58, 220), 0.55)
    base = add_glow(base, (size * 0.50, size * 0.50), size * 0.46, (20, 110, 150), 0.35)
    # Vignette
    vign = radial_mask(int(size * 1.35), 2.2).resize((size, size), Image.BICUBIC)
    vign = vign.point(lambda v: int(v * 0.82 + 18))
    dark = Image.new("RGB", (size, size), (2, 4, 14))
    base = Image.composite(base, dark, vign)
    return base


def hex_points(cx, cy, r, rotate_deg=-90):
    pts = []
    for k in range(6):
        a = math.radians(rotate_deg + k * 60)
        pts.append((cx + r * math.cos(a), cy + r * math.sin(a)))
    return pts


def draw_polyline(draw, pts, fill, width):
    draw.line(pts + [pts[0]], fill=fill, width=int(round(width)), joint="curve")
    # round caps at vertices
    r = width / 2.0
    for x, y in pts:
        draw.ellipse((x - r, y - r, x + r, y + r), fill=fill)


def make_emblem(layer_size=W):
    """Returns RGBA emblem layer (already supersampled to layer_size)."""
    k = layer_size / 1024.0
    cx, cy = 512 * k, 500 * k

    emblem = Image.new("RGBA", (layer_size, layer_size), (0, 0, 0, 0))

    outer_r, inner_r = 250 * k, 210 * k
    outer = hex_points(cx, cy, outer_r)
    inner = hex_points(cx, cy, inner_r)
    stroke_w = 24 * k

    # --- cyan/violet hex glow ---
    glow = Image.new("RGBA", (layer_size, layer_size), (0, 0, 0, 0))
    gd = ImageDraw.Draw(glow)
    draw_polyline(gd, outer, (80, 225, 255, 255), stroke_w * 1.9)
    glow_far = glow.filter(ImageFilter.GaussianBlur(34 * k))
    glow_near = glow.filter(ImageFilter.GaussianBlur(10 * k))
    a_far = glow_far.split()[3].point(lambda v: int(v * 0.85))
    a_near = glow_near.split()[3].point(lambda v: int(v * 0.75))
    glow_far.putalpha(a_far)
    glow_near.putalpha(a_near)
    emblem = Image.alpha_composite(emblem, glow_far)
    emblem = Image.alpha_composite(emblem, glow_near)

    # --- inner translucent plate ---
    plate = Image.new("RGBA", (layer_size, layer_size), (0, 0, 0, 0))
    pd = ImageDraw.Draw(plate)
    pd.polygon(inner, fill=(7, 12, 34, 214))
    plate = plate.filter(ImageFilter.GaussianBlur(1.2 * k))
    emblem = Image.alpha_composite(emblem, plate)

    # subtle diagonal sheen inside plate
    sheen = Image.new("RGBA", (layer_size, layer_size), (0, 0, 0, 0))
    sd = ImageDraw.Draw(sheen)
    sd.polygon(hex_points(cx, cy, inner_r * 0.86), fill=(60, 130, 220, 22))
    sheen.putalpha(sheen.split()[3])
    emblem = Image.alpha_composite(emblem, sheen)

    # --- inner thin outline ---
    inner_line = Image.new("L", (layer_size, layer_size), 0)
    ild = ImageDraw.Draw(inner_line)
    draw_polyline(ild, inner, 255, 4.5 * k)
    inner_line = inner_line.filter(ImageFilter.GaussianBlur(0.8 * k))
    ild_alpha = inner_line.point(lambda v: int(v * 0.55))
    color_inner = Image.new("RGBA", (layer_size, layer_size), (120, 220, 255, 255))
    color_inner.putalpha(ild_alpha)
    emblem = Image.alpha_composite(emblem, color_inner)

    # --- outer gradient stroke (cyan -> violet) ---
    mask = Image.new("L", (layer_size, layer_size), 0)
    md = ImageDraw.Draw(mask)
    draw_polyline(md, outer, 255, stroke_w)
    grad = linear_gradient((layer_size, layer_size), [
        (0.0, hex_rgb("#9BF6FF")),
        (0.35, hex_rgb("#35D7FF")),
        (0.70, hex_rgb("#7C6CFF")),
        (1.0, hex_rgb("#C084FC")),
    ])
    stroke = grad.convert("RGBA")
    stroke.putalpha(mask)
    emblem = Image.alpha_composite(emblem, stroke)

    # --- vertex nodes ---
    for i, (x, y) in enumerate(outer):
        nr = 15 * k
        col = (159, 246, 255, 255) if i % 2 == 0 else (190, 160, 255, 255)
        node = Image.new("RGBA", (layer_size, layer_size), (0, 0, 0, 0))
        nd = ImageDraw.Draw(node)
        nd.ellipse((x - nr * 1.25, y - nr * 1.25, x + nr * 1.25, y + nr * 1.25), fill=col)
        node_glow = Image.new("RGBA", (layer_size, layer_size), (0, 0, 0, 0))
        ngd = ImageDraw.Draw(node_glow)
        ngd.ellipse((x - nr * 2.2, y - nr * 2.2, x + nr * 2.2, y + nr * 2.2), fill=col)
        node_glow = node_glow.filter(ImageFilter.GaussianBlur(10 * k))
        node_glow.putalpha(node_glow.split()[3].point(lambda v: int(v * 0.6)))
        core = Image.new("RGBA", (layer_size, layer_size), (0, 0, 0, 0))
        cd = ImageDraw.Draw(core)
        cd.ellipse((x - nr, y - nr, x + nr, y + nr), fill=(240, 253, 255, 255))
        emblem = Image.alpha_composite(emblem, node_glow)
        emblem = Image.alpha_composite(emblem, node)
        emblem = Image.alpha_composite(emblem, core)

    # --- golden key ---
    key_mask = Image.new("L", (layer_size, layer_size), 0)
    kd = ImageDraw.Draw(key_mask)

    def rect(x0, y0, x1, y1, r):
        kd.rounded_rectangle((x0 * k, y0 * k, x1 * k, y1 * k), radius=r * k, fill=255)

    # shadow under key
    shadow = Image.new("RGBA", (layer_size, layer_size), (0, 0, 0, 0))
    sh = Image.new("L", (layer_size, layer_size), 0)
    # draw bow ring
    kd.ellipse(((512 - 68) * k, (410 - 68) * k, (512 + 68) * k, (410 + 68) * k), outline=255, width=int(32 * k))
    kd.ellipse(((512 - 34) * k, (410 - 34) * k, (512 + 34) * k, (410 + 34) * k), fill=0)
    # shaft + collar + teeth
    rect(497, 462, 527, 668, 15)
    rect(462, 500, 562, 524, 11)
    rect(527, 566, 582, 590, 10)
    rect(527, 610, 606, 636, 10)

    sh = key_mask.filter(ImageFilter.GaussianBlur(10 * k))
    shadow.putalpha(sh.point(lambda v: int(v * 0.55)))
    shadow = Image.composite(Image.new("RGBA", (layer_size, layer_size), (0, 0, 0, 255)), Image.new("RGBA", (layer_size, layer_size), (0, 0, 0, 0)), shadow.split()[3])
    # offset shadow: build by pasting shifted mask
    shadow_alpha = Image.new("L", (layer_size, layer_size), 0)
    shadow_alpha.paste(key_mask.filter(ImageFilter.GaussianBlur(9 * k)), (0, int(10 * k)))
    shadow_rgba = Image.new("RGBA", (layer_size, layer_size), (0, 0, 0, 255))
    shadow_rgba.putalpha(shadow_alpha.point(lambda v: int(v * 0.5)))
    emblem = Image.alpha_composite(emblem, shadow_rgba)

    # gold glow
    gold_glow = Image.new("RGBA", (layer_size, layer_size), (255, 180, 60, 255))
    gold_glow.putalpha(key_mask.filter(ImageFilter.GaussianBlur(24 * k)).point(lambda v: int(v * 0.70)))
    emblem = Image.alpha_composite(emblem, gold_glow)

    gold_grad = linear_gradient((layer_size, layer_size), [
        (0.30, hex_rgb("#FFF3C4")),
        (0.46, hex_rgb("#FFD166")),
        (0.62, hex_rgb("#F7A928")),
        (0.70, hex_rgb("#E08A12")),
    ])
    # Mask gradient roughly to key's vertical span so colors read well
    key_fill = gold_grad.convert("RGBA")
    key_fill.putalpha(key_mask)
    emblem = Image.alpha_composite(emblem, key_fill)

    # specular highlight on bow (thin arc)
    hl = Image.new("RGBA", (layer_size, layer_size), (0, 0, 0, 0))
    hd = ImageDraw.Draw(hl)
    hd.arc(((512 - 52) * k, (410 - 52) * k, (512 + 52) * k, (410 + 52) * k), start=205, end=300,
           fill=(255, 255, 235, 190), width=int(7 * k))
    hl = hl.filter(ImageFilter.GaussianBlur(1.6 * k))
    emblem = Image.alpha_composite(emblem, hl)

    return emblem


def rounded_mask(size, radius):
    m = Image.new("L", (size, size), 0)
    d = ImageDraw.Draw(m)
    d.rounded_rectangle((0, 0, size - 1, size - 1), radius=radius, fill=255)
    return m


def circle_mask(size):
    m = Image.new("L", (size, size), 0)
    d = ImageDraw.Draw(m)
    d.ellipse((0, 0, size - 1, size - 1), fill=255)
    return m


def main():
    os.makedirs(SRC, exist_ok=True)
    bg = make_background(W)
    emblem = make_emblem(W)
    full = Image.alpha_composite(bg.convert("RGBA"), emblem)

    # Master assets
    master = full.resize((S, S), Image.LANCZOS).convert("RGB")
    master.save(os.path.join(SRC, "icon-1024.png"))
    round_master = master.convert("RGBA")
    round_master.putalpha(circle_mask(S))
    round_master.save(os.path.join(SRC, "icon-round-1024.png"))

    # Legacy mipmaps
    densities = {
        "ldpi": 36, "mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192,
    }
    for dens, px in densities.items():
        d = os.path.join(RES, "mipmap-" + dens)
        os.makedirs(d, exist_ok=True)
        ic = master.resize((px, px), Image.LANCZOS)
        ic.save(os.path.join(d, "ic_launcher.png"))
        ic.save(os.path.join(d, "ic_launcher_beta.png"))
        rc = round_master.resize((px, px), Image.LANCZOS)
        rc.save(os.path.join(d, "ic_launcher_round.png"))
        rc.save(os.path.join(d, "ic_launcher_round_beta.png"))

    # Adaptive background (full-bleed, 432x432)
    adaptive_size = 432
    bg_adaptive = bg.resize((adaptive_size, adaptive_size), Image.LANCZOS)
    bg_adaptive.save(os.path.join(RES, "drawable-nodpi", "ic_launcher_adaptive_bg.png"))

    # Adaptive foreground (transparent emblem, centered, safe margins)
    emb_small = emblem.resize((adaptive_size, adaptive_size), Image.LANCZOS)
    fg = Image.new("RGBA", (adaptive_size, adaptive_size), (0, 0, 0, 0))
    layer_sz = 470
    emb_layer = emblem.resize((layer_sz, layer_sz), Image.LANCZOS)
    off = (adaptive_size - layer_sz) // 2
    fg.alpha_composite(emb_layer, (off, off))
    fg.save(os.path.join(RES, "drawable-nodpi", "ic_launcher_adaptive_foreground.png"))

    # Splash-ish preview strip
    preview = Image.new("RGB", (S + 300, S), (10, 12, 26))
    preview.paste(master, (0, 0))
    preview.paste(round_master.resize((300, 300), Image.LANCZOS), (S, 40), round_master.resize((300, 300), Image.LANCZOS))
    preview.save(os.path.join(SRC, "preview.png"))

    print("icon generated:", master.size)


if __name__ == "__main__":
    main()
