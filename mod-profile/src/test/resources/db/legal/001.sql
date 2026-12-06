-- Test-Attrappe des Moduls legal: documents (Test legt Arten per SQL an) und record_consent wie das Original
CREATE TABLE documents (kind text PRIMARY KEY);
CREATE TABLE consents (
    id       uuid PRIMARY KEY DEFAULT uuidv7(),
    user_id  uuid NOT NULL,
    kind     text NOT NULL,
    given_at timestamptz NOT NULL DEFAULT now()
);
GRANT SELECT ON documents, consents TO legal;

CREATE FUNCTION record_consent(p_user uuid, p_kinds text[]) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, legal, pg_temp AS $$
DECLARE
    k text;
BEGIN
    IF p_user IS NULL OR p_kinds IS NULL OR cardinality(p_kinds) = 0 THEN
        RAISE EXCEPTION 'legal.record_consent: ungueltig';
    END IF;
    FOREACH k IN ARRAY p_kinds LOOP
        IF NOT EXISTS (SELECT 1 FROM legal.documents d WHERE d.kind = k) THEN
            RAISE EXCEPTION 'legal.record_consent: kein Dokument fuer kind %', k;
        END IF;
    END LOOP;
    INSERT INTO legal.consents (user_id, kind) SELECT p_user, unnest(p_kinds);
END
$$;
REVOKE EXECUTE ON FUNCTION record_consent(uuid, text[]) FROM PUBLIC;
