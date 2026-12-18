from pathlib import Path

import pytest

from autopost_helper.parsers import ParseError, parse_feed, parse_html

PAGES = Path(__file__).parent / "pages"
SHOP_PROFILE = {
    "item": "div.card",
    "id": "@data-id",
    "title": ".name",
    "description": ".desc",
    "price": ".price",
    "stock": ".stock",
    "image": "img@src",
    "link": "a.more@href",
}


def page(name):
    return (PAGES / name).read_bytes()


def test_profile_reads_every_card_and_skips_broken_ones():
    items = parse_html(page("shop.html"), "https://shop.example/list", SHOP_PROFILE)
    assert [i["external_id"] for i in items] == ["coins-500", "coins-1200"]
    first, second = items
    assert (first["title"], first["price_minor"], first["currency"], first["in_stock"]) == ("Game Coins 500", 499, "USD", True)
    assert first["image_url"] == "https://shop.example/img/coins500.png"
    assert first["link"] == "https://shop.example/p/coins-500"
    assert (second["price_minor"], second["in_stock"]) == (129950, False)


def test_profile_without_a_stock_selector_looks_for_sold_out_words_in_the_card():
    profile = dict(SHOP_PROFILE)
    del profile["stock"]
    items = parse_html(page("shop.html"), "https://shop.example/", profile)
    assert [i["in_stock"] for i in items] == [True, False]


def test_json_ld_product_is_read():
    (item,) = parse_html(page("product_jsonld.html"), "https://shop.example/gc-25")
    assert item["external_id"] == "GC-25"
    assert (item["title"], item["price_minor"], item["currency"], item["in_stock"]) == ("Gift Card 25", 2500, "EUR", False)
    assert item["image_url"] == "https://shop.example/img/gc25.png"


def test_meta_tags_are_the_last_resort():
    (item,) = parse_html(page("product_meta.html"), "https://shop.example/sub")
    assert item["external_id"] == "https://shop.example/sub"
    assert (item["title"], item["price_minor"], item["currency"], item["in_stock"]) == ("Streaming Subscription 1 month", 999, "USD", True)
    assert item["image_url"] == "https://shop.example/img/sub.png"


def test_a_page_with_nothing_to_read_gives_no_items():
    assert parse_html("<html><body><p>hello</p></body></html>", "https://x.example/") == []


def test_feed_items_carry_price_stock_and_image():
    items = parse_feed(page("feed.xml"), "https://shop.example/")
    by_id = {i["external_id"]: i for i in items}
    card = by_id["sku-1"]
    assert (card["price_minor"], card["currency"], card["in_stock"]) == (1000, "EUR", True)
    assert card["link"] == "https://shop.example/gc-10"
    assert card["image_url"] == "https://shop.example/img/gc10.png"
    assert card["description"] == "Ten euro card"


def test_feed_free_text_price_needs_a_currency_and_sold_out_words_are_seen():
    by_id = {i["external_id"]: i for i in parse_feed(page("feed.xml"), "https://shop.example/")}
    assert by_id["sku-2"]["price_minor"] == 350 and by_id["sku-2"]["in_stock"] is False
    assert by_id["sku-3"]["price_minor"] is None


def test_unreadable_feed_is_an_error_not_an_empty_list():
    with pytest.raises(ParseError):
        parse_feed("this is not a feed <<<", "https://shop.example/")


def test_a_challenge_or_soft_404_page_without_a_price_gives_no_item():
    page = "<html><head><title>Just a moment...</title></head><body>Checking your browser</body></html>"
    assert parse_html(page, "https://shop.example/list") == []


def test_a_price_split_by_markup_gives_no_price_instead_of_a_wrong_one():
    html = '<div class="card" data-id="x"><h2 class="name">Coins</h2><span class="price"><span>$</span>12<sup>99</sup></span></div>'
    (item,) = parse_html(html, "https://shop.example/", {"item": "div.card", "id": "@data-id", "title": ".name", "price": ".price"})
    assert item["price_minor"] is None


def test_machine_prices_in_json_ld_never_read_three_decimal_currencies():
    html = (
        '<script type="application/ld+json">{"@type":"Product","sku":"k","name":"Card",'
        '"offers":{"price":"1.299","priceCurrency":"KWD"}}</script>'
    )
    (item,) = parse_html(html, "https://shop.example/k")
    assert item["price_minor"] is None
