from pathlib import Path

import pytest

from autopost_helper.fetch import HostPacer
from autopost_helper.jobs import make_check_source, parse_only
from autopost_helper.protocol import JobError
from test_fetch import FakeResponse, FakeSession, public

PAGES = Path(__file__).parent / "pages"


def handler(*responses):
    session = FakeSession(*responses)
    return make_check_source(HostPacer(0), session, resolve=public), session


def test_check_source_fetches_then_parses():
    check, _ = handler(FakeResponse(200, (PAGES / "feed.xml").read_bytes(), {"ETag": '"v2"'}))
    result = check({"url": "https://shop.example/feed", "kind": "feed", "allowed_hosts": ["shop.example"]})
    assert result["status"] == "ok" and result["etag"] == '"v2"' and len(result["items"]) == 3


def test_not_modified_and_not_found_have_no_items():
    check, _ = handler(FakeResponse(304), FakeResponse(404))
    args = {"url": "https://shop.example/p", "kind": "html", "allowed_hosts": ["shop.example"]}
    assert check(args)["status"] == "not_modified"
    assert check(args) == {"status": "not_found", "http_status": 404, "etag": None, "last_modified": None, "items": []}


def test_server_errors_are_load_failed_and_never_not_found():
    check, _ = handler(FakeResponse(503))
    with pytest.raises(JobError) as caught:
        check({"url": "https://shop.example/p", "kind": "html", "allowed_hosts": ["shop.example"]})
    assert caught.value.code == "load_failed"


def test_an_unreadable_feed_is_a_failed_load():
    check, _ = handler(FakeResponse(200, b"<<< nonsense"))
    with pytest.raises(JobError) as caught:
        check({"url": "https://shop.example/f", "kind": "feed", "allowed_hosts": ["shop.example"]})
    assert caught.value.code == "load_failed"


def test_parse_job_needs_no_network():
    result = parse_only({"kind": "html", "body": (PAGES / "product_meta.html").read_text(), "url": "https://shop.example/s"})
    assert result["items"][0]["price_minor"] == 999


def test_render_and_template_info_jobs(tmp_path):
    from autopost_helper.jobs import render_image, template_info

    template = {"id": "t", "version": 1, "size": [400, 200], "background": "#000000",
                "boxes": [{"text": "{title} {price}", "x": 10, "y": 10, "width": 380, "height": 180}]}
    info = template_info({"template": template})
    assert info == {"placeholders": ["price", "title"], "text_layout": True}
    result = render_image({"template": template, "language": "ar", "values": {"title": "عملات", "price": "$1"},
                           "out_dir": str(tmp_path), "name": "00112233445566778899aabbccddeeff.png"})
    assert Path(result["path"]).exists() and len(result["sha256"]) == 64
    with pytest.raises(JobError) as caught:
        render_image({"template": template, "language": "xx", "values": {"title": "a", "price": "b"},
                      "out_dir": str(tmp_path), "name": "00112233445566778899aabbccddeeff.png"})
    assert caught.value.code == "bad_request"
