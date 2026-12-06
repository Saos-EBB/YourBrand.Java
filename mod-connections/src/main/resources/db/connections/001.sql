-- legt connections.connections (Paar mit a_id < b_id) und die Ports request, is_accepted und remove an
CREATE TABLE connections (
    a_id         uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,
    b_id         uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,
    requested_by uuid NOT NULL,
    status       text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'accepted')),
    created_at   timestamptz NOT NULL DEFAULT now(),
    accepted_at  timestamptz,
    PRIMARY KEY (a_id, b_id),
    CHECK (a_id < b_id),
    CHECK (requested_by IN (a_id, b_id)),
    CHECK ((status = 'accepted') = (accepted_at IS NOT NULL))
);
CREATE INDEX connections_b_id_idx ON connections (b_id);
CREATE INDEX connections_requested_by_idx ON connections (requested_by) WHERE status = 'pending';

-- Schreiben nur über die Ports (DEFINER). Die Rolle connections darf lesen und löschen, und zwar nur Zeilen des
-- Users der laufenden tx (RLS). Der Eigentümer (die Ports) ist von RLS ausgenommen.
GRANT SELECT, DELETE ON connections TO connections;
ALTER TABLE connections ENABLE ROW LEVEL SECURITY;
CREATE POLICY connections_select_own ON connections FOR SELECT TO connections
    USING (a_id = kernel.current_user_id() OR b_id = kernel.current_user_id());
CREATE POLICY connections_delete_own ON connections FOR DELETE TO connections
    USING (a_id = kernel.current_user_id() OR b_id = kernel.current_user_id());

-- Port request: p_from muss der User der tx sein (sonst könnte ein Modul mit Injection im Namen anderer anfragen).
-- Ergebnis 'pending', 'accepted' oder 'blocked'. Ein Lock pro Paar serialisiert gegenseitige Likes: genau eine Zeile.
-- SQLSTATE: YB020 = from ist nicht der Aufrufer, YB021 = ungültiges Paar, YB022 = Ziel unbekannt oder gelöscht,
-- YB023 = zu viele offene Anfragen.
CREATE FUNCTION request(p_from uuid, p_to uuid) RETURNS text
    LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, connections, pg_temp
AS $$
DECLARE
    v_a      uuid;
    v_b      uuid;
    v_row    connections.connections%ROWTYPE;
    v_open   integer;
BEGIN
    IF p_from IS NULL OR p_from IS DISTINCT FROM kernel.current_user_id() THEN
        RAISE EXCEPTION 'connections: from ist nicht der Aufrufer' USING ERRCODE = 'YB020';
    END IF;
    IF p_to IS NULL OR p_to = p_from THEN
        RAISE EXCEPTION 'connections: ungueltiges Paar' USING ERRCODE = 'YB021';
    END IF;
    v_a := least(p_from, p_to);
    v_b := greatest(p_from, p_to);
    PERFORM pg_advisory_xact_lock(hashtextextended('connections.pair:' || v_a::text || ':' || v_b::text, 0));

    IF NOT EXISTS (SELECT 1 FROM auth.users WHERE id = p_to AND deleted_at IS NULL) THEN
        RAISE EXCEPTION 'connections: Ziel unbekannt' USING ERRCODE = 'YB022';
    END IF;

    IF to_regprocedure('security.is_blocked(uuid,uuid)') IS NOT NULL AND security.is_blocked(p_from, p_to) THEN
        DELETE FROM connections.connections WHERE a_id = v_a AND b_id = v_b;
        RETURN 'blocked';
    END IF;

    SELECT * INTO v_row FROM connections.connections WHERE a_id = v_a AND b_id = v_b FOR UPDATE;
    IF NOT FOUND THEN
        SELECT count(*) INTO v_open FROM connections.connections WHERE requested_by = p_from AND status = 'pending';
        IF v_open >= 200 THEN
            RAISE EXCEPTION 'connections: zu viele offene Anfragen' USING ERRCODE = 'YB023';
        END IF;
        BEGIN
            INSERT INTO connections.connections (a_id, b_id, requested_by, status) VALUES (v_a, v_b, p_from, 'pending');
        EXCEPTION WHEN foreign_key_violation THEN
            RAISE EXCEPTION 'connections: Ziel unbekannt' USING ERRCODE = 'YB022';
        END;
        RETURN 'pending';
    END IF;
    IF v_row.status = 'accepted' THEN
        RETURN 'accepted';
    END IF;
    IF v_row.requested_by = p_from THEN
        RETURN 'pending';
    END IF;
    UPDATE connections.connections SET status = 'accepted', accepted_at = now() WHERE a_id = v_a AND b_id = v_b;
    RETURN 'accepted';
END
$$;
REVOKE EXECUTE ON FUNCTION request(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION request(uuid, uuid) TO connections;

-- Port is_accepted: für chat. Reihenfolge egal, NULL oder gleiche User ergeben false.
CREATE FUNCTION is_accepted(p_a uuid, p_b uuid) RETURNS boolean
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, connections, pg_temp
AS $$
    SELECT coalesce(p_a IS DISTINCT FROM p_b AND EXISTS (
        SELECT 1 FROM connections.connections
        WHERE a_id = least(p_a, p_b) AND b_id = greatest(p_a, p_b) AND status = 'accepted'), false)
$$;
REVOKE EXECUTE ON FUNCTION is_accepted(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION is_accepted(uuid, uuid) TO connections;

-- Port remove: löst das Paar (jeder Status). Der User der tx muss einer der beiden sein. true, wenn eine Zeile weg ist.
CREATE FUNCTION remove(p_a uuid, p_b uuid) RETURNS boolean
    LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, connections, pg_temp
AS $$
DECLARE
    v_n integer;
BEGIN
    IF p_a IS NULL OR p_b IS NULL OR kernel.current_user_id() IS NULL
       OR kernel.current_user_id() NOT IN (p_a, p_b) THEN
        RAISE EXCEPTION 'connections: Aufrufer gehoert nicht zum Paar' USING ERRCODE = 'YB020';
    END IF;
    IF p_a = p_b THEN
        RETURN false;
    END IF;
    DELETE FROM connections.connections WHERE a_id = least(p_a, p_b) AND b_id = greatest(p_a, p_b);
    GET DIAGNOSTICS v_n = ROW_COUNT;
    RETURN v_n > 0;
END
$$;
REVOKE EXECUTE ON FUNCTION remove(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION remove(uuid, uuid) TO connections;
