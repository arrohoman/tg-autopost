"""Price text to whole minor units (cents), without floats.

A price is the number written next to a currency sign or code ("$4.99", "0.99 USD"). Other numbers in the text (a
"500 Diamonds" pack size) are never the price. If the text holds several different prices, or a number with no currency
next to it among other numbers, there is no price: a wrong price is worse than none (CLAUDE.md guardrail 14).
"""

from __future__ import annotations

import re
from decimal import ROUND_HALF_UP, Decimal, InvalidOperation

SYMBOLS = {"$": "USD", "€": "EUR", "£": "GBP", "₹": "INR", "৳": "BDT", "₨": "PKR"}
# Only currencies with two decimals, so "1.299 KWD" can never be read as 1299.
CODES = frozenset(
    "USD EUR GBP INR BDT PKR AUD CAD NZD CHF SEK NOK DKK PLN CZK HUF RON TRY AED SAR EGP ZAR NGN KES GHS BRL MXN ARS CLP COP PEN"
    " SGD MYR THB PHP IDR CNY HKD TWD RUB UAH ILS QAR".split(),
)
# A number: digits with an optional decimal part, or thousands groups of exactly three digits. A plain space is never a
# thousands separator (only the no-break spaces are), and a number never runs into more digits, so "$12.99, 500 coins"
# and "$12.99 2 left" read as 12.99.
_NUMBER = r"(?<![\d.,])(?:\d{1,3}(?:[.,\u00a0\u202f]\d{3})+(?:[.,]\d{1,2})?|\d+(?:[.,]\d{1,2})?)(?![\d]|[.,]\d)"
_SYMBOL = "|".join(re.escape(s) for s in SYMBOLS)
_CODE = "|".join(sorted(CODES))
# A sign is not a symbol when a letter sits in front of it ("C$" is Canadian dollars, not US).
_BEFORE = re.compile(rf"(?<![A-Za-z])(?:(?P<sym>{_SYMBOL})|\b(?P<code>{_CODE})\b)\s?(?P<num>{_NUMBER})")
_AFTER = re.compile(rf"(?P<num>{_NUMBER})\s?(?:(?P<sym>{_SYMBOL})|\b(?P<code>{_CODE})\b)")
_BARE = re.compile(_NUMBER)


def parse_price(text: str | None, default_currency: str | None = None) -> tuple[int, str | None] | None:
    """Returns (minor units, currency or None) or None when the text holds no clear price.

    "$1,299.50" -> (129950, "USD"); "12,50 €" -> (1250, "EUR"); "500 Diamonds - $4.99" -> (499, "USD");
    "PUBG 60 UC 5" -> None; "9.99" -> (999, None) (the caller's default currency applies).
    """
    if not text:
        return None
    found = {(m.group("num"), _currency(m)) for pattern in (_BEFORE, _AFTER) for m in pattern.finditer(text)}
    amounts = {(_amount(num), cur) for num, cur in found}
    amounts.discard((None, None))
    if len(amounts) == 1:
        amount, currency = next(iter(amounts))
        return _minor(amount), currency
    if amounts:
        return None
    # A number with no currency is a price only when it is all the text says ("9.99"), never when words come with it.
    if _BARE.fullmatch(text.strip()) is None:
        return None
    amount = _amount(text.strip())
    return (_minor(amount), default_currency) if amount is not None else None


def _currency(match: re.Match[str]) -> str:
    return SYMBOLS[match.group("sym")] if match.group("sym") else match.group("code")


def _minor(amount: Decimal | None) -> int:
    assert amount is not None
    return int((amount * 100).quantize(Decimal(1), rounding=ROUND_HALF_UP))


def _amount(raw: str) -> Decimal | None:
    cleaned = re.sub(r"[\u00a0\u202f]", "", raw)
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
