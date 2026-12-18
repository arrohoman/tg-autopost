import socket

import pytest
import requests

from autopost_helper.fetch import USER_AGENT, FetchError, HostPacer, fetch


class FakeResponse:
    def __init__(self, status=200, body=b"<html></html>", headers=None):
        self.status_code, self._body, self.headers = status, body, headers or {}
        self.closed = False

    def iter_content(self, chunk_size=1):
        for i in range(0, len(self._body), chunk_size):
            yield self._body[i : i + chunk_size]

    def close(self):
        self.closed = True


class FakeSession:
    def __init__(self, *responses):
        self.responses, self.calls = list(responses), []

    def get(self, url, **kwargs):
        self.calls.append((url, kwargs))
        item = self.responses.pop(0)
        if isinstance(item, Exception):
            raise item
        return item


def no_wait():
    return HostPacer(interval=0)


def public(host, _port):
    return [(2, 1, 6, "", ("93.184.215.14", 0))]


def run(session, url="https://shop.example/list", hosts=("shop.example",), **kw):
    kw.setdefault("resolve", public)
    return fetch(url, list(hosts), session=session, pacer=no_wait(), **kw)


def test_ok_returns_body_and_validators():
    s = FakeSession(FakeResponse(200, b"hello", {"ETag": '"a"', "Last-Modified": "Tue, 01 Jan 2030 00:00:00 GMT"}))
    r = run(s)
    assert (r.status, r.body, r.etag, r.last_modified) == ("ok", b"hello", '"a"', "Tue, 01 Jan 2030 00:00:00 GMT")


def test_validators_are_sent_and_304_is_not_modified():
    s = FakeSession(FakeResponse(304))
    r = run(s, etag='"a"', last_modified="Tue, 01 Jan 2030 00:00:00 GMT")
    assert r.status == "not_modified"
    headers = s.calls[0][1]["headers"]
    assert headers["If-None-Match"] == '"a"' and headers["If-Modified-Since"] == "Tue, 01 Jan 2030 00:00:00 GMT"


def test_identity_is_honest_and_no_proxy_is_used():
    s = FakeSession(FakeResponse())
    run(s)
    headers = s.calls[0][1]["headers"]
    assert headers["User-Agent"] == USER_AGENT and "Mozilla" not in USER_AGENT
    assert s.calls[0][1]["allow_redirects"] is False


def test_real_session_ignores_proxy_settings(monkeypatch):
    from autopost_helper.fetch import _new_session

    monkeypatch.setenv("HTTPS_PROXY", "http://proxy.invalid:1")
    session = _new_session()
    assert session.trust_env is False and session.proxies == {}


@pytest.mark.parametrize("status", [404, 410])
def test_gone_pages_are_not_found(status):
    assert run(FakeSession(FakeResponse(status))).status == "not_found"


@pytest.mark.parametrize("status", [401, 403, 429, 500, 502, 503])
def test_every_other_problem_is_a_failed_load_never_not_found(status):
    with pytest.raises(FetchError) as caught:
        run(FakeSession(FakeResponse(status)))
    assert caught.value.code == "load_failed"


def test_network_errors_are_failed_loads():
    with pytest.raises(FetchError) as caught:
        run(FakeSession(requests.ConnectionError("boom")))
    assert caught.value.code == "load_failed"


def test_only_listed_hosts_are_touched():
    s = FakeSession(FakeResponse())
    with pytest.raises(FetchError) as caught:
        run(s, url="https://other.example/x")
    assert caught.value.code == "not_listed" and s.calls == []


@pytest.mark.parametrize("host", ["quora.com", "www.quora.com", "reddit.com", "old.reddit.com", "x.com", "facebook.com", "REDDIT.COM.", "www.facebook.com.", "fb.com", "redd.it", "fbcdn.net", "threads.net"])
def test_social_sites_are_never_fetched_even_when_listed(host):
    s = FakeSession(FakeResponse())
    with pytest.raises(FetchError) as caught:
        run(s, url=f"https://{host}/p", hosts=(host,))
    assert caught.value.code == "never_fetch" and s.calls == []


@pytest.mark.parametrize("host", ["127.0.0.1", "10.0.0.5", "192.168.1.1", "[::1]", "localhost", "printer.local", "db.internal"])
def test_addresses_on_this_pc_or_in_a_network_are_never_read(host):
    s = FakeSession(FakeResponse())
    with pytest.raises(FetchError) as caught:
        run(s, url=f"http://{host}/x", hosts=(host.strip("[]"),))
    assert caught.value.code == "not_listed" and s.calls == []


@pytest.mark.parametrize("address", ["127.0.0.1", "10.1.2.3", "192.168.0.10", "169.254.169.254", "::1", "fd00::1"])
def test_a_listed_name_that_points_at_a_private_address_is_never_read(address):
    s = FakeSession(FakeResponse())
    with pytest.raises(FetchError) as caught:
        run(s, url="https://127.0.0.1.nip.example/x", hosts=("127.0.0.1.nip.example",), resolve=lambda h, p: [(2, 1, 6, "", (address, 0))])
    assert caught.value.code == "not_listed" and s.calls == []


def test_a_name_that_does_not_resolve_is_left_to_fail_as_a_load():
    def nowhere(host, port):
        raise socket.gaierror("no such name")

    with pytest.raises(FetchError) as caught:
        run(FakeSession(requests.ConnectionError("no such name")), resolve=nowhere)
    assert caught.value.code == "load_failed"


def test_a_redirect_to_a_listed_host_is_followed():
    s = FakeSession(FakeResponse(301, headers={"Location": "/new"}), FakeResponse(200, b"ok"))
    r = run(s)
    assert r.body == b"ok" and r.final_url == "https://shop.example/new"


def test_a_redirect_to_an_unlisted_host_is_refused():
    s = FakeSession(FakeResponse(302, headers={"Location": "https://evil.example/"}), FakeResponse(200))
    with pytest.raises(FetchError) as caught:
        run(s)
    assert caught.value.code == "not_listed" and len(s.calls) == 1


def test_redirect_loops_stop():
    s = FakeSession(*[FakeResponse(302, headers={"Location": "/again"}) for _ in range(10)])
    with pytest.raises(FetchError) as caught:
        run(s)
    assert caught.value.code == "load_failed"


def test_huge_pages_are_refused():
    with pytest.raises(FetchError) as caught:
        run(FakeSession(FakeResponse(200, b"x" * 2_100_000)))
    assert caught.value.code == "load_failed"


def test_one_request_every_two_seconds_per_host():
    now, slept = [100.0], []
    pacer = HostPacer(2.0, clock=lambda: now[0], sleep=lambda s: (slept.append(s), now.__setitem__(0, now[0] + s)))
    pacer.wait("a.example")
    pacer.wait("a.example")
    pacer.wait("a.example")
    pacer.wait("b.example")  # another host is not delayed
    assert slept == [2.0, 2.0]
