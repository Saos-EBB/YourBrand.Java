-- legt media.storage_journal an: jede Datei steht in files oder im Journal, so findet media.cleanup Waisen ohne Listing
CREATE TABLE storage_journal (
    storage_key text PRIMARY KEY,
    created_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX storage_journal_created_idx ON storage_journal (created_at);
GRANT SELECT, INSERT, DELETE ON storage_journal TO media;
