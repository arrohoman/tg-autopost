-- Frozen copy of schema v12 (Sprint 10 review fixes, before live sending). Never edit: it stands for databases already made.
CREATE TABLE account (
    id INTEGER NOT NULL PRIMARY KEY,
    label TEXT NOT NULL,
    telegram_user_id INTEGER UNIQUE,
    status TEXT NOT NULL DEFAULT 'NEW',
    dry_run INTEGER NOT NULL DEFAULT 1 CHECK (dry_run IN (0, 1)),
    session_folder TEXT NOT NULL UNIQUE,
    created_at_ms INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL
);

CREATE TABLE community (
    id INTEGER NOT NULL PRIMARY KEY,
    account_id INTEGER NOT NULL REFERENCES account(id),
    chat_id INTEGER NOT NULL UNIQUE,
    title TEXT NOT NULL,
    username TEXT,
    kind TEXT NOT NULL,
    time_zone TEXT NOT NULL,
    stage TEXT NOT NULL DEFAULT 'FOUND',
    dry_run INTEGER NOT NULL DEFAULT 1 CHECK (dry_run IN (0, 1)),
    created_at_ms INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL
);

CREATE INDEX community_account ON community(account_id);

CREATE TABLE permission (
    id INTEGER NOT NULL PRIMARY KEY,
    community_id INTEGER NOT NULL REFERENCES community(id),
    version INTEGER NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('ALLOWED', 'NOT_ALLOWED')),
    granted_by TEXT NOT NULL,
    granted_at_ms INTEGER NOT NULL,
    proof TEXT NOT NULL,
    frequency TEXT NOT NULL,
    content TEXT NOT NULL,
    review_at_ms INTEGER NOT NULL,
    created_at_ms INTEGER NOT NULL,
    UNIQUE (community_id, version)
);

CREATE TRIGGER permission_no_update BEFORE UPDATE ON permission
BEGIN
    SELECT RAISE(ABORT, 'permission records are versioned; add a new version instead');
END;

CREATE TABLE contact (
    id INTEGER NOT NULL PRIMARY KEY,
    name TEXT NOT NULL,
    telegram_username TEXT,
    notes TEXT NOT NULL DEFAULT '',
    created_at_ms INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL
);

CREATE TABLE rule (
    id INTEGER NOT NULL PRIMARY KEY,
    community_id INTEGER REFERENCES community(id),
    preset_name TEXT,
    rule_key TEXT NOT NULL,
    rule_value TEXT NOT NULL,
    locked_by_admin INTEGER NOT NULL DEFAULT 0 CHECK (locked_by_admin IN (0, 1)),
    created_at_ms INTEGER NOT NULL,
    CHECK ((community_id IS NULL) <> (preset_name IS NULL))
);

CREATE INDEX rule_community ON rule(community_id);

CREATE TABLE team_member (
    id INTEGER NOT NULL PRIMARY KEY,
    display_name TEXT NOT NULL,
    role TEXT NOT NULL CHECK (role IN ('OWNER', 'MODERATOR', 'STAFF')),
    telegram_user_id INTEGER UNIQUE,
    active INTEGER NOT NULL DEFAULT 1 CHECK (active IN (0, 1)),
    created_at_ms INTEGER NOT NULL
);

CREATE TABLE audit_log (
    id INTEGER NOT NULL PRIMARY KEY,
    at_ms INTEGER NOT NULL,
    actor TEXT NOT NULL,
    action TEXT NOT NULL,
    subject TEXT NOT NULL,
    detail TEXT NOT NULL
);

CREATE TRIGGER audit_log_no_update BEFORE UPDATE ON audit_log
BEGIN
    SELECT RAISE(ABORT, 'audit_log is append-only');
END;

CREATE TRIGGER audit_log_no_delete BEFORE DELETE ON audit_log
BEGIN
    SELECT RAISE(ABORT, 'audit_log is append-only');
END;

CREATE TABLE settings (
    setting_key TEXT NOT NULL PRIMARY KEY,
    setting_value TEXT NOT NULL,
    updated_at_ms INTEGER NOT NULL
);

CREATE TABLE app_lock (
    id INTEGER NOT NULL PRIMARY KEY CHECK (id = 1),
    pin_hash BLOB NOT NULL,
    pin_salt BLOB NOT NULL,
    pin_iterations INTEGER NOT NULL,
    failed_attempts INTEGER NOT NULL DEFAULT 0,
    last_failure_at_ms INTEGER,
    updated_at_ms INTEGER NOT NULL
);

CREATE TABLE account_health_event (
    id INTEGER NOT NULL PRIMARY KEY,
    account_id INTEGER NOT NULL REFERENCES account(id),
    event_type TEXT NOT NULL CHECK (event_type IN ('SPAM_LIMIT', 'REMOVED_OR_BANNED', 'ADMIN_DELETION')),
    at_ms INTEGER NOT NULL,
    detail TEXT NOT NULL DEFAULT ''
);

CREATE INDEX account_health_event_account ON account_health_event(account_id, at_ms);

CREATE TRIGGER account_health_event_no_update BEFORE UPDATE ON account_health_event
BEGIN
    SELECT RAISE(ABORT, 'account_health_event is append-only');
END;

CREATE TRIGGER account_health_event_no_delete BEFORE DELETE ON account_health_event
BEGIN
    SELECT RAISE(ABORT, 'account_health_event is append-only');
END;

CREATE TABLE removed_account (
    account_id INTEGER NOT NULL PRIMARY KEY REFERENCES account(id),
    telegram_user_id INTEGER NOT NULL,
    removed_at_ms INTEGER NOT NULL
);

CREATE INDEX removed_account_user ON removed_account(telegram_user_id);

CREATE TABLE account_pause (
    account_id INTEGER NOT NULL PRIMARY KEY REFERENCES account(id),
    reason TEXT NOT NULL CHECK (reason IN ('OWNER', 'WARNING', 'LOW_HEALTH', 'SESSION_ENDED', 'DUPLICATE_ACCOUNT', 'DIFFERENT_USER')),
    paused_at_ms INTEGER NOT NULL,
    previous_reason TEXT CHECK (previous_reason IN ('OWNER', 'WARNING', 'LOW_HEALTH', 'SESSION_ENDED', 'DUPLICATE_ACCOUNT', 'DIFFERENT_USER'))
);

CREATE TABLE community_pause (
    community_id INTEGER NOT NULL PRIMARY KEY REFERENCES community(id),
    reason TEXT NOT NULL CHECK (reason IN ('AWAITING_PERMISSION', 'OWNER', 'REVIEW_DUE', 'NOT_ALLOWED', 'NOT_A_MEMBER')),
    paused_at_ms INTEGER NOT NULL
);

CREATE TABLE community_membership (
    community_id INTEGER NOT NULL PRIMARY KEY REFERENCES community(id),
    is_member INTEGER NOT NULL CHECK (is_member IN (0, 1)),
    checked_at_ms INTEGER NOT NULL
);

CREATE TABLE rule_preset (
    name TEXT NOT NULL PRIMARY KEY,
    created_at_ms INTEGER NOT NULL
);

CREATE TABLE community_preset (
    community_id INTEGER NOT NULL PRIMARY KEY REFERENCES community(id),
    preset_name TEXT NOT NULL REFERENCES rule_preset(name)
);

CREATE TABLE permission_term (
    permission_id INTEGER NOT NULL REFERENCES permission(id),
    rule_key TEXT NOT NULL,
    rule_value TEXT NOT NULL,
    PRIMARY KEY (permission_id, rule_key)
);

CREATE TRIGGER permission_term_no_update BEFORE UPDATE ON permission_term
BEGIN
    SELECT RAISE(ABORT, 'permission terms are kept with their record; add a new version instead');
END;

CREATE TRIGGER permission_term_no_delete BEFORE DELETE ON permission_term
BEGIN
    SELECT RAISE(ABORT, 'permission terms are kept with their record; add a new version instead');
END;

CREATE TRIGGER permission_no_delete BEFORE DELETE ON permission
BEGIN
    SELECT RAISE(ABORT, 'permission records are kept; add a new version instead');
END;

CREATE TABLE product_source (
    id INTEGER NOT NULL PRIMARY KEY,
    kind TEXT NOT NULL CHECK (kind IN ('CHANNEL', 'WEBSITE', 'FEED')),
    location TEXT NOT NULL,
    host TEXT,
    product_type TEXT NOT NULL CHECK (product_type IN ('GAME_COINS', 'GIFT_CARDS', 'SUBSCRIPTIONS')),
    profile TEXT NOT NULL DEFAULT '',
    account_id INTEGER REFERENCES account(id),
    enabled INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0, 1)),
    etag TEXT,
    last_modified TEXT,
    created_at_ms INTEGER NOT NULL,
    last_run_ms INTEGER,
    good_loads INTEGER NOT NULL DEFAULT 0,
    suspect_signature TEXT,
    suspect_count INTEGER NOT NULL DEFAULT 0,
    UNIQUE (kind, location)
);

CREATE TABLE product (
    id INTEGER NOT NULL PRIMARY KEY,
    source_id INTEGER NOT NULL REFERENCES product_source(id),
    external_id TEXT NOT NULL,
    title TEXT NOT NULL,
    description TEXT NOT NULL,
    image_url TEXT NOT NULL,
    link TEXT NOT NULL,
    product_type TEXT NOT NULL CHECK (product_type IN ('GAME_COINS', 'GIFT_CARDS', 'SUBSCRIPTIONS')),
    state TEXT NOT NULL CHECK (state IN ('ACTIVE', 'SOLD_OUT', 'UNKNOWN', 'DELISTED', 'ARCHIVED')),
    price_minor INTEGER,
    currency TEXT,
    in_stock INTEGER NOT NULL CHECK (in_stock IN (0, 1)),
    content_hash TEXT NOT NULL,
    offer_hash TEXT NOT NULL,
    failed_loads INTEGER NOT NULL DEFAULT 0,
    not_found_loads INTEGER NOT NULL DEFAULT 0,
    pending_price_minor INTEGER,
    pending_currency TEXT,
    pending_since_ms INTEGER,
    created_at_ms INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL,
    last_checked_ms INTEGER,
    last_ok_ms INTEGER,
    last_alert_ms INTEGER,
    seen_in_load INTEGER NOT NULL DEFAULT 0,
    judged_in_load INTEGER NOT NULL DEFAULT 0,
    UNIQUE (source_id, external_id)
);

CREATE INDEX product_content_hash ON product(content_hash);

CREATE TABLE product_history (
    id INTEGER NOT NULL PRIMARY KEY,
    product_id INTEGER NOT NULL REFERENCES product(id),
    at_ms INTEGER NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN (
        'CREATED', 'PRICE_CHANGED', 'PRICE_HELD', 'PRICE_CONFIRMED', 'PRICE_RELEASED',
        'STOCK_CHANGED', 'CONTENT_CHANGED', 'STATE_CHANGED', 'ARCHIVED', 'UNARCHIVED', 'CHANNEL_POST_DELETED',
        'ID_CHANGED'
    )),
    price_minor INTEGER,
    currency TEXT,
    in_stock INTEGER,
    state TEXT,
    content_hash TEXT,
    offer_hash TEXT,
    detail TEXT NOT NULL DEFAULT ''
);

CREATE INDEX product_history_product ON product_history(product_id, id);

CREATE TRIGGER product_history_no_update BEFORE UPDATE ON product_history
BEGIN
    SELECT RAISE(ABORT, 'product history is append-only');
END;

CREATE TRIGGER product_history_no_delete BEFORE DELETE ON product_history
BEGIN
    SELECT RAISE(ABORT, 'product history is append-only');
END;

CREATE TABLE channel_message (
    source_id INTEGER NOT NULL REFERENCES product_source(id),
    message_id INTEGER NOT NULL,
    product_id INTEGER REFERENCES product(id),
    text_hash TEXT NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0, 1)),
    PRIMARY KEY (source_id, message_id)
);

CREATE TABLE telegram_wait (
    account_id INTEGER NOT NULL PRIMARY KEY REFERENCES account(id),
    until_ms INTEGER NOT NULL
);

CREATE TABLE template (
    template_id TEXT NOT NULL,
    version INTEGER NOT NULL,
    layout TEXT NOT NULL,
    layout_hash TEXT NOT NULL,
    draws TEXT NOT NULL,
    shows_price INTEGER NOT NULL CHECK (shows_price IN (0, 1)),
    created_at_ms INTEGER NOT NULL,
    PRIMARY KEY (template_id, version)
);

CREATE TRIGGER template_no_update BEFORE UPDATE ON template
BEGIN
    SELECT RAISE(ABORT, 'a template version is never edited; save a new version instead');
END;

CREATE TABLE image (
    image_key TEXT NOT NULL PRIMARY KEY,
    product_id INTEGER NOT NULL REFERENCES product(id),
    template_id TEXT NOT NULL,
    template_version INTEGER NOT NULL,
    language TEXT NOT NULL,
    data_hash TEXT NOT NULL,
    file_name TEXT NOT NULL,
    file_sha256 TEXT NOT NULL,
    created_at_ms INTEGER NOT NULL,
    last_used_ms INTEGER NOT NULL,
    kept INTEGER NOT NULL DEFAULT 0 CHECK (kept IN (0, 1)),
    FOREIGN KEY (template_id, template_version) REFERENCES template(template_id, version)
);

CREATE INDEX image_last_used ON image(kept, last_used_ms);

-- v6 -> v7: post texts, glossaries and each group's language (Sprint 7).
CREATE TABLE post_text (
    id INTEGER NOT NULL PRIMARY KEY,
    product_id INTEGER NOT NULL REFERENCES product(id),
    language TEXT NOT NULL,
    version INTEGER NOT NULL,
    text TEXT NOT NULL,
    back_translation TEXT NOT NULL,
    content_hash TEXT NOT NULL,
    state TEXT NOT NULL CHECK (state IN ('DRAFT', 'APPROVED', 'REJECTED', 'RETIRED')),
    writer TEXT NOT NULL,
    created_at_ms INTEGER NOT NULL,
    decided_by TEXT,
    decided_at_ms INTEGER,
    UNIQUE (product_id, language, version)
);

CREATE INDEX post_text_current ON post_text(product_id, language, state);

CREATE TRIGGER post_text_words_fixed BEFORE UPDATE OF product_id, language, version, text, back_translation, content_hash, writer ON post_text
BEGIN
    SELECT RAISE(ABORT, 'the words of a post text are never edited; save a new version instead');
END;

CREATE TRIGGER post_text_no_delete BEFORE DELETE ON post_text
BEGIN
    SELECT RAISE(ABORT, 'post texts are kept; retire one instead');
END;

CREATE TABLE glossary_term (
    language TEXT NOT NULL,
    term TEXT NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('KEEP', 'AVOID')),
    PRIMARY KEY (language, term, kind)
);

CREATE TABLE community_language (
    community_id INTEGER NOT NULL PRIMARY KEY REFERENCES community(id),
    language TEXT,
    source TEXT CHECK (source IN ('ADMIN', 'DETECTED', 'OWNER')),
    ask_reason TEXT,
    suggestions TEXT NOT NULL DEFAULT '',
    totals TEXT NOT NULL DEFAULT '',
    undetermined INTEGER NOT NULL DEFAULT 0,
    checked_at_ms INTEGER
);

-- v7 -> v8: each team member's own PIN and scope, the owner's permission changes, ready posts and decision events (Sprint 8).
ALTER TABLE team_member ADD COLUMN pin_hash BLOB;
ALTER TABLE team_member ADD COLUMN pin_salt BLOB;
ALTER TABLE team_member ADD COLUMN pin_iterations INTEGER;
ALTER TABLE team_member ADD COLUMN failed_attempts INTEGER NOT NULL DEFAULT 0;
ALTER TABLE team_member ADD COLUMN last_failure_at_ms INTEGER;
ALTER TABLE team_member ADD COLUMN scope_languages TEXT;
ALTER TABLE team_member ADD COLUMN scope_product_types TEXT;

CREATE TABLE permission_override (
    subject TEXT NOT NULL,
    action TEXT NOT NULL,
    allowed INTEGER NOT NULL CHECK (allowed IN (0, 1)),
    PRIMARY KEY (subject, action)
);

CREATE TABLE ready_post (
    id INTEGER NOT NULL PRIMARY KEY,
    product_id INTEGER NOT NULL REFERENCES product(id),
    language TEXT NOT NULL,
    post_text_id INTEGER NOT NULL REFERENCES post_text(id),
    template_id TEXT,
    template_version INTEGER,
    layout_hash TEXT,
    content_hash TEXT NOT NULL UNIQUE,
    state TEXT NOT NULL CHECK (state IN ('WAITING', 'APPROVED', 'REJECTED', 'STALE')),
    created_at_ms INTEGER NOT NULL,
    decided_by TEXT,
    decided_at_ms INTEGER
);

CREATE INDEX ready_post_by_product ON ready_post(product_id, language, state);

CREATE TRIGGER ready_post_frozen BEFORE UPDATE OF product_id, language, post_text_id, template_id, template_version, layout_hash, content_hash, created_at_ms ON ready_post
BEGIN
    SELECT RAISE(ABORT, 'a ready post is frozen; make a new one instead');
END;

CREATE TRIGGER ready_post_first_decision BEFORE UPDATE OF state ON ready_post
BEGIN
    SELECT RAISE(ABORT, 'the first decision wins')
    WHERE old.state = 'STALE' OR (old.state IN ('APPROVED', 'REJECTED') AND new.state <> 'STALE');
END;

CREATE TRIGGER ready_post_no_delete BEFORE DELETE ON ready_post
BEGIN
    SELECT RAISE(ABORT, 'ready posts are kept; they go stale instead');
END;

CREATE TABLE decision_event (
    id INTEGER NOT NULL PRIMARY KEY,
    at_ms INTEGER NOT NULL,
    actor TEXT NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('APPROVED', 'REJECTED', 'EDITED', 'REDRAFT_REQUESTED')),
    ready_post_id INTEGER NOT NULL REFERENCES ready_post(id),
    post_text_id INTEGER NOT NULL REFERENCES post_text(id),
    product_id INTEGER NOT NULL REFERENCES product(id),
    language TEXT NOT NULL,
    template_id TEXT,
    template_version INTEGER,
    reason TEXT CHECK (reason IS NULL OR reason IN ('WRONG_LANGUAGE', 'WRONG_TONE', 'FALSE_CLAIM', 'WRONG_PRODUCT_DETAILS', 'TOO_LONG', 'BAD_IMAGE', 'OTHER')),
    note TEXT NOT NULL DEFAULT '',
    ai_text TEXT,
    final_text TEXT
);

CREATE INDEX decision_event_by_post ON decision_event(ready_post_id);

CREATE TRIGGER decision_event_no_update BEFORE UPDATE ON decision_event
BEGIN
    SELECT RAISE(ABORT, 'decision events are append-only');
END;

CREATE TRIGGER decision_event_no_delete BEFORE DELETE ON decision_event
BEGIN
    SELECT RAISE(ABORT, 'decision events are append-only');
END;

-- v8 -> v9: approval bot pairings, the previews it sent, and products whose posting a person paused (Sprint 9).
CREATE TABLE bot_pairing (
    person_id TEXT NOT NULL PRIMARY KEY,
    telegram_user_id INTEGER NOT NULL UNIQUE,
    chat_id INTEGER NOT NULL,
    alerts INTEGER NOT NULL DEFAULT 1 CHECK (alerts IN (0, 1)),
    paired_at_ms INTEGER NOT NULL
);

CREATE TABLE bot_preview (
    ready_post_id INTEGER NOT NULL REFERENCES ready_post(id),
    telegram_user_id INTEGER NOT NULL,
    chat_id INTEGER NOT NULL,
    message_id INTEGER NOT NULL,
    sent_at_ms INTEGER NOT NULL,
    PRIMARY KEY (ready_post_id, telegram_user_id)
);

CREATE TABLE product_pause (
    product_id INTEGER NOT NULL PRIMARY KEY REFERENCES product(id),
    paused_by TEXT NOT NULL,
    paused_at_ms INTEGER NOT NULL
);

CREATE TABLE ready_post_new (
    id INTEGER NOT NULL PRIMARY KEY,
    product_id INTEGER NOT NULL REFERENCES product(id),
    language TEXT NOT NULL,
    post_text_id INTEGER NOT NULL REFERENCES post_text(id),
    template_id TEXT,
    template_version INTEGER,
    layout_hash TEXT,
    content_hash TEXT NOT NULL,
    state TEXT NOT NULL CHECK (state IN ('WAITING', 'APPROVED', 'REJECTED', 'STALE')),
    created_at_ms INTEGER NOT NULL,
    decided_by TEXT,
    decided_at_ms INTEGER
);

INSERT INTO ready_post_new (id, product_id, language, post_text_id, template_id, template_version, layout_hash, content_hash, state, created_at_ms, decided_by, decided_at_ms)
SELECT id, product_id, language, post_text_id, template_id, template_version, layout_hash, content_hash, state, created_at_ms, decided_by, decided_at_ms FROM ready_post;

CREATE TABLE decision_event_new (
    id INTEGER NOT NULL PRIMARY KEY,
    at_ms INTEGER NOT NULL,
    actor TEXT NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('APPROVED', 'REJECTED', 'EDITED', 'REDRAFT_REQUESTED')),
    ready_post_id INTEGER NOT NULL REFERENCES ready_post_new(id),
    post_text_id INTEGER NOT NULL REFERENCES post_text(id),
    product_id INTEGER NOT NULL REFERENCES product(id),
    language TEXT NOT NULL,
    template_id TEXT,
    template_version INTEGER,
    reason TEXT CHECK (reason IS NULL OR reason IN ('WRONG_LANGUAGE', 'WRONG_TONE', 'FALSE_CLAIM', 'WRONG_PRODUCT_DETAILS', 'TOO_LONG', 'BAD_IMAGE', 'OTHER')),
    note TEXT NOT NULL DEFAULT '',
    ai_text TEXT,
    final_text TEXT
);

INSERT INTO decision_event_new (id, at_ms, actor, kind, ready_post_id, post_text_id, product_id, language, template_id, template_version, reason, note, ai_text, final_text)
SELECT id, at_ms, actor, kind, ready_post_id, post_text_id, product_id, language, template_id, template_version, reason, note, ai_text, final_text FROM decision_event;

CREATE TABLE bot_preview_new (
    ready_post_id INTEGER NOT NULL REFERENCES ready_post_new(id),
    telegram_user_id INTEGER NOT NULL,
    chat_id INTEGER NOT NULL,
    message_id INTEGER NOT NULL,
    sent_at_ms INTEGER NOT NULL,
    PRIMARY KEY (ready_post_id, telegram_user_id)
);

INSERT INTO bot_preview_new (ready_post_id, telegram_user_id, chat_id, message_id, sent_at_ms)
SELECT ready_post_id, telegram_user_id, chat_id, message_id, sent_at_ms FROM bot_preview;

DROP TABLE bot_preview;

DROP TABLE decision_event;

DROP TABLE ready_post;

ALTER TABLE ready_post_new RENAME TO ready_post;

ALTER TABLE decision_event_new RENAME TO decision_event;

ALTER TABLE bot_preview_new RENAME TO bot_preview;

CREATE INDEX ready_post_by_product ON ready_post(product_id, language, state);

CREATE UNIQUE INDEX ready_post_live_hash ON ready_post(content_hash) WHERE state <> 'STALE';

CREATE TRIGGER ready_post_frozen BEFORE UPDATE OF product_id, language, post_text_id, template_id, template_version, layout_hash, content_hash, created_at_ms ON ready_post
BEGIN
    SELECT RAISE(ABORT, 'a ready post is frozen; make a new one instead');
END;

CREATE TRIGGER ready_post_first_decision BEFORE UPDATE OF state ON ready_post
BEGIN
    SELECT RAISE(ABORT, 'the first decision wins')
    WHERE old.state = 'STALE' OR (old.state IN ('APPROVED', 'REJECTED') AND new.state <> 'STALE');
END;

CREATE TRIGGER ready_post_decision_fixed BEFORE UPDATE OF decided_by, decided_at_ms ON ready_post
BEGIN
    SELECT RAISE(ABORT, 'who decided and when is never changed')
    WHERE old.state <> 'WAITING';
END;

CREATE TRIGGER ready_post_no_delete BEFORE DELETE ON ready_post
BEGIN
    SELECT RAISE(ABORT, 'ready posts are kept; they go stale instead');
END;

CREATE INDEX decision_event_by_post ON decision_event(ready_post_id);

CREATE TRIGGER decision_event_no_update BEFORE UPDATE ON decision_event
BEGIN
    SELECT RAISE(ABORT, 'decision events are append-only');
END;

CREATE TRIGGER decision_event_no_delete BEFORE DELETE ON decision_event
BEGIN
    SELECT RAISE(ABORT, 'decision events are append-only');
END;

CREATE TABLE post (
    id INTEGER NOT NULL PRIMARY KEY,
    ready_post_id INTEGER NOT NULL REFERENCES ready_post(id),
    destination_id INTEGER NOT NULL REFERENCES community(id),
    account_id INTEGER NOT NULL REFERENCES account(id),
    product_id INTEGER NOT NULL REFERENCES product(id),
    language TEXT NOT NULL,
    slot_at_ms INTEGER NOT NULL,
    slot_date TEXT NOT NULL,
    send_key TEXT NOT NULL,
    state TEXT NOT NULL CHECK (state IN ('PLANNED', 'QUEUED', 'FILLED', 'SENDING', 'SENT', 'FAILED', 'UNKNOWN', 'HELD', 'MISSED', 'SKIPPED', 'EXPIRED', 'CANCELLED', 'CLOSED')),
    state_at_ms INTEGER NOT NULL,
    reason TEXT,
    filled_text TEXT,
    image_file TEXT,
    dry_run INTEGER NOT NULL CHECK (dry_run IN (0, 1)),
    sent_at_ms INTEGER,
    created_at_ms INTEGER NOT NULL
);

CREATE UNIQUE INDEX post_send_key ON post(send_key) WHERE state NOT IN ('MISSED', 'SKIPPED', 'EXPIRED', 'CANCELLED');

CREATE INDEX post_by_state ON post(state, slot_at_ms);

CREATE INDEX post_by_destination ON post(destination_id, slot_at_ms);

CREATE TRIGGER post_slot_fixed BEFORE UPDATE OF ready_post_id, destination_id, account_id, product_id, language, slot_at_ms, slot_date, send_key, created_at_ms ON post
BEGIN
    SELECT RAISE(ABORT, 'a post keeps its slot; plan a new one instead');
END;

CREATE TRIGGER post_sent_fixed BEFORE UPDATE OF filled_text, image_file, dry_run ON post
BEGIN
    SELECT RAISE(ABORT, 'what was sent is never changed')
    WHERE old.state IN ('SENDING', 'SENT', 'UNKNOWN', 'CLOSED');
END;

CREATE TRIGGER post_sent_time_fixed BEFORE UPDATE OF sent_at_ms ON post
BEGIN
    SELECT RAISE(ABORT, 'when it was sent is never changed')
    WHERE old.sent_at_ms IS NOT NULL;
END;

CREATE TRIGGER post_no_delete BEFORE DELETE ON post
BEGIN
    SELECT RAISE(ABORT, 'posts are kept');
END;

CREATE TABLE send_log (
    id INTEGER NOT NULL PRIMARY KEY,
    post_id INTEGER NOT NULL REFERENCES post(id),
    at_ms INTEGER NOT NULL,
    mode TEXT NOT NULL CHECK (mode IN ('DRY_RUN', 'LIVE')),
    text TEXT NOT NULL,
    image_file TEXT,
    image_sha256 TEXT
);

CREATE INDEX send_log_by_post ON send_log(post_id);

CREATE TRIGGER send_log_no_update BEFORE UPDATE ON send_log
BEGIN
    SELECT RAISE(ABORT, 'the send log is append-only');
END;

CREATE TRIGGER send_log_no_delete BEFORE DELETE ON send_log
BEGIN
    SELECT RAISE(ABORT, 'the send log is append-only');
END;

CREATE TABLE schedule_event (
    id INTEGER NOT NULL PRIMARY KEY,
    at_ms INTEGER NOT NULL,
    actor TEXT NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('MOVED', 'PUSHED', 'SKIPPED', 'HELD', 'RELEASED', 'CANCELLED', 'DROPPED', 'REPLANNED')),
    post_id INTEGER REFERENCES post(id),
    product_id INTEGER NOT NULL REFERENCES product(id),
    destination_id INTEGER REFERENCES community(id),
    from_ms INTEGER,
    to_ms INTEGER,
    note TEXT NOT NULL DEFAULT ''
);

CREATE TRIGGER schedule_event_no_update BEFORE UPDATE ON schedule_event
BEGIN
    SELECT RAISE(ABORT, 'schedule events are append-only');
END;

CREATE TRIGGER schedule_event_no_delete BEFORE DELETE ON schedule_event
BEGIN
    SELECT RAISE(ABORT, 'schedule events are append-only');
END;

DROP INDEX post_send_key;

CREATE UNIQUE INDEX post_send_key ON post(send_key) WHERE state NOT IN ('SKIPPED', 'EXPIRED', 'CANCELLED');
