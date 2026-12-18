import pytest

from autopost_helper.prices import parse_price


@pytest.mark.parametrize(
    "text,expected",
    [
        ("$4.99", (499, "USD")),
        ("$1,299.50", (129950, "USD")),
        ("12,50 €", (1250, "EUR")),
        ("1.299,50 EUR", (129950, "EUR")),
        ("1\u00a0299,50", (129950, None)),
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


@pytest.mark.parametrize(
    "text,expected",
    [
        ("500 Diamonds - $4.99", (499, "USD")),
        ("PUBG 60 UC for 0.99 USD", (99, "USD")),
        ("Gift card 25 EUR", (2500, "EUR")),
        ("Top up 500 coins, only \u20ac3,50!", (350, "EUR")),
        ("$4.99 (was $4.99)", (499, "USD")),
        ("$12.99, 500 coins", (1299, "USD")),
        ("$4.99, 100 bonus", (499, "USD")),
        ("$12.99 2 left", (1299, "USD")),
        ("USD 4.99 500", (499, "USD")),
        ("$5.00 $5", (500, "USD")),
        ("$5 100 bonus", (500, "USD")),
    ],
)
def test_the_price_is_the_number_next_to_the_currency(text, expected):
    assert parse_price(text) == expected


@pytest.mark.parametrize("text", ["NEW 60 UC 5", "C$ 12.99", "1.299 KWD", "$4.99 or $5.99", "60 UC and 500 coins", "Buy 2 get 1 free", "1,2345 USD"])
def test_unclear_text_is_no_price_rather_than_a_wrong_one(text):
    assert parse_price(text) is None
