-- Test-Attrappe von media. Testtabellen: files(id, owner_id, kind, purpose, status, expires_at), shares(file_id, viewer_id, expires_at); Ports claim, file_info, share, unshare
CREATE TABLE files (
    id         uuid PRIMARY KEY DEFAULT uuidv7(),
    owner_id   uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,
    kind       text NOT NULL DEFAULT 'photo',
    purpose    text NOT NULL DEFAULT 'chat',
    status     text NOT NULL DEFAULT 'approved',
    expires_at timestamptz
);
CREATE TABLE shares (
    file_id   uuid NOT NULL REFERENCES files (id) ON DELETE CASCADE,
    viewer_id uuid NOT NULL,
    expires_at timestamptz,
    PRIMARY KEY (file_id, viewer_id)
);

CREATE FUNCTION claim(p_file uuid, p_user uuid, p_purpose text)
RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, media, pg_temp
AS $$
    SELECT EXISTS (SELECT 1 FROM media.files f
                   WHERE f.id = p_file AND f.owner_id = p_user AND f.purpose = p_purpose AND f.status <> 'rejected'
                     AND (f.expires_at IS NULL OR f.expires_at > now()))
$$;
REVOKE EXECUTE ON FUNCTION claim(uuid, uuid, text) FROM PUBLIC;

CREATE FUNCTION file_info(p_file uuid)
RETURNS TABLE (owner_id uuid, kind text, purpose text, status text, expires_at timestamptz)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, media, pg_temp
AS $$
    SELECT f.owner_id, f.kind, f.purpose, f.status, f.expires_at FROM media.files f WHERE f.id = p_file
$$;
REVOKE EXECUTE ON FUNCTION file_info(uuid) FROM PUBLIC;

CREATE FUNCTION share(p_file uuid, p_viewer uuid)
RETURNS boolean
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, media, pg_temp
AS $$
    WITH ok AS (
        SELECT f.id, f.expires_at AS exp FROM media.files f
        WHERE f.id = p_file AND f.owner_id = kernel.current_user_id() AND f.purpose = 'chat' AND f.status = 'approved'
          AND (f.expires_at IS NULL OR f.expires_at > now())),
    ins AS (
        INSERT INTO media.shares (file_id, viewer_id, expires_at) SELECT id, p_viewer, exp FROM ok
        ON CONFLICT (file_id, viewer_id) DO UPDATE SET expires_at = excluded.expires_at RETURNING 1)
    SELECT EXISTS (SELECT 1 FROM ok)
$$;
REVOKE EXECUTE ON FUNCTION share(uuid, uuid) FROM PUBLIC;

CREATE FUNCTION unshare(p_file uuid, p_viewer uuid)
RETURNS boolean
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, media, pg_temp
AS $$
    WITH d AS (
        DELETE FROM media.shares s USING media.files f
        WHERE s.file_id = p_file AND s.viewer_id = p_viewer AND f.id = s.file_id AND f.owner_id = kernel.current_user_id()
        RETURNING 1)
    SELECT EXISTS (SELECT 1 FROM d)
$$;
REVOKE EXECUTE ON FUNCTION unshare(uuid, uuid) FROM PUBLIC;
