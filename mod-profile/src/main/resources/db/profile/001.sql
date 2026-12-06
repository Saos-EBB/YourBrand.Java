-- legt profiles, sensitive (RLS, Trigger), Interessen und die Ports card, nearby und interests_of an
CREATE TABLE profiles (
    user_id       uuid PRIMARY KEY REFERENCES auth.users (id) ON DELETE CASCADE,
    display_name  text NOT NULL CHECK (char_length(display_name) BETWEEN 1 AND 50),
    city          text CHECK (char_length(city) <= 100),
    bio           text CHECK (char_length(bio) <= 2000),
    about_me      text CHECK (char_length(about_me) <= 2000),
    music         text CHECK (char_length(music) <= 500),
    movies        text CHECK (char_length(movies) <= 500),
    quote         text CHECK (char_length(quote) <= 300),
    main_photo_id uuid REFERENCES media.files (id) ON DELETE SET NULL,
    is_published  boolean NOT NULL DEFAULT false,
    updated_at    timestamptz NOT NULL DEFAULT now()
);

-- Sensibel: genaues Geburtsdatum, genauer Standort (ungerundet), Art.-9-Angaben (AES-GCM, AAD
-- profile.sensitive.<feld>:<user_id>, Klartext höchstens 100 Zeichen). Nur die eigene Zeile ist sichtbar und
-- änderbar. FORCE gilt auch für den Eigentümer, darum bekommt yb_migrator (Eigentümer der Port-Funktionen) eine eigene,
-- nur lesende Policy. Die Rolle profile darf diese Zeilen nie löschen (Standort-Limit, siehe Trigger).
CREATE TABLE sensitive (
    user_id             uuid PRIMARY KEY REFERENCES profiles (user_id) ON DELETE CASCADE,
    birth_date          date CHECK (birth_date > DATE '1900-01-01'),
    lat                 double precision CHECK (lat BETWEEN -90 AND 90),
    lon                 double precision CHECK (lon BETWEEN -180 AND 180),
    location_changed_at timestamptz,
    orientation         bytea CHECK (octet_length(orientation) <= 512),
    religion            bytea CHECK (octet_length(religion) <= 512),
    health              bytea CHECK (octet_length(health) <= 512),
    CHECK ((lat IS NULL) = (lon IS NULL))
);

-- Position auf ein Raster gelegt, Mittelpunkt der Zelle: 0,05 Grad Breite (rund 5,5 km) und 0,05/cos(Breite) Grad Länge.
-- nearby rechnet nur mit diesen Mittelpunkten, beide Seiten gerastert: Wer seinen eigenen Standort verschiebt, kann einen
-- anderen Standort nicht feiner als eine Zelle bestimmen (Trilateration).
CREATE FUNCTION snap(p_lat double precision, p_lon double precision) RETURNS ext.earth
LANGUAGE sql IMMUTABLE STRICT SET search_path = pg_catalog, ext, pg_temp
AS $$
    SELECT ext.ll_to_earth(c.slat, (floor(p_lon / c.lstep) + 0.5) * c.lstep)
    FROM (SELECT s.slat, 0.05 / cos(radians(least(abs(s.slat), 89.9))) AS lstep
          FROM (SELECT (floor(p_lat / 0.05) + 0.5) * 0.05 AS slat) s) c
$$;
-- Der Index ruft snap mit den Rechten des schreibenden Users auf, also braucht die Rolle profile EXECUTE.
REVOKE EXECUTE ON FUNCTION snap(double precision, double precision) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION snap(double precision, double precision) TO profile;

CREATE INDEX sensitive_geo ON sensitive USING gist (profile.snap(lat, lon)) WHERE lat IS NOT NULL;

CREATE TABLE interests (
    id   smallint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    slug text NOT NULL UNIQUE CHECK (slug ~ '^[a-z_]{2,30}$')
);

CREATE TABLE user_interests (
    user_id     uuid NOT NULL REFERENCES profiles (user_id) ON DELETE CASCADE,
    interest_id smallint NOT NULL REFERENCES interests (id),
    PRIMARY KEY (user_id, interest_id)
);
CREATE INDEX user_interests_interest_idx ON user_interests (interest_id);

-- Namen stehen als Text-Key profile.interest.<slug> in texts/profile/<sprache>.properties.
INSERT INTO interests (slug) VALUES
    ('music'), ('movies'), ('series'), ('books'), ('travel'), ('hiking'), ('cycling'), ('running'), ('swimming'),
    ('fitness'), ('yoga'), ('football'), ('tennis'), ('climbing'), ('skiing'), ('dancing'), ('cooking'), ('baking'),
    ('wine'), ('coffee'), ('photography'), ('painting'), ('theatre'), ('concerts'), ('festivals'), ('gaming'),
    ('boardgames'), ('technology'), ('programming'), ('gardening'), ('animals'), ('dogs'), ('cats'), ('fashion'),
    ('nature'), ('camping'), ('volunteering'), ('languages'), ('meditation'), ('cars');

-- Veröffentlichen geht nur mit Geburtsdatum und mindestens 18 Jahren (zweite Absicherung neben der Java-Prüfung).
CREATE FUNCTION check_publishable() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, profile, pg_temp
AS $$
BEGIN
    IF NEW.is_published AND NOT EXISTS (
        SELECT 1 FROM profile.sensitive s
        WHERE s.user_id = NEW.user_id AND s.birth_date IS NOT NULL AND s.birth_date <= current_date - interval '18 years') THEN
        RAISE EXCEPTION 'profile: veröffentlichen braucht ein Geburtsdatum ab 18 Jahren' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER profiles_publishable BEFORE INSERT OR UPDATE OF is_published ON profiles
    FOR EACH ROW EXECUTE FUNCTION check_publishable();

-- Ist das Profil veröffentlicht, muss das Geburtsdatum gesetzt und mindestens 18 Jahre alt bleiben.
CREATE FUNCTION check_birth_date() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, profile, pg_temp
AS $$
BEGIN
    -- Bei INSERT zählt nur ein gesetztes Datum: ein INSERT ohne Datum kann in ON CONFLICT … DO UPDATE landen (dann
    -- greift der UPDATE-Zweig), und ein veröffentlichtes Profil hat immer schon eine Zeile.
    IF (TG_OP = 'INSERT' AND NEW.birth_date IS NOT NULL OR TG_OP = 'UPDATE' AND NEW.birth_date IS DISTINCT FROM OLD.birth_date)
       AND (NEW.birth_date IS NULL OR NEW.birth_date > current_date - interval '18 years')
       AND EXISTS (SELECT 1 FROM profile.profiles p WHERE p.user_id = NEW.user_id AND p.is_published) THEN
        RAISE EXCEPTION 'profile: ein veröffentlichtes Profil braucht ein Geburtsdatum ab 18 Jahren' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER sensitive_birth_date BEFORE INSERT OR UPDATE OF birth_date ON sensitive
    FOR EACH ROW EXECUTE FUNCTION check_birth_date();

-- Standort-Limit in der DB (nicht nur in Java): Eine Änderung auf einen Standort höchstens alle 10 Minuten, sonst
-- SQLSTATE YB030 (Java macht daraus 429). location_changed_at setzt nur der Trigger, nie der Aufrufer (die Rolle profile
-- hat auf die Spalte kein Recht). Löschen des Standorts ist erlaubt und lässt den Zeitstempel stehen, so wird das Limit
-- weder durch Leeren und Neusetzen noch durch die DSGVO-Löschung umgangen. Die Rolle profile darf die Zeile nicht löschen.
CREATE FUNCTION guard_location() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, profile, pg_temp
AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        NEW.location_changed_at := CASE WHEN NEW.lat IS NOT NULL THEN now() END;
    ELSIF NEW.lat IS DISTINCT FROM OLD.lat OR NEW.lon IS DISTINCT FROM OLD.lon THEN
        IF NEW.lat IS NULL THEN
            NEW.location_changed_at := OLD.location_changed_at;
        ELSE
            IF OLD.location_changed_at IS NOT NULL AND OLD.location_changed_at > now() - interval '10 minutes' THEN
                RAISE EXCEPTION 'profile: Standort höchstens alle 10 Minuten ändern' USING ERRCODE = 'YB030';
            END IF;
            NEW.location_changed_at := now();
        END IF;
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER sensitive_location BEFORE INSERT OR UPDATE ON sensitive
    FOR EACH ROW EXECUTE FUNCTION guard_location();

-- Rechte und Zeilenschutz. Kein DELETE auf profiles und sensitive (DSGVO-Löschung anonymisiert per UPDATE).
-- Spaltenrechte auf sensitive: location_changed_at und user_id (nach INSERT) sind für die Rolle nicht schreibbar.
GRANT SELECT, INSERT, UPDATE ON profiles TO profile;
GRANT SELECT ON sensitive TO profile;
GRANT INSERT (user_id, birth_date, lat, lon, orientation, religion, health) ON sensitive TO profile;
GRANT UPDATE (birth_date, lat, lon, orientation, religion, health) ON sensitive TO profile;
GRANT SELECT, INSERT, DELETE ON user_interests TO profile;
GRANT SELECT ON interests TO profile;

ALTER TABLE profiles ENABLE ROW LEVEL SECURITY;
ALTER TABLE profiles FORCE ROW LEVEL SECURITY;
CREATE POLICY profiles_select ON profiles FOR SELECT TO profile
    USING (user_id = kernel.current_user_id() OR is_published);
CREATE POLICY profiles_insert ON profiles FOR INSERT TO profile WITH CHECK (user_id = kernel.current_user_id());
CREATE POLICY profiles_update ON profiles FOR UPDATE TO profile
    USING (user_id = kernel.current_user_id()) WITH CHECK (user_id = kernel.current_user_id());
CREATE POLICY profiles_owner_read ON profiles FOR SELECT TO yb_migrator USING (true);

ALTER TABLE sensitive ENABLE ROW LEVEL SECURITY;
ALTER TABLE sensitive FORCE ROW LEVEL SECURITY;
CREATE POLICY sensitive_select ON sensitive FOR SELECT TO profile USING (user_id = kernel.current_user_id());
CREATE POLICY sensitive_insert ON sensitive FOR INSERT TO profile WITH CHECK (user_id = kernel.current_user_id());
CREATE POLICY sensitive_update ON sensitive FOR UPDATE TO profile
    USING (user_id = kernel.current_user_id()) WITH CHECK (user_id = kernel.current_user_id());
CREATE POLICY sensitive_owner_read ON sensitive FOR SELECT TO yb_migrator USING (true);

ALTER TABLE user_interests ENABLE ROW LEVEL SECURITY;
ALTER TABLE user_interests FORCE ROW LEVEL SECURITY;
CREATE POLICY user_interests_select ON user_interests FOR SELECT TO profile USING (user_id = kernel.current_user_id());
CREATE POLICY user_interests_insert ON user_interests FOR INSERT TO profile WITH CHECK (user_id = kernel.current_user_id());
CREATE POLICY user_interests_delete ON user_interests FOR DELETE TO profile USING (user_id = kernel.current_user_id());
CREATE POLICY user_interests_owner_read ON user_interests FOR SELECT TO yb_migrator USING (true);

-- Port card: schlanke Karte. Nur veröffentlichte Profile von Usern, die nicht gelöscht, nicht gesperrt sind und keine
-- Löschung beantragt haben, mit Alter ab 18. Nur die nötigen Spalten, nie Standort oder Art.-9-Angaben.
CREATE VIEW card WITH (security_barrier) AS
    SELECT p.user_id, p.display_name, p.city,
           extract(year FROM age(current_date, s.birth_date))::integer AS age,
           p.main_photo_id
    FROM profiles p
    JOIN auth.users u ON u.id = p.user_id AND u.deleted_at IS NULL AND u.delete_requested_at IS NULL
                     AND (u.banned_until IS NULL OR u.banned_until <= now())
    JOIN sensitive s ON s.user_id = p.user_id AND s.birth_date <= current_date - interval '18 years'
    WHERE p.is_published;

-- Port nearby: veröffentlichte Profile in der Nähe des Viewers. Liefert nie Koordinaten. Beide Positionen sind auf das
-- Raster von snap gelegt, die Entfernung steht in 5-km-Stufen (aufgerundet, mindestens 5). Der Radius filtert auf der
-- Stufe, nicht auf der genauen Entfernung. Der Viewer muss selbst veröffentlicht, volljährig, nicht gelöscht und nicht
-- gesperrt sein, sonst ist das Ergebnis leer. Radius 5 bis 500 (die kleinste Stufe ist 5).
CREATE FUNCTION nearby(p_viewer uuid, p_radius_km integer)
RETURNS TABLE (user_id uuid, distance_km integer, age integer, interests smallint[])
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, profile, ext, pg_temp
AS $$
DECLARE
    v_lat  double precision;
    v_lon  double precision;
    v_here ext.earth;
BEGIN
    IF p_viewer IS NULL OR p_radius_km IS NULL OR p_radius_km < 5 OR p_radius_km > 500 THEN
        RAISE EXCEPTION 'profile.nearby: Radius muss zwischen 5 und 500 km liegen' USING ERRCODE = 'invalid_parameter_value';
    END IF;
    SELECT v.lat, v.lon INTO v_lat, v_lon
    FROM profile.sensitive v
    JOIN profile.profiles vp ON vp.user_id = v.user_id AND vp.is_published
    JOIN auth.users vu ON vu.id = v.user_id AND vu.deleted_at IS NULL AND vu.delete_requested_at IS NULL
                      AND (vu.banned_until IS NULL OR vu.banned_until <= now())
    WHERE v.user_id = p_viewer AND v.lat IS NOT NULL AND v.birth_date <= current_date - interval '18 years';
    IF v_lat IS NULL THEN
        RETURN;
    END IF;
    v_here := profile.snap(v_lat, v_lon);
    RETURN QUERY
    SELECT q.uid, q.step, q.yrs, q.ints
    FROM (
        SELECT s.user_id AS uid,
               greatest(5, ceil(round(ext.earth_distance(v_here, profile.snap(s.lat, s.lon))::numeric) / 5000.0)::integer * 5) AS step,
               extract(year FROM age(current_date, s.birth_date))::integer AS yrs,
               coalesce((SELECT array_agg(ui.interest_id ORDER BY ui.interest_id)
                         FROM profile.user_interests ui WHERE ui.user_id = s.user_id), '{}'::smallint[]) AS ints
        FROM profile.sensitive s
        JOIN profile.profiles p ON p.user_id = s.user_id AND p.is_published
        JOIN auth.users u ON u.id = s.user_id AND u.deleted_at IS NULL AND u.delete_requested_at IS NULL
                         AND (u.banned_until IS NULL OR u.banned_until <= now())
        WHERE s.user_id <> p_viewer
          AND s.lat IS NOT NULL
          AND s.birth_date IS NOT NULL
          AND s.birth_date <= current_date - interval '18 years'
          AND ext.earth_box(v_here, p_radius_km * 1000.0) @> profile.snap(s.lat, s.lon)
    ) q
    WHERE q.step <= p_radius_km
    ORDER BY q.step, q.uid
    LIMIT 500;
END
$$;
REVOKE EXECUTE ON FUNCTION nearby(uuid, integer) FROM PUBLIC;

-- Port interests_of: Interessen-Ids eines veröffentlichten, nicht gesperrten Profils (fürs Matching), sonst NULL.
CREATE FUNCTION interests_of(p_user uuid)
RETURNS smallint[]
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, profile, pg_temp
AS $$
    SELECT CASE WHEN EXISTS (
            SELECT 1 FROM profile.profiles p
            JOIN auth.users u ON u.id = p.user_id AND u.deleted_at IS NULL AND u.delete_requested_at IS NULL
                             AND (u.banned_until IS NULL OR u.banned_until <= now())
            WHERE p.user_id = p_user AND p.is_published)
        THEN coalesce((SELECT array_agg(ui.interest_id ORDER BY ui.interest_id)
                       FROM profile.user_interests ui WHERE ui.user_id = p_user), '{}'::smallint[])
    END
$$;
REVOKE EXECUTE ON FUNCTION interests_of(uuid) FROM PUBLIC;
