-- legt profiles, sensitive (RLS), Interessen und die Ports card, nearby und interests_of an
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

-- Sensibel: genaues Geburtsdatum, genauer Standort (ungerundet), Art.-9-Angaben. Nur die eigene Zeile ist sichtbar
-- und änderbar. FORCE gilt auch für den Eigentümer, darum bekommt yb_migrator (Eigentümer der Port-Funktionen)
-- eine eigene, nur lesende Policy.
CREATE TABLE sensitive (
    user_id             uuid PRIMARY KEY REFERENCES profiles (user_id) ON DELETE CASCADE,
    birth_date          date CHECK (birth_date > DATE '1900-01-01'),
    lat                 double precision CHECK (lat BETWEEN -90 AND 90),
    lon                 double precision CHECK (lon BETWEEN -180 AND 180),
    location_changed_at timestamptz,
    orientation         text CHECK (char_length(orientation) <= 100),
    religion            text CHECK (char_length(religion) <= 100),
    health              text CHECK (char_length(health) <= 100),
    CHECK ((lat IS NULL) = (lon IS NULL))
);
CREATE INDEX sensitive_geo ON sensitive USING gist (ext.ll_to_earth(lat, lon)) WHERE lat IS NOT NULL;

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

-- Rechte und Zeilenschutz. Fremde Profile liest man nur veröffentlicht, ändern nur das eigene.
GRANT SELECT, INSERT, UPDATE, DELETE ON profiles, sensitive, user_interests TO profile;
GRANT SELECT ON interests TO profile;

ALTER TABLE profiles ENABLE ROW LEVEL SECURITY;
ALTER TABLE profiles FORCE ROW LEVEL SECURITY;
CREATE POLICY profiles_select ON profiles FOR SELECT TO profile
    USING (user_id = kernel.current_user_id() OR is_published);
CREATE POLICY profiles_insert ON profiles FOR INSERT TO profile WITH CHECK (user_id = kernel.current_user_id());
CREATE POLICY profiles_update ON profiles FOR UPDATE TO profile
    USING (user_id = kernel.current_user_id()) WITH CHECK (user_id = kernel.current_user_id());
CREATE POLICY profiles_delete ON profiles FOR DELETE TO profile USING (user_id = kernel.current_user_id());
CREATE POLICY profiles_owner_read ON profiles FOR SELECT TO yb_migrator USING (true);

ALTER TABLE sensitive ENABLE ROW LEVEL SECURITY;
ALTER TABLE sensitive FORCE ROW LEVEL SECURITY;
CREATE POLICY sensitive_select ON sensitive FOR SELECT TO profile USING (user_id = kernel.current_user_id());
CREATE POLICY sensitive_insert ON sensitive FOR INSERT TO profile WITH CHECK (user_id = kernel.current_user_id());
CREATE POLICY sensitive_update ON sensitive FOR UPDATE TO profile
    USING (user_id = kernel.current_user_id()) WITH CHECK (user_id = kernel.current_user_id());
CREATE POLICY sensitive_delete ON sensitive FOR DELETE TO profile USING (user_id = kernel.current_user_id());
CREATE POLICY sensitive_owner_read ON sensitive FOR SELECT TO yb_migrator USING (true);

ALTER TABLE user_interests ENABLE ROW LEVEL SECURITY;
ALTER TABLE user_interests FORCE ROW LEVEL SECURITY;
CREATE POLICY user_interests_select ON user_interests FOR SELECT TO profile USING (user_id = kernel.current_user_id());
CREATE POLICY user_interests_insert ON user_interests FOR INSERT TO profile WITH CHECK (user_id = kernel.current_user_id());
CREATE POLICY user_interests_update ON user_interests FOR UPDATE TO profile
    USING (user_id = kernel.current_user_id()) WITH CHECK (user_id = kernel.current_user_id());
CREATE POLICY user_interests_delete ON user_interests FOR DELETE TO profile USING (user_id = kernel.current_user_id());
CREATE POLICY user_interests_owner_read ON user_interests FOR SELECT TO yb_migrator USING (true);

-- Port card: schlanke Karte. Nur veröffentlichte Profile von Usern, die nicht gelöscht sind und keine Löschung
-- beantragt haben. Nur die nötigen Spalten, nie Standort oder Art.-9-Angaben.
CREATE VIEW card WITH (security_barrier) AS
    SELECT p.user_id, p.display_name, p.city,
           CASE WHEN s.birth_date IS NULL THEN NULL
                ELSE extract(year FROM age(current_date, s.birth_date))::integer END AS age,
           p.main_photo_id
    FROM profiles p
    JOIN auth.users u ON u.id = p.user_id AND u.deleted_at IS NULL AND u.delete_requested_at IS NULL
    LEFT JOIN sensitive s ON s.user_id = p.user_id
    WHERE p.is_published;

-- Port nearby: veröffentlichte Profile in der Nähe des Viewers. Liefert nie Koordinaten. Die Entfernung steht in
-- 5-km-Stufen (aufgerundet, mindestens 5). Der Radius filtert auf der gestuften Entfernung, nicht auf der genauen:
-- sonst ließe sich die genaue Entfernung durch viele Aufrufe mit wachsendem Radius eingrenzen.
CREATE FUNCTION nearby(p_viewer uuid, p_radius_km integer)
RETURNS TABLE (user_id uuid, distance_km integer, age integer, interests smallint[])
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, profile, ext, pg_temp
AS $$
DECLARE
    v_lat  double precision;
    v_lon  double precision;
    v_here ext.earth;
BEGIN
    IF p_viewer IS NULL OR p_radius_km IS NULL OR p_radius_km < 1 OR p_radius_km > 500 THEN
        RAISE EXCEPTION 'profile.nearby: Radius muss zwischen 1 und 500 km liegen' USING ERRCODE = 'invalid_parameter_value';
    END IF;
    SELECT v.lat, v.lon INTO v_lat, v_lon FROM profile.sensitive v WHERE v.user_id = p_viewer;
    IF v_lat IS NULL THEN
        RETURN;
    END IF;
    v_here := ext.ll_to_earth(v_lat, v_lon);
    RETURN QUERY
    SELECT q.uid, q.step, q.yrs, q.ints
    FROM (
        SELECT s.user_id AS uid,
               greatest(5, ceil(round(ext.earth_distance(v_here, ext.ll_to_earth(s.lat, s.lon))::numeric) / 5000.0)::integer * 5) AS step,
               extract(year FROM age(current_date, s.birth_date))::integer AS yrs,
               coalesce((SELECT array_agg(ui.interest_id ORDER BY ui.interest_id)
                         FROM profile.user_interests ui WHERE ui.user_id = s.user_id), '{}'::smallint[]) AS ints
        FROM profile.sensitive s
        JOIN profile.profiles p ON p.user_id = s.user_id AND p.is_published
        JOIN auth.users u ON u.id = s.user_id AND u.deleted_at IS NULL AND u.delete_requested_at IS NULL
        WHERE s.user_id <> p_viewer
          AND s.lat IS NOT NULL
          AND s.birth_date IS NOT NULL
          AND s.birth_date <= current_date - interval '18 years'
          AND ext.earth_box(v_here, p_radius_km * 1000.0) @> ext.ll_to_earth(s.lat, s.lon)
    ) q
    WHERE q.step <= p_radius_km
    ORDER BY q.step, q.uid
    LIMIT 500;
END
$$;
REVOKE EXECUTE ON FUNCTION nearby(uuid, integer) FROM PUBLIC;

-- Port interests_of: Interessen-Ids eines veröffentlichten Profils (fürs Matching), sonst NULL.
CREATE FUNCTION interests_of(p_user uuid)
RETURNS smallint[]
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, profile, pg_temp
AS $$
    SELECT CASE WHEN EXISTS (
            SELECT 1 FROM profile.profiles p
            JOIN auth.users u ON u.id = p.user_id AND u.deleted_at IS NULL AND u.delete_requested_at IS NULL
            WHERE p.user_id = p_user AND p.is_published)
        THEN coalesce((SELECT array_agg(ui.interest_id ORDER BY ui.interest_id)
                       FROM profile.user_interests ui WHERE ui.user_id = p_user), '{}'::smallint[])
    END
$$;
REVOKE EXECUTE ON FUNCTION interests_of(uuid) FROM PUBLIC;
