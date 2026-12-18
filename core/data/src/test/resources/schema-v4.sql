-- Frozen copy of schema v4 (Sprint 4 final, before products). Never edit: it stands for databases already made.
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
