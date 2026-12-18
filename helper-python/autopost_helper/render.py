"""Draws a product's image from a template, per language (PLAN.md Sprint 6).

A template is a JSON object:

    {"id": "coins-card", "version": 1, "size": [1080, 1080],
     "background": "#14213d"  or  {"image": "coins.png"},
     "boxes": [{"text": "{title}", "x": 80, "y": 120, "width": 920, "height": 260,
                "size": 84, "min_size": 40, "weight": 700, "color": "#ffffff", "align": "start",
                "line_spacing": 1.2, "font": "language" or "latin"}]}

- Text uses the language's Noto font ("latin" forces Noto Sans, for a price or a brand name), laid out by libraqm, so
  Arabic joins and runs right to left, Vietnamese marks stack and Chinese wraps between characters.
- Text that does not fit its box shrinks, step by step, down to "min_size". If it still does not fit, nothing is drawn:
  the template or the words must change. Text is never cut off.
- For a right-to-left language every box is mirrored (x from the right edge) and "start" means the right side.
- The saved file carries no metadata: the image is drawn fresh, and a background photo is copied pixel by pixel.
"""

from __future__ import annotations

import hashlib
import os
import re
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from . import fonts

# FriBiDi (Windows) sits with the fonts. Pillow looks for it on PATH when its layout module loads, so this comes first.
if sys.platform == "win32" and (fonts.ASSETS / "fribidi-0.dll").exists():
    os.environ["PATH"] = str(fonts.ASSETS) + os.pathsep + os.environ.get("PATH", "")

from PIL import Image, ImageColor, ImageDraw, ImageFont, ImageOps, features  # noqa: E402

PLACEHOLDER = re.compile(r"\{([a-z_]+)\}")
MAX_SIDE = 4096
SHRINK_STEP = 2
_NAME = re.compile(r"[0-9a-f]{16,64}\.png")


class RenderError(Exception):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message


@dataclass
class Box:
    text: str
    x: int
    y: int
    width: int
    height: int
    size: int
    min_size: int
    weight: int
    color: str
    align: str
    line_spacing: float
    font: str


def has_text_layout() -> bool:
    return bool(features.check_feature("raqm"))


def placeholders(template: dict[str, Any]) -> set[str]:
    """The values a template draws, e.g. {"title", "price"}. A template showing {price} re-renders when the price changes."""
    return {name for box in template.get("boxes", []) for name in PLACEHOLDER.findall(str(box.get("text", "")))}


def _boxes(template: dict[str, Any], width: int, height: int) -> list[Box]:
    boxes = []
    for raw in template.get("boxes", []):
        box = Box(
            text=str(raw["text"]),
            x=int(raw["x"]),
            y=int(raw["y"]),
            width=int(raw["width"]),
            height=int(raw["height"]),
            size=int(raw.get("size", 48)),
            min_size=int(raw.get("min_size", 24)),
            weight=int(raw.get("weight", 400)),
            color=str(raw.get("color", "#000000")),
            align=str(raw.get("align", "start")),
            line_spacing=float(raw.get("line_spacing", 1.2)),
            font=str(raw.get("font", "language")),
        )
        if box.align not in ("start", "center", "end") or box.font not in ("language", "latin"):
            raise RenderError("bad_template", f"unknown align or font in box {raw}")
        if box.x < 0 or box.y < 0 or box.x + box.width > width or box.y + box.height > height or box.min_size > box.size:
            raise RenderError("bad_template", f"box {raw} does not fit the image")
        ImageColor.getrgb(box.color)
        boxes.append(box)
    return boxes


def _font(path: Path, size: int, weight: int) -> ImageFont.FreeTypeFont:
    font = ImageFont.truetype(str(path), size, layout_engine=ImageFont.Layout.RAQM)
    try:
        axes = font.get_variation_axes()
    except OSError:
        return font  # not a variable font
    values = []
    for axis in axes:
        name = axis["name"].decode() if isinstance(axis["name"], bytes) else str(axis["name"])
        wanted = weight if name.lower() == "weight" else axis["default"]
        values.append(max(axis["minimum"], min(axis["maximum"], wanted)))
    font.set_variation_by_axes(values)
    return font


def _tokens(text: str, language: str) -> list[str]:
    if language == "zh":
        # Chinese wraps between characters; Latin words inside stay whole.
        return re.findall(r"[A-Za-z0-9.,$€%+\-]+|\s|.", text)
    return re.findall(r"\S+|\s+", text)


def _wrap(text: str, font: ImageFont.FreeTypeFont, width: int, language: str, direction: str, tag: str) -> list[str]:
    def length(s: str) -> float:
        return font.getlength(s, direction=direction, language=tag)

    lines: list[str] = []
    for paragraph in text.split("\n"):
        line = ""
        for token in _tokens(paragraph, language):
            candidate = line + token
            if not line or length(candidate.strip()) <= width:
                line = candidate
                continue
            lines.append(line.strip())
            line = token.lstrip()
        lines.append(line.strip())
    return lines


def _fit(box: Box, text: str, path: Path, language: str, direction: str, tag: str):
    for size in range(box.size, box.min_size - 1, -SHRINK_STEP):
        font = _font(path, size, box.weight)
        lines = _wrap(text, font, box.width, language, direction, tag)
        ascent, descent = font.getmetrics()
        line_height = int((ascent + descent) * box.line_spacing)
        too_wide = any(font.getlength(line, direction=direction, language=tag) > box.width for line in lines)
        if not too_wide and line_height * len(lines) <= box.height:
            return font, lines, line_height
    raise RenderError("text_too_long", f"{text!r} does not fit its box even at size {box.min_size}")


def _background(template: dict[str, Any], size: tuple[int, int], templates_dir: Path | None) -> Image.Image:
    background = template.get("background", "#ffffff")
    if isinstance(background, str):
        return Image.new("RGB", size, ImageColor.getrgb(background))
    if templates_dir is None:
        raise RenderError("bad_template", "an image background needs the templates folder")
    root = templates_dir.resolve()
    path = (root / str(background["image"])).resolve()
    if not path.is_relative_to(root) or not path.is_file():
        raise RenderError("bad_template", "the background image must be a file inside the templates folder")
    with Image.open(path) as source:
        upright = ImageOps.exif_transpose(source).convert("RGB")
        fitted = ImageOps.fit(upright, size)
    # A fresh image with only the pixels: no EXIF, no colour profile, no text chunks come along.
    clean = Image.new("RGB", size)
    clean.paste(fitted)
    return clean


def render(
    template: dict[str, Any],
    language: str,
    values: dict[str, str],
    out_dir: Path,
    name: str,
    templates_dir: Path | None = None,
) -> dict[str, Any]:
    if not has_text_layout():
        raise RenderError("no_text_layout", "Pillow has no libraqm/FriBiDi here, so complex scripts cannot be laid out")
    if not _NAME.fullmatch(name):
        raise RenderError("bad_request", "the file name must be the image key")
    width, height = (int(v) for v in template["size"])
    if not (0 < width <= MAX_SIDE and 0 < height <= MAX_SIDE):
        raise RenderError("bad_template", "image size out of range")
    try:
        script, tag = fonts.script_for(language)
    except ValueError as error:
        raise RenderError("bad_request", str(error)) from error
    direction = "rtl" if script.rtl else "ltr"
    missing = placeholders(template) - values.keys()
    if missing:
        raise RenderError("bad_request", f"no value for {sorted(missing)}")

    image = _background(template, (width, height), templates_dir)
    draw = ImageDraw.Draw(image)
    sizes = []
    for box in _boxes(template, width, height):
        text = PLACEHOLDER.sub(lambda m: values[m.group(1)], box.text)
        font_file = fonts.LATIN.font if box.font == "latin" else script.font
        box_direction = "ltr" if box.font == "latin" else direction
        font, lines, line_height = _fit(box, text, fonts.font_path(font_file), language, box_direction, tag)
        x0 = width - box.x - box.width if script.rtl else box.x  # mirrored layout for right-to-left languages
        start_is_right = script.rtl
        for i, line in enumerate(lines):
            line_width = font.getlength(line, direction=box_direction, language=tag)
            if box.align == "center":
                x = x0 + (box.width - line_width) / 2
            elif (box.align == "start") != start_is_right:
                x = x0
            else:
                x = x0 + box.width - line_width
            draw.text((x, box.y + i * line_height), line, font=font, fill=box.color, direction=box_direction, language=tag)
        sizes.append(font.size)

    out_dir.mkdir(parents=True, exist_ok=True)
    target = out_dir / name
    partial = out_dir / (name + ".part")
    image.save(partial, "PNG", optimize=True)
    os.replace(partial, target)
    return {
        "path": str(target),
        "width": width,
        "height": height,
        "sha256": hashlib.sha256(target.read_bytes()).hexdigest(),
        "font_sizes": sizes,
    }


def strip_metadata(source: Path, target: Path) -> dict[str, Any]:
    """A product photo, upright and with every piece of metadata (EXIF, GPS, profiles, comments) removed."""
    with Image.open(source) as original:
        upright = ImageOps.exif_transpose(original)
        mode = "RGBA" if upright.mode in ("RGBA", "LA", "P") else "RGB"
        pixels = upright.convert(mode)
    clean = Image.new(mode, pixels.size)
    clean.paste(pixels)
    target.parent.mkdir(parents=True, exist_ok=True)
    partial = target.with_name(target.name + ".part")
    if mode == "RGB" and target.suffix.lower() in (".jpg", ".jpeg"):
        clean.save(partial, "JPEG", quality=90, optimize=True)
    else:
        clean.save(partial, "PNG", optimize=True)
    os.replace(partial, target)
    return {"path": str(target), "width": clean.width, "height": clean.height}
