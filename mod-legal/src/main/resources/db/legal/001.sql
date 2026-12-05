-- Dokumente, Einwilligungen (nur anhängen) und zwei DB-Ports
CREATE TABLE documents (
    id           uuid PRIMARY KEY DEFAULT uuidv7(),
    kind         text NOT NULL CHECK (kind IN ('terms', 'privacy', 'imprint')),
    lang         text NOT NULL,
    version      int  NOT NULL CHECK (version >= 1),
    body         text NOT NULL,
    sha256       bytea NOT NULL,
    published_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (kind, lang, version)
);

CREATE TABLE consents (
    id       uuid PRIMARY KEY DEFAULT uuidv7(),
    user_id     uuid NOT NULL,
    document_id uuid NOT NULL REFERENCES documents (id),
    kind     text NOT NULL CHECK (kind IN ('terms', 'privacy', 'imprint')),
    version  int  NOT NULL,
    given_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX consents_user_id_idx ON consents (user_id);

-- Eine Zeile: Standardsprache des Mandanten (setzt der Import beim Start).
CREATE TABLE state (
    id           boolean PRIMARY KEY DEFAULT true CHECK (id),
    default_lang text NOT NULL
);

-- Einwilligungen sind Nachweis (Art. 7 Abs. 1 DSGVO): kein UPDATE, DELETE, TRUNCATE, auch nicht für den Eigentümer.
CREATE FUNCTION consents_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'legal.consents ist nur zum Anhängen' USING ERRCODE = 'integrity_constraint_violation';
END
$$;
CREATE TRIGGER consents_no_change BEFORE UPDATE OR DELETE ON consents
    FOR EACH ROW EXECUTE FUNCTION consents_append_only();
CREATE TRIGGER consents_no_truncate BEFORE TRUNCATE ON consents
    FOR EACH STATEMENT EXECUTE FUNCTION consents_append_only();

GRANT SELECT, INSERT ON documents TO legal;
-- Nur lesen (Export): Einwilligungen entstehen ausschließlich über record_consent.
GRANT SELECT ON consents TO legal;
GRANT SELECT, INSERT, UPDATE ON state TO legal;

CREATE FUNCTION current_versions() RETURNS TABLE (kind text, version int)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, legal, pg_temp AS $$
    SELECT d.kind, max(d.version)
    FROM legal.documents d JOIN legal.state s ON s.default_lang = d.lang
    GROUP BY d.kind
$$;
REVOKE EXECUTE ON FUNCTION current_versions() FROM PUBLIC;

CREATE FUNCTION record_consent(p_user uuid, p_kinds text[]) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, legal, pg_temp AS $$
DECLARE
    k text;
BEGIN
    IF p_user IS NULL THEN
        RAISE EXCEPTION 'legal.record_consent: user ist null';
    END IF;
    IF p_kinds IS NULL OR cardinality(p_kinds) = 0 THEN
        RAISE EXCEPTION 'legal.record_consent: keine kinds';
    END IF;
    -- Erst alles prüfen, dann schreiben: ein unbekannter kind schreibt nichts. Doppelte kinds zählen einmal.
    FOR k IN SELECT DISTINCT unnest(p_kinds) LOOP
        IF k IS NULL OR NOT EXISTS (SELECT 1 FROM legal.current_versions() c WHERE c.kind = k) THEN
            RAISE EXCEPTION 'legal.record_consent: kein Dokument für kind %', k;
        END IF;
    END LOOP;
    -- document_id ist der Beleg: genau das Dokument, dem zugestimmt wurde (neueste Version der Standardsprache).
    INSERT INTO legal.consents (user_id, document_id, kind, version)
    SELECT p_user, d.id, d.kind, d.version
    FROM legal.documents d JOIN legal.state s ON s.default_lang = d.lang
    WHERE d.kind = ANY (p_kinds)
      AND d.version = (SELECT max(m.version) FROM legal.documents m WHERE m.kind = d.kind AND m.lang = d.lang);
END
$$;
REVOKE EXECUTE ON FUNCTION record_consent(uuid, text[]) FROM PUBLIC;
