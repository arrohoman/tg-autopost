# helper-python

The `autopost_helper` package. It runs on the Python embeddable package and talks to the Kotlin app
over JSON lines on stdin/stdout, with no network port. Filled in Sprints 5 to 7.

```
cd helper-python
python -m pip install -e .[test]
python -m pytest
```
