-- Tageszaehler pro Owner (Loeschen zaehlt nicht zurueck), reserve nutzt ihn, reserve nicht fuer PUBLIC
CREATE TABLE chat_daily (
    owner_id uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,
    -- Tag in UTC
    day      date NOT NULL,
    n        int  NOT NULL CHECK (n >= 0),
    PRIMARY KEY (owner_id, day)
);
GRANT SELECT, INSERT, UPDATE, DELETE ON chat_daily TO media;

-- Bestand aus 001: die heutigen Chat-Uploads gelten als gezaehlt.
INSERT INTO chat_daily (owner_id, day, n)
SELECT owner_id, (now() AT TIME ZONE 'UTC')::date, count(*) FROM files
WHERE purpose = 'chat' AND created_at >= date_trunc('day', now() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC'
GROUP BY owner_id;

CREATE OR REPLACE FUNCTION reserve(p_id uuid, p_owner uuid, p_kind text, p_purpose text, p_bytes bigint, p_mime text,
                                   p_key text, p_budget bigint, p_daily int, p_retention_days int)
RETURNS text
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, media, pg_temp
AS $$
DECLARE
    v_used bigint;
    v_n    int;
    v_day  date := (now() AT TIME ZONE 'UTC')::date;
BEGIN
    PERFORM pg_advisory_xact_lock(1835363689, hashtext(p_owner::text));
    IF p_purpose = 'profile' THEN
        SELECT coalesce(sum(bytes), 0) INTO v_used FROM media.files
            WHERE owner_id = p_owner AND purpose = 'profile' AND status IN ('pending', 'approved');
        IF v_used + p_bytes > p_budget THEN
            RETURN 'budget';
        END IF;
    ELSE
        INSERT INTO media.chat_daily (owner_id, day, n) VALUES (p_owner, v_day, 0) ON CONFLICT DO NOTHING;
        SELECT n INTO v_n FROM media.chat_daily WHERE owner_id = p_owner AND day = v_day;
        IF v_n >= p_daily THEN
            RETURN 'daily';
        END IF;
        UPDATE media.chat_daily SET n = n + 1 WHERE owner_id = p_owner AND day = v_day;
    END IF;
    INSERT INTO media.files (id, owner_id, kind, purpose, status, mime, bytes, duration_ms, storage_key, expires_at)
    VALUES (p_id, p_owner, p_kind, p_purpose, 'pending', p_mime, p_bytes, 0, p_key,
            CASE WHEN p_purpose = 'chat' THEN now() + make_interval(days => p_retention_days) END);
    RETURN 'ok';
END
$$;
REVOKE EXECUTE ON FUNCTION reserve(uuid, uuid, text, text, bigint, text, text, bigint, int, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION reserve(uuid, uuid, text, text, bigint, text, text, bigint, int, int) TO media;
