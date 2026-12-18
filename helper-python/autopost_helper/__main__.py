import sys

from .jobs import default_handlers
from .protocol import serve


def main() -> None:
    protocol_out = sys.stdout
    # A stray print must never corrupt the protocol: everything else writes to stderr.
    sys.stdout = sys.stderr
    protocol_out.reconfigure(encoding="utf-8", newline="\n")
    sys.stdin.reconfigure(encoding="utf-8")
    serve(sys.stdin, protocol_out, default_handlers())


if __name__ == "__main__":
    main()
