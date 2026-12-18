"""Golden-image tests per script (PLAN.md Sprint 6). Regenerate the golden files with UPDATE_GOLDEN=1 and look at
every one before committing: they are the proof that each script renders correctly."""

import io
import os
from pathlib import Path

import pytest
from PIL import Image, ImageChops

from autopost_helper import render

GOLDEN = Path(__file__).parent / "golden"
TEMPLATE = {
    "id": "golden",
    "version": 1,
    "size": [800, 500],
    "background": "#14213d",
    "boxes": [
        {"text": "{title}", "x": 40, "y": 40, "width": 720, "height": 220, "size": 64, "min_size": 28, "weight": 700,
         "color": "#ffffff", "align": "start"},
        {"text": "{price}", "x": 40, "y": 330, "width": 360, "height": 120, "size": 72, "min_size": 32, "weight": 800,
         "color": "#ffd166", "align": "start", "font": "latin"},
    ],
}
SAMPLES = {
    "en": "Game Coins 500, delivered at once",
    "ar": "عملات اللعبة ٥٠٠، تصل فورًا",
    "zh": "游戏币 500 个，即时到账",
    "vi": "Xu trò chơi 500, giao ngay lập tức",
    "ru": "Игровые монеты 500, доставка сразу",
    "fr": "Pièces de jeu 500, livrées tout de suite",
}
NAME = "0123456789abcdef.png"


def draw(tmp_path, language, title, template=TEMPLATE, **values):
    return render.render(template, language, {"title": title, "price": "$4.99", **values}, tmp_path, NAME)


def test_text_layout_is_available():
    # Without libraqm and FriBiDi, Arabic would not join or run right to left: that must fail, not pass quietly.
    assert render.has_text_layout()


@pytest.mark.parametrize("language", sorted(SAMPLES))
def test_each_script_matches_its_golden_image(tmp_path, language):
    out = Path(draw(tmp_path, language, SAMPLES[language])["path"])
    golden = GOLDEN / f"{language}.png"
    if os.environ.get("UPDATE_GOLDEN") == "1":
        golden.write_bytes(out.read_bytes())
    with Image.open(out) as got, Image.open(golden) as want:
        assert got.size == want.size
        diff = ImageChops.difference(got.convert("RGB"), want.convert("RGB")).convert("L")
        changed = sum(diff.histogram()[49:])
        # Allow for small anti-aliasing differences between FreeType builds, never for a different shape.
        assert changed <= 0.005 * got.width * got.height, f"{changed} pixels differ from {golden.name}"


def ink_box(path, region):
    with Image.open(path) as image:
        crop = image.convert("RGB").crop(region)
        background = Image.new("RGB", crop.size, (0x14, 0x21, 0x3D))
        return ImageChops.difference(crop, background).convert("L").point(lambda v: 255 if v > 48 else 0).getbbox()


def test_right_to_left_layout_is_mirrored(tmp_path):
    left = ink_box(draw(tmp_path / "en", "en", "Coins")["path"], (0, 0, 800, 260))
    right = ink_box(draw(tmp_path / "ar", "ar", "عملات")["path"], (0, 0, 800, 260))
    assert left[0] <= 45  # English starts at the left edge of the box
    assert right[2] >= 755  # Arabic starts at the right edge of the mirrored box


def test_arabic_is_joined_not_drawn_letter_by_letter(tmp_path):
    joined = Path(draw(tmp_path, "ar", "عملات")["path"])
    apart = Path(draw(tmp_path / "x", "ar", "ع م ل ا ت")["path"])
    # Joined letters take far less room than the same letters standing alone.
    assert (ink_box(joined, (0, 0, 800, 260))[2] - ink_box(joined, (0, 0, 800, 260))[0]) < (
        ink_box(apart, (0, 0, 800, 260))[2] - ink_box(apart, (0, 0, 800, 260))[0]
    )


def test_long_text_shrinks_to_fit_and_text_that_cannot_fit_is_refused(tmp_path):
    long_title = "Game Coins 500 " * 8
    assert draw(tmp_path, "en", long_title)["font_sizes"][0] < 64
    with pytest.raises(render.RenderError) as caught:
        draw(tmp_path, "en", long_title * 20)
    assert caught.value.code == "text_too_long"


def test_chinese_wraps_between_characters(tmp_path):
    result = draw(tmp_path, "zh", "游戏币即时到账" * 6)
    assert result["font_sizes"][0] <= 64  # it wrapped onto lines instead of failing


def test_placeholders_and_missing_values():
    assert render.placeholders(TEMPLATE) == {"title", "price"}
    without_price = {**TEMPLATE, "boxes": TEMPLATE["boxes"][:1]}
    assert render.placeholders(without_price) == {"title"}


@pytest.mark.parametrize(
    "language,values,name,code",
    [
        ("en", {"title": "x"}, NAME, "bad_request"),  # no price value
        ("hi", {"title": "x", "price": "$1"}, NAME, "bad_request"),  # not a launch language
        ("en", {"title": "x", "price": "$1"}, "../evil.png", "bad_request"),
    ],
)
def test_bad_requests_are_refused(tmp_path, language, values, name, code):
    with pytest.raises(render.RenderError) as caught:
        render.render(TEMPLATE, language, values, tmp_path, name)
    assert caught.value.code == code


def test_a_box_outside_the_image_is_a_bad_template(tmp_path):
    bad = {**TEMPLATE, "boxes": [{**TEMPLATE["boxes"][0], "x": 700}]}
    with pytest.raises(render.RenderError) as caught:
        draw(tmp_path, "en", "x", template=bad)
    assert caught.value.code == "bad_template"


def photo_with_metadata(path):
    image = Image.new("RGB", (64, 48), (200, 30, 30))
    exif = Image.Exif()
    exif[0x010F] = "SecretCam"  # Make
    exif[0x0131] = "Editor 1.0"  # Software
    image.save(path, "JPEG", exif=exif.tobytes(), comment=b"private note")


def test_a_background_photo_brings_no_metadata_and_must_be_in_the_templates_folder(tmp_path):
    folder = tmp_path / "templates"
    folder.mkdir()
    photo_with_metadata(folder / "bg.jpg")
    with_photo = {**TEMPLATE, "background": {"image": "bg.jpg"}}
    out = render.render(with_photo, "en", {"title": "x", "price": "$1"}, tmp_path / "out", NAME, templates_dir=folder)
    with Image.open(out["path"]) as image:
        assert not image.getexif() and "exif" not in image.info and "comment" not in image.info
    outside = {**TEMPLATE, "background": {"image": "../escape.jpg"}}
    with pytest.raises(render.RenderError):
        render.render(outside, "en", {"title": "x", "price": "$1"}, tmp_path / "out", NAME, templates_dir=folder)


def test_strip_metadata_removes_exif_and_comments(tmp_path):
    source = tmp_path / "in.jpg"
    photo_with_metadata(source)
    with Image.open(source) as before:
        assert before.getexif()
    result = render.strip_metadata(source, tmp_path / "out.jpg")
    data = Path(result["path"]).read_bytes()
    assert b"SecretCam" not in data and b"private note" not in data
    with Image.open(io.BytesIO(data)) as after:
        assert not after.getexif()
