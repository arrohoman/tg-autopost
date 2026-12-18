# helper-python

The `autopost_helper` package. It runs on the Python embeddable package and talks to the Kotlin app
over JSON lines on stdin/stdout, with no network port. It never sees a Telegram secret (CLAUDE.md guardrail 11):
the app starts it with a clean environment (no proxy settings, no keys).

```
cd helper-python
python -m pip install -e .[test]
python -m pytest
```

## Protocol

One JSON object per line. Replies may come out of order (up to four jobs run at once); the id ties them together.

```
-> {"id": "7", "job": "check_source", "timeout_s": 35, "args": {...}}
<- {"id": "7", "ok": true,  "result": {...}}
<- {"id": "7", "ok": false, "error": {"code": "load_failed", "message": "HTTP 503"}}
```

| Job | What it does |
|---|---|
| `ping` | Version of the helper and of Python. |
| `check_source` | Loads one listed page or feed (`url`, `kind` "html" or "feed", `allowed_hosts`, optional `profile`, `etag`, `last_modified`, `timeout_s`) and returns `status` ("ok", "not_modified" or "not_found") and its `items`. |
| `parse` | Parses a page or feed that is already in hand (no network). |
| `shutdown` | Ends the helper. |

The hard time limit belongs to the Kotlin side: a job that runs over gets the helper killed and started again.

## Rules the helper keeps

- Only hosts in `allowed_hosts` are fetched, and every redirect hop is checked too. Quora, Reddit, Facebook, X and
  Instagram are refused even if listed (guardrail 6).
- Honest user agent, no proxies, proxy environment variables ignored (guardrails 4 and 7).
- One request every 2 seconds per host, and 304 answers for pages that sent an ETag or Last-Modified.
- 404 and 410 mean "not found". Every other problem (timeouts, 5xx, 403, 429, unreadable data) is `load_failed`,
  which never means the product is gone.
- Prices are read as whole minor units without floats.

## Page profiles

For a website, the owner gives a profile (JSON) naming CSS selectors, optionally `css@attribute`:

```json
{"item": "div.card", "id": "@data-id", "title": ".name", "price": ".price", "stock": ".stock",
 "image": "img@src", "link": "a.more@href", "description": ".desc", "out_of_stock_text": ["sold out"]}
```

Without a profile the page's schema.org (JSON-LD) product data is used, then its Open Graph and `product:*` meta tags.

## The runtime the app ships

```
python helper-python/scripts/build_embedded.py
```

Downloads the Python 3.12.10 embeddable package (SHA-256 checked, matching the release signature), installs the
libraries from `requirements.txt` with `--require-hashes`, copies `autopost_helper` in, and checks it answers `ping`.
Windows only. Pillow (Sprint 6) and lingua (Sprint 7) are added to `pyproject.toml` and `requirements.txt` then.
