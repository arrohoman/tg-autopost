"""Language detection for a group's sampled messages (PLAN.md Sprint 7). Runs on this PC with lingua.

Only totals leave this module: how many messages were in each language, and how many could not be told. The message
texts are never stored, logged or returned (CLAUDE.md guardrail 10).
"""

from __future__ import annotations

from collections import Counter
from functools import lru_cache
from typing import Any

MAX_MESSAGES = 200
MIN_LETTERS = 3


@lru_cache(maxsize=1)
def _detector():
    from lingua import LanguageDetectorBuilder

    # All languages, so a language the app does not post in counts as itself, never as the nearest launch language.
    return LanguageDetectorBuilder.from_all_languages().with_minimum_relative_distance(0.1).build()


def _code(language) -> str:
    return language.iso_code_639_1.name.lower()


def detect_totals(texts: list[str]) -> dict[str, Any]:
    """Counts per ISO 639-1 code ("tl" is Filipino/Tagalog), plus "undetermined" for messages too short or too unclear."""
    detector = _detector()
    totals: Counter[str] = Counter()
    undetermined = 0
    for text in texts[:MAX_MESSAGES]:
        if sum(ch.isalpha() for ch in text) < MIN_LETTERS:
            undetermined += 1
            continue
        language = detector.detect_language_of(text)
        if language is None:
            undetermined += 1
        else:
            totals[_code(language)] += 1
    return {"totals": dict(totals), "undetermined": undetermined, "sampled": min(len(texts), MAX_MESSAGES)}
