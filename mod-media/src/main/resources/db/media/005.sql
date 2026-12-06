-- legt media.shares an (Freigabe einer Chat-Datei an einen Betrachter) und die Ports share und unshare
CREATE TABLE shares (
    file_id   uuid NOT NULL REFERENCES files (id) ON DELETE CASCADE,
    viewer_id uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,
    created_at timestamptz NOT NULL DEFAULT now(),
    -- Ende der Freigabe: nie nach dem Ablauf der Datei (Chat-Dateien laufen immer ab, Aufbewahrung chatRetentionDays ab Upload)
    expires_at timestamptz,
    PRIMARY KEY (file_id, viewer_id)
);
CREATE INDEX shares_viewer_idx ON shares (viewer_id);

-- Die Rolle media liest (Auslieferung) und löscht (DSGVO: Shares als Betrachter). Schreiben nur über den Port.
GRANT SELECT, DELETE ON shares TO media;

-- Port share (nur für chat): der Besitzer (User der tx) gibt eine eigene, freigegebene, nicht abgelaufene Chat-Datei
-- für p_viewer frei. Ergebnis true (idempotent), sonst false und nichts geschrieben. Keine Dynamik, kein SQL-Text.
CREATE FUNCTION share(p_file uuid, p_viewer uuid)
RETURNS boolean
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, media, pg_temp
AS $$
    WITH ok AS (
        SELECT f.id, f.expires_at AS exp FROM media.files f
        WHERE f.id = p_file AND f.owner_id = kernel.current_user_id() AND p_viewer IS NOT NULL
          AND p_viewer <> f.owner_id AND f.purpose = 'chat' AND f.status = 'approved'
          AND (f.expires_at IS NULL OR f.expires_at > now())
          AND EXISTS (SELECT 1 FROM auth.users u WHERE u.id = p_viewer AND u.deleted_at IS NULL)),
    ins AS (
        INSERT INTO media.shares (file_id, viewer_id, expires_at) SELECT id, p_viewer, exp FROM ok
        ON CONFLICT (file_id, viewer_id) DO UPDATE SET expires_at = excluded.expires_at RETURNING 1)
    SELECT EXISTS (SELECT 1 FROM ok)
$$;
REVOKE EXECUTE ON FUNCTION share(uuid, uuid) FROM PUBLIC;

-- Port unshare (nur für chat): nimmt die Freigabe zurück. Nur der Besitzer der Datei (User der tx) darf.
-- Ergebnis true, wenn eine Freigabe gelöscht wurde.
CREATE FUNCTION unshare(p_file uuid, p_viewer uuid)
RETURNS boolean
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, media, pg_temp
AS $$
    WITH d AS (
        DELETE FROM media.shares s USING media.files f
        WHERE s.file_id = p_file AND s.viewer_id = p_viewer AND f.id = s.file_id
          AND f.owner_id = kernel.current_user_id()
        RETURNING 1)
    SELECT EXISTS (SELECT 1 FROM d)
$$;
REVOKE EXECUTE ON FUNCTION unshare(uuid, uuid) FROM PUBLIC;
