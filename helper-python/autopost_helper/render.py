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
import json
import os
import re
import sys
import uuid
import warnings
from dataclasses import dataclass
from pathlib import Path, PurePath
from typing import Any

from . import __version__, fonts


def _load_fribidi() -> None:
    """Loads FriBiDi (Windows) by its full path, after checking its SHA-256, before Pillow's layout module asks for it by
    name: a DLL of the same name planted in the working folder can then never be the one used."""
    if sys.platform != "win32":
        return
    dll = fonts.ASSETS / "fribidi-0.dll"
    if not dll.exists():
        return
    manifest = json.loads((fonts.ASSETS / "assets.json").read_text(encoding="utf-8"))
    if hashlib.sha256(dll.read_bytes()).hexdigest() != manifest["fribidi"]["dll_sha256"]:
        raise RuntimeError("fribidi-0.dll does not match its SHA-256; it is not loaded")
    import ctypes

    ctypes.WinDLL(str(dll))
    os.environ["PATH"] = str(fonts.ASSETS) + os.pathsep + os.environ.get("PATH", "")


_load_fribidi()

from PIL import Image, ImageColor, ImageDraw, ImageFont, ImageOps, features  # noqa: E402

# Photos: only these formats, and nothing over 40 megapixels (a decompression bomb is refused, not just warned about).
PHOTO_FORMATS = ["JPEG", "PNG", "WEBP", "GIF"]
Image.MAX_IMAGE_PIXELS = 40_000_000

PLACEHOLDER = re.compile(r"\{([a-z_]+)\}")
MAX_SIDE = 4096
SHRINK_STEP = 2
_NAME = re.compile(r"[0-9a-f]{16,64}\.png")


# Chinese lines never start with closing punctuation or end with opening punctuation.
_NO_LINE_START = set("，。、！？；：）」』】》〉,.!?;:)")
_NO_LINE_END = set("（「『【《〈(")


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
        if not isinstance(raw, dict) or not isinstance(raw.get("text"), str):
            raise RenderError("bad_template", "every box needs a text")
        try:
            box = _box(raw)
        except (KeyError, TypeError, ValueError) as error:
            raise RenderError("bad_template", f"box {raw} is not valid") from error
        if box.size <= 0 or box.min_size <= 0 or box.width <= 0 or box.height <= 0 or box.line_spacing <= 0:
            raise RenderError("bad_template", f"box {raw} has a size of zero or less")
        if box.align not in ("start", "center", "end") or box.font not in ("language", "latin"):
            raise RenderError("bad_template", f"unknown align or font in box {raw}")
        if box.x < 0 or box.y < 0 or box.x + box.width > width or box.y + box.height > height or box.min_size > box.size:
            raise RenderError("bad_template", f"box {raw} does not fit the image")
        try:
            ImageColor.getrgb(box.color)
        except ValueError as error:
            raise RenderError("bad_template", f"box {raw} has an unknown colour") from error
        boxes.append(box)
    return boxes


def _box(raw: dict[str, Any]) -> Box:
    return Box(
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
            # Closing punctuation stays with the line before it, even if that makes the line too wide (the text shrinks).
            if not line or length(candidate.strip()) <= width or token in _NO_LINE_START:
                line = candidate
                continue
            carried = ""
            while line and line[-1] in _NO_LINE_END:  # opening punctuation moves down with what it opens
                carried = line[-1] + carried
                line = line[:-1]
            lines.append(line.strip())
            line = carried + token.lstrip()
        lines.append(line.strip())
    return [line for line in lines if line] or [""]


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


def _photo_name(name: str) -> str:
    """A background photo is a plain file name inside the templates folder: no folders, drives, UNC names or "..", checked
    before anything touches the disk (a UNC name would otherwise open a network connection)."""
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,120}", name) or ".." in name or PurePath(name).name != name:
        raise RenderError("bad_template", "the background must be a plain file name inside the templates folder")
    return name


def _open_photo(path: Path) -> Image.Image:
    try:
        with warnings.catch_warnings():
            # Over the limit is refused, not just warned about, whatever warning filters the caller has set.
            warnings.simplefilter("error", Image.DecompressionBombWarning)
            return Image.open(path, formats=PHOTO_FORMATS)
    except (Image.UnidentifiedImageError, Image.DecompressionBombError, Image.DecompressionBombWarning) as error:
        raise RenderError("bad_photo", f"{path.name} is not a photo the app accepts (JPEG, PNG, WEBP or GIF up to 40 MP)") from error


def _background(template: dict[str, Any], size: tuple[int, int], templates_dir: Path | None) -> Image.Image:
    background = template.get("background", "#ffffff")
    if isinstance(background, str):
        try:
            return Image.new("RGB", size, ImageColor.getrgb(background))
        except ValueError as error:
            raise RenderError("bad_template", "unknown background colour") from error
    if templates_dir is None or not isinstance(background, dict):
        raise RenderError("bad_template", "an image background needs the templates folder")
    name = _photo_name(str(background.get("image", "")))
    expected = str(background.get("sha256", ""))
    root = templates_dir.resolve()
    path = (root / name).resolve()
    if not path.is_relative_to(root) or not path.is_file():
        raise RenderError("bad_template", "the background image must be a file inside the templates folder")
    # The photo is part of the approved template version: a changed file is refused until the template is saved again.
    if hashlib.sha256(path.read_bytes()).hexdigest() != expected:
        raise RenderError("template_changed", f"{name} changed since the template was saved; save the template again")
    with _open_photo(path) as source:
        upright = ImageOps.exif_transpose(source).convert("RGB")
        fitted = ImageOps.fit(upright, size)
    # A fresh image with only the pixels: no EXIF, XMP, colour profile, GPS or text chunks come along.
    clean = Image.new("RGB", size)
    clean.paste(fitted)
    return clean


def renderer_id() -> str:
    """Everything that changes how an image looks: this helper's version, Pillow and its layout libraries, and the fonts.
    It is part of every image key, so an update draws images again instead of reusing ones drawn the old way."""
    manifest_path = fonts.ASSETS / "assets.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8")) if manifest_path.exists() else {}
    parts = [
        __version__,
        Image.__version__,
        str(features.version_feature("raqm")),
        str(features.version_feature("fribidi")),
        str(features.version_feature("harfbuzz")),
        *sorted(f["sha256"] for f in manifest.get("fonts", []) if f["file"].endswith(".ttf")),
    ]
    return hashlib.sha256("\n".join(parts).encode("utf-8")).hexdigest()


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
    try:
        width, height = (int(v) for v in template["size"])
    except (KeyError, TypeError, ValueError) as error:
        raise RenderError("bad_template", "the template needs a size of two numbers") from error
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
    partial = out_dir / f"{name}.{uuid.uuid4().hex}.part"  # two jobs drawing the same image never share a temp file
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
    with _open_photo(source) as original:
        upright = ImageOps.exif_transpose(original)
        mode = "RGBA" if upright.mode in ("RGBA", "LA", "P") else "RGB"
        pixels = upright.convert(mode)
    clean = Image.new(mode, pixels.size)
    clean.paste(pixels)
    target.parent.mkdir(parents=True, exist_ok=True)
    partial = target.with_name(f"{target.name}.{uuid.uuid4().hex}.part")
    if mode == "RGB" and target.suffix.lower() in (".jpg", ".jpeg"):
        clean.save(partial, "JPEG", quality=90, optimize=True)
    else:
        clean.save(partial, "PNG", optimize=True)
    os.replace(partial, target)
    return {"path": str(target), "width": clean.width, "height": clean.height}
