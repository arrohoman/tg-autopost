"""Price text to whole minor units (cents), without floats."""

from __future__ import annotations

import re
from decimal import ROUND_HALF_UP, Decimal, InvalidOperation

SYMBOLS = {"$": "USD", "€": "EUR", "£": "GBP", "₹": "INR", "৳": "BDT", "₨": "PKR"}
_ISO = re.compile(r"\b([A-Z]{3})\b")
_NUMBER = re.compile(r"\d[\d.,\u00a0\u202f ]*\d|\d")


def parse_price(text: str | None, default_currency: str | None = None) -> tuple[int, str | None] | None:
    """Returns (minor units, currency or None) or None when the text holds no price.

    "$1,299.50" -> (129950, "USD"); "12,50 €" -> (1250, "EUR"); "1.299,50" -> (129950, None).
    """
    if not text:
        return None
    match = _NUMBER.search(text)
    if match is None:
        return None
    amount = _amount(match.group(0))
    if amount is None:
        return None
    return int((amount * 100).quantize(Decimal(1), rounding=ROUND_HALF_UP)), _currency(text) or default_currency


def _currency(text: str) -> str | None:
    for symbol, code in SYMBOLS.items():
        if symbol in text:
            return code
    iso = _ISO.search(text)
    return iso.group(1) if iso else None


def _amount(raw: str) -> Decimal | None:
    cleaned = re.sub(r"[\u00a0\u202f ]", "", raw)
    dots, commas = cleaned.count("."), cleaned.count(",")
    if dots and commas:
        decimal_sep = "." if cleaned.rfind(".") > cleaned.rfind(",") else ","
    elif dots or commas:
        sep = "." if dots else ","
        parts = cleaned.split(sep)
        # Repeated separators, or exactly three digits after a single one, are thousands.
        decimal_sep = None if len(parts) > 2 or len(parts[-1]) == 3 else sep
    else:
        decimal_sep = None
    if decimal_sep is None:
        digits = re.sub(r"[.,]", "", cleaned)
    else:
        whole, _, frac = cleaned.rpartition(decimal_sep)
        digits = re.sub(r"[.,]", "", whole) + "." + frac
    try:
        return Decimal(digits)
    except InvalidOperation:
        return None
