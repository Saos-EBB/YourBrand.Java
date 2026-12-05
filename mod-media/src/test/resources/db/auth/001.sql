-- Test-Attrappe des Moduls auth (mod-media darf mod-auth nicht kennen): nur die Tabelle users
CREATE TABLE users (
    id         uuid PRIMARY KEY DEFAULT uuidv7(),
    handle     text NOT NULL,
    role       text NOT NULL DEFAULT 'user',
    deleted_at timestamptz
);
GRANT SELECT ON users TO auth;
