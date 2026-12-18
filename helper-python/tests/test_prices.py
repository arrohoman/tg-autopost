import pytest

from autopost_helper.prices import parse_price


@pytest.mark.parametrize(
    "text,expected",
    [
        ("$4.99", (499, "USD")),
        ("$1,299.50", (129950, "USD")),
        ("12,50 €", (1250, "EUR")),
        ("1.299,50 EUR", (129950, "EUR")),
        ("1 299,50", (129950, None)),
        ("USD 25", (2500, "USD")),
        ("৳ 450", (45000, "BDT")),
        ("1,299", (129900, None)),
        ("Price: 0.05 GBP", (5, "GBP")),
    ],
)
def test_prices_become_minor_units(text, expected):
    assert parse_price(text) == expected


@pytest.mark.parametrize("text", ["", None, "free", "no digits here"])
def test_text_without_a_price_gives_none(text):
    assert parse_price(text) is None


def test_default_currency_is_used_only_when_the_text_names_none():
    assert parse_price("9.99", "USD") == (999, "USD")
    assert parse_price("9.99 EUR", "USD") == (999, "EUR")


def test_no_float_rounding_errors():
    assert parse_price("0.29") == (29, None)
    assert parse_price("1.15") == (115, None)
