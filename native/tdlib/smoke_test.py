"""Loads a built tdjson.dll and checks it is the pinned TDLib version. Usage: python smoke_test.py tdjson.dll 1.8.72"""

import ctypes
import json
import sys


def main() -> None:
    path, expected = sys.argv[1], sys.argv[2]
    td = ctypes.CDLL(path)
    td.td_execute.restype = ctypes.c_char_p
    td.td_execute.argtypes = [ctypes.c_char_p]
    # Keep TDLib quiet on stderr during the check.
    td.td_execute(json.dumps({"@type": "setLogVerbosityLevel", "new_verbosity_level": 0}).encode())
    raw = td.td_execute(json.dumps({"@type": "getOption", "name": "version"}).encode())
    reply = json.loads(raw)
    version = reply.get("value")
    print(f"tdjson reports version {version}")
    if version != expected:
        sys.exit(f"expected TDLib {expected}, got {reply}")


if __name__ == "__main__":
    main()
