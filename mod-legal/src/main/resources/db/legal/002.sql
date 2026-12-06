-- erlaubt die Arten art9_orientation, art9_religion, art9_health (ausdrückliche Einwilligung, Art. 9 DSGVO)
ALTER TABLE documents DROP CONSTRAINT documents_kind_check;
ALTER TABLE documents ADD CONSTRAINT documents_kind_check CHECK (kind IN
    ('terms', 'privacy', 'imprint', 'art9_orientation', 'art9_religion', 'art9_health'));
ALTER TABLE consents DROP CONSTRAINT consents_kind_check;
ALTER TABLE consents ADD CONSTRAINT consents_kind_check CHECK (kind IN
    ('terms', 'privacy', 'imprint', 'art9_orientation', 'art9_religion', 'art9_health'));

-- Port für profile: Einwilligung des eigenen Users (kernel.current_user_id(), also der User der tx) nur für Art.-9-Arten.
-- Anders als record_consent kann der Aufrufer keinen fremden User und keine Art außer art9_* angeben.
CREATE FUNCTION record_own_consent(p_kinds text[]) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, legal, pg_temp AS $$
DECLARE
    v_user uuid := kernel.current_user_id();
    k      text;
BEGIN
    IF v_user IS NULL THEN
        RAISE EXCEPTION 'legal.record_own_consent: kein User in der tx';
    END IF;
    IF p_kinds IS NULL OR cardinality(p_kinds) = 0 THEN
        RAISE EXCEPTION 'legal.record_own_consent: keine kinds';
    END IF;
    FOREACH k IN ARRAY p_kinds LOOP
        IF k IS NULL OR k NOT LIKE 'art9\_%' THEN
            RAISE EXCEPTION 'legal.record_own_consent: nur art9_*-Arten, nicht %', k;
        END IF;
    END LOOP;
    PERFORM legal.record_consent(v_user, p_kinds);
END
$$;
REVOKE EXECUTE ON FUNCTION record_own_consent(text[]) FROM PUBLIC;
