"""Turn a failed Gradle build into GitHub annotations, which are readable without signing in.

Usage: python annotate_failure.py build.log
Prints the "What went wrong" section and each failed test with its first lines of output.
"""

import glob
import sys
import xml.etree.ElementTree as ET


def emit(title: str, text: str) -> None:
    body = text.strip()[:3500].replace("%", "%25").replace("\r", "").replace("\n", "%0A")
    print(f"::error title={title}::{body}")


def main() -> None:
    try:
        with open(sys.argv[1], encoding="utf-8", errors="replace") as f:
            lines = f.read().splitlines()
    except OSError:
        lines = []
    for i, line in enumerate(lines):
        if line.startswith("* What went wrong"):
            emit("Gradle failure", "\n".join(lines[i : i + 25]))
    # Lint findings and compiler errors appear as file:line messages in the log.
    findings = [l for l in lines if (".kt:" in l or ".kts:" in l) and ("e: " in l or "[" in l or "Unexpected" in l)]
    if findings:
        emit("Lint or compile findings", "\n".join(findings[:40]))
    for path in glob.glob("**/build/test-results/test/*.xml", recursive=True):
        for case in ET.parse(path).getroot().iter("testcase"):
            for fail in list(case.findall("failure")) + list(case.findall("error")):
                detail = (fail.get("message") or "") + "\n" + "\n".join((fail.text or "").splitlines()[:15])
                emit(f"Test failed: {case.get('classname')}.{case.get('name')}", detail)


if __name__ == "__main__":
    main()
