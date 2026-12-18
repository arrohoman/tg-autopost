"""The launch languages (PLAN.md, Starting values) and the Noto font, direction and layout tag for each."""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path

ASSETS = Path(__file__).resolve().parent / "assets"


@dataclass(frozen=True)
class Script:
    font: str
    rtl: bool = False


LATIN = Script("NotoSans.ttf")  # Latin with every Vietnamese mark, and Cyrillic
ARABIC = Script("NotoNaskhArabic.ttf", rtl=True)
CHINESE = Script("NotoSansSC.ttf")

# English first, then the owner's 10 (2026-12-19). Chinese is Simplified unless the owner says otherwise.
LANGUAGES: dict[str, tuple[Script, str]] = {
    "en": (LATIN, "en"),
    "es": (LATIN, "es"),
    "pt": (LATIN, "pt"),
    "vi": (LATIN, "vi"),
    "fil": (LATIN, "fil"),
    "zh": (CHINESE, "zh-Hans"),
    "ar": (ARABIC, "ar"),
    "ru": (LATIN, "ru"),
    "fr": (LATIN, "fr"),
    "zu": (LATIN, "zu"),
    "sw": (LATIN, "sw"),
}


def script_for(language: str) -> tuple[Script, str]:
    """The script and the layout language tag for a launch language. Anything else is refused, not guessed."""
    try:
        return LANGUAGES[language]
    except KeyError as error:
        raise ValueError(f"{language!r} is not a launch language") from error


def font_path(name: str) -> Path:
    path = ASSETS / name
    if not path.exists():
        raise FileNotFoundError(f"{name} is missing; run scripts/fetch_assets.py")
    return path
