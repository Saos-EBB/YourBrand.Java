-- Test-Attrappe des Moduls media: minimale Tabelle files und der Port claim (gleiche Signatur wie das Original)
CREATE TABLE files (
    id       uuid PRIMARY KEY DEFAULT uuidv7(),
    owner_id uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,
    purpose  text NOT NULL,
    status   text NOT NULL DEFAULT 'pending',
    kind     text NOT NULL DEFAULT 'photo',
    expires_at timestamptz
);
GRANT SELECT, INSERT, UPDATE, DELETE ON files TO media;

CREATE FUNCTION claim(p_file uuid, p_user uuid, p_purpose text)
RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, media, pg_temp
AS $$
    SELECT EXISTS (SELECT 1 FROM media.files f
                   WHERE f.id = p_file AND f.owner_id = p_user AND f.purpose = p_purpose AND f.status <> 'rejected')
$$;
REVOKE EXECUTE ON FUNCTION claim(uuid, uuid, text) FROM PUBLIC;

-- Wie das echte media.file_info: Besitzer, Art, Zweck, Status, Ablauf (leer für unbekannte Ids).
CREATE FUNCTION file_info(p_file uuid)
RETURNS TABLE (owner_id uuid, kind text, purpose text, status text, expires_at timestamptz)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, media, pg_temp
AS $$
    SELECT f.owner_id, f.kind, f.purpose, f.status, f.expires_at FROM media.files f WHERE f.id = p_file
$$;
REVOKE EXECUTE ON FUNCTION file_info(uuid) FROM PUBLIC;
