-- Blockierungen und Port is_blocked
CREATE TABLE blocks (
    blocker_id uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,
    blocked_id uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (blocker_id, blocked_id),
    CHECK (blocker_id <> blocked_id)
);
CREATE INDEX blocks_blocked_id_idx ON blocks (blocked_id);
GRANT SELECT, INSERT, DELETE ON blocks TO security;

-- Wahr, wenn a b oder b a blockiert hat.
CREATE FUNCTION is_blocked(a uuid, b uuid) RETURNS boolean
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, security, pg_temp
AS $$ SELECT EXISTS (SELECT 1 FROM security.blocks
                     WHERE (blocker_id = a AND blocked_id = b) OR (blocker_id = b AND blocked_id = a)) $$;
REVOKE EXECUTE ON FUNCTION is_blocked(uuid, uuid) FROM PUBLIC;
