"""The jobs the Kotlin app can ask for."""

from __future__ import annotations

import platform
from typing import Any

from . import __version__
from .fetch import FetchError, Fetched, HostPacer, fetch
from .parsers import ParseError, parse_feed, parse_html
from .protocol import Handler, JobError


def ping(_args: dict[str, Any]) -> dict[str, Any]:
    return {"version": __version__, "python": platform.python_version()}


def _parse(kind: str, body: bytes | str, url: str, profile: dict[str, Any] | None) -> list[dict[str, Any]]:
    try:
        if kind == "feed":
            return parse_feed(body, url)
        if kind == "html":
            return parse_html(body, url, profile)
    except ParseError as error:
        raise JobError("load_failed", str(error)) from error
    raise JobError("bad_request", f"unknown kind {kind!r}")


def parse_only(args: dict[str, Any]) -> dict[str, Any]:
    return {"items": _parse(args["kind"], args["body"], args.get("url", ""), args.get("profile"))}


def make_check_source(pacer: HostPacer | None = None, session: Any = None, resolve: Any = None) -> Handler:
    shared_pacer = pacer or HostPacer()

    def check_source(args: dict[str, Any]) -> dict[str, Any]:
        url = args["url"]
        try:
            fetched: Fetched = fetch(
                url,
                args["allowed_hosts"],
                etag=args.get("etag"),
                last_modified=args.get("last_modified"),
                timeout_s=float(args.get("timeout_s", 20)),
                session=session,
                pacer=shared_pacer,
                **({"resolve": resolve} if resolve else {}),
            )
        except FetchError as error:
            raise JobError(error.code, error.message) from error
        result = {
            "status": fetched.status,
            "http_status": fetched.http_status,
            "etag": fetched.etag,
            "last_modified": fetched.last_modified,
            "items": [],
        }
        if fetched.status == "ok":
            result["items"] = _parse(args["kind"], fetched.body, fetched.final_url or url, args.get("profile"))
        return result

    return check_source


def default_handlers() -> dict[str, Handler]:
    return {"ping": ping, "parse": parse_only, "check_source": make_check_source()}
