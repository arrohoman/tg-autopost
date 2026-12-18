import json
import subprocess
import sys

from autopost_helper.detect import detect_totals
from autopost_helper.jobs import detect_languages

SAMPLE = [
    "Bom dia a todos, tudo bem?",
    "Quanto custa o passe de batalha?",
    "Alguém tem diamantes para vender?",
    "Hello, how are you today?",
    "ok",
    "👍",
]


def test_only_totals_come_back():
    result = detect_totals(SAMPLE)
    assert result["totals"]["pt"] == 3 and result["totals"]["en"] == 1
    assert result["undetermined"] == 2 and result["sampled"] == 6
    # Nothing of any message is in the answer: guardrail 10.
    text = json.dumps(result, ensure_ascii=False)
    assert not any(fragment in text for fragment in ("Bom dia", "custa", "diamantes", "Hello"))


def test_launch_languages_are_told_apart():
    texts = {
        "es": "¿Cuánto cuesta el pase de batalla?",
        "vi": "Xin chào các bạn, giá bao nhiêu?",
        "tl": "Magandang umaga sa inyong lahat",
        "zh": "你好，今天怎么样",
        "ar": "مرحبا كيف حالك اليوم",
        "ru": "Привет, сколько это стоит?",
        "fr": "Bonjour à tous, combien ça coûte?",
        "zu": "Ngicela ungitshele ukuthi kubiza malini lokhu",
        "sw": "Habari za asubuhi rafiki zangu",
    }
    for code, text in texts.items():
        assert detect_totals([text])["totals"] == {code: 1}, code


def test_a_message_too_close_to_call_is_undetermined_never_guessed():
    # Short Zulu is close to Xhosa: it is counted as unclear, not as the wrong language.
    assert detect_totals(["Sawubona, unjani namhlanje"]) == {"totals": {}, "undetermined": 1, "sampled": 1}


def test_at_most_200_messages_are_read():
    assert detect_totals(["Hello there, friends"] * 250)["sampled"] == 200


def test_the_job_refuses_anything_but_a_list_of_texts():
    import pytest

    from autopost_helper.protocol import JobError

    with pytest.raises(JobError):
        detect_languages({"texts": "one string"})


def test_the_helper_process_never_writes_message_text_to_its_output_or_errors():
    secret = "Mensagem privada número 42 do grupo"
    ask = json.dumps({"id": "1", "job": "detect_languages", "args": {"texts": [secret]}}) + "\n" + json.dumps({"id": "2", "job": "shutdown"}) + "\n"
    done = subprocess.run([sys.executable, "-m", "autopost_helper"], input=ask, capture_output=True, text=True, encoding="utf-8", timeout=120)
    assert secret not in done.stdout and secret not in done.stderr
    assert json.loads(done.stdout.splitlines()[0])["result"]["totals"] == {"pt": 1}
