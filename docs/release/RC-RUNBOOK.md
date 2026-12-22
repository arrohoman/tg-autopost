# Release candidate runbook (Sprint 15)

The parts of Sprint 15 that need people, in the order to do them. Everything here runs on the **release build**
(`./gradlew :app-desktop:packageMsi`, then install the MSI). A test (dev) build never sends for real.

## 1. Install and set up (owner, about 30 minutes)

1. Install the MSI on the PC that will run the app. Accept the licence the installer shows.
2. Open the app. Set the owner PIN (top right, under your name).
3. **Settings, Setup** shows what is left. Work down the list:
   - Accounts page: Telegram API keys, then Add account and sign in (type everything into the app, never into a chat).
   - Settings, AI: an Ollama model on this PC (or a cloud key). Then confirm the model's licence on the Setup page.
   - Settings, Approval bot: pair your own Telegram.
   - Settings, Backups: choose a folder on another drive or a synced folder, set a backup password (write it down), and
     press **Back up now**, then **Test the newest backup**.
   - Setup page: read and accept the licence and privacy notice.
4. When every item shows **Done**, the Setup page says "Everything is ready". Nothing is live yet.

## 2. Full day on Telegram's test server, with a sleep and a crash (owner or helper, one day)

Use the **test build** for this day: `./gradlew :app-desktop:run`. It signs in only on Telegram's test server and, by
your rule, never sends for real, so every post goes through the whole schedule in dry run. That is what this day checks:
the schedule, sleep and crash handling, and the send log. The same day also runs automatically in every build, with a
simulated chat (`SchedulerTest`: "a full live day with a crash mid-send sends every post at most once").

1. Sign in two test accounts (phone numbers `99966XYYYY`; Telegram documents the login code for its test servers).
2. Add three groups made on the test server, record a permission record for each, and resume them.
3. Leave the app running from 09:00. At 13:00 put the PC to sleep for 2 hours, then wake it.
   - Expected: posts whose slot passed while it slept are **Missed** on the Schedule page and wait for you; nothing
     posts in a burst after waking.
4. At 16:00 end the app from Task Manager, then open it again.
   - Expected: a run that ended without closing is noticed; nothing is sent twice; the Schedule page carries on.
5. At the end of the day check the send log (Dashboard, Export send log): at most one post per group per day, at least
   3 minutes between an account's posts, no post twice.

## 3. Language review (native speakers, about an hour per language)

1. Let the app write and approve a few posts per language (Approvals page).
2. Dashboard, **Export words for language review**: one CSV with each post's words, the English back-translation and
   the language.
3. Send each language's rows to a native speaker. Ask them to mark, per row: reads naturally (yes or no), anything wrong
   or odd, and a better wording if needed.
4. Words they correct: edit them on the Approvals page (Edit) so a person approves the new words. Add words the model
   should keep or avoid to Settings, Glossary.
5. Launch languages: English, Spanish, Portuguese, Vietnamese, Filipino, Chinese (Simplified), Arabic, Russian, French,
   Zulu and Swahili.

## 4. Owner beta: one account, one group live (owner, one week)

1. Choose one group whose admin has agreed, with a permission record saved, at the Posting stage.
2. Groups page, that group, Overview: **Go live**. Only that group.
3. Watch for a week: Dashboard (results, deletions, warnings), Inbox, and the approval bot's alerts.
4. Stop at once if anything looks wrong: Groups page, **Back to dry run**, or pause the account on the Accounts page.
5. If a post is held, the bot says why; the Schedule page lists it.

## 5. Sign-off

The release candidate is ready when every line below is ticked:

- [ ] Load test targets met (see PLAN.md Sprint 15): preview under 1 second, start under 10 seconds, the 2-hourly check
      inside its window
- [ ] Security review: no open critical or high finding
- [ ] Guardrail audit: every guardrail met
- [ ] Full day with a sleep and a crash: no burst, nothing sent twice
- [ ] Every launch language read by a native speaker, corrections made
- [ ] Owner beta week: no problem left open
- [ ] Owner signs off: ______________________ date __________
