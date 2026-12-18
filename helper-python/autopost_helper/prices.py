"""Price text to whole minor units (cents), without floats.

A price is written the usual way: a currency sign or code right next to one number, "$12.99", "12.99 USD", "€4,99".
Anything else gives no price, because a wrong price is worse than none (CLAUDE.md guardrail 14):

- other numbers in the text ("500 Diamonds - $4.99") are never the price;
- a number with spaces inside it, or next to another number across a space ("1 299,00 €", "$ 12 99", "$12.99 2 left"),
  is not a price: thousands are written with "," or ".";
- a range ("$4.99-9.99"), or several different prices in one text, is not a price;
- only currencies with two decimals are known, so "1.299 KWD" can never be read as 1299.

The Kotlin side (core/domain PriceText.kt) follows the same rules; both test suites share the same examples.
"""

from __future__ import annotations

import re
from decimal import ROUND_HALF_UP, Decimal, InvalidOperation

SYMBOLS = {"$": "USD", "€": "EUR", "£": "GBP", "₹": "INR", "৳": "BDT", "₨": "PKR"}
CODES = frozenset(
    "USD EUR GBP INR BDT PKR AUD CAD NZD CHF SEK NOK DKK PLN CZK HUF RON TRY AED SAR EGP ZAR NGN KES GHS BRL MXN ARS CLP COP PEN"
    " SGD MYR THB PHP IDR CNY HKD TWD RUB UAH ILS QAR".split(),
)
_GAP = "[ \u00a0\u202f]"
_SYMBOL = "|".join(re.escape(s) for s in SYMBOLS)
_CODE = "|".join(sorted(CODES))
# Not the second end of a range: no number and dash right before ("4.99-", "4.99 - ").
_NOT_AFTER_RANGE = "(?<![0-9][-–])(?<![0-9] [-–])(?<![0-9][-–] )(?<![0-9] [-–] )"
# One number: digits with up to two decimals, or thousands in groups of three after "," or ".". It may not touch other
# digits or sit next to another number across a space ("1 299", "$12 99"), and may not be one end of a range ("4.99-9.99").
_NUMBER = (
    rf"(?<![0-9.,])(?<![0-9]{_GAP}){_NOT_AFTER_RANGE}"
    r"(?:[0-9]{1,3}(?:[.,][0-9]{3})+(?:[.,][0-9]{1,2})?|[0-9]+(?:[.,][0-9]{1,2})?)"
    rf"(?![0-9]|[.,][0-9])(?!{_GAP}[0-9])(?! ?[-–] ?(?:{_SYMBOL})? ?[0-9])"
)
# A sign is not a symbol when a letter sits in front of it ("C$" is Canadian dollars, not US).
_BEFORE = re.compile(rf"(?<![A-Za-z]){_NOT_AFTER_RANGE}(?:(?P<sym>{_SYMBOL})|\b(?P<code>{_CODE})\b){_GAP}?(?P<num>{_NUMBER})")
_AFTER = re.compile(rf"(?P<num>{_NUMBER}){_GAP}?(?:(?P<sym>{_SYMBOL})|\b(?P<code>{_CODE})\b)")
_BARE = re.compile(_NUMBER)
_DIGITS = re.compile("[0-9]")
_MACHINE = re.compile(r"[0-9]+(?:\.[0-9]+)?")


def parse_price(text: str | None, default_currency: str | None = None) -> tuple[int, str | None] | None:
    """Returns (minor units, currency or None) or None when the text holds no clear price.

    "$12.99" -> (1299, "USD"); "12,50 €" -> (1250, "EUR"); "500 Diamonds - $4.99" -> (499, "USD");
    "1 299,00 €" -> None; "9.99" -> (999, default_currency).
    """
    found = _find(text, default_currency)
    return (found[0], found[1]) if found else None


def parse_price_field(text: str | None, default_currency: str | None = None) -> tuple[int, str | None] | None:
    """For a field that should hold only a price (a page's price element): the price must account for every digit in it,
    so markup like <span>$</span>12<sup>99</sup> ("$ 12 99") gives no price instead of $12.00."""
    found = _find(text, default_currency)
    if not found or text is None:
        return None
    return (found[0], found[1]) if len(_DIGITS.findall(text)) == len(_DIGITS.findall(found[2])) else None


def parse_machine_price(value: object, currency: object) -> tuple[int, str] | None:
    """A price in machine form (schema.org offers.price, product:price:amount): "." is always the decimal point."""
    code = str(currency or "").strip().upper()
    text = str(value if value is not None else "").strip()
    if code not in CODES or not _MACHINE.fullmatch(text):
        return None
    cents = Decimal(text) * 100
    if cents != cents.to_integral_value() or cents > MAX_MINOR:
        return None
    return int(cents), code


def _find(text: str | None, default_currency: str | None) -> tuple[int, str | None, str] | None:
    if not text:
        return None
    found = {(m.group("num"), _currency(m)) for pattern in (_BEFORE, _AFTER) for m in pattern.finditer(text)}
    amounts = {}
    for number, currency in found:
        amount = _amount(number)
        if amount is not None:
            amounts.setdefault((amount, currency), number)
    if len(amounts) == 1:
        (amount, currency), number = next(iter(amounts.items()))
        minor = _minor(amount)
        return (minor, currency, number) if minor is not None else None
    if amounts:
        return None
    # A number with no currency is a price only when it is all the text says ("9.99"), and only with a known currency.
    stripped = text.strip()
    if _BARE.fullmatch(stripped) is None or (default_currency is not None and default_currency not in CODES):
        return None
    amount = _amount(stripped)
    minor = _minor(amount) if amount is not None else None
    return (minor, default_currency, stripped) if minor is not None else None


def _currency(match: re.Match[str]) -> str:
    return SYMBOLS[match.group("sym")] if match.group("sym") else match.group("code")


MAX_MINOR = 1_000_000_000_000  # the same limit as Money.MAX_MINOR in Kotlin


def _minor(amount: Decimal | None) -> int | None:
    assert amount is not None
    minor = int((amount * 100).quantize(Decimal(1), rounding=ROUND_HALF_UP))
    return minor if minor <= MAX_MINOR else None


def _amount(raw: str) -> Decimal | None:
    dots, commas = raw.count("."), raw.count(",")
    if dots and commas:
        decimal_sep = "." if raw.rfind(".") > raw.rfind(",") else ","
    elif dots or commas:
        sep = "." if dots else ","
        parts = raw.split(sep)
        # Repeated separators, or exactly three digits after a single one, are thousands.
        decimal_sep = None if len(parts) > 2 or len(parts[-1]) == 3 else sep
    else:
        decimal_sep = None
    if decimal_sep is None:
        digits = re.sub(r"[.,]", "", raw)
    else:
        whole, _, frac = raw.rpartition(decimal_sep)
        digits = re.sub(r"[.,]", "", whole) + "." + frac
    try:
        return Decimal(digits)
    except InvalidOperation:
        return None
