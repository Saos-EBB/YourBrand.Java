-- legt media.shares an (Freigabe einer Chat-Datei an einen Betrachter) und den Port share
CREATE TABLE shares (
    file_id   uuid NOT NULL REFERENCES files (id) ON DELETE CASCADE,
    viewer_id uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,
    created_at timestamptz NOT NULL DEFAULT now(),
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
        SELECT f.id FROM media.files f
        WHERE f.id = p_file AND f.owner_id = kernel.current_user_id() AND p_viewer IS NOT NULL
          AND p_viewer <> f.owner_id AND f.purpose = 'chat' AND f.status = 'approved'
          AND (f.expires_at IS NULL OR f.expires_at > now())
          AND EXISTS (SELECT 1 FROM auth.users u WHERE u.id = p_viewer AND u.deleted_at IS NULL)),
    ins AS (
        INSERT INTO media.shares (file_id, viewer_id) SELECT id, p_viewer FROM ok ON CONFLICT DO NOTHING RETURNING 1)
    SELECT EXISTS (SELECT 1 FROM ok)
$$;
REVOKE EXECUTE ON FUNCTION share(uuid, uuid) FROM PUBLIC;
