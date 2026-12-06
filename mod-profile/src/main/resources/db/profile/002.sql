-- legt Audio und Video am Profil an und den Port distance_between (gestufte Entfernung zu einem anderen Profil)
ALTER TABLE profiles ADD COLUMN audio_id uuid REFERENCES media.files (id) ON DELETE SET NULL;
ALTER TABLE profiles ADD COLUMN video_id uuid REFERENCES media.files (id) ON DELETE SET NULL;

-- Port distance_between: Entfernung in derselben 5-km-Stufe wie nearby (gerasterte Zellen, aufgerundet, mindestens 5).
-- Nur für den Aufrufer selbst: p_viewer muss kernel.current_user_id() sein, sonst NULL (niemand fragt für einen anderen
-- User ab). Beide Profile müssen veröffentlicht, volljährig, nicht gelöscht und nicht gesperrt sein und einen Standort
-- haben, sonst NULL. Der Aufrufer selbst als Ziel ergibt NULL. Gibt nie Koordinaten zurück.
CREATE FUNCTION distance_between(p_viewer uuid, p_other uuid)
RETURNS integer
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, profile, ext, pg_temp
AS $$
    SELECT greatest(5, ceil(round(ext.earth_distance(profile.snap(v.lat, v.lon), profile.snap(o.lat, o.lon))::numeric) / 5000.0)::integer * 5)
    FROM profile.sensitive v
    JOIN profile.profiles vp ON vp.user_id = v.user_id AND vp.is_published
    JOIN auth.users vu ON vu.id = v.user_id AND vu.deleted_at IS NULL AND vu.delete_requested_at IS NULL
                      AND (vu.banned_until IS NULL OR vu.banned_until <= now()),
         profile.sensitive o
    JOIN profile.profiles op ON op.user_id = o.user_id AND op.is_published
    JOIN auth.users ou ON ou.id = o.user_id AND ou.deleted_at IS NULL AND ou.delete_requested_at IS NULL
                      AND (ou.banned_until IS NULL OR ou.banned_until <= now())
    WHERE p_viewer IS NOT NULL AND p_other IS NOT NULL AND p_viewer <> p_other
      AND p_viewer = kernel.current_user_id()
      AND v.user_id = p_viewer AND o.user_id = p_other
      AND v.lat IS NOT NULL AND o.lat IS NOT NULL
      AND v.birth_date <= current_date - interval '18 years'
      AND o.birth_date <= current_date - interval '18 years'
$$;
REVOKE EXECUTE ON FUNCTION distance_between(uuid, uuid) FROM PUBLIC;
-- Die Seiten des Moduls selbst rufen den Port auf (der Kernel vergibt nur an Nutzer in dbUses).
GRANT EXECUTE ON FUNCTION distance_between(uuid, uuid) TO profile;

-- Die Seiten lesen fremde Profile nur über die Karte (veröffentlicht, 18+, nicht gelöscht, nicht gesperrt).
GRANT SELECT ON card TO profile;
