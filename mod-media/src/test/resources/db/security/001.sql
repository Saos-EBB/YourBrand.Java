-- Test-Attrappe des Moduls security: Tabelle cases und der Port create_case (gleiche Signatur wie im echten Modul)
CREATE TABLE cases (
    id          uuid PRIMARY KEY DEFAULT uuidv7(),
    kind        text NOT NULL,
    category    text,
    module      text NOT NULL,
    source      text NOT NULL,
    ref_id      uuid,
    subject_id  uuid,
    reporter_id uuid,
    details     jsonb NOT NULL
);

CREATE FUNCTION create_case(p_kind text, p_category text, p_module text, p_ref_id uuid, p_subject_id uuid,
                            p_reporter_id uuid, p_details jsonb) RETURNS uuid
    LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, security, pg_temp
AS $$
DECLARE
    v_id uuid;
BEGIN
    IF p_kind NOT IN ('media_review', 'filter_hit') OR p_reporter_id IS NOT NULL THEN
        RAISE EXCEPTION 'create_case: nicht erlaubt';
    END IF;
    INSERT INTO security.cases (kind, category, module, source, ref_id, subject_id, reporter_id, details)
    VALUES (p_kind, p_category, p_module, session_user, p_ref_id, p_subject_id, p_reporter_id,
            coalesce(p_details, '{}'::jsonb))
    RETURNING id INTO v_id;
    RETURN v_id;
END
$$;
REVOKE EXECUTE ON FUNCTION create_case(text, text, text, uuid, uuid, uuid, jsonb) FROM PUBLIC;
