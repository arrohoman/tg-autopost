"""The price table in price_cases.json is shared with the Kotlin tests (core/domain PriceTextTest), so both sides read
every example the same way."""

import json
from pathlib import Path

import pytest

from autopost_helper.prices import parse_machine_price, parse_price, parse_price_field

CASES = json.loads((Path(__file__).parent / "price_cases.json").read_text(encoding="utf-8"))


@pytest.mark.parametrize("text,default,minor,currency", CASES["text"])
def test_shared_price_table(text, default, minor, currency):
    expected = None if minor is None else (minor, currency)
    assert parse_price(text, default) == expected


@pytest.mark.parametrize("text,minor,currency", CASES["field"])
def test_a_price_field_must_be_only_the_price(text, minor, currency):
    expected = None if minor is None else (minor, currency)
    assert parse_price_field(text) == expected


@pytest.mark.parametrize(
    "value,currency,expected",
    [
        ("12.99", "USD", (1299, "USD")),
        ("19.990", "EUR", (1999, "EUR")),
        (25, "eur", (2500, "EUR")),
        ("1.299", "KWD", None),
        ("19.995", "EUR", None),
        ("1,299.00", "USD", None),
        ("12.99", None, None),
        ("", "USD", None),
        (None, "USD", None),
    ],
)
def test_machine_prices_use_a_dot_and_a_known_currency(value, currency, expected):
    assert parse_machine_price(value, currency) == expected


def test_no_float_rounding_errors():
    assert parse_price("0.29 USD") == (29, "USD")
    assert parse_price("1.15 USD") == (115, "USD")
