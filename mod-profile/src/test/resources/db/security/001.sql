-- Test-Attrappe des Moduls security: blocks und der Port is_blocked (wahr, wenn einer den anderen blockiert hat)
CREATE TABLE blocks (
    blocker_id uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,
    blocked_id uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,
    PRIMARY KEY (blocker_id, blocked_id)
);
GRANT SELECT, INSERT, DELETE ON blocks TO security;

CREATE FUNCTION is_blocked(p_a uuid, p_b uuid)
RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, security, pg_temp
AS $$
    SELECT EXISTS (SELECT 1 FROM security.blocks
                   WHERE (blocker_id = p_a AND blocked_id = p_b) OR (blocker_id = p_b AND blocked_id = p_a))
$$;
REVOKE EXECUTE ON FUNCTION is_blocked(uuid, uuid) FROM PUBLIC;
