"""Turns saved or fetched pages and feeds into product items. No network here."""

from __future__ import annotations

import json
from typing import Any
from urllib.parse import urljoin

import feedparser
from bs4 import BeautifulSoup, Tag

from .prices import parse_machine_price, parse_price, parse_price_field

OUT_OF_STOCK_WORDS = ("sold out", "out of stock", "unavailable", "sold-out", "no stock")


class ParseError(Exception):
    """The page or feed could not be read at all."""


def _item(external_id, title, description, image_url, link, price, in_stock) -> dict[str, Any]:
    minor, currency = price if price else (None, None)
    return {
        "external_id": external_id,
        "title": (title or "").strip(),
        "description": (description or "").strip(),
        "image_url": image_url or "",
        "link": link or "",
        "price_minor": minor,
        "currency": currency,
        "in_stock": in_stock,
    }


def _is_out_of_stock(text: str, extra: tuple[str, ...] = ()) -> bool:
    lowered = text.lower()
    return any(word in lowered for word in OUT_OF_STOCK_WORDS + extra)


# ---------------------------------------------------------------------------------------------------- HTML


def parse_html(html: str | bytes, base_url: str, profile: dict[str, Any] | None = None) -> list[dict[str, Any]]:
    """A profile with an "item" selector reads every matching block. Without one, the page's schema.org
    data is used, then its meta tags. Selectors are CSS, optionally "css@attribute"."""
    soup = BeautifulSoup(html, "lxml")
    if profile and profile.get("item"):
        return _from_profile(soup, base_url, profile)
    items = _from_json_ld(soup, base_url)
    return items or _from_meta(soup, base_url)


def _pick(scope: Tag, spec: str | None, base_url: str | None = None) -> str:
    if not spec:
        return ""
    selector, _, attribute = spec.partition("@")
    node = scope.select_one(selector) if selector else scope
    if node is None:
        return ""
    if attribute:
        value = node.get(attribute, "")
        value = " ".join(value) if isinstance(value, list) else str(value)
    else:
        value = node.get_text(" ", strip=True)
    return urljoin(base_url, value) if base_url and value and attribute else value


def _from_profile(soup: BeautifulSoup, base_url: str, profile: dict[str, Any]) -> list[dict[str, Any]]:
    out_words = tuple(str(w).lower() for w in profile.get("out_of_stock_text", ()))
    items = []
    for block in soup.select(profile["item"]):
        link = _pick(block, profile.get("link"), base_url)
        title = _pick(block, profile.get("title"))
        external_id = _pick(block, profile.get("id")) or link or title
        if not external_id or not title:
            continue
        stock_text = _pick(block, profile["stock"]) if profile.get("stock") else block.get_text(" ", strip=True)
        items.append(
            _item(
                external_id,
                title,
                _pick(block, profile.get("description")),
                _pick(block, profile.get("image"), base_url),
                link,
                parse_price_field(_pick(block, profile.get("price")), profile.get("currency")),
                not _is_out_of_stock(stock_text, out_words),
            )
        )
    return items


def _walk(node: Any):
    if isinstance(node, dict):
        yield node
        for value in node.values():
            yield from _walk(value)
    elif isinstance(node, list):
        for value in node:
            yield from _walk(value)


def _from_json_ld(soup: BeautifulSoup, base_url: str) -> list[dict[str, Any]]:
    items = []
    for script in soup.find_all("script", type="application/ld+json"):
        try:
            data = json.loads(script.string or "")
        except (TypeError, ValueError):
            continue
        for node in _walk(data):
            kind = node.get("@type")
            if kind != "Product" and not (isinstance(kind, list) and "Product" in kind):
                continue
            offer = node.get("offers") or {}
            if isinstance(offer, list):
                offer = offer[0] if offer else {}
            image = node.get("image") or ""
            if isinstance(image, list):
                image = image[0] if image else ""
            if isinstance(image, dict):
                image = image.get("url", "")
            link = urljoin(base_url, str(node.get("url") or offer.get("url") or base_url))
            price = parse_machine_price(offer.get("price"), offer.get("priceCurrency"))
            availability = str(offer.get("availability", ""))
            in_stock = not any(w in availability for w in ("OutOfStock", "SoldOut", "Discontinued"))
            items.append(
                _item(
                    str(node.get("sku") or node.get("productID") or link),
                    node.get("name"),
                    node.get("description"),
                    urljoin(base_url, str(image)) if image else "",
                    link,
                    price,
                    in_stock,
                )
            )
    return items


def _from_meta(soup: BeautifulSoup, base_url: str) -> list[dict[str, Any]]:
    def meta(*names: str) -> str:
        for name in names:
            tag = soup.find("meta", attrs={"property": name}) or soup.find("meta", attrs={"name": name})
            if tag is not None and tag.get("content"):
                return str(tag["content"])
        return ""

    title = meta("og:title") or (soup.title.get_text(strip=True) if soup.title else "")
    price = parse_machine_price(meta("product:price:amount", "og:price:amount"), meta("product:price:currency", "og:price:currency"))
    # No price, no product: a challenge page ("Just a moment...") or a soft 404 has a title but never a price.
    if not title or price is None or price[1] is None:
        return []
    availability = meta("product:availability", "og:availability").lower()
    image = meta("og:image")
    return [
        _item(
            base_url,
            title,
            meta("og:description", "description"),
            urljoin(base_url, image) if image else "",
            base_url,
            price,
            not _is_out_of_stock(availability),
        )
    ]


# ---------------------------------------------------------------------------------------------------- feeds


def parse_feed(data: str | bytes, base_url: str) -> list[dict[str, Any]]:
    parsed = feedparser.parse(data)
    if not parsed.entries:
        if parsed.bozo:
            raise ParseError("feed could not be read")
        return []
    items = []
    for entry in parsed.entries:
        link = urljoin(base_url, entry.get("link", ""))
        title = entry.get("title", "")
        summary = BeautifulSoup(entry.get("summary", ""), "lxml").get_text(" ", strip=True)
        price = _feed_price(entry, title, summary)
        availability = str(entry.get("g_availability", "")) or f"{title} {summary}"
        items.append(
            _item(
                str(entry.get("id") or link or title),
                title,
                summary,
                _feed_image(entry, base_url),
                link,
                price,
                not _is_out_of_stock(availability),
            )
        )
    return items


def _feed_price(entry: Any, title: str, summary: str) -> tuple[int, str | None] | None:
    for field in ("g_price", "price"):
        if entry.get(field):
            found = parse_price_field(str(entry[field]), entry.get("g_currency") or entry.get("currency"))
            if found:
                return found
    for text in (title, summary):
        found = parse_price(text)
        # Prices found in free text must name a currency, so "Top up 500 coins" is not read as a price.
        if found and found[1]:
            return found
    return None


def _feed_image(entry: Any, base_url: str) -> str:
    for key in ("media_content", "media_thumbnail"):
        for media in entry.get(key, []) or []:
            if media.get("url"):
                return urljoin(base_url, media["url"])
    for enclosure in entry.get("enclosures", []) or []:
        if str(enclosure.get("type", "")).startswith("image/") and enclosure.get("href"):
            return urljoin(base_url, enclosure["href"])
    return ""
