# PLAN.md: build plan in phases and sprints

Source of truth: the Claude Doc "Telegram auto-post app: policy check and plan" (product rules) and CLAUDE.md (stack, conventions, guardrails). Sprints are two weeks each and run in order; a sprint starts only when the previous sprint's acceptance criteria pass. Tick items as they land.

Nothing reaches a real Telegram group before Sprint 11, and even then only after the owner switches a destination from dry run to live.

## Starting values (confirmed by the owner, 2026-12-18)

These live in one `Defaults.kt` as first-run values. Every one of them is editable by the owner in Settings (Settings screen, owner only, each change written to the audit log), and changes apply to new destinations and new posts from then on:

- Staff permissions: the default permission table (Sprint 8), editable per role and per person in Settings.
- New destination defaults: 1 post a day, 4 a week, 24-hour gap, 10:00 to 21:00 local time, both post types, links off. Editable in Settings; each destination's Rules tab can still override within the ceilings.
- Telegram approval: every post is approved by a person. Owner (admin) and Moderator approve posts by default; Staff do not approve unless the owner grants it in Settings. Auto-approve from templates stays off by default (owner can enable per destination).
- Dry run: a new destination stays in dry run until the owner switches it to live.
- 30% price-jump threshold and the join limit (5 a day), editable in Settings within the CLAUDE.md ceilings.

## Which Claude model builds each sprint

To save tokens, each sprint names the model that leads it. Sonnet 5.5 (`claude-sonnet-5-5`) does well-specified UI, CRUD, wiring and tests. Opus 5.5 (`claude-opus-5-5`) does work where a mistake is costly or the design is hard: security, concurrency, native builds, sending, pacing and the safety rules. Opus 5.5 also reviews every Sonnet sprint's diff against CLAUDE.md's guardrails before the sprint is ticked. If a Sonnet sprint fails its acceptance twice, hand it to Opus 5.5.

| Sprint | Lead model | Why |
|---|---|---|
| 0 Repo, build and CI | Sonnet 5.5 | Standard Gradle and CI setup |
| 1 Database, secrets, logging | Opus 5.5 | Encryption, DPAPI, log redaction |
| 2 TDLib build and sign-in | Opus 5.5 | Native build, JNI, auth state machine |
| 3 Accounts screen | Sonnet 5.5 | UI on top of Sprint 2 |
| 4 Communities, permissions, Rules tab | Opus 5.5 | Ceiling logic and permission records (guardrails) |
| 5 Python helper and product catalog | Sonnet 5.5 | Scraping and CRUD to a clear spec |
| 6 Templates and images | Sonnet 5.5 | Rendering pipeline, well specified |
| 7 AI writer and languages | Opus 5.5 | Prompt rules, no-price validator, language detection |
| 8 Approval queue, preview, roles | Sonnet 5.5 | UI-heavy; Opus reviews the permission matrix |
| 9 Approval bot | Opus 5.5 | Pairing, auth and first-decision-wins |
| 10 Scheduler, post states, dry run | Opus 5.5 | State machine, send keys, concurrency |
| 11 Live Telegram sending | Opus 5.5 | Real sends, pacing, flood-wait handling |
| 12 Find and join groups | Sonnet 5.5 | Bot queries and UI; Opus reviews join pacing |
| 13 Built-in browser, assisted posting | Sonnet 5.5 | JCEF UI; Opus reviews no-scripted-posting rule |
| 14 Dashboard, metrics, CRM | Sonnet 5.5 | Screens and queries |
| 15 Install, update, backup, first run | Opus 5.5 | Signing, migrations, encrypted backups |
| 16 Hardening and release candidate | Opus 5.5 | Load, failure and security review |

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
- **Scope:** pinned TDLib version built for Windows x64 with JNI (`native/tdlib`); `TdClient` wrapper with coroutine API; one client per account with its own folder and DPAPI-protected database key; every sign-in state (phone, code, password, email address, email code, other-device confirmation, registration = stop, Premium purchase = stop, ready, logging out, closed); honest device and app name; sign-in screen says the app uses the Telegram API.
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

### Sprint 3: Accounts screen
- **Goal:** manage up to 10 accounts.
- **Scope:** add, pause, resume, sign out, Remove account (logs out and deletes the folder); account card with status, health score, groups, posts today, last warning; uninstall offers to remove all sessions; health score formula (start 100, -40 spam limit, -20 removal or ban, -5 per admin deletion within a day, +1 per clean day, pause below 50).
- **Modules:** `telegram`, `core/domain`, `app-desktop`.
- **Acceptance:** 10 test accounts run side by side, each on its own thread and folder; removing one leaves no files.
- **Tests:** health score unit tests; remove-account file cleanup test.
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

### Sprint 4: Communities, permissions and Rules tab
- **Goal:** destinations exist with permission records and rules, and the ceiling logic is proven.
- **Scope:** Communities list from each account's joined groups, matched by chat ID; supergroup upgrade moves the record; permission record (required to leave "paused"); stages (Found, Joined, Permission asked, Posting, Rules ban ads, Not allowed, No reply); Rules tab with frequency, gap, post types, hours and days in the destination's time zone, language, product types, links, account, approval mode, posting mode, typing status; presets with overrides; strictest-rule-wins and admin-word locks; global ceilings.
- **Modules:** `core/domain` (rules engine), `core/data`, `app-desktop`.
- **Acceptance:** a destination without a permission record can never be planned; a value above a ceiling saves as the ceiling; an expired review date pauses the destination.
- **Tests:** property tests for the rules engine (result is never looser than any input rule or ceiling); time zone and daylight-saving tests.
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

---

## Phase 2: Content pipeline

### Sprint 5: Python helper and product catalog
- **Goal:** products come in and are checked every 2 hours.
- **Scope:** embeddable Python with pinned libraries; JSON-lines protocol with job id and time limit, restart on crash; intake from the owner's channel (agreed post format, edits and deletions tracked, duplicates skipped) and from listed websites or feeds (requests with ETag/Last-Modified, Beautiful Soup + lxml, feedparser); Product and Product history tables; content hash and offer hash (SHA-256); product states (Sold out at once, Restocked after 2 checks, Unknown after 3 failed loads, Delisted after 3 loads not found, Archived); 2-hourly check spread over the window, at most 4 sites at once and one request every 2 seconds per site; 30% price-jump hold that needs one confirmation; 24-hour failed-check alert hook.
- **Modules:** `helper-python`, `pipeline`, `core/data`.
- **Acceptance:** a price change adds a history row and never re-opens approval; a failed load never marks a product delisted; checks touch only listed sources.
- **Tests:** product state machine tests; helper protocol tests (timeout, crash, restart); pytest for parsers with saved pages; hash tests.
- **Built (2026-12-18, on Sonnet 5.5). Not ticked yet: it waits for the Opus 5.5 review against the guardrails.** The boxes below are ticked by that review, not by the build.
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
  - [ ] Embeddable Python with pinned libraries: `helper-python/scripts/build_embedded.py` builds Python 3.12.10 (SHA-256 checked) with requests, beautifulsoup4, lxml and feedparser installed from `requirements.txt` with `--require-hashes`, and checks that it answers `ping`; run in Windows CI
  - [ ] JSON-lines protocol: job id, time limit (the Kotlin side kills a helper that runs over and starts a new one), restart after a crash, up to four jobs at once; the helper gets a clean environment (no Telegram secret, no key, no proxy setting)
  - [ ] Intake from websites and feeds: only listed sources are fetched (the helper checks every redirect hop too; Quora, Reddit, Facebook, X and Instagram are refused even if listed); requests with ETag and Last-Modified; Beautiful Soup + lxml with a page profile, then schema.org data, then meta tags; feedparser for feeds; honest user agent, no proxies
  - [ ] Intake from the owner's channel: product posts in the agreed format (below), edits tracked as checks, deletions archive the product, repeats skipped; the Telegram reader only reads (`getChat`, `getChatHistory`, `getMessages`) and a flood wait stops the read
  - [ ] Product, product history and channel-message tables (schema v5, `migrations/4.sqm`); history is append-only (database triggers); content hash and offer hash (SHA-256, known answers checked against Python)
  - [ ] Product states Active, Sold out (at once), Restocked after 2 in-stock loads, Unknown after 3 failed loads, Delisted after 3 loads not found, Archived, as a table with a test per row
  - [ ] Checks every 2 hours, each source at its own spot in the window, at most 4 sites at once, one request every 2 seconds per site, no catch-up burst after a sleep
  - [ ] 30% price-jump hold that waits for one confirmation by a person; 24-hour failed-check alert hook (once a day per product)
  - [ ] Acceptance: a price change adds a history row and never touches the content hash (so never re-opens approval); a failed load never marks a product delisted (property test over random check histories, and through the database); checks touch only listed sources
  - [ ] Tests: domain (state table, hashes, price jump, schedule, source policy, price text), repository, pipeline (helper process with timeout, crash and restart; loader and checker; runner in virtual time; channel parser and intake; real Python helper), Telegram reader, pytest (177); all pass
  - Decisions for the owner:
    - **The channel post format is my proposal** (PLAN.md did not give one): `#product` on the first line, then Title, Price (with currency), and optionally Type, Stock, Link, Description. Say if the owner's channel already uses another format.
    - A price rise of more than 30% (or a new currency) is held until a person confirms it; a held product keeps its last confirmed price and the planner must skip it (Sprint 10). A page that goes back to the old price clears the hold by itself. Who may confirm is a role check in Sprint 8; until then the caller passes who did it and the audit log records it.
    - A page that loads but reads as empty counts as a failed load, so a layout change on a site can never delist its whole catalog.
    - A deleted channel post archives its product (a person did that, and it can be brought back), with its own history row.
    - An answer of "not modified" is applied as "nothing changed since last time", so it keeps a held price held and counts as a good load.
  - Not done: no screen yet (the Sources and Products screens come with Sprint 8's approval queue); nothing starts the 2-hour loop inside the app yet (`CheckRunner.runForever` is built and tested, wiring it into `app-desktop` belongs with those screens); the MSI does not ship the Python runtime yet (the build script exists and runs in CI; packaging is Sprint 15).

### Sprint 6: Templates and images
- **Goal:** each product gets its image per template and language.
- **Scope:** template file format (text boxes, font, size, colour, alignment, max width, mirrored RTL version, shrink to fit); Pillow rendering with libraqm and fribidi.dll; Noto fonts for all 10 languages; image key includes data hash; cleanup of unused files after 30 days; photo metadata removed.
- **Modules:** `helper-python`, `pipeline`.
- **Acceptance:** Bangla, Hindi, Urdu (Nastaliq) and Arabic render correctly; the same data reuses the same file; price-showing images re-render only when price changes.
- **Tests:** golden-image tests per script; cache-key tests.

### Sprint 7: AI writer and languages
- **Goal:** one post text per product and language, with placeholders.
- **Scope:** `DraftWriter` with Ollama, Gemini and Claude; model per language; prompt rules (real price, how to buy, no false claims, admin limits); placeholders only, never typed prices; glossary per language; English back-translation; writes only languages that an active destination uses; content hash change retires texts and drafts once per language; 3 redrafts then manual edit; language detection with lingua on the last 200 messages (totals only), 60% majority rule, admin's language wins, monthly recheck; romanised Bangla/Hindi/Urdu asks the owner.
- **Modules:** `ai`, `pipeline`, `helper-python`.
- **Acceptance:** no prices in model output (validator rejects digits next to currency); no message text stored from detection; cloud keys only from `SecretStore`.
- **Tests:** placeholder validator tests; detection totals-only test; fake writer for pipeline tests.

---

## Phase 3: Approval

### Sprint 8: Approval queue, preview panel, roles
- **Goal:** people with the right role see exactly what will go out and approve it.
- **Scope:** Ready post freeze (text version + template version); approval queue with keyboard shortcuts and batch approve by product and language; preview panel (one tab per platform, real image, text and back-translation, latest check numbers with their time, per-destination rules, all-languages grid, warnings: Telegram caption limit from TDLib, X 280, Facebook See more, missing link or image, failing checks, image language; over-limit caption blocks approval); roles Owner, Moderator, Staff with the default permission table (Owner and Moderator approve; Staff approval off unless granted); owner-only Settings screen to edit the permission table per role and per person, new-destination defaults, price-jump threshold and join limit, every change audit-logged; scope per person, optional no-self-approval, first decision wins; audit log with CSV export; auto-approve per destination, owner only.
- **Modules:** `app-desktop`, `pipeline`, `core/domain`.
- **Acceptance:** approval records who, when and the content hash; an approval after a rejection is refused; staff see no Edit button; by default staff see no Approve button; a Settings change to new-destination defaults applies to the next destination created and is in the audit log.
- **Tests:** permission matrix tests for every role and action; first-decision-wins concurrency test; preview warning tests.

### Sprint 9: Approval bot
- **Goal:** the team approves from their phones safely.
- **Scope:** bot token in `SecretStore`; pairing with a 6-digit code that lasts 10 minutes; bot answers only paired IDs, checks role and scope on every press; Telegram preview as the real photo and caption, mockup picture for other platforms, back-translation, Approve, Edit, Reject; buttons work only on posts still waiting; alerts per member; owner's daily summary; Pause all; failed-check daily alert with Keep posting, Pause, Archive; unpair in one click; token rotation keeps pairings.
- **Modules:** `approvalbot`, `core/domain`.
- **Acceptance:** an unpaired user gets no response; removing a member stops their buttons at once; old messages can't approve anything.
- **Tests:** `FakeBotApi` tests for pairing, scope, stale buttons, concurrent presses.

---

## Phase 4: Scheduling and sending

### Sprint 10: Scheduler, post states and dry run
- **Goal:** the whole pipeline runs end to end with no real sends.
- **Scope:** planner picks slots from Rules tabs for Active products and Unknown ones whose last stock was in stock; caps across all of an account's destinations; random gap; post states (Planned, Queued, Filled, Sending, Sent, Failed, Unknown, Held, Missed, Skipped, Expired, Cancelled, Closed) with time limits so nothing waits forever; send key unique index; fill price, stock, link and image at send time (last known price while checks fail; sold out skips the slot; delisted cancels); pre-flight check (membership, send rights, slow mode, permission date, account health); `DryRunSender` that writes "would send" with exact text and image to the send log; dry-run banner; new install, account and destination start in dry run; calendar and test-run timeline; missed posts after sleep wait for a person; keep-awake while queued.
- **Modules:** `scheduler`, `core/domain`, `app-desktop`.
- **Acceptance:** a simulated week with 10 accounts and 500 groups produces no cap, gap or ceiling breach and no duplicate send key; a sleep in the middle produces Missed posts, not a burst.
- **Tests:** post state machine tests; scheduler property tests with `FakeClock`; full-day simulation with a sleep and a crash.

### Sprint 11: Live Telegram sending
- **Goal:** real posts on Telegram, only where the owner switched a destination live.
- **Scope:** `TelegramSender` via TDLib with send-succeeded/failed updates; error table (FLOOD_WAIT_X waits that account, SLOWMODE_WAIT_X waits that post, PEER_FLOOD pauses account and points to @SpamBot, write-forbidden or ban pauses the group, media-forbidden holds and asks about text only, network errors retry 3 times with backoff then hold, anything else holds and alerts); typing status via sendChatAction for 3 to 6 seconds, cancelled on hold or failure; crash recovery (transactions, timers rebuilt on start, Sending posts checked in the chat then Sent or Held, Windows scheduled task restarts the app and the bot tells the owner); owner-only Go live switch per destination.
- **Modules:** `scheduler`, `telegram`.
- **Acceptance:** on the test DC, a full day with a forced crash mid-send produces no duplicate; every error code maps to its action; dev builds refuse live mode outside the test DC.
- **Tests:** error mapping tests; crash-recovery integration test; guardrail tests that fail if any limit is loosened.

---

## Phase 5: Growth and other platforms

### Sprint 12: Find and join groups
- **Goal:** find candidate groups and join them one at a time.
- **Scope:** filters (keywords, language, type, members, activity, sources); TDLib searchPublicChats and direct @username lookup; adapters for @SemagramBot, @en_SearchBot and @oSearchBot, each with an on/off switch and the date its terms were checked, one message per press, More for the next page, only @usernames and t.me links kept, ads dropped, every link re-looked-up through Telegram; result details for 20 on screen, cached 7 days; dedupe by chat ID with source badges; Join with account choice, 5 a day, 10 minutes apart, flood wait stops joining for the wait plus a day, CHANNELS_TOO_MUCH suggests leaving, join requests show Requested; the joining account becomes the owner; admin request drafts (one per group, one follow-up after 7 days, 5 a day, stop on PEER_FLOOD), each sent by a person pressing Send; stages up to Posting only with a permission record.
- **Modules:** `groupsearch`, `telegram`, `app-desktop`.
- **Acceptance:** no background bot queries; no Join all; a joined group never reaches the scheduler without a permission record.
- **Tests:** bot reply parser tests with saved replies; join limiter tests; stage machine tests.

### Sprint 13: Built-in browser for assisted posting
- **Goal:** prepare Reddit, Quora, Facebook group and X posts for a person to post.
- **Scope:** JCEF with one process and profile folder per account; sign-in by the person on each site; Post button unlocks only after caps and gaps pass; side panel with rules, permission, last post and Copy buttons; Log this post reads the current address and checks it's a post link; results asked a day later; Missed after posting hours; Remove account deletes the profile; honest user agent.
- **Modules:** `browser`, `scheduler`, `app-desktop`.
- **Acceptance:** code review confirms no script fills or submits forms and no simulated input on these sites; profiles never share cookies.
- **Tests:** profile isolation test; a static check that fails the build if `browser` calls JCEF input or JavaScript-execution APIs on third-party pages.

### Sprint 14: Dashboard, metrics and CRM screens
- **Goal:** results and the rest of the CRM.
- **Scope:** live sent, deletions (permanent deletes only, ignoring the app's own and auto-delete), reactions, views where available, replies, membership changes; recheck the last 7 days in small batches on start; deletion-rate flag; account health; Contacts, Campaigns, Inbox (replies typed by a person, AI may suggest); send-log export; destinations list, Due now, calendar, warnings.
- **Modules:** `telegram`, `app-desktop`, `core/data`.
- **Acceptance:** metrics recheck never triggers a flood wait in the load test.
- **Tests:** metric update tests with `FakeTdClient`; batch pacing tests.

---

## Phase 6: Production release

### Sprint 15: Install, update, backup, first run
- **Goal:** a signed installer that sets itself up safely and recovers from problems.
- **Scope:** signed MSI with bundled Java, Python and libraries, JCEF, TDLib and notices; fixed upgrade code; weekly update check, signature verified, install on next start, migrations after a backup; JCEF security update path; daily automatic backups (7 daily, 4 weekly, plus before each update), encrypted with the owner's backup password, monthly test restore with an alert on failure; restore brings back everything but sessions; first-run checklist (api_id, accounts, Ollama or cloud key, fonts, helper, approval bot pairing for the owner, each search bot started once, Meta token if used, backup folder; posting stays off until all pass, everything starts in dry run); support bundle with redaction; audit log archive after 2 years; EULA, privacy notice, model license check.
- **Modules:** `installer`, `app-desktop`, `core/data`.
- **Acceptance:** clean install on a fresh Windows 10 22H2 and 11 machine; upgrade from the previous build keeps data; a deleted database is restored from backup.
- **Tests:** backup and restore round trip; update signature failure test; first-run checklist tests.

### Sprint 16: Hardening and release candidate
- **Goal:** proven at the target size and safe to hand to the owner.
- **Scope:** load test in dry run with 10 accounts, 500 groups, 2,000 products in 10 languages (preview under 1 second, start under 10 seconds, 2-hourly check finishes inside the window); security review of secrets, logs, bot and browser; guardrail audit against CLAUDE.md; language test runs read by a native speaker; full-day test on the test DC with a sleep and a crash; owner beta on one account and one destination switched live.
- **Acceptance:** all targets met; no open critical or high bug; owner signs off.

---

## v1.1 (after release)

- Facebook Page posting through the Pages API (owner's Page only, token set up as in the plan's Meta app setup, Facebook-side scheduling, pause and fall back to assisted on token loss).
- Tracked links for clicks and sales, per-group score, best time to post.
- Later: Android companion, Bot mode for groups the owner runs, AI images. X and subreddits stay assisted unless the owner changes that decision.
