-- Konten, Credentials, Geräte, Sessions und Tokens
CREATE TABLE users (
    id           uuid PRIMARY KEY DEFAULT uuidv7(),
    handle       text  NOT NULL,
    -- NULL nur bei einem Grabstein (deleted_at gesetzt), siehe CHECK.
    email_enc    bytea,
    email_hash   bytea UNIQUE,
    role         text  NOT NULL DEFAULT 'user' CHECK (role IN ('user', 'admin', 'owner')),
    verified_at  timestamptz,
    banned_until timestamptz,
    created_at   timestamptz NOT NULL DEFAULT now(),
    deleted_at   timestamptz,
    CONSTRAINT users_email_present CHECK (deleted_at IS NOT NULL OR (email_enc IS NOT NULL AND email_hash IS NOT NULL))
);
CREATE UNIQUE INDEX users_handle ON users (lower(handle));
-- Höchstens ein Owner (ohne gelöschte).
CREATE UNIQUE INDEX users_one_owner ON users (role) WHERE role = 'owner' AND deleted_at IS NULL;

CREATE TABLE credentials (
    id           uuid PRIMARY KEY DEFAULT uuidv7(),
    user_id      uuid NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    kind         text NOT NULL CHECK (kind IN ('password', 'webauthn')),
    secret       bytea NOT NULL,
    label        text,
    created_at   timestamptz NOT NULL DEFAULT now(),
    last_used_at timestamptz
);
CREATE UNIQUE INDEX one_password ON credentials (user_id) WHERE kind = 'password';

CREATE TABLE devices (
    id           uuid PRIMARY KEY DEFAULT uuidv7(),
    user_id      uuid NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    token_hash   bytea NOT NULL UNIQUE,
    label        text,
    confirmed_at timestamptz,
    created_at   timestamptz NOT NULL DEFAULT now(),
    last_seen_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX devices_user_id_idx ON devices (user_id);

CREATE TABLE sessions (
    token_hash   bytea PRIMARY KEY,
    user_id      uuid NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    device_id    uuid NOT NULL REFERENCES devices (id) ON DELETE CASCADE,
    created_at   timestamptz NOT NULL DEFAULT now(),
    last_seen_at timestamptz NOT NULL DEFAULT now(),
    expires_at   timestamptz NOT NULL
);
CREATE INDEX sessions_user_id_idx ON sessions (user_id);
CREATE INDEX sessions_device_id_idx ON sessions (device_id);

-- Mail bestätigen, Reset, Setup, neues Gerät. Die DB kennt nur SHA-256 des Tokens.
CREATE TABLE tokens (
    token_hash bytea PRIMARY KEY,
    user_id    uuid REFERENCES users (id) ON DELETE CASCADE,
    purpose    text NOT NULL CHECK (purpose IN ('verify', 'reset', 'setup', 'device')),
    expires_at timestamptz NOT NULL,
    used_at    timestamptz
);
CREATE INDEX tokens_user_id_idx ON tokens (user_id);

-- Least Privilege: kein UPDATE auf role und banned_until (Pfade dafür kommen später als schmale Funktionen).
-- DELETE nur für den Job auth.purge_unverified.
GRANT SELECT, INSERT, DELETE ON users TO auth;
GRANT UPDATE (verified_at, handle, email_enc, email_hash, deleted_at) ON users TO auth;
GRANT SELECT, INSERT, UPDATE, DELETE ON credentials, devices, sessions, tokens TO auth;
