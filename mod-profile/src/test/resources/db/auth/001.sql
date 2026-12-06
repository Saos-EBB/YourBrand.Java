-- Test-Attrappe des Moduls auth (mod-profile darf mod-auth nicht kennen): nur die Tabelle users
CREATE TABLE users (
    id                  uuid PRIMARY KEY DEFAULT uuidv7(),
    handle              text NOT NULL,
    role                text NOT NULL DEFAULT 'user',
    deleted_at          timestamptz,
    delete_requested_at timestamptz,
    banned_until        timestamptz
);
GRANT SELECT ON users TO auth;
