-- legt media.files, die Reservierung (Budget, Tageslimit) und die Ports file_info und claim an
CREATE TABLE files (
    id          uuid PRIMARY KEY DEFAULT uuidv7(),
    owner_id    uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,
    kind        text NOT NULL CHECK (kind IN ('photo', 'audio', 'video')),
    purpose     text NOT NULL CHECK (purpose IN ('profile', 'chat')),
    status      text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'approved', 'rejected')),
    mime        text NOT NULL,
    bytes       bigint NOT NULL CHECK (bytes > 0),
    -- Vorläufig 0, die echte Dauer misst die Transkodierung.
    duration_ms int,
    width       int,
    height      int,
    storage_key text NOT NULL UNIQUE,
    expires_at  timestamptz,
    created_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX files_owner_idx ON files (owner_id, purpose, created_at);

GRANT SELECT, INSERT, UPDATE, DELETE ON files TO media;

-- Prüft Budget (profile) bzw. Tageslimit (chat) und legt die Zeile an. INVOKER: läuft in der tx des Uploads unter
-- der Rolle media. Der Advisory Lock pro Owner serialisiert parallele Uploads, sonst sprengten zwei gleichzeitige
-- Uploads das Budget (beide sähen die Summe ohne den anderen). Namespace 1835363689 = 'medi'.
-- Ergebnis: 'ok', 'budget' oder 'daily'.
CREATE FUNCTION reserve(p_id uuid, p_owner uuid, p_kind text, p_purpose text, p_bytes bigint, p_mime text,
                        p_key text, p_budget bigint, p_daily int, p_retention_days int)
RETURNS text
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, media, pg_temp
AS $$
DECLARE
    v_used  bigint;
    v_today int;
    v_start timestamptz := date_trunc('day', now() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC';
BEGIN
    PERFORM pg_advisory_xact_lock(1835363689, hashtext(p_owner::text));
    IF p_purpose = 'profile' THEN
        SELECT coalesce(sum(bytes), 0) INTO v_used FROM media.files
            WHERE owner_id = p_owner AND purpose = 'profile' AND status IN ('pending', 'approved');
        IF v_used + p_bytes > p_budget THEN
            RETURN 'budget';
        END IF;
    ELSE
        SELECT count(*) INTO v_today FROM media.files
            WHERE owner_id = p_owner AND purpose = 'chat' AND created_at >= v_start;
        IF v_today >= p_daily THEN
            RETURN 'daily';
        END IF;
    END IF;
    INSERT INTO media.files (id, owner_id, kind, purpose, status, mime, bytes, duration_ms, storage_key, expires_at)
    VALUES (p_id, p_owner, p_kind, p_purpose, 'pending', p_mime, p_bytes, 0, p_key,
            CASE WHEN p_purpose = 'chat' THEN now() + make_interval(days => p_retention_days) END);
    RETURN 'ok';
END
$$;

-- Port für profile und chat: was ist das für eine Datei? Leer für unbekannte Ids.
CREATE FUNCTION file_info(p_file uuid)
RETURNS TABLE (owner_id uuid, kind text, purpose text, status text, expires_at timestamptz)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, media, pg_temp
AS $$
    SELECT f.owner_id, f.kind, f.purpose, f.status, f.expires_at FROM media.files f WHERE f.id = p_file
$$;
REVOKE EXECUTE ON FUNCTION file_info(uuid) FROM PUBLIC;

-- Port: darf p_user diese Datei für p_purpose benutzen? Besitz, Zweck, nicht abgelehnt, nicht abgelaufen.
CREATE FUNCTION claim(p_file uuid, p_user uuid, p_purpose text)
RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, media, pg_temp
AS $$
    SELECT EXISTS (
        SELECT 1 FROM media.files f
        WHERE f.id = p_file AND f.owner_id = p_user AND f.purpose = p_purpose AND f.status <> 'rejected'
          AND (f.expires_at IS NULL OR f.expires_at > now()))
$$;
REVOKE EXECUTE ON FUNCTION claim(uuid, uuid, text) FROM PUBLIC;
