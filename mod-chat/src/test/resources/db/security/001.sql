-- Test-Attrappe von security. Testtabellen: blocks(blocker_id, blocked_id), cases(id, kind, category, module, source, ref_id, subject_id, reporter_id, details); Ports is_blocked, create_case
CREATE TABLE blocks (
    blocker_id uuid NOT NULL,
    blocked_id uuid NOT NULL,
    PRIMARY KEY (blocker_id, blocked_id)
);

CREATE FUNCTION is_blocked(a uuid, b uuid) RETURNS boolean
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, security, pg_temp
AS $$ SELECT EXISTS (SELECT 1 FROM security.blocks
                     WHERE (blocker_id = a AND blocked_id = b) OR (blocker_id = b AND blocked_id = a)) $$;
REVOKE EXECUTE ON FUNCTION is_blocked(uuid, uuid) FROM PUBLIC;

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
