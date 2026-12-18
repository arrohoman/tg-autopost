"""JSON lines on stdin/stdout. One request per line, one reply per line, no network port.

Request:  {"id": "7", "job": "ping", "timeout_s": 30, "args": {...}}
Reply:    {"id": "7", "ok": true, "result": {...}}  or  {"id": "7", "ok": false, "error": {"code": "...", "message": "..."}}

Replies may come out of order (jobs run on up to four worker threads); the id ties each reply to its request.
The Kotlin side owns the hard time limit: it kills and restarts this process when a job runs over.
"""

from __future__ import annotations

import json
import threading
from concurrent.futures import ThreadPoolExecutor
from typing import Any, Callable, TextIO

Handler = Callable[[dict[str, Any]], dict[str, Any]]
MAX_WORKERS = 4


class JobError(Exception):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message


def serve(stdin: TextIO, stdout: TextIO, handlers: dict[str, Handler], workers: int = MAX_WORKERS) -> None:
    lock = threading.Lock()

    def reply(payload: dict[str, Any]) -> None:
        line = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
        with lock:
            stdout.write(line + "\n")
            stdout.flush()

    def run(job_id: Any, handler: Handler, args: dict[str, Any]) -> None:
        try:
            reply({"id": job_id, "ok": True, "result": handler(args)})
        except JobError as error:
            reply({"id": job_id, "ok": False, "error": {"code": error.code, "message": error.message}})
        except Exception as error:  # noqa: BLE001 - one bad job must not stop the helper
            reply({"id": job_id, "ok": False, "error": {"code": "internal", "message": type(error).__name__}})

    with ThreadPoolExecutor(max_workers=workers) as pool:
        for raw in stdin:
            line = raw.strip()
            if not line:
                continue
            try:
                request = json.loads(line)
                job_id, job = request["id"], request["job"]
            except (ValueError, KeyError, TypeError):
                reply({"id": None, "ok": False, "error": {"code": "bad_request", "message": "not a request"}})
                continue
            if job == "shutdown":
                break
            handler = handlers.get(job)
            if handler is None:
                reply({"id": job_id, "ok": False, "error": {"code": "unknown_job", "message": str(job)}})
                continue
            pool.submit(run, job_id, handler, request.get("args") or {})
