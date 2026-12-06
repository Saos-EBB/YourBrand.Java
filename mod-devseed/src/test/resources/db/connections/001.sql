-- Test-Attrappe von connections. Testtabelle: links(from_id, to_id) (offene Anfrage, gegenseitig = angenommen); Port request
CREATE TABLE links (
    from_id uuid NOT NULL,
    to_id   uuid NOT NULL,
    PRIMARY KEY (from_id, to_id)
);

CREATE FUNCTION request(p_from uuid, p_to uuid) RETURNS text
    LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, connections, pg_temp
AS $$
BEGIN
    IF p_from IS DISTINCT FROM kernel.current_user_id() THEN
        RAISE EXCEPTION 'from muss der User der tx sein' USING ERRCODE = 'YB020';
    END IF;
    INSERT INTO connections.links (from_id, to_id) VALUES (p_from, p_to) ON CONFLICT DO NOTHING;
    IF EXISTS (SELECT 1 FROM connections.links WHERE from_id = p_to AND to_id = p_from) THEN
        RETURN 'accepted';
    END IF;
    RETURN 'pending';
END
$$;
REVOKE EXECUTE ON FUNCTION request(uuid, uuid) FROM PUBLIC;
