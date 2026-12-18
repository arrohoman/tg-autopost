"""autopost Python helper.

Product intake and checks (Sprint 5); image rendering (Sprint 6) and language detection (Sprint 7) come later.
Talks to the Kotlin app over JSON lines on stdin/stdout, never opens a network port, and never sees any Telegram
secret (CLAUDE.md guardrail 11).
"""

__version__ = "0.1.0"
