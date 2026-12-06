-- Test-Attrappe security: Tabelle security.blocks (blocker_id, blocked_id) und Port is_blocked(uuid, uuid), beide Richtungen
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
