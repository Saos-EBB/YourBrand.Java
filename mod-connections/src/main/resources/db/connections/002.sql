-- Abkühlzeit gegen Anfrage-Spam (cooldowns) und request mit Lock pro User fürs Limit und Abkühlzeit (YB024)
CREATE TABLE cooldowns (
    from_id uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,
    to_id   uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,
    until   timestamptz NOT NULL,
    PRIMARY KEY (from_id, to_id)
);
CREATE INDEX cooldowns_to_id_idx ON cooldowns (to_id);

-- Die Routen decline und withdraw schreiben die Abkühlzeit selbst, aber nur für Paare mit dem User der tx.
GRANT SELECT, INSERT, UPDATE, DELETE ON cooldowns TO connections;
ALTER TABLE cooldowns ENABLE ROW LEVEL SECURITY;
CREATE POLICY cooldowns_own ON cooldowns FOR ALL TO connections
    USING (from_id = kernel.current_user_id() OR to_id = kernel.current_user_id())
    WITH CHECK (from_id = kernel.current_user_id() OR to_id = kernel.current_user_id());

-- request wie in 001.sql, dazu: ein Lock pro Anfragendem (nach dem Lock des Paares), unter dem die 200 offenen
-- Anfragen gezählt werden, und die Abkühlzeit (YB024) für neue Anfragen. Eine Gegenanfrage auf eine offene Anfrage
-- der anderen Seite ist davon nicht betroffen.
CREATE OR REPLACE FUNCTION request(p_from uuid, p_to uuid) RETURNS text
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
    PERFORM pg_advisory_xact_lock(hashtextextended('connections.user:' || p_from::text, 0));

    IF NOT EXISTS (SELECT 1 FROM auth.users WHERE id = p_to AND deleted_at IS NULL) THEN
        RAISE EXCEPTION 'connections: Ziel unbekannt' USING ERRCODE = 'YB022';
    END IF;

    IF to_regprocedure('security.is_blocked(uuid,uuid)') IS NOT NULL AND security.is_blocked(p_from, p_to) THEN
        DELETE FROM connections.connections WHERE a_id = v_a AND b_id = v_b;
        RETURN 'blocked';
    END IF;

    SELECT * INTO v_row FROM connections.connections WHERE a_id = v_a AND b_id = v_b;
    IF NOT FOUND THEN
        DELETE FROM connections.cooldowns WHERE from_id = p_from AND to_id = p_to AND until <= now();
        IF EXISTS (SELECT 1 FROM connections.cooldowns WHERE from_id = p_from AND to_id = p_to) THEN
            RAISE EXCEPTION 'connections: Abkuehlzeit' USING ERRCODE = 'YB024';
        END IF;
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
