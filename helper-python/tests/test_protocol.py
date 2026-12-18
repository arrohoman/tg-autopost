import io
import json
import subprocess
import sys

from autopost_helper.protocol import JobError, serve


def run_serve(lines, handlers):
    out = io.StringIO()
    serve(io.StringIO("\n".join(lines) + "\n"), out, handlers, workers=1)
    return [json.loads(line) for line in out.getvalue().splitlines()]


def req(job_id, job, args=None):
    return json.dumps({"id": job_id, "job": job, "args": args or {}})


def test_replies_carry_the_request_id():
    replies = run_serve([req("1", "echo", {"x": 1}), req("2", "echo", {"x": 2})], {"echo": lambda a: a})
    assert replies == [{"id": "1", "ok": True, "result": {"x": 1}}, {"id": "2", "ok": True, "result": {"x": 2}}]


def test_unknown_jobs_bad_json_and_failing_jobs_get_error_replies_and_the_helper_carries_on():
    def boom(_):
        raise ValueError("secret detail that must not leak")

    def refuse(_):
        raise JobError("load_failed", "HTTP 500")

    replies = run_serve(["not json", req("1", "nope"), req("2", "boom"), req("3", "refuse"), req("4", "ok")],
                        {"boom": boom, "refuse": refuse, "ok": lambda a: {"fine": True}})
    assert replies[0]["error"]["code"] == "bad_request" and replies[0]["id"] is None
    assert replies[1]["error"]["code"] == "unknown_job"
    assert replies[2]["error"] == {"code": "internal", "message": "ValueError"}
    assert replies[3]["error"] == {"code": "load_failed", "message": "HTTP 500"}
    assert replies[4]["result"] == {"fine": True}


def test_shutdown_stops_reading():
    replies = run_serve([req("1", "ok"), req("2", "shutdown"), req("3", "ok")], {"ok": lambda a: {}})
    assert [r["id"] for r in replies] == ["1"]


def test_real_process_answers_ping_and_keeps_stdout_clean():
    proc = subprocess.Popen([sys.executable, "-m", "autopost_helper"], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                            stderr=subprocess.PIPE, text=True, encoding="utf-8")
    out, _ = proc.communicate(req("p", "ping") + "\n" + req("q", "shutdown") + "\n", timeout=30)
    lines = out.splitlines()
    assert len(lines) == 1
    reply = json.loads(lines[0])
    assert reply["id"] == "p" and reply["ok"] and reply["result"]["version"] == "0.1.0"
    assert proc.returncode == 0


def test_real_process_checks_only_listed_sources():
    proc = subprocess.Popen([sys.executable, "-m", "autopost_helper"], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                            stderr=subprocess.PIPE, text=True, encoding="utf-8")
    ask = req("c", "check_source", {"url": "https://unlisted.example/x", "kind": "html", "allowed_hosts": ["shop.example"]})
    out, _ = proc.communicate(ask + "\n" + req("q", "shutdown") + "\n", timeout=30)
    reply = json.loads(out.splitlines()[0])
    assert reply["ok"] is False and reply["error"]["code"] == "not_listed"
