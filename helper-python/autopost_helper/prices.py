"""Price text to whole minor units (cents), without floats.

A price is written the usual way: a currency sign or code right next to one well-formed number, "$12.99",
"12.99 USD", "€4,99", "$1,299.50", "1.299,50 EUR". Anything else gives no price, because a wrong price is worse than
none (CLAUDE.md guardrail 14). In particular:

- the number is well formed: no leading zeros, thousands in groups of three with one separator throughout, and a decimal
  part of exactly two digits after the other separator ("$1,000,00", "$0.999", "$4.5" are not prices);
- it does not touch any other number: no spaces or other marks inside it ("1 299,00", "CHF 1'234.50", "$12½"), and no
  other number joined to it ("$4.99/9.99", "$12.99 2 left" is fine only because a space separates them);
- it is not one end of a range ("$4.99-9.99", "$4.99 to 9.99", "$4.99~9.99");
- the text names one currency only ("$12.99 (CAD)" and "C$ 12.99" are not prices), and only currencies with two
  decimals are known, so "1.299 KWD" is never 1299;
- several different prices in one text are not a price.

The Kotlin side (core/domain PriceText.kt) follows the same rules, and both test suites read the same table of examples
(tests/price_cases.json).
"""

from __future__ import annotations

import re
import unicodedata
from decimal import Decimal

SYMBOLS = {"$": "USD", "€": "EUR", "£": "GBP", "₹": "INR", "৳": "BDT", "₨": "PKR"}
CODES = frozenset(
    "USD EUR GBP INR BDT PKR AUD CAD NZD CHF SEK NOK DKK PLN CZK HUF RON TRY AED SAR EGP ZAR NGN KES GHS BRL MXN ARS CLP COP PEN"
    " SGD MYR THB PHP IDR CNY HKD TWD RUB UAH ILS QAR".split(),
)
MAX_MINOR = 1_000_000_000_000  # the same limit as Money.MAX_MINOR in Kotlin

_GAP = "[ \u00a0\u202f]"
# Spelled out, so Python and Kotlin (whose \s and \S differ on no-break spaces) mean the same thing.
_WS = "[ \t\r\n\u00a0\u202f\u2009]"
_NWS = "[^ \t\r\n\u00a0\u202f\u2009]"
_SYMBOL = "|".join(re.escape(s) for s in SYMBOLS)
_CODE = "|".join(sorted(CODES))
_CODE_WORD = rf"(?<![A-Za-z0-9_])(?:{_CODE})(?![A-Za-z0-9_])"
# A well-formed number: "1,299.50" or "1.299,50" (thousands), or "1299", "12.99", "12,99".
_NUMBER = (
    r"(?:[1-9][0-9]{0,2}(?:,[0-9]{3})+(?:\.[0-9]{2})?"
    r"|[1-9][0-9]{0,2}(?:\.[0-9]{3})+(?:,[0-9]{2})?"
    r"|(?:0|[1-9][0-9]*)(?:[.,][0-9]{2})?)"
    r"(?![0-9]|[.,][0-9])"
)
# A sign is not a symbol when a letter sits right in front of it ("C$" is Canadian dollars, not US).
_SIGN = rf"(?<![A-Za-z])(?P<sym>{_SYMBOL})"
_CODE_GROUP = rf"(?P<code>{_CODE_WORD})"
_BEFORE = re.compile(rf"(?:{_SIGN}|{_CODE_GROUP}){_GAP}?(?P<num>{_NUMBER})")
_AFTER = re.compile(rf"(?<![0-9.,])(?P<num>{_NUMBER}){_GAP}?(?:(?P<sym>{_SYMBOL})|(?P<code>{_CODE_WORD}))")
_BARE = re.compile(_NUMBER)
_ANY_CODE = re.compile(_CODE_WORD)
_ANY_SIGN = re.compile(rf"(?P<letter>[A-Za-z])?(?P<sym>{_SYMBOL})")
_RANGE_AFTER = re.compile(rf"{_WS}*(?:-|–|—|~|(?i:to)(?![A-Za-z])){_WS}*(?:{_SYMBOL}|{_CODE})?{_WS}*[0-9]")
_RANGE_BEFORE = re.compile(rf"[0-9]{_WS}*(?:-|–|—|~|(?<![A-Za-z])(?i:to)){_WS}*$")
_RUN_AFTER = re.compile(rf"{_NWS}*")
_RUN_BEFORE = re.compile(rf"{_NWS}*$")
_GAP_DIGIT_AFTER = re.compile(rf"{_GAP}{_NWS}*[0-9]")
_DIGIT_GAP_BEFORE = re.compile(rf"[0-9]{_NWS}*{_GAP}$")
_UNKNOWN = "?"


def _is_number_char(ch: str) -> bool:
    return unicodedata.category(ch) in ("Nd", "No", "Nl")


def parse_price(text: str | None, default_currency: str | None = None) -> tuple[int, str | None] | None:
    """Returns (minor units, currency or None) or None when the text holds no clear price.

    "$12.99" -> (1299, "USD"); "12,50 €" -> (1250, "EUR"); "500 Diamonds - $4.99" -> (499, "USD");
    "1 299,00 €" -> None; "9.99" -> (999, default_currency).
    """
    found = _find(text, default_currency)
    return (found[0], found[1]) if found else None


def parse_price_field(text: str | None, default_currency: str | None = None) -> tuple[int, str | None] | None:
    """For a field that should hold only a price (a page's price element): the price must account for every digit in it,
    so markup like <span>$</span>12<sup>99</sup> ("$ 12 99") or "Was $15, now $12.99" gives no price."""
    found = _find(text, default_currency)
    if not found or text is None:
        return None
    every_digit = sum(1 for ch in text if _is_number_char(ch))
    return (found[0], found[1]) if every_digit == sum(1 for ch in found[2] if ch.isdigit()) else None


def parse_machine_price(value: object, currency: object) -> tuple[int, str] | None:
    """A price in machine form (schema.org offers.price, product:price:amount): "." is always the decimal point."""
    code = str(currency or "").strip().upper()
    text = str(value if value is not None else "").strip()
    if code not in CODES or not re.fullmatch(r"[0-9]+(?:\.[0-9]+)?", text):
        return None
    cents = Decimal(text) * 100
    if cents != cents.to_integral_value() or cents > MAX_MINOR:
        return None
    return int(cents), code


def _currencies_named(text: str) -> set[str]:
    named = {m.group(0) for m in _ANY_CODE.finditer(text)}
    for m in _ANY_SIGN.finditer(text):
        named.add(_UNKNOWN if m.group("letter") else SYMBOLS[m.group("sym")])
    return named


def _stands_alone(text: str, match: re.Match[str]) -> bool:
    """The number touches no other number (across marks, or across one space: "1 299", "$12 99") and is not one end of
    a range."""
    start, end = match.span("num")
    after = _RUN_AFTER.match(text, end).group(0)
    before = _RUN_BEFORE.search(text[:start]).group(0)
    if any(_is_number_char(ch) for ch in after + before):
        return False
    if _GAP_DIGIT_AFTER.match(text, end) or _DIGIT_GAP_BEFORE.search(text[:start]):
        return False
    ranged = any(_RANGE_AFTER.match(text, at) for at in (end, match.end()))
    return not ranged and not _RANGE_BEFORE.search(text[: match.start()]) and not _RANGE_BEFORE.search(text[:start])


def _find(text: str | None, default_currency: str | None) -> tuple[int, str | None, str] | None:
    if not text:
        return None
    found: dict[tuple[int, str], str] = {}
    for pattern in (_BEFORE, _AFTER):
        for m in pattern.finditer(text):
            if not _stands_alone(text, m):
                continue
            currency = SYMBOLS[m.group("sym")] if m.group("sym") else m.group("code")
            minor = _minor(m.group("num"))
            if minor is not None:
                found.setdefault((minor, currency), m.group("num"))
    if found:
        if len(found) != 1 or len(_currencies_named(text)) != 1:
            return None
        (minor, currency), number = next(iter(found.items()))
        return minor, currency, number
    # A number with no currency is a price only when it is all the text says, and only with a known currency.
    stripped = text.strip()
    if _BARE.fullmatch(stripped) is None or (default_currency is not None and default_currency not in CODES):
        return None
    minor = _minor(stripped)
    return (minor, default_currency, stripped) if minor is not None else None


def _minor(number: str) -> int | None:
    """Whole minor units of a well-formed number: the last separator followed by exactly two digits is the decimal point."""
    whole, cents = number, "00"
    if len(number) > 3 and number[-3] in ".,":
        whole, cents = number[:-3], number[-2:]
    minor = int(re.sub(r"[.,]", "", whole) + cents)
    return minor if minor <= MAX_MINOR else None
