# autopost

Code name for a Windows desktop CRM for permitted social posting. Read `CLAUDE.md` (stack, conventions,
guardrails) and `PLAN.md` (sprints) before working on it.

## Requirements

- Windows 10 22H2 or 11 for the app and the MSI; Linux works for building and tests.
- Any JDK 17+ to start the Gradle wrapper. Gradle runs its daemon and compiles on JDK 21
  (`gradle/gradle-daemon-jvm.properties` and the Kotlin toolchain); it downloads Temurin 21 if it is missing.
- Python 3.12+ for `helper-python`.

## Build and run

```
./gradlew build                     # compile, tests, detekt, detektMain, ktlintCheck
./gradlew :app-desktop:run          # dev profile: dry run forced on
./gradlew ktlintFormat              # fix formatting
./gradlew :app-desktop:packageMsi   # Windows only; dev-profile MSI unless -Pautopost.release=true
cd helper-python && python -m pytest
```

## Build profiles and dry run

Only `-Pautopost.release=true` makes a release build (`-Dautopost.profile=release`). Every other build,
including CI artifacts, is the dev profile: dry run is forced on and cannot be switched off, and the
app keeps its files in `%LOCALAPPDATA%\autopost-dev`. A release build is also forced into dry run by
`AUTOPOST_DRY_RUN=1`.

## Single instance

The app takes an OS file lock on `instance.lock` in its data folder. A second launch drops a signal
file into `signals/` and exits; the first copy restores its window and comes to the front. No network
port is opened.

## Layout

See the repository layout in `CLAUDE.md`. Every module has a README naming the sprint that fills it.
