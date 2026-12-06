-- Test-Attrappe von auth. Testtabelle: users(id, handle, role)
CREATE TABLE users (
    id     uuid PRIMARY KEY,
    handle text NOT NULL UNIQUE,
    role   text NOT NULL DEFAULT 'user'
);
GRANT SELECT, INSERT ON users TO auth;
