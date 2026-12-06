-- Test-Attrappe des Moduls auth (mod-security darf mod-auth nicht kennen): Nutzer, Sessions und die drei Ports
CREATE TABLE users (
    id           uuid PRIMARY KEY,
    handle       text NOT NULL,
    role         text NOT NULL DEFAULT 'user',
    banned_until timestamptz,
    deleted_at   timestamptz
);
CREATE TABLE sessions (
    token_hash bytea PRIMARY KEY,
    user_id    uuid NOT NULL REFERENCES users (id) ON DELETE CASCADE
);
GRANT SELECT ON users TO auth;

CREATE FUNCTION role_of(p_user uuid) RETURNS text
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, auth, pg_temp
AS $$ SELECT role FROM auth.users WHERE id = p_user AND deleted_at IS NULL $$;
REVOKE EXECUTE ON FUNCTION role_of(uuid) FROM PUBLIC;

CREATE FUNCTION set_ban(p_user uuid, p_until timestamptz) RETURNS void
    LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, auth, pg_temp
AS $$
    UPDATE auth.users SET banned_until = p_until WHERE id = p_user;
    DELETE FROM auth.sessions WHERE user_id = p_user AND p_until IS NOT NULL AND p_until > now()
$$;
REVOKE EXECUTE ON FUNCTION set_ban(uuid, timestamptz) FROM PUBLIC;

CREATE FUNCTION revoke_sessions(p_user uuid) RETURNS void
    LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, auth, pg_temp
AS $$ DELETE FROM auth.sessions WHERE user_id = p_user $$;
REVOKE EXECUTE ON FUNCTION revoke_sessions(uuid) FROM PUBLIC;
