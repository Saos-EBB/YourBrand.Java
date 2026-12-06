-- Test-Attrappe profile: Tabellen cards (user_id, display_name, city, age, main_photo_id), near (viewer_id, user_id, distance_km), interests (user_id, interest_id smallint); View card; Ports nearby, interests_of
CREATE TABLE cards (
    user_id       uuid PRIMARY KEY,
    display_name  text NOT NULL,
    city          text,
    age           integer NOT NULL DEFAULT 30,
    main_photo_id uuid
);

-- Wer wen in welcher Stufe sieht (gerichtet): ersetzt die Koordinaten des echten Moduls.
CREATE TABLE near (
    viewer_id   uuid NOT NULL,
    user_id     uuid NOT NULL,
    distance_km integer NOT NULL,
    PRIMARY KEY (viewer_id, user_id)
);

CREATE TABLE interests (
    user_id     uuid NOT NULL,
    interest_id smallint NOT NULL,
    PRIMARY KEY (user_id, interest_id)
);

CREATE VIEW card WITH (security_barrier) AS
    SELECT user_id, display_name, city, age, main_photo_id FROM profile.cards;

-- Wie das echte nearby: Zeilen aus near des Viewers mit Karte, höchstens im Radius. Schließt den Viewer NICHT aus
-- (das soll discover.rank selbst tun), Radius 5 bis 500 wie im echten Port.
CREATE FUNCTION nearby(p_viewer uuid, p_radius_km integer)
RETURNS TABLE (user_id uuid, distance_km integer, age integer, interests smallint[])
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, profile, pg_temp
AS $$
BEGIN
    IF p_viewer IS NULL OR p_radius_km IS NULL OR p_radius_km < 5 OR p_radius_km > 500 THEN
        RAISE EXCEPTION 'profile.nearby: Radius muss zwischen 5 und 500 km liegen' USING ERRCODE = 'invalid_parameter_value';
    END IF;
    RETURN QUERY
    SELECT n.user_id, n.distance_km, c.age,
           coalesce((SELECT array_agg(i.interest_id ORDER BY i.interest_id) FROM profile.interests i
                     WHERE i.user_id = n.user_id), '{}'::smallint[])
    FROM profile.near n
    JOIN profile.cards c ON c.user_id = n.user_id
    WHERE n.viewer_id = p_viewer AND n.distance_km <= p_radius_km
    ORDER BY n.distance_km, n.user_id
    LIMIT 500;
END
$$;
REVOKE EXECUTE ON FUNCTION nearby(uuid, integer) FROM PUBLIC;

CREATE FUNCTION interests_of(p_user uuid) RETURNS smallint[]
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, profile, pg_temp
AS $$
    SELECT CASE WHEN EXISTS (SELECT 1 FROM profile.cards WHERE user_id = p_user)
        THEN coalesce((SELECT array_agg(interest_id ORDER BY interest_id) FROM profile.interests WHERE user_id = p_user),
                      '{}'::smallint[])
    END
$$;
REVOKE EXECUTE ON FUNCTION interests_of(uuid) FROM PUBLIC;
