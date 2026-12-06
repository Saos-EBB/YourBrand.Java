-- Test-Attrappe des Moduls media: minimale Tabelle files und der Port claim (gleiche Signatur wie das Original)
CREATE TABLE files (
    id       uuid PRIMARY KEY DEFAULT uuidv7(),
    owner_id uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,
    purpose  text NOT NULL,
    status   text NOT NULL DEFAULT 'pending'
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
