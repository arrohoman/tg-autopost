"""The jobs the Kotlin app can ask for."""

from __future__ import annotations

import platform
from pathlib import Path
from typing import Any

from . import __version__
from .fetch import FetchError, Fetched, HostPacer, fetch
from .parsers import ParseError, parse_feed, parse_html
from .protocol import Handler, JobError


def _render_module():
    # Imported on first use: it sets up FriBiDi before Pillow's layout module loads, and checks need no Pillow at all.
    from . import render

    return render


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


def render_image(args: dict[str, Any]) -> dict[str, Any]:
    """Draws one image: args "template" (the JSON object), "language", "values", "out_dir", "name" (the image key + .png),
    and "templates_dir" for a background photo. The app decides the key and whether a file can be reused."""
    render = _render_module()
    templates_dir = Path(args["templates_dir"]) if args.get("templates_dir") else None
    try:
        return render.render(args["template"], args["language"], dict(args["values"]), Path(args["out_dir"]), args["name"], templates_dir)
    except render.RenderError as error:
        raise JobError(error.code, error.message) from error


def template_info(args: dict[str, Any]) -> dict[str, Any]:
    """The values a template draws (so the app knows whether it shows the price) and whether text layout works here."""
    render = _render_module()
    return {"placeholders": sorted(render.placeholders(args["template"])), "text_layout": render.has_text_layout()}


def strip_metadata(args: dict[str, Any]) -> dict[str, Any]:
    render = _render_module()
    try:
        return render.strip_metadata(Path(args["source"]), Path(args["target"]))
    except render.RenderError as error:
        raise JobError(error.code, error.message) from error


def renderer_info(_args: dict[str, Any]) -> dict[str, Any]:
    """What draws the images, as one id: it goes into every image key, so an update never reuses old drawings."""
    render = _render_module()
    return {"renderer": render.renderer_id(), "text_layout": render.has_text_layout()}


def detect_languages(args: dict[str, Any]) -> dict[str, Any]:
    """Totals only: the texts come in with the job and are dropped when it ends (guardrail 10)."""
    from .detect import detect_totals

    texts = args.get("texts")
    if not isinstance(texts, list) or not all(isinstance(t, str) for t in texts):
        raise JobError("bad_request", "texts must be a list of strings")
    return detect_totals(texts)


def default_handlers() -> dict[str, Handler]:
    return {
        "ping": ping,
        "parse": parse_only,
        "check_source": make_check_source(),
        "render_image": render_image,
        "template_info": template_info,
        "strip_metadata": strip_metadata,
        "renderer_info": renderer_info,
        "detect_languages": detect_languages,
    }
