-- Admin-Rolle: UPDATE (role) für das Modul, Wechsel von und zu owner verboten
GRANT UPDATE (role) ON users TO auth;

-- Löschanfrage gestellt (GdprService.requestDelete): Login, Reset und Session gelten ab da wie bei einem gelöschten Konto,
-- bis der Job kernel.gdpr_delete den Grabstein setzt.
ALTER TABLE users ADD COLUMN delete_requested_at timestamptz;
GRANT UPDATE (delete_requested_at) ON users TO auth;

-- Owner entsteht nur per INSERT beim Setup (Setup-Token). Jedes UPDATE, das role auf oder von owner ändert, scheitert,
-- auch direkt per SQL mit der Modul-Rolle. Ausgenommen sind Superuser (Betrieb, Wiederherstellung).
CREATE FUNCTION forbid_owner_role_change() RETURNS trigger
    LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF NEW.role IS DISTINCT FROM OLD.role AND (NEW.role = 'owner' OR OLD.role = 'owner')
       AND NOT (SELECT rolsuper FROM pg_catalog.pg_roles WHERE rolname = current_user) THEN
        RAISE EXCEPTION 'auth.users.role: owner cannot be granted or revoked by UPDATE' USING ERRCODE = '42501';
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER users_forbid_owner_role_change BEFORE UPDATE OF role ON users
    FOR EACH ROW EXECUTE FUNCTION forbid_owner_role_change();

-- Per INSERT entsteht nur user oder (mit Setup-Token, der partielle Unique-Index users_one_owner erlaubt höchstens einen
-- lebenden) owner. admin gibt es nur per UPDATE durch den Owner. Wie der UPDATE-Trigger: Schutz gegen Fehler im Code,
-- keine Grenze gegen eine übernommene Modul-Rolle (die könnte den Trigger nicht entfernen, aber andere Wege suchen).
CREATE FUNCTION forbid_admin_insert() RETURNS trigger
    LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF NEW.role = 'admin' AND NOT (SELECT rolsuper FROM pg_catalog.pg_roles WHERE rolname = current_user) THEN
        RAISE EXCEPTION 'auth.users.role: admin cannot be set by INSERT' USING ERRCODE = '42501';
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER users_forbid_admin_insert BEFORE INSERT ON users
    FOR EACH ROW EXECUTE FUNCTION forbid_admin_insert();

-- start_session kennt die Löschanfrage: Ein Login, der zwischen Passwortprüfung und Session-Anlage mit der Löschanfrage
-- zusammentrifft, bekommt keine Session mehr (Zeilensperre auf users serialisiert beides).
CREATE OR REPLACE FUNCTION start_session(p_user uuid, p_device uuid, p_token_hash bytea, p_ttl interval) RETURNS uuid
    LANGUAGE plpgsql SET search_path = pg_catalog, auth, pg_temp
AS $$
DECLARE
    v_removed  uuid;
    v_verified timestamptz;
    v_banned   timestamptz;
    v_deleted  timestamptz;
    v_delreq   timestamptz;
BEGIN
    -- Zeile sperren und den Zustand in der gesperrten tx neu prüfen: Zwischen Passwortprüfung und hier kann eine
    -- Sperre oder das Löschen dazwischengekommen sein. SQLSTATE YB001 gesperrt, YB002 nicht bestätigt, YB003 unbekannt.
    SELECT verified_at, banned_until, deleted_at, delete_requested_at INTO v_verified, v_banned, v_deleted, v_delreq
    FROM auth.users WHERE id = p_user FOR UPDATE;
    IF NOT FOUND OR v_deleted IS NOT NULL OR v_delreq IS NOT NULL THEN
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
