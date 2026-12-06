-- Test-Attrappe von connections. Testtabelle: accepted(a_id, b_id) (ein Eintrag = angenommene Verbindung, Reihenfolge egal); Port is_accepted
CREATE TABLE accepted (
    a_id uuid NOT NULL,
    b_id uuid NOT NULL,
    PRIMARY KEY (a_id, b_id)
);

CREATE FUNCTION is_accepted(p_a uuid, p_b uuid) RETURNS boolean
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, connections, pg_temp
AS $$
    SELECT coalesce(p_a IS DISTINCT FROM p_b AND EXISTS (
        SELECT 1 FROM connections.accepted
        WHERE (a_id = p_a AND b_id = p_b) OR (a_id = p_b AND b_id = p_a)), false)
$$;
REVOKE EXECUTE ON FUNCTION is_accepted(uuid, uuid) FROM PUBLIC;
