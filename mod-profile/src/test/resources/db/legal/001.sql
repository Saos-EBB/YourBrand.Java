-- Test-Attrappe des Moduls legal: documents (Test legt Arten per SQL an) und record_own_consent wie das Original
CREATE TABLE documents (kind text PRIMARY KEY);
CREATE TABLE consents (
    id       uuid PRIMARY KEY DEFAULT uuidv7(),
    user_id  uuid NOT NULL,
    kind     text NOT NULL,
    given_at timestamptz NOT NULL DEFAULT now()
);
GRANT SELECT ON documents, consents TO legal;

-- User aus kernel.current_user_id(), nur art9_*, das Dokument muss existieren.
CREATE FUNCTION record_own_consent(p_kinds text[]) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, legal, pg_temp AS $$
DECLARE
    v_user uuid := kernel.current_user_id();
    k      text;
BEGIN
    IF v_user IS NULL OR p_kinds IS NULL OR cardinality(p_kinds) = 0 THEN
        RAISE EXCEPTION 'legal.record_own_consent: ungueltig';
    END IF;
    FOREACH k IN ARRAY p_kinds LOOP
        IF k IS NULL OR k NOT LIKE 'art9\_%' THEN
            RAISE EXCEPTION 'legal.record_own_consent: nur art9_*';
        END IF;
        IF NOT EXISTS (SELECT 1 FROM legal.documents d WHERE d.kind = k) THEN
            RAISE EXCEPTION 'legal.record_own_consent: kein Dokument fuer kind %', k;
        END IF;
    END LOOP;
    INSERT INTO legal.consents (user_id, kind) SELECT v_user, unnest(p_kinds);
END
$$;
REVOKE EXECUTE ON FUNCTION record_own_consent(text[]) FROM PUBLIC;
