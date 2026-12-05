-- Admin-Rolle: UPDATE (role) für das Modul, Wechsel von und zu owner verboten
GRANT UPDATE (role) ON users TO auth;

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
