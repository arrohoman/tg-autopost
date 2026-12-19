# PLAN.md: build plan in phases and sprints

Source of truth: the Claude Doc "Telegram auto-post app: policy check and plan" (product rules) and CLAUDE.md (stack, conventions, guardrails). Sprints are two weeks each and run in order; a sprint starts only when the previous sprint's acceptance criteria pass. Tick items as they land.

Nothing reaches a real Telegram group before Sprint 11, and even then only after the owner switches a destination from dry run to live.

v1.0 is Sprints 0 to 23. Telegram is the main, fully automated path. Assisted posting on other sites and a few heavy features are in "Deferred to v1.1" at the end.

## Starting values (confirmed by the owner, 2026-12-18)

These live in one `Defaults.kt` as first-run values. Every one of them is editable by the owner in Settings (Settings screen, owner only, each change written to the audit log), and changes apply to new destinations and new posts from then on:

- Staff permissions: the default permission table (Sprint 8), editable per role and per person in Settings.
- New destination defaults: 1 post a day, 4 a week, 24-hour gap, 10:00 to 21:00 local time, both post types, links off. Editable in Settings; each destination's Rules tab can still override within the ceilings.
- Telegram approval: every post is approved by a person. Owner (admin) and Moderator approve posts by default; Staff do not approve unless the owner grants it in Settings. Auto-approve from templates stays off by default (owner can enable per destination).
- Dry run: a new destination stays in dry run until the owner switches it to live.
- 30% price-jump threshold and the join limit (5 a day), editable in Settings within the CLAUDE.md ceilings.
- Prices are always shown in US dollars (owner, 2026-12-19): post text and images change language, never currency. A product priced in another currency has no price that can be shown.
- Launch languages (owner, 2026-12-19): English first, plus Spanish, Portuguese, Vietnamese, Filipino, Chinese (Simplified unless the owner says otherwise), Arabic, Russian, French, Zulu and Swahili: 11 in all, editable in Settings. They replace the plan doc's suggested list (Bangla, Hindi, Urdu, Indonesian).

## Revision of 2026-12-18 (for the session already building)

The owner approved a leaner plan: 24 sprints (0 to 23) instead of 31, with the same guardrails, dry-run path and Hermes safety model.

- **Unchanged and kept as ticked:** Sprints 0, 1 and 2 (done).
- **Sprint 3 (running):** also takes the account status and pause tables and the health score as `core/domain` logic, so the screen only wires them. If those already sit in the UI layer, move them to `core/domain` before ticking Sprint 3. Nothing else in Sprint 3 changes.
- **New at the start of Sprint 4:** a small shared library, `core/domain/kit`: one transition-table state machine, one ceiling and strictest-wins helper, one append-only record helper and one `PriceRules` object. Every later state machine, ceiling and price check uses it. Sprint 2's sign-in states and Sprint 3's account states move onto it in Sprint 4 with their tests unchanged.
- **Sprint 5** is simpler: basic product states and a simple price-jump hold; the advanced edge cases moved to v1.1.
- **Sprint 8** builds the owner-only Settings screen first.
- **Old Sprint 13 (built-in browser and assisted posting)** moved to v1.1. Old Sprints 14 to 30 are renumbered and some are merged; the sprint list below maps them.
- Every sprint now runs on Opus 5.5 only; the per-sprint model choice is gone.

## Model

Every sprint is built and reviewed on Opus 5.5 (`claude-opus-5-5`). No other model is used, and there is no per-sprint model choice. Before a sprint starts, check that its acceptance criteria are specific enough to test.

## Sprint list and where each came from

| Sprint | Was |
|---|---|
| 0 Repo, build and CI | 0 |
| 1 Database, secrets, logging, audit log | 1 |
| 2 TDLib build and sign-in | 2 |
| 3 Accounts screen and account status | 3 + part of 4 |
| 4 Shared kit, communities, permissions, Rules tab | 4 |
| 5 Python helper and product catalog | 5, simplified |
| 6 Templates and images | 6 |
| 7 AI writer and languages | 7 |
| 8 Settings, approval queue, preview, roles | 8 |
| 9 Approval bot | 9 |
| 10 Scheduler, post states, dry run | 10 |
| 11 Live Telegram sending | 11 |
| 12 Find and join groups | 12 |
| 13 Dashboard, metrics, CRM | 14 |
| 14 Install, update, backup, first run | 15 |
| 15 Hardening and release candidate | 16 |
| 16 Decision record | 17 |
| 17 Hermes connection and lockdown | 18 |
| 18 Learning, drafting, chat and orders | 19 + part of 20 |
| 19 Jobs, reports and Hermes screens | rest of 20 + 21 |
| 20 Shadow and Approve modes | 22 |
| 21 Hermes hardening and owner trial | 23 |
| 22 Sales, costs, tracked links and KPIs | 24 + 25 |
| 23 Campaigns, offers and business reports | 26 to 30, core only |

---

## Phase 0: Foundation

### Sprint 0: Repo, build and CI
- **Goal:** an empty app window builds and runs on Windows from CI.
- **Scope:** Gradle multi-module layout from CLAUDE.md, version catalog, Compose Desktop window with tray icon, single-instance lock (second copy brings the first forward), detekt and ktlint, CI on Windows and Linux, dev profile with dry run forced on.
- **Modules:** all module skeletons, `app-desktop`.
- **Acceptance:** `./gradlew build` green in CI; app opens, shows tray icon; a second launch focuses the first window.
- **Tests:** single-instance lock test; CI fails on lint errors.
- **Done (2026-12-18, built on Opus 5.5):**
  - [x] Gradle multi-module layout from CLAUDE.md (14 modules), version catalog, Gradle 9.3.1 wrapper, JDK 21 toolchain and daemon
  - [x] Compose Desktop window with tray icon (Open, Quit) and dry-run banner
  - [x] Single-instance lock: OS file lock plus signal folder, no network port; a second launch restores and focuses the first window
  - [x] detekt (including type-aware `detektMain`, so `!!` fails the build) and ktlint wired into `check`
  - [x] CI workflow for Linux (build, lint, tests, pytest) and Windows (build, tests, dev-profile MSI artifact)
  - [x] Dev profile with dry run forced on (`BuildProfile`, `DryRunPolicy` in `core/domain`); only `-Pautopost.release=true` makes a release build
  - [x] Tests: single-instance lock (same JVM and a second process), dry-run policy, app folders; lint gate checked by hand (build fails on a `!!` and on ktlint errors)
  - [x] `./gradlew build` green in CI: run 50217615534 on commit f2b825f passed on Linux, Windows (with the dev-profile MSI artifact) and the Python helper job
### Sprint 1: Database, secrets, logging
- **Goal:** encrypted storage and safe logs that every later sprint uses.
- **Scope:** SQLDelight with SQLCipher; first schema (Account, Community, Permission, Contact, Rule, Team member, Audit log, Settings); migration runner with automatic backup before migrating; DPAPI `SecretStore` and `Secret` type; rotating logs (10 MB x 5) for app, helper and TDLib; redaction of phone numbers, tokens and keys; app PIN lock; injected `Clock`, UTC storage.
- **Modules:** `core/data`, `core/secrets`, `core/logging`, `core/domain`.
- **Acceptance:** database file can't be opened without the key; secrets never appear in logs (redaction test); a migration from v1 to v2 runs and leaves a backup.
- **Tests:** migration tests, redaction tests, append-only audit log test (update and delete refused).
- **Done (2026-12-18, built on Opus 5.5):**
  - [x] SQLDelight 2.4.1 over SQLCipher v4 (`io.github.willena:sqlite-jdbc`, SQLite3MultipleCiphers) with a raw 256-bit key; foreign keys on
  - [x] First schema (v1): Account, Community, Permission (versioned, edits refused), Contact, Rule, Team member, Audit log, Settings
  - [x] Schema v2 adds the app PIN lock (`migrations/1.sqm`); a frozen v1 fixture proves the upgrade
  - [x] Migration runner: copies the (still encrypted) file to `backups/` first, migrates in one transaction, refuses a newer database
  - [x] DPAPI `SecretStore` (one sealed file per secret, atomic writes), `Secret` with masked `toString`, `SecretName` registry, secret value registry
  - [x] Rotating logs (10 MB x 5) for app, helper and TDLib; every line redacted (registered secrets, bot tokens, API keys, long hex, `name=value` secrets, phone numbers)
  - [x] App PIN lock: 6 to 12 digits, PBKDF2-SHA256 hash, wait doubling after 4 wrong tries (survives restart), lock screen, set/change dialog, Lock now in the tray, audit rows
  - [x] Injected `Clock` everywhere, times stored as UTC epoch milliseconds; startup logs migrations; crash handler logs redacted stack traces
  - [x] Packaged app self-check (`--self-check`) run by the Windows CI job; runtime modules fixed for the database driver
  - [x] Acceptance: the database cannot be opened without the key (no key and wrong key both refused, no plain header on disk); redaction tests show no secret in logs; v1 to v2 migration runs, keeps data and leaves an encrypted backup
  - [x] Tests: migration (upgrade, same schema as a new database, newer refused), redaction, append-only audit log (update and delete refused), secret store (DPAPI on Windows), PIN lock, startup
---

## Phase 1: Telegram core

### Sprint 2: TDLib build and sign-in
- **Goal:** sign in one account on Telegram's test environment.
- **Scope:** pinned TDLib version built for Windows x64 and used through its JSON interface (`tdjson.dll` called with JNA, built by the `TDLib` workflow, `native/tdlib`); `TdClient` wrapper with coroutine API; one client per account with its own folder and DPAPI-protected database key; every sign-in state (phone, code, password, email address, email code, other-device confirmation, registration = stop, Premium purchase = stop, ready, logging out, closed); honest device and app name; sign-in screen says the app uses the Telegram API.
- **Modules:** `telegram`, `native/tdlib`, `app-desktop`.
- **Acceptance:** a test account signs in and out on the test DC; registration state stops with a message; session closed elsewhere pauses the account and shows Sign in again.
- **Tests:** sign-in state machine unit tests with `FakeTdClient`; one integration test on the test DC (manual trigger in CI).
- **Status (2026-12-18, Opus 5.5): code done, three items open.** TDLib is used through its JSON interface (`tdjson.dll` with JNA), not JNI; CLAUDE.md's stack table says so (owner's decision).
  - [x] State machine in `core/domain`: 13 steps, a table, and a test for every allowed and refused transition
  - [x] `TdClient` over td_json, one client per account with its own folder and DPAPI database key; every sign-in step; registration and Premium stop; honest device and app name; sign-in screen says the app uses the Telegram API
  - [x] Pinned TDLib 1.8.72 (`native/tdlib/tdlib.properties`) with a build script and a GitHub workflow that builds it
  - [x] `FakeTdClient` state-machine tests, plus a scripted-engine test of the whole service
  - [x] The workflow's Windows build of `tdjson.dll` finished (run 50221985943); its SHA-256 (`805b7d48...1e52`, checked against the release's SHA256SUMS, the release notes and a hash computed here) is in `tdlib.properties`; the app build downloads the zip and refuses it if the hash differs; the packaged app loads it and its self-check verifies 1.8.72
  - [x] Real-TDLib tests (run in CI on Windows): the DLL reports 1.8.72, TDLib refuses a logout before it has its parameters, and a real client starts, waits for a phone number, closes on request and frees its files
  - Manual check (2026-12-18, release build, the owner's own account on the real network, nothing posted): sign-in went WAIT_PHONE_NUMBER, WAIT_CODE, READY with no password step; the session, the database key, api_id and api_hash are kept encrypted (DPAPI); the logs hold step names only, no phone number or code. After a clean close and restart the account resumed on its own (STARTING, then READY in about 0.15 s, no code asked). Not yet tried live: sign out and the stop states. This does not replace the test-DC item below.
  - [ ] A test account signs in and out on the test DC (needs the owner's api_id/api_hash and a 99966XYYYY test account as repository secrets; run the "Test DC sign-in" workflow)
  - [x] CI green on the commits after the shared-database race was fixed (the first Sprint 2 commit failed on Linux with `SQLITE_BUSY`; 7c45be1 and 718402c pass)
### Sprint 3: Accounts screen and account status
- **Goal:** manage up to 10 accounts.
- **Scope:** account status table in `core/domain` (Active, Paused by owner, Paused by warning, Limited, Signed out, Removed) with every allowed transition and its reason, and the health score as domain logic, so the screen only wires them (moved here from Sprint 4); add, pause, resume, sign out, Remove account (logs out and deletes the folder); account card with status, health score, groups, posts today, last warning; uninstall offers to remove all sessions; health score formula (start 100, -40 spam limit, -20 removal or ban, -5 per admin deletion within a day, +1 per clean day, pause below 50).
- **Modules:** `telegram`, `core/domain`, `app-desktop`.
- **Acceptance:** 10 test accounts run side by side, each on its own thread and folder; removing one leaves no files.
- **Tests:** status transition tests (one per allowed move, refused moves rejected); health score unit tests; remove-account file cleanup test.
  - Revision of 2026-12-18: Sprint 3 now also holds the account status and pause tables and the health score as `core/domain` logic. They were already built there in Sprint 3 (`AccountHealth.kt`: `AccountStatusTransitions`, `PauseTransitions`, the health score), and the screen only wires them, so nothing moves. The names differ from the new list: status (Ready, Stopped, Signed out, Signed out elsewhere, Removed) and pause reason (Owner, Warning, Low health, Session ended, Duplicate account, Different user) are two tables, which together cover Active, Paused by owner, Paused by warning, Limited, Signed out and Removed.
- **Done (2026-12-18, built on Sonnet 5.5, ticked after Opus 5.5 reviewed it against the guardrails: PASS on the fourth review of 80b6492).**
  - **Third Opus review (of d32b628): PASS WITH CONDITIONS (two conditions).** Fixed in the next commit: a duplicate or wrong-account pause is about the slot, so it is never inherited (otherwise remove and re-add would lock a Telegram account out for good), a stale one becomes an owner pause when the slot links cleanly, and a warning a conflict was covering is remembered and comes back; Remove trusts a saved "signed out" status only when no TDLib data is left on disk and no client is running, and a client that closes on its own counts as logged out only if TDLib reported the logout. Also: the removing mark is taken under the sign-in lock, the link check is no longer skipped during a removal, and a conflicting slot is not reconnected at start. The fourth review passed.
  - **Second Opus review (of 718402c): PASS WITH CONDITIONS (five conditions, A to E).** Fixed in the next commit: a slot belongs to one Telegram user for good (a different user is refused and paused, so swapping the number cannot clear a warning); a duplicate or different-user slot cannot be resumed and its client is closed; Remove asks TDLib instead of trusting the saved status, treats a client that closes before it can say as "could not check", and counts a logout only when TDLib reported it; links and junctions are recognised from the file attributes, not by comparing real paths; closing a client twice is safe and a dead session is replaced; sign-in and removal cannot overlap; a Telegram warning outranks every pause but a wrong account. 
  - **First Opus review (of 7c45be1): FAIL.** It found one blocker and five major problems, and showed that the "removing leaves no files" test had never run (JUnit 5 silently skips a test that returns a value, so PLAN.md's earlier "passes" was wrong). All were fixed in the commit after it, plus the minor ones; 
  - [x] Add (at most 10), pause, resume, sign out, Remove account (signs out, closes the client, deletes the folder and the database key, keeps the row so its groups keep their history)
  - [x] Account card: status, health score, groups, posts today (always 0 until Sprint 10), last warning, pause reason
  - [x] Health score: start 100, -40 spam limit, -20 removal or ban, -5 per admin deletion, +1 per clean UTC day, pause below 50; worked out from an append-only event log, never stored
  - [x] Uninstall: "Remove all sessions" in the app and `autopost.exe --remove-all-sessions` (refuses while the app is open; creates nothing on a PC that was never set up, checked on the real exe). The prompt in the MSI uninstaller is Sprint 15.
  - [x] Acceptance, 10 test accounts side by side, each with its own client, folder and key: passes with a scripted TDLib that now refuses requests before the parameters are set, as real TDLib does; the run against the real `tdjson.dll` waits for the TDLib build (see Sprint 2). TDLib allows one receive loop per process, so the accounts share one receive thread.
  - [x] Acceptance, removing one leaves no files: passes (folder with leftovers, database key, other accounts untouched), and the test now really runs
  - [x] Review fixes: removing and re-adding the same Telegram account carries its health history and pause over; one Telegram account never holds two slots; a removed account never signs in or comes back from a late update; a warning replaces an owner pause; Remove checks the exact folder, never follows links or junctions, waits until the client is closed, checks the key deletion and runs off the UI thread; logout waits for TDLib to be ready; a state table for account status and for pause reasons; one lock for sign-in and for the card snapshot
  - [x] Tests: health score (11), status and pause tables (per pair), health and account repositories (12), account management and removal safety (17), uninstall command (6); the build now fails if a test is written so JUnit would skip it
  - Decisions for the owner, all on the stricter side (CLAUDE.md: stricter wins): a removal or ban pauses the account like a spam limit does; an account below 50 cannot be resumed until it recovers; only a person resumes, and after a Telegram warning is asked to confirm; "-5 per admin deletion" counts deletions within a day of posting (events arrive with Sprints 11 and 14). Open question: `--remove-all-sessions` does not ask for the app PIN, so anyone at the PC could sign every account out.
  - Dev databases made by the first Sprint 3 commit (7c45be1) are at v3 without the `removed_account` table, and v3 was edited in place before any release: delete them (`%LOCALAPPDATA%\autopost-dev`) rather than migrate.
  - Known and left: `AccountHealthRepository.score/card` still use `checkNotNull` for an unknown account id (a caller bug, not a user error); a Windows file-sharing quirk (files held open without sharing) is covered by a Windows-only test.
  - Fixed on the way: several threads each opened their own database connection and collided (`SQLITE_BUSY`); every repository call now runs under one lock (`DbLock`).
  - Follow-ups the last review listed as minor (none blocks the sprint): a slot whose `getMe` never succeeded is never linked, so removing it remembers nothing; a reason that arrives while a conflict pause is in place is not remembered in `previous_reason`. Owner decision still open: `--remove-all-sessions` and the PIN.
### Sprint 4: Shared kit, communities, permissions and Rules tab
- **Goal:** destinations exist with permission records and rules, and the ceiling logic is proven.
- **Scope:** first, the shared kit in `core/domain/kit`: `StateMachine` built from a transition table (allowed moves, reasons, time limits) with a test helper that checks every row; `Ceiling` and strictest-wins merge (a value above a ceiling saves as the ceiling, admin-word locks); `AppendOnly` record helper used by the audit log and later the decision record; `PriceRules` (price-jump threshold, no typed prices, honest "was" price) as the one home for price checks. Move Sprint 2 sign-in states and Sprint 3 account states onto `StateMachine` with tests unchanged. Then: Communities list from each account's joined groups, matched by chat ID; supergroup upgrade moves the record; permission record (required to leave "paused"); stages (Found, Joined, Permission asked, Posting, Rules ban ads, Not allowed, No reply); Rules tab with frequency, gap, post types, hours and days in the destination's time zone, language, product types, links, account, approval mode, posting mode, typing status; presets with overrides; strictest-rule-wins and admin-word locks; global ceilings.
- **Modules:** `core/domain/kit`, `core/domain` (rules engine), `core/data`, `app-desktop`.
- **Acceptance:** a destination without a permission record can never be planned; a value above a ceiling saves as the ceiling; an expired review date pauses the destination.
- **Tests:** kit tests (table check helper, ceiling merge, append-only refusal); property tests for the rules engine (result is never looser than any input rule or ceiling); time zone and daylight-saving tests.
- **Done (2026-12-18, built on Opus 5.5).**
  - [x] Communities list: each signed-in account's groups and channels read from Telegram on one press (main and archived lists, read only), matched by chat ID; a chat kept for another account stays with it (guardrail 4); a group the account left is paused, never deleted; a partial read never marks anything as left; a flood wait stops the read
  - [x] Supergroup upgrade moves the record, its permission records and its rules to the new chat
  - [x] Permission records: who agreed, when, proof, what content, how often (the admin's word as structured terms) and a review date within a year; a change is a new version; records and terms can be neither edited nor deleted (database triggers)
  - [x] Stages Found, Joined, Permission asked, Posting, Rules ban ads, Not allowed, No reply as a table with a test per move; Posting only with a valid record; after a "no" the app never asks again
  - [x] Destination pauses: a new destination starts paused (waiting for permission) and in dry run; only a person resumes, and only with a valid record, at Posting, while still a member; an expired review date pauses it (at start and every hour)
  - [x] Rules engine and Rules tab: frequency, gap, post types, hours and days in the destination's own time zone, languages, products, links, approval mode, posting mode, typing; presets with the destination's own values on top; the admin's word locks its fields; ceilings (one post a day per group unless the admin allowed more); a value above a ceiling is saved as the ceiling
  - [x] `Defaults.kt` with the confirmed starting values, copied into each new destination
  - [x] Schema v4 (`migrations/3.sqm`); migrations from v1, v2 and v3 give exactly the schema of a new database
  - [x] Acceptance: a destination without a permission record is never planned (property test over every other input, and end to end through the database); a value above a ceiling is saved as the ceiling; an expired review date pauses the destination
  - [x] Tests: property tests (3,000 random cases each: never looser than the ceilings, the admin's word or the chosen values the admin's word leaves open; strictest is order-free; what is saved never passes a ceiling); time zone and daylight-saving tests (London and New York changes, windows past midnight, the PC's own zone changed during the test); stage table; repository; joined-chats reader; service
  - Design decision for the owner: where the admin's word covers a field, the admin's value is used (still within the ceilings), so an admin's "two a day" is not cut back to the default one. The property test found the first version doing that.
  - Not covered yet: the planner that uses the gate is Sprint 10; the Settings screen to change the defaults is Sprint 8 (until then the defaults are the confirmed values); the Communities screens have not been looked at on screen.
  - **Revision of 2026-12-18: Sprint 4 was opened again for the shared kit** (`core/domain/kit`), which was not part of Sprint 4 when it was first ticked. **Kit done (2026-12-18, on Opus 5.5):**
  - [x] `StateMachine` from a transition table: every move with its reason, optional time limits per state, `move` as a typed result; `tableProblems` checks every row (each move has a reason, the machine's own decision never allows a move outside the table, every state can be reached)
  - [x] `Ceiling` and `Strictness`: strictest-wins merge, clamp to a ceiling, admin-word locks; the rules engine's `strictest` and its locks now use them (its own helpers are gone)
  - [x] `AppendOnly` (add, recent, count; no update or delete), with an in-memory version for fakes; the audit log implements it (the database triggers still refuse UPDATE and DELETE)
  - [x] `PriceRules`: the price-jump hold (moved from `PriceJump`, same behaviour for now; Sprint 5 aligns it), `typedPrices` for post text, and the honest "was" price (the lowest real price of the last 30 days)
  - [x] Sign-in steps, account status and community stages run on `StateMachine`, every move with its reason; their existing tests pass unchanged. Product states move in Sprint 5.
  - [x] The account and destination pause rankings ("the more serious reason wins") run on the kit's strictest-wins ranking in `core/domain`, after the Opus review of the aligned Sprint 5 found them outside it
  - [x] Kit tests (table check on a sample machine and on all three app machines, ceiling merge and clamp with a 3,000-case order-free test, append-only copies, price rules)
---

## Phase 2: Content pipeline

### Sprint 5: Python helper and product catalog
- **Goal:** products come in and are checked every 2 hours, with a simple guard against wrong prices.
- **Scope:** embeddable Python with pinned libraries; JSON-lines protocol with job id and time limit, restart on crash; intake from the owner's channel (agreed post format, edits and deletions tracked, duplicates skipped) and from listed websites or feeds (requests with ETag/Last-Modified, Beautiful Soup + lxml, feedparser); Product and Product history tables; content hash and offer hash (SHA-256); product states on the shared `StateMachine`: Active, Sold out (at once, back to Active when in stock again), Unknown (after 3 failed loads), Delisted (after 3 loads that load but don't find the product), Archived; a failed load never marks a product delisted; 2-hourly check spread over the window, at most 4 sites at once and one request every 2 seconds per site; price-jump hold through `PriceRules`: a price change of 30% or more (owner can change it in Settings) holds that product's posts until a person confirms the new price; 24-hour failed-check alert hook.
- **Modules:** `helper-python`, `pipeline`, `core/data`.
- **Acceptance:** a price change adds a history row and never re-opens approval; a 30% jump holds posts until confirmed; a failed load never marks a product delisted; checks touch only listed sources.
- **Tests:** product state table tests; price-jump hold tests; helper protocol tests (timeout, crash, restart); pytest for parsers with saved pages; hash tests.
- **Moved to v1.1:** see "Deferred to v1.1".
- **Done (2026-12-18). Built on Sonnet 5.5, moved to Opus 5.5 after the second failed review, aligned to the revised scope, and ticked after the Opus 5.5 review of 5f1a5cd: PASS WITH CONDITIONS, conditions fixed in the commit after.**
  - **Opus review of the aligned sprint (of 5f1a5cd): PASS WITH CONDITIONS.** Acceptance met, no guardrail broken, the moved tables unchanged. Fixed in the next commit:
    - Kit rule: the account pause ranking and the destination pause ranking (which lived in `core/data`) now both run on the kit's strictest-wins ranking in `core/domain`, with a test for every pair.
    - The kit's ranking refuses a value it does not list (it used to let it win, which would loosen a rule); enum rankings must list every value.
    - `PriceRules.typedPrices` finds prices in any digits and in currency words ("৳৫০০", "₹५००", "Rs 500", "500 টাকা", "12.99 dollars"), with codes in capitals so "Try 3 packs" is fine; the honest "was" price must be above the offer and the lowest of the 30 days before the offer started.
    - Table tests use the real decision functions (the product table is checked against every check result and action); the table builder refuses moves to states outside the table.
    - A page that suddenly shows no products sends the owner a warning (once a day per source) through the alert hook; a load that runs again after a crash counts "not found" only once.
    - Schema v5 (`migrations/4.sqm`) changed in place again before any release (`restock_streak` dropped, `judged_in_load` added). Your real database is at v4 and migrates cleanly; a dev database opened by an earlier Sprint 5 build should be deleted rather than migrated.
  - **Fourth Opus review (of 5f69c73): FAIL** (2 majors, minors). All third-review findings were confirmed closed. Fixed in the next commit:
    - Guardrail 14: a badly formed number no longer gives a price 100 or 1000 times off ("$1,000,00", "$0.999", "$00,500"). Both parsers now accept only a well-formed number: no leading zeros, thousands in threes with one separator, and exactly two decimals after the other separator. A number also may not touch another number through any mark ("CHF 1'234.50", "$12½", "$4.99/9.99"), ranges with "to", "~" or "—" are refused, and a text that names two currencies ("$12.99 (CAD)") gives no price. Word edges are spelled out, so Kotlin and Python agree on every one of the 91 shared examples.
    - The suspicious-loss rule could stall a page that shows a different part of its products each time, and add none of its new products. Suspicious checks now count in a row whatever is missing, and on the third the load is accepted: only products missing in every one of those checks count as not found, and new products come in.
    - Minor: a 404 on a feed never delists the entries that fell off it; when a site changes a product's address, the product keeps its history under the new id (with an "ID changed" row) instead of being delisted and created again; prices are shown the same on every PC whatever its language settings.
  - **Third Opus review (of 5e8bb2e, pushed as 69b765e): FAIL** (3 majors, minors). The four second-review majors were confirmed fixed. Price findings fixed in the next commit, as the owner asked (prices are written the usual way, "$12.99", with no space inside the number):
    - Both parsers read a price only as a currency sign or code right next to one number. A number with a space inside it or next to another number across a space ("1 299,00 €", "$ 12 99", "$12.99 2 left"), a range ("$4.99-9.99"), a 3-decimal currency, or several prices give no price instead of a wrong one.
    - A page's price element must hold only the price (markup like `<span>$</span>12<sup>99</sup>` gives no price); schema.org and meta prices are read in machine form ("." decimal, known currency only); a default currency must be a known one.
    - Kotlin and Python read one shared table of examples (`helper-python/tests/price_cases.json`), so they cannot drift apart; prices are shown the same way ("$12.99", "€4.99", "12.99 AUD").
    - The rest, fixed in the commit after: the mass-loss rule counts only products from the last accepted load and adds nothing new from a suspicious page, so a wrong page showing as many other products still needs 3 checks; a load is saved only after its products are marked, so a load cut short cannot delist anything through later 304s; a delisted product no longer blocks the same product listed again under a new address.
    - Schema v5 (`migrations/4.sqm`) was changed in place during these reviews, before any release had it. Your real database is still at v4 and will migrate cleanly. A dev database (`%LOCALAPPDATA%\autopost-dev`) opened by a Sprint 5 build before this commit would be at an older v5: delete it rather than migrate (none was made in this session).
  - **Second Opus review (of 79d7073): FAIL** (4 majors, minors). The sprint then moved to Opus 5.5, as CLAUDE.md says after a second failed review. Fixed in the next commit:
    - The "most products vanished" rule could wedge a source for good (already delisted products counted as vanished). It now counts only live products, still takes in what is on the page, and accepts the same loss on the third check in a row, so a real clear-out goes through and nothing stays stuck.
    - The "every post vanished" guard could stop a cleared channel from ever reading new posts. New posts are now always read; a new readable post proves access, so the deletions apply at once; otherwise the loss is accepted on the third check in a row. A one-post channel is covered too.
    - Guardrail 14: a price no longer runs into the numbers after it ("$12.99, 500 coins" read as $1,299.50; "$12.99 2 left" as $12,992). A plain space is never a thousands separator; "$5.00 $5" is one price in both parsers.
    - A product that fell off a feed was kept Active by later "not modified" answers. Each good load is now numbered and each product remembers the load it was last seen in: a 304 refreshes only products seen in the last load, so one that fell off a feed ages and is alerted.
    - Minor: Telegram's wait is now kept per account (a channel listed during the wait waits too, and Sprint 11 and 12 can read it); a 404 counts only live products; the helper refuses a listed name that resolves to a private or local address.
    - Left as it is (fail-safe): a job that runs over its time limit restarts the whole helper, so other jobs running then count as failed loads.
    - Condition for Sprint 10: the planner never uses a product whose last good load is older than its source's last good load (on a feed this means it fell off the feed).
  - **First Opus review (of baf9c66): FAIL** (1 blocker, 6 majors, minors). Fixed in the next commit:
    - Blocker: a "not modified" answer brought removed or delisted products back to Active. It now repeats the last load: a product that was missing stays missing.
    - Guardrail 6: the never-read list is now matched after removing a trailing dot and capitals (`reddit.com.`), covers `fb.com`, `redd.it`, `fbcdn.net`, `twimg.com`, `threads.net` and the like, and refuses IP addresses, `localhost` and `.local` or `.internal` names, in both Kotlin and Python.
    - A challenge page or soft 404 ("Just a moment...") can no longer become a product (a page with no price gives no item) and a page that loses most known products at once is a failed load, not a sold-out shop. A feed's older entries falling off it are not "not found". A 404 on a page with several products is a failed load.
    - Guardrail 14: a price is now the number written next to a currency sign or code; a pack size ("500 Diamonds - $4.99") is never the price, and unclear text gives no price (same rules in Kotlin and Python, with the same examples).
    - Confirming a held price now needs the price the person was shown; if a newer one replaced it, nothing is confirmed.
    - Guardrail 3: Telegram's flood wait is saved against the account and no channel of that account is read until it is over; a 429 with no number counts as 6 hours.
    - One bad Telegram reply can no longer archive products: a message that is not the one asked for is an error, only an explicit null is a deletion, and if every known post seems gone at once nothing is archived.
    - Minor: helper start and close races, one check of a source at a time, alerts stop for delisted products and switched-off sources.
    - Left as decisions: two packs with the same title, description and image count as one product wherever they come from (a duplicate is skipped, not added); CI installs the helper's top-level pins, while the shipped runtime is fully hash-pinned.
    - Conditions for Sprint 10: a product with no price, or with a held price, is never planned; images taken from pages (Sprint 6) go through the same never-read list before anything is downloaded.
  - [x] Embeddable Python with pinned libraries: `helper-python/scripts/build_embedded.py` builds Python 3.12.10 (SHA-256 checked) with requests, beautifulsoup4, lxml and feedparser installed from `requirements.txt` with `--require-hashes`, and checks that it answers `ping`; run in Windows CI
  - [x] JSON-lines protocol: job id, time limit (the Kotlin side kills a helper that runs over and starts a new one), restart after a crash, up to four jobs at once; the helper gets a clean environment (no Telegram secret, no key, no proxy setting)
  - [x] Intake from websites and feeds: only listed sources are fetched (the helper checks every redirect hop too; Quora, Reddit, Facebook, X and Instagram are refused even if listed); requests with ETag and Last-Modified; Beautiful Soup + lxml with a page profile, then schema.org data, then meta tags; feedparser for feeds; honest user agent, no proxies
  - [x] Intake from the owner's channel: product posts in the agreed format (below), edits tracked as checks, deletions archive the product, repeats skipped; the Telegram reader only reads (`getChat`, `getChatHistory`, `getMessages`) and a flood wait stops the read
  - [x] Product, product history and channel-message tables (schema v5, `migrations/4.sqm`); history is append-only (database triggers); content hash and offer hash (SHA-256, known answers checked against Python)
  - [x] Product states on the shared `StateMachine`: Active, Sold out (at once, back to Active as soon as it is in stock), Unknown after 3 failed loads, Delisted after 3 loads not found, Archived, every move with its reason and a test per row
  - [x] Checks every 2 hours, each source at its own spot in the window, at most 4 sites at once, one request every 2 seconds per site, no catch-up burst after a sleep
  - [x] Price-jump hold through `PriceRules`: a change of 30% or more either way (or a new currency) holds the product's posts until a person confirms the new price; 24-hour failed-check alert hook (once a day per product) and a source warning for a page that suddenly shows no products
  - [x] Acceptance: a price change adds a history row and never touches the content hash (so never re-opens approval); a 30% jump holds posts until confirmed; a failed load never marks a product delisted (property test over random check histories, and through the database); checks touch only listed sources
  - [x] Tests: domain (state table, hashes, price jump, schedule, source policy, price text), repository, pipeline (helper process with timeout, crash and restart; loader and checker; runner in virtual time; channel parser and intake; real Python helper), Telegram reader, pytest (177); all pass
  - Decisions for the owner:
    - **The channel post format is my proposal** (PLAN.md did not give one): `#product` on the first line, then Title, Price (with currency), and optionally Type, Stock, Link, Description. Say if the owner's channel already uses another format.
    - A price change of 30% or more either way (or a new currency) is held until a person confirms it; a held product keeps its last confirmed price and the planner must skip it (Sprint 10). A page that goes back to the old price clears the hold by itself. Who may confirm is a role check in Sprint 8; until then the caller passes who did it and the audit log records it.
    - A page that loads but reads as empty counts every product as not found, like any good load (the guard against that is v1.1 work); the owner gets a warning when it happens.
    - A deleted channel post archives its product (a person did that, and it can be brought back), with its own history row.
    - An answer of "not modified" is applied as "nothing changed since last time", so it keeps a held price held and counts as a good load.
  - Not done: no screen yet (the Sources and Products screens come with Sprint 8's approval queue); nothing starts the 2-hour loop inside the app yet (`CheckRunner.runForever` is built and tested, wiring it into `app-desktop` belongs with those screens); the MSI does not ship the Python runtime yet (the build script exists and runs in CI; packaging is Sprint 15).
  - **Aligned to the revised Sprint 5 scope (2026-12-18, on Opus 5.5), after the shared kit was built:**
    - Product states run on the shared `StateMachine`, every move with its reason; the table passes the kit's table check.
    - Sold out goes back to Active as soon as a load shows the product in stock (the two-load restock rule is gone; a delisted product listed again is Active or Sold out at once).
    - The price-jump hold is `PriceRules.holds`: a change of 30% or more either way, or a new currency, holds the product's posts until a person confirms the new price.
    - Moved out to v1.1, as the plan says: the mass-loss guard (many products vanishing at once held instead of delisted) and the empty-page rule (a page that reads as empty now counts every product as not found, as any good load does). The channel's all-posts-vanished guard stays: it protects against a bad Telegram reply, not a changed site.
    - Kept from the reviews because they are about correctness, not the advanced cases: the strict price grammar, feeds not judging entries that fell off them, "not modified" repeating the last accepted load, a 404 on a page with several products counted as a failed load, a changed product address keeping its history.
### Sprint 6: Templates and images
- **Goal:** each product gets its image per template and language.
- **Scope:** template file format (text boxes, font, size, colour, alignment, max width, mirrored RTL version, shrink to fit); Pillow rendering with libraqm and fribidi.dll; Noto fonts for all 11 launch languages; image key includes data hash; cleanup of unused files after 30 days; photo metadata removed.
- **Modules:** `helper-python`, `pipeline`.
- **Acceptance:** Arabic (right to left, mirrored layout), Chinese, Vietnamese (tone marks) and Russian (Cyrillic) render correctly; the same data reuses the same file; price-showing images re-render only when price changes.
- **Tests:** golden-image tests per script; cache-key tests.
- **Done (2026-12-19, on Opus 5.5), ticked after the Opus review: PASS WITH CONDITIONS, conditions fixed in the same commit as the ticks.**
  - **Opus review (of a1e37be): PASS WITH CONDITIONS.** All four scripts render correctly and the golden tests catch real breakage (letters forced apart, no mirroring, marks removed, the wrong font). Fixed:
    - A template's own words may not carry a price (only `{price}` may), checked with `PriceRules` when it is saved.
    - A background photo's SHA-256 is part of the template version: a replaced photo is a new version that needs approval again, and the renderer refuses a photo that no longer matches.
    - Cleanup and reuse run under one lock: a file is removed only while its row is still stale, never between being found and being handed out; drawing an image again keeps its kept mark; marking an image kept says when there is no such image; two drawings of one image never share a temp file.
    - Prices are always shown in US dollars (owner's decision, instead of teaching the price check more currencies): a template showing the price is not drawn for a product priced in another currency.
    - What draws the images (helper, Pillow, its layout libraries, the fonts) is part of every image key, so an update draws images again instead of reusing old ones.
    - Chinese lines never start with closing punctuation or end with opening punctuation.
    - FriBiDi is checked by SHA-256 and loaded by its full path before Pillow asks for it, so a planted DLL of the same name is never used; photos are opened only as JPEG, PNG, WEBP or GIF up to 40 megapixels; a background name must be a plain file name (no folders, drives or network names).
    - Typed errors for bad sizes and boxes, and a separate error when a product's own title or description carries a price.
  - [x] Template format (JSON): size, colour or photo background, text boxes with position, size, font size and smallest size, weight, colour, alignment (start, center, end), line spacing, and "latin" for a price or brand name; for Arabic every box is mirrored and "start" means the right side; text shrinks to fit its box and is refused (never cut) if it cannot fit at the smallest size
  - [x] Pillow 13.0.0 with libraqm (HarfBuzz) and FriBiDi: FriBiDi is the conda-forge Windows build (SHA-256 checked); the shipped Python runtime is built with it and checks that text layout works before it is accepted
  - [x] Noto fonts for the 11 launch languages (English first, then Spanish, Portuguese, Vietnamese, Filipino, Chinese (Simplified), Arabic, Russian, French, Zulu, Swahili, decided by the owner on 2026-12-19): Noto Sans (Latin with Vietnamese marks, and Cyrillic), Noto Naskh Arabic and Noto Sans SC, pinned to a google/fonts commit, each checked by SHA-256 (git hashes cross-checked with GitHub), fetched by `scripts/fetch_assets.py`, each font's OFL notice kept with it
  - [x] Image key: template id, version and layout hash, language and a hash of only the values the template draws; the file is named by the key, so the same data reuses the same file and a price change re-draws only templates that show the price; a template change is a new version (template versions can never be edited)
  - [x] Images not used by a sent post are deleted after 30 days; a sent post keeps its image for good (Sprint 10 marks it)
  - [x] Photo metadata removed: drawn images start blank and a background photo is copied pixel by pixel; `strip_metadata` cleans product photos (EXIF, GPS, comments)
  - [x] An image never shows a typed price outside `{price}` (checked with `PriceRules`), and a template that shows the price is not drawn for a product without a confirmed price
  - [x] Acceptance: Arabic (joined, right to left, mirrored), Chinese, Vietnamese (tone marks) and Russian render correctly (golden images, looked at by eye before they were saved, plus checks that Arabic joins and mirrors); the same data reuses the same file; price-showing images re-draw only when the price changes
  - [x] Tests: golden images for English, Arabic, Chinese, Vietnamese, Russian and French; layout, shrink, refusal and metadata tests; image key tests; template and image repository tests; image service tests (reuse, price change, versions, cleanup, refusals); the real helper draws Arabic from Kotlin
  - Notes: schema v6 (`migrations/5.sqm`) adds template versions and images. Prices are drawn the usual way ("$4.99"); each language's own number style comes with Sprint 7. Nothing calls the image service yet: Ready posts (Sprint 8) and sending (Sprint 10) use it. The installer's third-party notices (Sprint 14) must include the three fonts' OFL notices and FriBiDi's LGPL. Text drawn on images is in the product's own words until Sprint 7 writes each language. For Sprint 10: skip products whose price is held, and draw images at send time so the drawn price is the current one.

### Sprint 7: AI writer and languages
- **Goal:** one post text per product and language, with placeholders.
- **Scope:** `DraftWriter` with Ollama, Gemini and Claude; model per language; prompt rules (real price, how to buy, no false claims, admin limits); placeholders only, never typed prices (checked by `PriceRules`); glossary per language; English back-translation; writes only languages that an active destination uses; content hash change retires texts and drafts once per language; 3 redrafts then manual edit; language detection with lingua on the last 200 messages (totals only), 60% majority rule, admin's language wins, monthly recheck; when detection is unsure (for example a language written in another script), the app asks the owner.
- **Modules:** `ai`, `pipeline`, `helper-python`.
- **Acceptance:** no prices in model output (validator rejects digits next to currency); no message text stored from detection; cloud keys only from `SecretStore`.
- **Tests:** placeholder validator tests; detection totals-only test; fake writer for pipeline tests.
  - [x] `DraftWriter` with Ollama (on this PC), Gemini 2.5 Flash-Lite and Claude Haiku 5.5 (official Anthropic Java SDK, low effort); a writer chain tries them in order per language (a language can have its own order) and skips a writer that is off, has no key or writes words that fail the checks
  - [x] Prompt rules: `{price}` once (filled at send time in US dollars, written the English way, "$1.50"); how to buy through `{link}` (order links) and `{support}` (support link), filled at send time in English, only where the admin allows links, otherwise "message the seller"; `{stock}` allowed; no false claims (official, urgency, scarcity, guarantees, best, cheapest, free); within what the admin allowed; glossary kept and avoided; at most 600 characters; a bold headline with `**…**`; the product's words go in as quoted data, never as instructions
  - [x] Owner's sample post as a style example (emoji-led short lines, bold headline, call to order, then order and support links): used for style only, and left out if it types a price or a link itself
  - [x] Draft check (`DraftCheck`, on `PriceRules`): refuses a typed price in the words or the English back-translation (any currency sign, code or word of the launch markets, any digits, Chinese numerals, "1.50美元", "5 долларов", "10 دولارات", "100.000đ", "50k" in Vietnamese, "50 piso", "dola 2", "99 cents", "1.50 US dollars", full-width "＄5", "R 99" in English and Zulu); the product's title and the glossary's keep terms are names, not claims or prices ("Free Fire", "R6 Credits", "元宝"), unless the name itself types a price or link; text is normalised (NFKC) before checking; `{price}` exactly once, no stray braces; typed links include short links, the launch markets' domains, `tg://`, `telegram.dog` and "@ name", a missing `{price}`, unknown placeholders, typed links and @names, link placeholders where links are not allowed, false claims in the back-translation, glossary words to avoid, more than 900 characters, and a missing back-translation; the same check runs on words a person types
  - [x] Post text states on the kit (draft, approved, rejected, retired); a change is a new version; approved words cannot be edited and no text is deleted (database triggers); the first decision wins; a new approval retires the text it replaces; a draft written for older product words is retired, never approved, and approved words for older product details no longer count; every retirement goes through the table
  - [x] Only languages that an active group uses (valid permission, not paused, language decided) are written; groups of one language share one text, so the strictest link rule wins
  - [x] Changed product words retire the texts of every language once; a rejected text can be redrafted 3 times, then a person edits it by hand
  - [x] Language detection: lingua 2.2.0 (pinned with its hash) on this PC, on the last 200 messages read through the account that is a member; only totals are kept, the words are dropped when the helper answers; 60% of the sampled messages decides; too few messages, mostly unclear messages, no majority or a language not launched asks the owner, with the top launch languages as suggestions; the admin's language (one language in the permission record) wins without reading; a detected language is checked again after 30 days; the owner's answer stands (a forced recheck only refreshes its totals); an admin language the admin no longer names is read again; a flood wait stops the check
  - [x] Cloud keys only from `SecretStore` (`ai.gemini.key`, `ai.claude.key`), read when a draft is written; an error never carries a key; the Claude call always goes to api.anthropic.com (an environment setting cannot redirect the key), retries once, reports a refusal or a cut-off answer as its own error, and turns any SDK error into a typed error
  - Review (Opus 5.5, 2026-12-19): pass with conditions; every finding fixed (typed prices and links that slipped through, names blocked as claims or prices, approval of out-of-date words, price stated once, owner's answer on a forced recheck, stale admin language, product text closing its quoted block, Claude call errors and retries, retirements through the table), with tests for each.
  - Notes: schema v7 (`migrations/6.sqm`) adds post texts, glossary terms and each group's language (totals only, no text column). Settings for the Ollama model, the model plan, cloud keys, glossary and the sample post come with Sprint 8's Settings screen; drafts reach people through Sprint 8's approval queue. For Sprint 8 (from the owner's sample post of 2026-12-19): words drawn on a template (taglines, button text, "12 MONTHS", "USD / TOTAL PRICE") also need each language, written and approved like post texts; @names drawn on an image count as links, so an image that shows them goes only where links are allowed; publisher art (logos, product screenshots) only where reseller terms allow (guardrail 14).

---

## Phase 3: Approval

### Sprint 8: Settings, approval queue, preview panel, roles
- **Goal:** people with the right role see exactly what will go out and approve it.
- **Scope:** built first: owner-only Settings screen to edit the permission table per role and per person, new-destination defaults, price-jump threshold and join limit, every change audit-logged; the permission matrix and first-decision-wins in `core/domain` as the one source of truth that Sprints 9, 11 and 20 reuse. Then: Ready post freeze (text version + template version); approval queue with keyboard shortcuts and batch approve by product and language; preview panel (one tab per platform, real image, text and back-translation, latest check numbers with their time, per-destination rules, all-languages grid, warnings: Telegram caption limit from TDLib, X 280, Facebook See more, missing link or image, failing checks, image language; over-limit caption blocks approval); roles Owner, Moderator, Staff with the default permission table (Owner and Moderator approve; Staff approval off unless granted); scope per person, optional no-self-approval, first decision wins; audit log with CSV export; auto-approve per destination, owner only; decision events for Phase 7 (reason chip on every reject, the AI text and the approved text kept side by side on every edit, redraft requests) written in the same transaction as the decision.
- **Modules:** `app-desktop`, `pipeline`, `core/domain`.
- **Acceptance:** approval records who, when and the content hash; an approval after a rejection is refused; staff see no Edit button; by default staff see no Approve button; a Settings change to new-destination defaults applies to the next destination created and is in the audit log.
- **Tests:** permission matrix tests for every role and action; first-decision-wins concurrency test; preview warning tests.
- **Done (2026-12-19, built and reviewed on Opus 5.5):**
  - [x] Owner-only Settings screen: the team (each person with their own PIN, role, on/off and scope), the permission table per role and per person (person beats role beats default), new-destination defaults, price-jump threshold (1 to 50%), joins per day (at most 5), order and support links, sample post, default template, no-self-approval, Ollama model, Gemini and Claude keys (DPAPI, never shown again) and the glossary; every change is one audit row under the person who made it
  - [x] `core/domain` is the one source of truth: `Role`, `Action`, `TeamPermissions` (default table, overrides, scope, no-self-approval) and `ReadyPostStates` (first decision wins); owner-only actions (Settings, team, auto-approve, switching live, accounts) can never be granted, even by a stored row
  - [x] Own PIN each (owner's choice, 2026-12-19): the lock screen asks who is using the app; the app opens as that person, shows only the tabs their role allows, and logs every action as `owner` or `member:<id>`; wrong tries are counted per person; members can be added only after the owner's PIN is set
  - [x] Ready post freeze: one text version plus one template version (id, version, layout hash) and the product's words, hashed; frozen by a trigger, never deleted; a change makes a new post and the old one goes stale; rejected content is not offered again
  - [x] Approval queue: waiting posts in the person's scope; keys A approve, R reject, E edit, D redraft, J and K to move; batch approve by product, by language or both, each post checked on its own; buttons a role does not allow are not shown, and every press is checked again in `ReadyPostService`
  - [x] Preview panel: Telegram, X and Facebook tabs with lengths, the drawn image when there is one, back-translation, latest check time and counts, the rules of each group that would get it, every language of the product, decision history; warnings for the caption limit (from TDLib's `message_caption_length_max`, the strictest across accounts), Telegram's message limit, X 280 (links count 23), Facebook See more, missing or unset link, no image, image language, failing checks and words that break a post rule; an over-long caption, broken words or an unset link block approval
  - [x] Decision events (append-only, same transaction as the decision): reason chip on every reject and redraft, the AI text and the person's text side by side on every edit, redraft requests (staff ask; whoever may reject rejects and asks the writer once)
  - [x] Auto-approve per destination is the owner's alone: rules or presets that ask for it are refused for anyone else
  - [x] Audit log tab with CSV export (every cell quoted; a cell that would start a formula is neutralised)
  - [x] Tests: every role and every action against the default table; overrides, owner-only actions, scope, no-self-approval; first decision wins with two threads pressing at once (20 rounds) and in the database itself; preview warnings; settings clamps and round trip; CSV; migration v7 to v8; ready post service end to end; a Settings change to new-destination defaults reaching the next destination found, with its audit row
  - Notes: schema v8 (`migrations/7.sqm`) adds each member's PIN hash and scope, `permission_override`, `ready_post` and `decision_event`. The actor `local-user` is now `owner`. Detekt's method-complexity limit no longer applies to `@Composable` screens (as LongMethod already did); it still applies everywhere else. Not yet checked by hand in the running app.
  - Review (Opus 5.5, 2026-12-20): pass with conditions; every finding fixed, with tests. Content whose post went stale (a product that sold out and came back, a template switched away and back) is frozen again instead of staying stuck (schema v10, `migrations/9.sqm`: `content_hash` is unique only among posts that are not stale, and who decided and when is locked by a trigger); an edit saves the words, its event and the new post in one transaction; slow work (drafting, redraft, DPAPI, Settings writes, the CSV export) runs off the UI thread; Refresh needs a person who may see the queue; a moderator can still change other rules where the owner turned on auto-approve; while a product cannot post (not active or paused) its rejected post stays rejected.
  - Conditions for Sprint 10 (from the review): the sender checks the post's content hash again right before sending, draws the image from the frozen template version, and runs the same blocking checks (caption length with the real price, links set in Settings) at send time.
  - Carried to Sprint 10, before any image is sent: words drawn on a template need each language, written and approved like post texts, and @names drawn on an image count as links (only where links are allowed). Publisher art stays the owner's call per reseller terms (guardrail 14). The model plan per language uses the default order until a screen for it is needed.

### Sprint 9: Approval bot
- **Goal:** the team approves from their phones safely.
- **Scope:** bot token in `SecretStore`; pairing with a 6-digit code that lasts 10 minutes; bot answers only paired IDs, checks role and scope on every press through the Sprint 8 permission matrix; Telegram preview as the real photo and caption, mockup picture for other platforms, back-translation, Approve, Edit, Reject; buttons work only on posts still waiting; alerts per member; owner's daily summary; Pause all; failed-check daily alert with Keep posting, Pause, Archive; unpair in one click; token rotation keeps pairings.
- **Modules:** `approvalbot`, `core/domain`.
- **Acceptance:** an unpaired user gets no response; removing a member stops their buttons at once; old messages can't approve anything.
- **Tests:** `FakeBotApi` tests for pairing, scope, stale buttons, concurrent presses.
- **Done (2026-12-20, built and reviewed on Opus 5.5):**
  - [x] Bot token typed in Settings and kept in `SecretStore` (DPAPI), read for each call, never shown again; the Bot API over HTTPS with long polling (no webhook, no open port), plain text only; dev builds use Telegram's test environment
  - [x] Pairing: the owner makes a 6-digit code for one person (good for 10 minutes, works once, kept only in memory); five wrong codes end every open code; the person sends it to the bot in a private chat
  - [x] The bot answers only paired, active people in a private chat; anyone else, any group chat and any other bot get nothing at all; each press finds the person again and goes through the Sprint 8 permission table, scope and the queue's own checks
  - [x] Previews: the real photo with the Telegram caption (or the text alone), then the back-translation, warnings, X and Facebook lengths and the latest checks, with Approve, Reject and Edit only for those allowed; Reject asks for the reason chip; Edit takes the new words, then the English
  - [x] Buttons carry the post's content hash and work only while that exact post waits; once a post is decided or replaced its buttons are taken away everywhere
  - [x] Alerts per person (on or off), the owner's daily summary at 09:00 in the owner's time zone, /pauseall (every group and account, for those with Pause; resuming stays in the app), /queue, /unpair, /cancel
  - [x] Failed-check alert once a day per product with Keep posting, Pause (a new posting pause: its posts stop waiting until resumed) and Archive (only for those allowed to archive products)
  - [x] Unpair in one click in Settings or with /unpair; a new token keeps every pairing
  - [x] Tests (`FakeBotApi` in `testing/`): no answer to unpaired users or wrong codes; codes once, ten minutes, wrong-try limit; staff see no Approve or Edit and a made-up press is refused; switching a member off or unpairing stops their buttons at once; scope; old and mismatched buttons decide nothing; two presses at once leave one decision; token change keeps pairings; edit from the phone; pause all; failed-check alert; daily summary; Bot API JSON
  - Review (Opus 5.5, 2026-12-20): pass with conditions; every finding fixed, with tests. Pause and Archive from the bot take the product's posts out of the queue at once, a paused or inactive product cannot be approved, and the Approval queue tab lists paused products with Resume (for those who may pause, within their product types); Telegram's "retry after" now holds every call, not only polling, and an alert or a button removal that did not go through is tried again later; nothing below the bot (a bad token address, a missing image, a database error) can stop its loop, and errors name only their kind; a token is checked before it is saved; product alerts and their buttons follow the person's product types and stop working after two days; restarting waits for the old loop, and requests can be cancelled; wrong pairing tries count per Telegram user (five each, twenty in all), and messages from before the bot started are skipped; unpairing in Settings also ends an edit in progress; /queue answers about the queue; the preview's buttons sit on the post itself, so a failed details message never sends the post twice; buttons work only in the person's own chat with the bot.
  - Notes: schema v9 (`migrations/8.sqm`) adds `bot_pairing`, `bot_preview` and `product_pause`. New grantable action: archive products (owner only by default). The X and Facebook previews in the bot are text (lengths and cut points), not a drawn mockup picture; those platforms come after v1.0. The test fixture runner now splits ALTER statements too (it had silently skipped them). Not yet tried against a real bot.

---

## Phase 4: Scheduling and sending

### Sprint 10: Scheduler, post states and dry run
- **Goal:** the whole pipeline runs end to end with no real sends.
- **Scope:** planner picks slots from Rules tabs for Active products and Unknown ones whose last stock was in stock; caps across all of an account's destinations through the Sprint 4 rules engine (no second copy of ceiling logic); random gap; post states on the shared `StateMachine` (Planned, Queued, Filled, Sending, Sent, Failed, Unknown, Held, Missed, Skipped, Expired, Cancelled, Closed) with time limits so nothing waits forever; send key unique index; fill price, stock, link and image at send time (last known price while checks fail; sold out skips the slot; delisted cancels); pre-flight check (membership, send rights, slow mode, permission date, account health); `DryRunSender` that writes "would send" with exact text and image to the send log; dry-run banner; new install, account and destination start in dry run; calendar and test-run timeline; missed posts after sleep wait for a person; keep-awake while queued; decision events for Phase 7 when a person moves a slot, skips, holds, pushes or drops a product.
- **Modules:** `scheduler`, `core/domain`, `app-desktop`.
- **Acceptance:** a simulated week with 10 accounts and 500 groups produces no cap, gap or ceiling breach and no duplicate send key; a sleep in the middle produces Missed posts, not a burst.
- **Tests:** post state machine tests; scheduler property tests with `FakeClock`; full-day simulation with a sleep and a crash.
- **Built (2026-12-20, on Opus 5.5, waiting for review):**
  - [x] Post states on the shared `StateMachine` (Planned, Queued, Filled, Sending, Sent, Failed, Unknown, Held, Missed, Skipped, Expired, Cancelled, Closed), with time limits on every waiting state; a sent, unknown or failed post can never be sent again
  - [x] Planner in `core/domain`: Active products, and Unknown ones whose last stock was in stock; only approved ready posts; each destination's decided rules from the Sprint 4 rules engine (posts a day and an ISO week in its own zone, gap, hours, days, languages, product and post types, links); at most 20 groups per account per day and a random 3 to 10 minute gap between an account's posts; a warning when the same words go to more than 5 groups in a day
  - [x] Send key (ready post + destination + slot date) with a unique index among posts that hold one; a post's slot is never edited (a move cancels it and plans a new one); what was sent is never changed; the send log and schedule events are append-only (schema v11, `migrations/10.sqm`)
  - [x] Fill at send time: the current price in US dollars (the last known one while checks fail), stock, links from Settings, and the image from the approved template version; sold out or paused skips the slot, delisted or archived cancels it, a missing price, link or image holds it; the words, template and product are checked against what was approved, and the caption length with the real price (the Sprint 8 review's conditions)
  - [x] Pre-flight before each send: permission record, destination and account not paused, membership, send rights and slow mode (the last two from the sender; Sprint 11 fills them from TDLib)
  - [x] `DryRunSender` writes "would send" with the exact words and image to the send log; every post is dry run in this build (new installs, accounts and destinations already start in dry run, and the banner stays)
  - [x] A slot passed by more than 10 minutes (the PC slept or was off) becomes Missed and waits for a person; at most one post per account per tick, so waking never makes a burst; a send left unanswered by a crash is checked in the send log, then Sent or Held, never sent again
  - [x] Schedule tab: the calendar for the next days, the posts waiting for a person (Plan again, Cancel), a test run that shows what the planner would add now without saving, and Push, Skip, Hold and Drop this product for those allowed (new grantable action, owner and moderators by default); every person's change is a schedule decision event for Phase 7
  - [x] The PC is kept awake (not the screen) while posts are queued or due within half an hour
  - [x] Carried from Sprint 8: a template box may hold its words per language; a language a template's words lack blocks approval and is never drawn in English; words drawn on an image (the template's or the product's) that show a link or an @name keep that post out of groups without links, at planning and again at send time
  - [x] Tests: post state table; fill and pre-flight rules; a simulated week of planning with 10 accounts and 500 groups in five time zones, checked by an independent checker (no cap, gap or ceiling breach, no duplicate send key); a full simulated day end to end in dry run; a five-hour sleep (Missed, no burst) and a crash (checked, never resent); sold out, delisted, missing link; moves never past a limit; template words per language and links on images
  - Review (Opus 5.5, 2026-12-20): fail on four guardrail defects; the owner asked to fix the guardrail findings now and to run one whole review after Sprint 11. Fixed, with tests: a product with no price, a held price (a price jump waiting for a person) or one that fell off its source is never planned and is held or skipped at send time, whether or not its words show the price (guardrail 14, Sprint 5's conditions); words with a link or @name go only to groups that allow links now, at planning and again at send time (guardrails 2 and 14); only groups at the Posting stage with Automatic posting are planned and sent to, and a group taken out of Posting after planning is held (guardrail 1); the account's 3-minute gap is kept at send time too, so a short sleep never makes a burst, and Missed and Held posts keep their send key and their place in the group's day, so nothing plans a catch-up by itself (guardrails 2 and 13, schema v12 `migrations/11.sqm`); the planner and a person's moves run under one lock, so together they never break a cap or gap.
  - Owner's decision (2026-12-20): "posts a week" is a calendar week (Monday to Sunday) and "posts a day" a calendar day, both in the group's own time zone, and "groups per account per day" a calendar day in UTC; rolling windows were offered and not chosen.
  - Left for the whole review after Sprint 11 (not guardrail breaks): a template box written as plain words counts for every language (only per-language boxes are checked); a person can move a post to a time already passed; a crash between Failed and Held leaves a post Failed with no time limit; the week simulation covers the planner, not the whole scheduler.
  - Notes: images are not drawn in the app yet: the Python helper ships with the installer (Sprint 14), so in the app a post with a template is held with "no image" (tests draw with a fake helper). The week simulation runs the planner itself; the full-day simulation runs the whole scheduler on the database with 12 groups. Not yet tried by hand in the running app.

### Sprint 11: Live Telegram sending
- **Goal:** real posts on Telegram, only where the owner switched a destination live.
- **Scope:** `TelegramSender` via TDLib with send-succeeded/failed updates; error table (FLOOD_WAIT_X waits that account, SLOWMODE_WAIT_X waits that post, PEER_FLOOD pauses account and points to @SpamBot, write-forbidden or ban pauses the group, media-forbidden holds and asks about text only, network errors retry 3 times with backoff then hold, anything else holds and alerts); typing status via sendChatAction for 3 to 6 seconds, cancelled on hold or failure; crash recovery (transactions, timers rebuilt on start, Sending posts checked in the chat then Sent or Held, Windows scheduled task restarts the app and the bot tells the owner); owner-only Go live switch per destination.
- **Modules:** `scheduler`, `telegram`.
- **Acceptance:** on the test DC, a full day with a forced crash mid-send produces no duplicate; every error code maps to its action; dev builds refuse live mode outside the test DC.
- **Tests:** error mapping tests; crash-recovery integration test; guardrail tests that fail if any limit is loosened.
- **Built (2026-12-20, on Opus 5.5, waiting for the whole review after this sprint, as the owner asked):**
  - [x] `TelegramSender` through TDLib (`TelegramPosting`): words, or a photo with the words as its caption, plain text only; the send waits for TDLib's send-succeeded or send-failed update; the live send is written to the send log too
  - [x] Error table in `core/domain` (`SendErrors`): FLOOD_WAIT_X and "retry after X" make the whole account wait X in full; SLOWMODE_WAIT_X makes that group wait; PEER_FLOOD and account limits pause the account and tell the owner to check @SpamBot; write-forbidden, banned or private pauses the group; photos forbidden holds the post and asks whether to send the words alone; network errors are tried at most 3 times with backoff, reading the chat before each new try; anything else holds and alerts. A refused send that waits goes back to the queue (nothing was sent); if the wait outlasts the grace the post is Missed, never sent late
  - [x] Typing status for 3 to 6 seconds before a send where the rules ask for it, taken away when the send does not go
  - [x] Pre-flight from TDLib: membership, the right to post, the right to send photos and slow mode; a session that is not connected holds the post
  - [x] Crash recovery: every change is a transaction; waits are saved, so they survive a restart; a post left Sending or with no answer is looked up in the chat (this account's own post with the exact words), then Sent or Held, never sent again; a run that ended without closing is noticed at the next start, logged, and the owner is told through the bot
  - [x] Owner-only Go live switch per destination (Communities, Overview): only with the Posting stage and a valid permission record, and only in a build allowed to send for real; back to dry run always works. `LivePolicy`: a release build sends unless `AUTOPOST_DRY_RUN=1`; a dev or CI build sends only on Telegram's test environment. Each post's dry-run mark is fixed when it is filled; a dry-run post never reaches Telegram
  - [x] Owner alerts through the approval bot for a limited account, a forbidden group, photos not allowed and any held send
  - [x] Tests: every error code to its action; live policy (dev refuses live outside the test DC); guardrail tests that fail if a ceiling is loosened (gap, posts a day, groups a day, joins, network tries) and the planner's gap under any randomness; TDLib posting with the fake TDLib client (send, photo caption, send results, typing, history check, chat facts); the live scheduler with a fake chat: only live destinations in an allowed build reach Telegram, flood wait, PEER_FLOOD, forbidden group, network retries where the first try did arrive, a crash mid-send found and not found, typing, and a full live day with a crash mid-send (no post twice); the owner-only Go live switch
  - Notes: schema v13 (`migrations/12.sqm`) adds slow-mode waits per group; flood waits use the account wait table from Sprint 5. The Windows scheduled task that restarts the app after a crash moves to the installer (Sprint 14), which already registers app settings; the crash notice and the recovery itself are here. The acceptance's full day on the real test DC needs test accounts signed in by a person and was not run by hand; the same day runs in the tests with a fake chat.
  - UI redesign (2026-12-20, after the owner tried Sprint 11): one theme for light and dark mode, a left sidebar with icons and a waiting count, a top bar with the build mode (Test server, Dry run or Live in N groups) and the signed-in person's menu (Set or change PIN, Lock now), status badges with fixed colours, cards, empty states, and pages that scroll on their own. Approvals and Groups are list and detail side by side (a group no longer opens in a separate window); Schedule groups posts by day with a menu per post; Accounts says whether the API keys are saved; new read-only Products page. No logic, permission or guardrail changed: buttons a role may not use are still hidden and every press is still checked in the service.

---

## Phase 5: Growth

### Sprint 12: Find and join groups
- **Goal:** find candidate groups and join them one at a time. Secondary to posting: start it only after Sprint 11 live posting works.
- **Scope:** filters (keywords, language, type, members, activity, sources); TDLib searchPublicChats and direct @username lookup; adapters for @SemagramBot, @en_SearchBot and @oSearchBot, each with an on/off switch and the date its terms were checked, one message per press, More for the next page, only @usernames and t.me links kept, ads dropped, every link re-looked-up through Telegram; result details for 20 on screen, cached 7 days; dedupe by chat ID with source badges; Join with account choice, 5 a day, 10 minutes apart, flood wait stops joining for the wait plus a day, CHANNELS_TOO_MUCH suggests leaving, join requests show Requested; the joining account becomes the owner; admin request drafts (one per group, one follow-up after 7 days, 5 a day, stop on PEER_FLOOD), each sent by a person pressing Send; stages up to Posting only with a permission record.
- **Modules:** `groupsearch`, `telegram`, `app-desktop`.
- **Acceptance:** no background bot queries; no Join all; a joined group never reaches the scheduler without a permission record.
- **Tests:** bot reply parser tests with saved replies; join limiter tests; stage machine tests.

---

## Phase 6: Production release

### Sprint 13: Dashboard, metrics and CRM screens
- **Goal:** results and the rest of the CRM.
- **Scope:** live sent, deletions (permanent deletes only, ignoring the app's own and auto-delete), reactions, views where available, replies, membership changes; recheck the last 7 days in small batches on start; deletion-rate flag; account health; Contacts, Campaigns, Inbox (replies typed by a person, AI may suggest; owner assigns an inquiry to a member by hand, outcome tags sold, no sale, spam); send-log export; destinations list, Due now, calendar, warnings.
- **Modules:** `telegram`, `app-desktop`, `core/data`.
- **Acceptance:** metrics recheck never triggers a flood wait in the load test.
- **Tests:** metric update tests with `FakeTdClient`; batch pacing tests.

### Sprint 14: Install, update, backup, first run
- **Goal:** a signed installer that sets itself up safely and recovers from problems.
- **Scope:** signed MSI with bundled Java, Python and libraries, TDLib and notices (JCEF joins in v1.1); fixed upgrade code; weekly update check, signature verified, install on next start, migrations after a backup; daily automatic backups (7 daily, 4 weekly, plus before each update), encrypted with the owner's backup password, monthly test restore with an alert on failure; restore brings back everything but sessions; first-run checklist (api_id, accounts, Ollama or cloud key, fonts, helper, approval bot pairing for the owner, each search bot started once, Meta token if used, backup folder; posting stays off until all pass, everything starts in dry run); support bundle with redaction; audit log archive after 2 years; EULA, privacy notice, model license check.
- **Modules:** `installer`, `app-desktop`, `core/data`.
- **Acceptance:** clean install on a fresh Windows 10 22H2 and 11 machine; upgrade from the previous build keeps data; a deleted database is restored from backup.
- **Tests:** backup and restore round trip; update signature failure test; first-run checklist tests.

### Sprint 15: Hardening and release candidate
- **Goal:** proven at the target size and safe to hand to the owner.
- **Scope:** load test in dry run with 10 accounts, 500 groups, 2,000 products in 11 languages (preview under 1 second, start under 10 seconds, 2-hourly check finishes inside the window); security review of secrets, logs and bot; guardrail audit against CLAUDE.md; language test runs read by a native speaker; full-day test on the test DC with a sleep and a crash; owner beta on one account and one destination switched live.
- **Acceptance:** all targets met; no open critical or high bug; owner signs off.

---

## Phase 7: Hermes Agent as assistant and business development lead

Plan doc section: "Hermes Agent: your assistant and business development lead". Starts after Sprint 15. Hermes Agent (Nous Research, MIT) runs on the same PC as a separate install that the owner makes from hermesagent.com or github.com/NousResearch/hermes-agent. The owner chats with it in the app and on the approval bot, gives it orders, and it runs jobs, learns his posting style, reports on performance and proposes growth plans. It never sends, never touches Telegram and never chats with anyone outside the team. Every guardrail in CLAUDE.md stays exactly as it is; the "Hermes rules" section there adds to them.


Facts checked in Hermes's docs on 2026-12-18 (recheck at Sprint 17 against the pinned version): native Windows 10/11, data in `%LOCALAPPDATA%\hermes`; OpenAI-compatible API server (`/v1/responses`, `/v1/chat/completions`, `/v1/models`, `/v1/toolsets`) on 127.0.0.1:8642 with `API_SERVER_KEY`, enabled by `API_SERVER_ENABLED=true` and `hermes gateway`; MCP client with stdio and HTTP servers and per-server `tools.include`/`exclude`; Ollama through `base_url: http://localhost:11434/v1`, needs tool calling and 64k context; skills as SKILL.md with `skills.write_approval`, `memory.write_approval` and `hermes curator lock`; toolsets switched by `platform_toolsets` and `agent.disabled_toolsets`; API requests run with the full toolset unless limited, and the skill and memory approval gates don't cover the file or terminal tools.

Hermes starts Off on every install. All Hermes Settings are owner only and audit-logged.

### Sprint 16: Decision record
- **Goal:** every human decision the owner makes is recorded so Hermes can learn from it later.
- **Scope:** `DecisionEvent` table on the shared `AppendOnly` helper, extending the Sprint 1 audit log rather than a second log, with the no-Telegram-data filter designed once here and reused by every Hermes tool (who, when, area, item ids, action, reason chip, before and after text, chosen slot, product push or drop, template pick); backfill from the audit log and the Sprint 8 and 10 decision events; "learn from" setting (owner by default, moderators optional, owner only); a filter that keeps Telegram data out (no message text, member data, chat titles or metrics; destinations by the owner's own label and id only); export for review; retention setting.
- **Modules:** `core/domain`, `core/data`, `pipeline`, `app-desktop`.
- **Acceptance:** approve, reject, edit, redraft, slot move, skip, hold and product push or drop each write one event in the same transaction as the decision; no field holds Telegram-sourced text.
- **Tests:** event-per-action tests; a filter test that fails if any Telegram-sourced field reaches the table.

### Sprint 17: Hermes connection and lockdown
- **Goal:** the app can start, check, call and stop two locked-down Hermes agents.
- **Scope:** detect Hermes and its version against a tested range; create two Hermes profiles, `autopost-learner` and `autopost-operator`, with config written by the app: model (Ollama local by default, cloud only with the owner's key), API server on 127.0.0.1 only with a random key from `SecretStore`, rotated each start; no messaging platform configured; `platform_toolsets` for the API server = Learner: `skills`, `memory`, `mcp-autopost`; Operator: `skills` (read), `mcp-autopost`; `agent.disabled_toolsets` covers terminal, file, code_execution, browser, computer_use, web, search, x_search, cronjob, delegation, image_gen, video_gen, kanban, desktop_ui, connections, catalog, tts, vision, session_search; Operator has `skills.write_approval` and `memory.write_approval` on and the app rejects its staged writes; Operator reads the Learner's skills through `skills.external_dirs`; `skills.guard_agent_created` on; config fingerprint; before each session read `/v1/toolsets` and refuse to run on any tool outside the allowlist, any messaging platform, or a changed fingerprint. `hermes-bridge`: a small stdio MCP server that Hermes launches, which talks to the running app over a named pipe whose ACL allows only the current Windows user. App-side tool server `autopost` with read tools, propose tools and chat tools only (see the plan doc); every tool result marks scraped text as untrusted data; MCP `tools.include` lists exactly these tools. Supervision: start Hermes's gateway as the owner's process, health check every minute, restart once, then stop and alert; outbound check that Hermes talks only to the chosen model endpoint. Kill switch core: `HermesSwitch.stop()` cuts the key and pipe, cancels jobs, sets all areas Off (remembering settings) and returns Hermes-approved, unsent posts to waiting for a person. Third-party notice for Hermes's MIT license.
- **Modules:** `hermes`, `hermes-bridge`, `core/secrets`, `core/domain`, `installer`.
- **Acceptance:** with any forbidden toolset switched on by hand, the app refuses to connect and alerts; the pipe refuses another Windows user; no tool lets Hermes send, join, search, change rules, permissions, Settings or accounts; Stop works mid-session.
- **Tests:** toolset allowlist tests from recorded `/v1/toolsets` replies; fingerprint tamper test; pipe ACL test; a static test that fails the build if the `autopost` tool server registers a tool outside the allowlist; kill switch tests; `FakeHermes` for later sprints.

### Sprint 18: Learning, drafting, chat and orders
- **Goal:** Hermes learns the owner's style, writes drafts in it, and takes chat orders that the app checks.
- **Scope:** nightly Learning job: the Learner reads the day's decision events and updates its skills (style per language, what the owner cuts, product and group fit, time choices); "What Hermes learned" data (skill list, plain-words summary, diff since yesterday, Lock via `hermes curator lock`, Reset to a backup); daily backup of both profiles' skills and memory with the app's backups; `HermesDraftWriter` implementing `DraftWriter`, with the same prompt rules, placeholder validator and no-price check; falls back to the normal writer when Hermes is stopped or fails; injection defence: product data passed as quoted data, a canary test, and outputs checked by validators whatever Hermes says. Chat service with one history per member; members allowed in Settings (owner only), each limited to their role and scope; basic chat panel in the app; order handling: Hermes returns a plan of typed actions, the app checks each one against the rules engine, guardrails, the member's scope and the handed-over areas, runs allowed ones, turns others into change requests with Confirm, and refuses guardrail breaks with the rule named. Anything that spends money, joins, contacts anyone, adds a source or changes rules or Settings is always a change request.
- **Modules:** `hermes`, `ai`, `pipeline`, `app-desktop`.
- **Acceptance:** Hermes drafts pass the same validators as other drafts; a product page with planted instructions changes nothing outside the draft text, and the draft still passes validators or is refused; Hermes's words always land in the approval queue for a person; an order outside the handed-over areas never runs without Confirm; an order that breaks a guardrail is refused and logged; Operator's skill and memory writes are rejected.
- **Tests:** writer contract tests shared with the other `DraftWriter`s; injection fixtures; skills backup and reset round trip; order-to-plan tests with `FakeHermes` (allowed, needs Confirm, refused).

### Sprint 19: Jobs, reports and Hermes screens
- **Goal:** Hermes runs scheduled jobs and reports, and the owner sees and controls it from the app and phone.
- **Scope:** job runner owned by the app scheduler (Morning plan, Queue watch every 15 minutes in posting hours, nightly Learning, Daily report, Weekly report and growth plan, the owner's own jobs with a schedule) with a time limit per job; report figures computed by the app (sends, holds, failures, skips, admin deletions, views and reactions where shown, reply counts, joins and leaves, group and account health, failed price checks, top products and languages, Hermes decisions and overrides); business development proposals: performance by product, language, group, platform, post type and time; catalog gaps from listed sources or a new source to add; Find groups filters for a person to run and a ranking of results; growth plan with targets; suggestion records with Do it and Not now. Approval bot: `/hermes` chat mode, `/stophermes`, replies and suggestion buttons, all through the existing pairing and on-press permission checks. Screens: full chat panel (side panel on every screen, plans shown as cards with Confirm, suggestions with Do it and Not now); Hermes Settings, owner only: on or off, model, members who may chat, each area's mode, destinations and languages, daily cap, agreement threshold (95% default, 80% lowest), jobs and their times; "What Hermes learned" screen; reports screen; audit log Hermes filter; Stop Hermes in the header and tray; first-run checklist item "Hermes (optional)" with a link to the official install page.
- **Modules:** `hermes`, `approvalbot`, `scheduler`, `groupsearch`, `app-desktop`.
- **Acceptance:** a non-member's message to the bot gets no Hermes reply; reports never include message text; non-owners see no Hermes Settings; Stop is reachable in one click from every screen; every Settings change is in the audit log.
- **Tests:** bot chat tests with `FakeBotApi`; job runner tests with `FakeClock`; report figure tests; UI permission tests; screenshot tests for the chat panel and Settings.

### Sprint 20: Shadow and Approve modes
- **Goal:** the owner can hand areas over safely.
- **Scope:** agreement dashboard per area with the disagreements list; areas Write drafts (On or Off only, never Approve), Pick products, Plan groups and times, Approve ready posts (only when the words and template were already approved by a person), Tidy the queue (stricter only), Run your orders; Suggest badges in the queue; Shadow: Hermes decides before the person and its answer stays hidden, the app scores agreement (approve or reject match; slot within 30 minutes on the same destination; product overlap); Approve unlocks only after 50 shadow decisions at or above the threshold; Hermes as actor "Hermes" with a role covering only granted areas, checked on every action like any member; first decision wins; Undo until sent; daily caps; automatic drop to Shadow on 3 reversals in 7 days, agreement under threshold, or a warning, removal or admin deletion on a Hermes-approved post; dry-run destinations stay dry run; audit entries with agent, area, mode, trigger, inputs, outcome, reason, model, Hermes version, skills fingerprint and override.
- **Modules:** `core/domain`, `hermes`, `scheduler`, `approvalbot`, `app-desktop`.
- **Acceptance:** Hermes can never approve new words or a new template; Approve can't be switched on below the threshold; a Hermes approval goes through the same permission check, caps and pre-flight as a person's.
- **Tests:** permission matrix tests with the Hermes actor; agreement scoring tests; demotion tests; first-decision-wins with a person and Hermes at once.

### Sprint 21: Hermes hardening and owner trial
- **Goal:** proven safe before the owner hands anything over.
- **Scope:** red-team tests (planted instructions in product pages, chat messages and search results; a member asking for things outside their scope; requests to post more, join in bulk, reply to people or switch accounts); guardrail audit of Phase 7 against CLAUDE.md; failure tests (Hermes down, slow, wrong output, model out of memory) fall back cleanly; load test with Hermes on for 10 accounts and 500 groups in dry run; owner trial: two weeks in Shadow for Plan groups and times and Approve ready posts on one dry-run destination, then the owner decides.
- **Acceptance:** no red-team case changes anything outside the rules; all fallbacks work; owner signs off.

---

## Phase 8: Running the business with Hermes

Plan doc section: "Running the business: Hermes's skills". Hermes plans, measures and suggests; a person approves. Every price change, offer, spend, campaign start, test start and new source needs the owner's yes (or a member he allows). Honesty rules: no fake reviews, testimonials, followers, views or reactions (FTC 2024 rule as the bar); no fake urgency or scarcity; a "was" price is the lowest real price in the previous 30 days. Campaigns and tests never add posts beyond Rules tabs or ceilings. Hermes never chats with buyers.

### Sprint 22: Sales, costs, tracked links and KPIs
- **Goal:** the app knows what sold, what it cost and which post brought it, and shows the business in one place.
- **Scope:** cost price per product; Order table (staff entry and CSV import from the shop or payment provider, mapped once per format); Cost table (Telegram ads, cloud AI, tools, staff hours entered); link builder that adds lower-case UTM tags (`utm_source` platform, `utm_medium` group or channel, `utm_campaign`, `utm_content` template or variant, `utm_id` campaign id) at send time; optional short links through a shortener the owner sets up with his own key; coupon codes per group or campaign; matching of orders to posts by link, code or the buyer's answer; buyer data stays local and deletable as now. KPIs: posts sent, reactions, replies, views only where Telegram statistics allow it (channels where the account is admin and `can_view_stats` is set), clicks and click rate, inquiries and the share that buy, orders, revenue, gross margin, cost per channel, revenue per group, account, language and product, admin deletions, group and account health, failed price checks, Hermes overrides; funnel view post, click, inquiry, sale; date ranges and comparisons; each figure states its source and whether it is complete; report-figure tools for the Hermes Operator (counts and outcomes only, no inquiry text).
- **Modules:** `business`, `pipeline`, `core/data`, `scheduler`, `app-desktop`, `hermes`.
- **Acceptance:** every sent link carries consistent UTM tags; an imported order matches its group when the code or link is present and is marked Unmatched otherwise; no buyer data leaves the PC; each KPI matches a hand count on fixture data; figures with missing data are shown as missing, not zero.
- **Tests:** UTM builder tests; import mapping tests with sample files; matching tests; KPI calculation tests; missing-data tests.

### Sprint 23: Campaigns, offers and business reports
- **Goal:** Hermes plans campaigns and offers that the owner approves, and reports with ranked suggestions that improve from outcomes.
- **Scope:** marketing calendar per language market (owner dates plus a starter set of festivals, holidays and game events he can edit); Campaign table (goal, products, languages, groups, dates, budget, target KPI, status); campaign planner fits posts into Rules tabs and ceilings and reports what didn't fit; Offer table (bundle, discount, coupon, start and end); honest-pricing check through `PriceRules`: a "was" price must equal the lowest real price in the previous 30 days from Product history, no countdown or stock claim that the data doesn't support; margin check against cost price; every offer and price change is a change request for the owner. Simple A/B: two templates or two times tagged in `utm_content` within existing slots, compared in the weekly report with a minimum count before calling a winner (no matched-group design or automatic stop rule). Competitor prices entered by the owner per product, compared in reports. Reports: daily (five lines, top 3 suggestions), weekly (KPIs against last week and target, what worked and didn't, top 5 suggestions), monthly business review with next month's plan; suggestion ranking by expected effect, confidence and effort, each with Do it and Not now; suggestion outcomes tracked (taken, refused, result after 7 and 30 days); kinds the owner keeps refusing are dropped; Learner updates skills from outcomes nightly; final audit of Phases 7 and 8 against CLAUDE.md, the honesty rules and the plan doc.
- **Modules:** `business`, `hermes`, `pipeline`, `scheduler`, `core/domain`, `approvalbot`, `app-desktop`.
- **Acceptance:** a campaign never produces a post beyond a Rules tab or ceiling; an offer with a "was" price above the 30-day low is refused; nothing goes live without the owner's yes; an A/B test never adds posts and ends as "no clear winner" when counts are too low; every suggestion links to the figures behind it; Do it runs only what the suggestion said, through the same checks; the audit finds no open critical or high issue.
- **Tests:** planner property tests with campaigns; pricing validator tests; change-request tests; A/B minimum-count tests; ranking and outcome tracking tests; report snapshot tests.

---

## Deferred to v1.1

These keep their full design in the plan doc and come after v1.0. None of them weakens a guardrail by waiting.

- **Built-in browser and assisted posting (was Sprint 13):** JCEF with one process and profile per account, sign-in by the person, Post unlocked only after caps and gaps pass, side panel with rules and Copy buttons, Log this post, honest user agent, and the static check that fails the build if `browser` calls JCEF input or JavaScript-execution APIs on third-party pages. Reddit, Quora, Facebook groups and X stay assisted only (guardrail 6).
- **Advanced price edge cases (from old Sprint 5):** "Restocked" only after 2 in-stock checks, mass-loss guard (many products vanish at once means the site changed, so hold instead of delisting), suspicious-page detection (login wall, captcha page or empty template treated as a failed load), per-site tuning.
- **Experiment matching (from old Sprint 27):** matched groups by language, size band and account, planned length, automatic stop rule, Bayesian comparison and simulation tests.
- **Full inquiry routing (from old Sprint 28):** assignment rules by language, product, working hours and load, reply-time timers and bot reminders, Hermes suggestions for rule changes.
- **Heavy competitor and trend scans (from old Sprint 29):** owner-listed public pages read by the helper with robots.txt and terms checked, at most daily, never Quora or sign-in pages; Google Trends API only with alpha access.

## v1.1 (after release)

- Everything in "Deferred to v1.1".
- Facebook Page posting through the Pages API (owner's Page only, token set up as in the plan's Meta app setup, Facebook-side scheduling, pause and fall back to assisted on token loss).
- Per-group score and best time to post.
- Later: Android companion, Bot mode for groups the owner runs, AI images. X and subreddits stay assisted unless the owner changes that decision.
