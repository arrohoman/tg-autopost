"""Fetching a listed source politely: only listed hosts, honest identity, no proxies, conditional requests."""

from __future__ import annotations

import ipaddress
import socket
import threading
import time
from dataclasses import dataclass
from typing import Any, Callable
from urllib.parse import urljoin, urlsplit

import requests

from . import __version__

# Honest identity (CLAUDE.md guardrail 7): never a browser user agent.
USER_AGENT = f"autopost-helper/{__version__} (owner's own product checks)"
MIN_SECONDS_BETWEEN_REQUESTS = 2.0
MAX_REDIRECTS = 3
MAX_BYTES = 2_000_000
# Sites the app must never read by script (CLAUDE.md guardrail 6), even if one is listed by mistake.
NEVER_FETCH = (
    "quora.com", "quoracdn.net", "reddit.com", "redd.it", "redditmedia.com", "redditstatic.com", "facebook.com", "fb.com", "fb.me",
    "fb.watch", "m.me", "fbcdn.net", "x.com", "twitter.com", "twimg.com", "t.co", "instagram.com", "threads.net",
)


class FetchError(Exception):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message


@dataclass
class Fetched:
    status: str  # "ok", "not_modified" or "not_found"
    http_status: int
    body: bytes = b""
    etag: str | None = None
    last_modified: str | None = None
    final_url: str = ""


class HostPacer:
    """One request every `interval` seconds per host, however many jobs run at once."""

    def __init__(self, interval: float = MIN_SECONDS_BETWEEN_REQUESTS, clock=time.monotonic, sleep=time.sleep):
        self._interval, self._clock, self._sleep = interval, clock, sleep
        self._next: dict[str, float] = {}
        self._lock = threading.Lock()

    def wait(self, host: str) -> None:
        with self._lock:
            now = self._clock()
            start = max(now, self._next.get(host, now))
            self._next[host] = start + self._interval
        if start > now:
            self._sleep(start - now)


def _is_ip_address(host: str) -> bool:
    try:
        ipaddress.ip_address(host.strip("[]"))
    except ValueError:
        return False
    return True


def host_of(url: str) -> str:
    return (urlsplit(url).hostname or "").lower()


Resolver = Callable[..., list]


def _resolves_to_private(host: str, resolve: Resolver) -> bool:
    """True when the name points at this PC or a private network (e.g. "127.0.0.1.nip.io"). A name that does not resolve
    is left to the request itself, which then fails as an ordinary failed load."""
    try:
        infos = resolve(host, None)
    except OSError:
        return False
    for info in infos:
        address = ipaddress.ip_address(str(info[4][0]).split("%")[0])
        if not address.is_global:
            return True
    return False


def _check_url(url: str, allowed_hosts: set[str], resolve: Resolver = socket.getaddrinfo) -> str:
    parts = urlsplit(url)
    # A trailing dot ("reddit.com.") names the same host, so it is removed before any comparison.
    host = (parts.hostname or "").lower().rstrip(".")
    if parts.scheme not in ("http", "https") or not host:
        raise FetchError("not_listed", f"not a web address: {url!r}")
    if _is_ip_address(host) or host == "localhost" or host.endswith((".localhost", ".local", ".internal")):
        raise FetchError("not_listed", "addresses on this PC or in a network are never read")
    if any(host == d or host.endswith("." + d) for d in NEVER_FETCH):
        raise FetchError("never_fetch", f"{host} is never read by script")
    if host not in allowed_hosts:
        raise FetchError("not_listed", f"{host} is not a listed source")
    if _resolves_to_private(host, resolve):
        raise FetchError("not_listed", f"{host} points at this PC or a private network")
    return host


def fetch(
    url: str,
    allowed_hosts: list[str],
    *,
    etag: str | None = None,
    last_modified: str | None = None,
    timeout_s: float = 20.0,
    session: Any = None,
    pacer: HostPacer | None = None,
    resolve: Resolver = socket.getaddrinfo,
) -> Fetched:
    """Loads `url` if its host (and the host of every redirect) is listed. 404 and 410 are "not_found"; every other
    problem raises FetchError("load_failed"), which never means the product is gone."""
    allowed = {h.lower() for h in allowed_hosts}
    session = session or _new_session()
    pacer = pacer or HostPacer()
    headers = {"User-Agent": USER_AGENT, "Accept": "text/html,application/xhtml+xml,application/xml,application/rss+xml,*/*;q=0.5"}
    if etag:
        headers["If-None-Match"] = etag
    if last_modified:
        headers["If-Modified-Since"] = last_modified
    current = url
    for _ in range(MAX_REDIRECTS + 1):
        host = _check_url(current, allowed, resolve)
        pacer.wait(host)
        try:
            response = session.get(current, headers=headers, timeout=(min(5.0, timeout_s), timeout_s), allow_redirects=False, stream=True)
        except requests.RequestException as error:
            raise FetchError("load_failed", type(error).__name__) from error
        try:
            if response.status_code in (301, 302, 303, 307, 308):
                location = response.headers.get("Location")
                if not location:
                    raise FetchError("load_failed", "redirect without a location")
                current = urljoin(current, location)
                continue
            return _result(response, current)
        finally:
            response.close()
    raise FetchError("load_failed", "too many redirects")


def _result(response: Any, url: str) -> Fetched:
    code = response.status_code
    if code == 304:
        return Fetched("not_modified", code, final_url=url)
    if code in (404, 410):
        return Fetched("not_found", code, final_url=url)
    if code != 200:
        raise FetchError("load_failed", f"HTTP {code}")
    chunks, size = [], 0
    try:
        for chunk in response.iter_content(chunk_size=65536):
            size += len(chunk)
            if size > MAX_BYTES:
                raise FetchError("load_failed", "page too large")
            chunks.append(chunk)
    except requests.RequestException as error:
        raise FetchError("load_failed", type(error).__name__) from error
    return Fetched(
        "ok",
        code,
        b"".join(chunks),
        response.headers.get("ETag"),
        response.headers.get("Last-Modified"),
        url,
    )


def _new_session() -> requests.Session:
    session = requests.Session()
    # No proxies, ever (guardrails 4 and 7): ignore proxy settings in the environment.
    session.trust_env = False
    session.proxies = {}
    return session


