"""Crisp supersampled app icon & UI badge renderer using Pillow."""

from __future__ import annotations

from pathlib import Path

from PIL import Image, ImageDraw


def _hex_rgba(hex_color: str, alpha: int = 255) -> tuple[int, int, int, int]:
    h = hex_color.lstrip("#")
    return (int(h[0:2], 16), int(h[2:4], 16), int(h[4:6], 16), alpha)


def generate_app_icon_image(size: int = 256, accent: str = "#6C63FF") -> Image.Image:
    """Render the AndroPC rounded-square badge with bidirectional transfer arrows."""
    scale = 4
    s = size * scale
    img = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    draw = ImageDraw.Draw(img)

    pad = int(s * 0.06)
    radius = int(s * 0.24)
    # Background squircle
    draw.rounded_rectangle(
        (pad, pad, s - pad, s - pad),
        radius=radius,
        fill=_hex_rgba("#12131A"),
        outline=_hex_rgba(accent),
        width=max(4, int(s * 0.035)),
    )

    # Inner accent glow ring
    inset = int(s * 0.14)
    draw.rounded_rectangle(
        (inset, inset, s - inset, s - inset),
        radius=int(radius * 0.78),
        fill=_hex_rgba(accent, 34),
    )

    # Top-right arrow (PC -> Android) in accent
    ac = _hex_rgba(accent)
    wh = (245, 245, 247, 255)
    gr = (48, 209, 88, 255)
    stroke = max(6, int(s * 0.07))

    # Rightward arrow (upper)
    y1 = int(s * 0.37)
    x_l = int(s * 0.26)
    x_r = int(s * 0.74)
    head = int(s * 0.12)
    draw.line((x_l, y1, x_r - int(head * 0.3), y1), fill=ac, width=stroke)
    draw.polygon([(x_r, y1), (x_r - head, y1 - head), (x_r - head, y1 + head)], fill=ac)

    # Leftward arrow (lower)
    y2 = int(s * 0.63)
    draw.line((x_l + int(head * 0.3), y2, x_r, y2), fill=wh, width=stroke)
    draw.polygon([(x_l, y2), (x_l + head, y2 - head), (x_l + head, y2 + head)], fill=wh)

    # Small security shield dot at bottom-right corner of inner card
    dot_r = int(s * 0.055)
    cx, cy = int(s * 0.77), int(s * 0.77)
    draw.ellipse((cx - dot_r, cy - dot_r, cx + dot_r, cy + dot_r), fill=gr)

    return img.resize((size, size), Image.Resampling.LANCZOS)


def generate_qr_image(payload: str, size: int = 210) -> Image.Image:
    """Render a crisp high-contrast black-on-white QR code with quiet zone for fast mobile scanning."""
    import qrcode

    qr = qrcode.QRCode(
        version=None,
        error_correction=qrcode.constants.ERROR_CORRECT_M,
        box_size=8,
        border=3,
    )
    qr.add_data(payload)
    qr.make(fit=True)
    img = qr.make_image(fill_color="#000000", back_color="#FFFFFF").convert("RGB")
    return img.resize((size, size), Image.Resampling.NEAREST)


def ensure_app_assets(assets_dir: Path) -> tuple[Path, Path]:
    """Ensure icon.png and multi-size icon.ico exist inside assets_dir."""
    assets_dir.mkdir(parents=True, exist_ok=True)
    png_path = assets_dir / "icon.png"
    ico_path = assets_dir / "icon.ico"
    if not png_path.exists() or not ico_path.exists():
        img = generate_app_icon_image(256)
        img.save(png_path, format="PNG")
        img.save(
            ico_path,
            format="ICO",
            sizes=[(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)],
        )
    return ico_path, png_path
