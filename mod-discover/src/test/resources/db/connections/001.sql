-- Test-Attrappe connections: Tabellen links (a_id, b_id, requested_by, status) und forced (from_id, sqlstate); Ports request, related_ids
CREATE TABLE links (
    a_id         uuid NOT NULL,
    b_id         uuid NOT NULL,
    requested_by uuid NOT NULL,
    status       text NOT NULL DEFAULT 'pending',
    PRIMARY KEY (a_id, b_id)
);

-- Eine Zeile hier lässt request des Users mit diesem SQLSTATE scheitern (z. B. YB023, YB024).
CREATE TABLE forced (
    from_id  uuid PRIMARY KEY,
    sqlstate text NOT NULL
);

-- Wie das echte request: from muss der User der tx sein (YB020), Ziel unbekannt YB022, blockiert 'blocked',
-- sonst pending oder bei Gegenanfrage accepted.
CREATE FUNCTION request(p_from uuid, p_to uuid) RETURNS text
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, connections, pg_temp
AS $$
DECLARE
    v_row  connections.links%ROWTYPE;
    v_code text;
BEGIN
    IF p_from IS NULL OR p_from IS DISTINCT FROM kernel.current_user_id() THEN
        RAISE EXCEPTION 'connections: from ist nicht der Aufrufer' USING ERRCODE = 'YB020';
    END IF;
    IF p_to IS NULL OR p_to = p_from THEN
        RAISE EXCEPTION 'connections: ungueltiges Paar' USING ERRCODE = 'YB021';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM auth.users WHERE id = p_to AND deleted_at IS NULL) THEN
        RAISE EXCEPTION 'connections: Ziel unbekannt' USING ERRCODE = 'YB022';
    END IF;
    SELECT f.sqlstate INTO v_code FROM connections.forced f WHERE f.from_id = p_from;
    IF v_code IS NOT NULL THEN
        RAISE EXCEPTION 'connections: erzwungen' USING ERRCODE = v_code;
    END IF;
    IF to_regprocedure('security.is_blocked(uuid,uuid)') IS NOT NULL AND security.is_blocked(p_from, p_to) THEN
        RETURN 'blocked';
    END IF;
    SELECT * INTO v_row FROM connections.links WHERE a_id = least(p_from, p_to) AND b_id = greatest(p_from, p_to);
    IF NOT FOUND THEN
        INSERT INTO connections.links (a_id, b_id, requested_by) VALUES (least(p_from, p_to), greatest(p_from, p_to), p_from);
        RETURN 'pending';
    END IF;
    IF v_row.status = 'accepted' THEN
        RETURN 'accepted';
    END IF;
    IF v_row.requested_by = p_from THEN
        RETURN 'pending';
    END IF;
    UPDATE connections.links SET status = 'accepted' WHERE a_id = v_row.a_id AND b_id = v_row.b_id;
    RETURN 'accepted';
END
$$;
REVOKE EXECUTE ON FUNCTION request(uuid, uuid) FROM PUBLIC;

-- Wie das echte related_ids: nur für den User der tx, angenommen oder eigene offene Anfrage.
CREATE FUNCTION related_ids(p_user uuid) RETURNS SETOF uuid
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, connections, pg_temp
AS $$
    SELECT CASE WHEN a_id = p_user THEN b_id ELSE a_id END
    FROM connections.links
    WHERE p_user IS NOT NULL AND p_user = kernel.current_user_id() AND (a_id = p_user OR b_id = p_user)
      AND (status = 'accepted' OR requested_by = p_user)
$$;
REVOKE EXECUTE ON FUNCTION related_ids(uuid) FROM PUBLIC;

-- Wie das echte is_accepted: Reihenfolge egal, nur Status accepted.
CREATE FUNCTION is_accepted(p_a uuid, p_b uuid) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, connections, pg_temp
AS $$
    SELECT coalesce(p_a IS DISTINCT FROM p_b AND EXISTS (
        SELECT 1 FROM connections.links
        WHERE a_id = least(p_a, p_b) AND b_id = greatest(p_a, p_b) AND status = 'accepted'), false)
$$;
REVOKE EXECUTE ON FUNCTION is_accepted(uuid, uuid) FROM PUBLIC;
