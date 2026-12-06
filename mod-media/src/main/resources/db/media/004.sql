-- legt media.storage_journal an, erlaubt abgelehnte Dateien ohne Schlüssel: jede Datei steht in files oder im Journal
-- Eine abgelehnte Zeile hält nie einen Schlüssel (der geht ins Journal, die Datei wird nach dem Commit gelöscht).
ALTER TABLE files ALTER COLUMN storage_key DROP NOT NULL;
ALTER TABLE files ADD CONSTRAINT files_key_rejected_chk CHECK (status = 'rejected' OR storage_key IS NOT NULL);

CREATE TABLE storage_journal (
    storage_key   text PRIMARY KEY
        CHECK (storage_key ~ '^media/[A-Za-z0-9._/-]{1,200}$' AND position('..' IN storage_key) = 0),
    created_at    timestamptz NOT NULL DEFAULT now(),
    -- Fehlgeschlagene Löschversuche: media.cleanup sortiert danach und gibt nach 10 auf.
    attempts      int NOT NULL DEFAULT 0,
    last_error_at timestamptz
);
CREATE INDEX storage_journal_created_idx ON storage_journal (attempts, created_at);
GRANT SELECT, INSERT, DELETE ON storage_journal TO media;
GRANT UPDATE (attempts, last_error_at) ON storage_journal TO media;
