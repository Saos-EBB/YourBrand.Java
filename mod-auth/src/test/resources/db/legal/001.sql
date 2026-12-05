-- Test-Attrappe des Moduls legal (mod-auth darf mod-legal nicht kennen): nur die zwei Ports
CREATE TABLE consents (
    id       uuid PRIMARY KEY DEFAULT uuidv7(),
    user_id  uuid NOT NULL,
    kind     text NOT NULL,
    version  int  NOT NULL,
    given_at timestamptz NOT NULL DEFAULT now()
);
GRANT SELECT, INSERT ON consents TO legal;

CREATE FUNCTION current_versions() RETURNS TABLE (kind text, version int)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, legal, pg_temp AS $$
    SELECT 'terms'::text, 1 UNION ALL SELECT 'privacy'::text, 1
$$;
REVOKE EXECUTE ON FUNCTION current_versions() FROM PUBLIC;

CREATE FUNCTION record_consent(p_user uuid, p_kinds text[]) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, legal, pg_temp AS $$
BEGIN
    IF p_user IS NULL OR p_kinds IS NULL OR cardinality(p_kinds) = 0 THEN
        RAISE EXCEPTION 'record_consent: ungueltig';
    END IF;
    INSERT INTO legal.consents (user_id, kind, version)
    SELECT p_user, k, 1 FROM (SELECT DISTINCT unnest(p_kinds) AS k) x;
END
$$;
REVOKE EXECUTE ON FUNCTION record_consent(uuid, text[]) FROM PUBLIC;
