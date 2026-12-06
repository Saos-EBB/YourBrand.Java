-- Abkühlzeit gegen Anfrage-Spam (cooldowns) und request mit Lock pro User fürs Limit und Abkühlzeit (YB024)
CREATE TABLE cooldowns (
    from_id uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,
    to_id   uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,
    until   timestamptz NOT NULL,
    PRIMARY KEY (from_id, to_id)
);
CREATE INDEX cooldowns_to_id_idx ON cooldowns (to_id);

-- Die Rolle connections darf ihre eigenen Zeilen nur lesen (Export). Geschrieben wird nur in den DEFINER-Funktionen
-- decline, withdraw, forget und purge_cooldowns (intern, nicht in dbPorts, nur für connections ausführbar).
GRANT SELECT ON cooldowns TO connections;
ALTER TABLE cooldowns ENABLE ROW LEVEL SECURITY;
CREATE POLICY cooldowns_select_own ON cooldowns FOR SELECT TO connections
    USING (from_id = kernel.current_user_id() OR to_id = kernel.current_user_id());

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

-- Intern: Anfrage der Gegenseite ablehnen. Löscht nur eine offene Anfrage von p_requester an p_me und sperrt p_requester
-- 7 Tage für neue Anfragen an p_me. false, wenn es nichts zu löschen gab.
CREATE FUNCTION decline(p_me uuid, p_requester uuid) RETURNS boolean
    LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, connections, pg_temp
AS $$
DECLARE
    v_n integer;
BEGIN
    IF p_me IS NULL OR p_me IS DISTINCT FROM kernel.current_user_id() THEN
        RAISE EXCEPTION 'connections: me ist nicht der Aufrufer' USING ERRCODE = 'YB020';
    END IF;
    IF p_requester IS NULL OR p_requester = p_me THEN
        RAISE EXCEPTION 'connections: ungueltiges Paar' USING ERRCODE = 'YB021';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('connections.pair:' || least(p_me, p_requester)::text || ':'
                                                   || greatest(p_me, p_requester)::text, 0));
    DELETE FROM connections.connections
        WHERE a_id = least(p_me, p_requester) AND b_id = greatest(p_me, p_requester)
          AND status = 'pending' AND requested_by = p_requester;
    GET DIAGNOSTICS v_n = ROW_COUNT;
    IF v_n = 0 THEN
        RETURN false;
    END IF;
    INSERT INTO connections.cooldowns (from_id, to_id, until) VALUES (p_requester, p_me, now() + interval '7 days')
        ON CONFLICT (from_id, to_id) DO UPDATE SET until = excluded.until;
    RETURN true;
END
$$;
REVOKE EXECUTE ON FUNCTION decline(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION decline(uuid, uuid) TO connections;

-- Intern: eigene offene Anfrage zurückziehen, 24 h Sperre für neue Anfragen an p_target.
CREATE FUNCTION withdraw(p_me uuid, p_target uuid) RETURNS boolean
    LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, connections, pg_temp
AS $$
DECLARE
    v_n integer;
BEGIN
    IF p_me IS NULL OR p_me IS DISTINCT FROM kernel.current_user_id() THEN
        RAISE EXCEPTION 'connections: me ist nicht der Aufrufer' USING ERRCODE = 'YB020';
    END IF;
    IF p_target IS NULL OR p_target = p_me THEN
        RAISE EXCEPTION 'connections: ungueltiges Paar' USING ERRCODE = 'YB021';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('connections.pair:' || least(p_me, p_target)::text || ':'
                                                   || greatest(p_me, p_target)::text, 0));
    DELETE FROM connections.connections
        WHERE a_id = least(p_me, p_target) AND b_id = greatest(p_me, p_target)
          AND status = 'pending' AND requested_by = p_me;
    GET DIAGNOSTICS v_n = ROW_COUNT;
    IF v_n = 0 THEN
        RETURN false;
    END IF;
    INSERT INTO connections.cooldowns (from_id, to_id, until) VALUES (p_me, p_target, now() + interval '24 hours')
        ON CONFLICT (from_id, to_id) DO UPDATE SET until = excluded.until;
    RETURN true;
END
$$;
REVOKE EXECUTE ON FUNCTION withdraw(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION withdraw(uuid, uuid) TO connections;

-- Intern: DSGVO-Löschen der Abkühlzeiten eines Users (nur der User der tx, der Hook läuft mit ihm).
CREATE FUNCTION forget(p_user uuid) RETURNS void
    LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, connections, pg_temp
AS $$
BEGIN
    IF p_user IS NULL OR p_user IS DISTINCT FROM kernel.current_user_id() THEN
        RAISE EXCEPTION 'connections: user ist nicht der Aufrufer' USING ERRCODE = 'YB020';
    END IF;
    DELETE FROM connections.cooldowns WHERE from_id = p_user OR to_id = p_user;
END
$$;
REVOKE EXECUTE ON FUNCTION forget(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION forget(uuid) TO connections;

-- Intern: abgelaufene Abkühlzeiten aller User löschen (Job connections.purge_cooldowns, läuft ohne User).
CREATE FUNCTION purge_cooldowns() RETURNS integer
    LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, connections, pg_temp
AS $$
DECLARE
    v_n integer;
BEGIN
    DELETE FROM connections.cooldowns WHERE until < now();
    GET DIAGNOSTICS v_n = ROW_COUNT;
    RETURN v_n;
END
$$;
REVOKE EXECUTE ON FUNCTION purge_cooldowns() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION purge_cooldowns() TO connections;

-- Port remove nur für angenommene Verbindungen: offene Anfragen gehen über decline und withdraw (Abkühlzeit).
CREATE OR REPLACE FUNCTION remove(p_a uuid, p_b uuid) RETURNS boolean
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
    DELETE FROM connections.connections
        WHERE a_id = least(p_a, p_b) AND b_id = greatest(p_a, p_b) AND status = 'accepted';
    GET DIAGNOSTICS v_n = ROW_COUNT;
    RETURN v_n > 0;
END
$$;
