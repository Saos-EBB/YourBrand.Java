-- Login: Geräte-Token, start_session und DB-Ports (set_ban, revoke_sessions, role_of)
ALTER TABLE tokens ADD COLUMN device_id uuid REFERENCES devices (id) ON DELETE CASCADE;
ALTER TABLE tokens ADD CONSTRAINT tokens_device_required CHECK (purpose <> 'device' OR device_id IS NOT NULL);
CREATE INDEX tokens_device_id_idx ON tokens (device_id);

-- Least Privilege enger ziehen (001 vergab breit): UPDATE nur auf die Spalten, die das Modul ändert.
REVOKE UPDATE ON credentials, devices, sessions, tokens FROM auth;
GRANT UPDATE (secret, last_used_at) ON credentials TO auth;
GRANT UPDATE (confirmed_at, last_seen_at) ON devices TO auth;
GRANT UPDATE (last_seen_at, expires_at) ON sessions TO auth;
GRANT UPDATE (used_at) ON tokens TO auth;

-- Legt eine Session an. Danach darf der User auf höchstens 2 verschiedenen Geräten aktive Sessions haben: Sonst
-- fliegt das Gerät mit dem ältesten last_seen_at raus (nie das aktuelle). Rückgabe: Id des abgemeldeten Geräts oder NULL.
-- Läuft mit den Rechten des Aufrufers (INVOKER), serialisiert pro User über die Zeile in users.
CREATE FUNCTION start_session(p_user uuid, p_device uuid, p_token_hash bytea, p_ttl interval) RETURNS uuid
    LANGUAGE plpgsql SET search_path = pg_catalog, auth, pg_temp
AS $$
DECLARE
    v_removed  uuid;
    v_verified timestamptz;
    v_banned   timestamptz;
    v_deleted  timestamptz;
BEGIN
    -- Zeile sperren und den Zustand in der gesperrten tx neu prüfen: Zwischen Passwortprüfung und hier kann eine
    -- Sperre oder das Löschen dazwischengekommen sein. SQLSTATE YB001 gesperrt, YB002 nicht bestätigt, YB003 unbekannt.
    SELECT verified_at, banned_until, deleted_at INTO v_verified, v_banned, v_deleted
    FROM auth.users WHERE id = p_user FOR UPDATE;
    IF NOT FOUND OR v_deleted IS NOT NULL THEN
        RAISE EXCEPTION 'auth.start_session: unknown user' USING ERRCODE = 'YB003';
    END IF;
    IF v_banned IS NOT NULL AND v_banned > now() THEN
        RAISE EXCEPTION 'auth.start_session: user is banned' USING ERRCODE = 'YB001';
    END IF;
    IF v_verified IS NULL THEN
        RAISE EXCEPTION 'auth.start_session: user is not verified' USING ERRCODE = 'YB002';
    END IF;
    PERFORM 1 FROM auth.devices WHERE id = p_device AND user_id = p_user AND confirmed_at IS NOT NULL;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'auth.start_session: device is not confirmed or belongs to another user';
    END IF;
    DELETE FROM auth.sessions WHERE user_id = p_user AND expires_at <= now();
    -- Ein Gerät hat höchstens eine Session.
    DELETE FROM auth.sessions WHERE device_id = p_device;
    INSERT INTO auth.sessions (token_hash, user_id, device_id, expires_at)
    VALUES (p_token_hash, p_user, p_device, now() + p_ttl);
    IF (SELECT count(DISTINCT device_id) FROM auth.sessions WHERE user_id = p_user) > 2 THEN
        SELECT s.device_id INTO v_removed
        FROM auth.sessions s
        WHERE s.user_id = p_user AND s.device_id <> p_device
        GROUP BY s.device_id
        ORDER BY max(s.last_seen_at), s.device_id
        LIMIT 1;
        DELETE FROM auth.sessions WHERE user_id = p_user AND device_id = v_removed;
    END IF;
    RETURN v_removed;
END
$$;
REVOKE EXECUTE ON FUNCTION start_session(uuid, uuid, bytea, interval) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION start_session(uuid, uuid, bytea, interval) TO auth;

-- Ports für das spätere Modul security (Vergabe macht der Kernel nach den Migrationen).
CREATE FUNCTION set_ban(p_user uuid, p_until timestamptz) RETURNS void
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, auth, pg_temp
AS $$
BEGIN
    UPDATE auth.users SET banned_until = p_until WHERE id = p_user AND deleted_at IS NULL;
    IF p_until IS NOT NULL AND p_until > now() THEN
        DELETE FROM auth.sessions WHERE user_id = p_user;
    END IF;
END
$$;
REVOKE EXECUTE ON FUNCTION set_ban(uuid, timestamptz) FROM PUBLIC;

CREATE FUNCTION revoke_sessions(p_user uuid) RETURNS void
    LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, auth, pg_temp
AS $$ DELETE FROM auth.sessions WHERE user_id = p_user $$;
REVOKE EXECUTE ON FUNCTION revoke_sessions(uuid) FROM PUBLIC;

CREATE FUNCTION role_of(p_user uuid) RETURNS text
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, auth, pg_temp
AS $$ SELECT role FROM auth.users WHERE id = p_user AND deleted_at IS NULL $$;
REVOKE EXECUTE ON FUNCTION role_of(uuid) FROM PUBLIC;
