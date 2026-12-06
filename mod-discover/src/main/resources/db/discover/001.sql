-- legt preferences und skips (RLS mit FORCE), rank (INVOKER) und die internen Funktionen purge_skips und forget an
-- Präferenzen sind sensibel (wants = wen man sucht): nur die eigene Zeile, auch für den Eigentümer (FORCE).
CREATE TABLE preferences (
    user_id   uuid PRIMARY KEY REFERENCES auth.users (id) ON DELETE CASCADE,
    radius_km smallint NOT NULL DEFAULT 50 CHECK (radius_km BETWEEN 5 AND 500),
    age_min   smallint NOT NULL DEFAULT 18 CHECK (age_min >= 18),
    age_max   smallint NOT NULL DEFAULT 99 CHECK (age_max >= age_min AND age_max <= 120),
    wants     text[] CHECK (cardinality(wants) <= 10)
);

CREATE TABLE skips (
    viewer_id  uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,
    target_id  uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,
    skipped_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (viewer_id, target_id),
    CHECK (viewer_id <> target_id)
);
CREATE INDEX skips_target_id_idx ON skips (target_id);
CREATE INDEX skips_skipped_at_idx ON skips (skipped_at);

GRANT SELECT, INSERT, UPDATE, DELETE ON preferences TO discover;
GRANT SELECT, INSERT, UPDATE, DELETE ON skips TO discover;

ALTER TABLE preferences ENABLE ROW LEVEL SECURITY;
ALTER TABLE preferences FORCE ROW LEVEL SECURITY;
CREATE POLICY preferences_select ON preferences FOR SELECT TO discover USING (user_id = kernel.current_user_id());
CREATE POLICY preferences_insert ON preferences FOR INSERT TO discover WITH CHECK (user_id = kernel.current_user_id());
CREATE POLICY preferences_update ON preferences FOR UPDATE TO discover
    USING (user_id = kernel.current_user_id()) WITH CHECK (user_id = kernel.current_user_id());
CREATE POLICY preferences_delete ON preferences FOR DELETE TO discover USING (user_id = kernel.current_user_id());

ALTER TABLE skips ENABLE ROW LEVEL SECURITY;
ALTER TABLE skips FORCE ROW LEVEL SECURITY;
CREATE POLICY skips_select ON skips FOR SELECT TO discover USING (viewer_id = kernel.current_user_id());
CREATE POLICY skips_insert ON skips FOR INSERT TO discover WITH CHECK (viewer_id = kernel.current_user_id());
CREATE POLICY skips_update ON skips FOR UPDATE TO discover
    USING (viewer_id = kernel.current_user_id()) WITH CHECK (viewer_id = kernel.current_user_id());
CREATE POLICY skips_delete ON skips FOR DELETE TO discover USING (viewer_id = kernel.current_user_id());
-- Der Eigentümer (die DEFINER-Funktionen purge_skips und forget) darf Skips lesen und löschen, sonst nichts.
CREATE POLICY skips_owner_select ON skips FOR SELECT TO yb_migrator USING (true);
CREATE POLICY skips_owner_delete ON skips FOR DELETE TO yb_migrator USING (true);

-- rank: Rangliste für einen Viewer. SECURITY INVOKER: läuft als Rolle discover, die RLS auf preferences und skips
-- gilt also. p_viewer muss der User der tx sein (YB040). Liefert nie Koordinaten, die Entfernung kommt gestuft aus
-- profile.nearby. Ausgeschlossen: der Viewer, Skips unter 30 Tagen, connections.related_ids (verbunden oder eigene
-- offene Anfrage), Blockierte (nur wenn security.is_blocked existiert), Alter außerhalb age_min..age_max.
-- Ohne Präferenz-Zeile gelten die Defaults (50 km, 18 bis 99). shared = Schnitt der Interessen-Ids beider Seiten,
-- score = Anzahl shared * p_w_interest - distance_km * p_w_distance, sortiert nach score absteigend, distance_km, user_id.
CREATE FUNCTION rank(p_viewer uuid, p_limit integer, p_w_interest integer, p_w_distance integer)
RETURNS TABLE (user_id uuid, distance_km integer, age integer, shared smallint[], score integer)
LANGUAGE plpgsql STABLE SECURITY INVOKER SET search_path = pg_catalog, discover, pg_temp
AS $$
#variable_conflict use_column
DECLARE
    v_radius    integer := 50;
    v_min       integer := 18;
    v_max       integer := 99;
    v_mine      smallint[];
    v_related   uuid[];
    v_has_block boolean;
    v_n         integer := 0;
    r           record;
BEGIN
    IF p_viewer IS NULL OR p_viewer IS DISTINCT FROM kernel.current_user_id() THEN
        RAISE EXCEPTION 'discover.rank: viewer ist nicht der Aufrufer' USING ERRCODE = 'YB040';
    END IF;
    IF p_limit IS NULL OR p_limit < 1 OR p_limit > 200
       OR p_w_interest IS NULL OR p_w_interest < 0 OR p_w_interest > 1000000
       OR p_w_distance IS NULL OR p_w_distance < 0 OR p_w_distance > 1000000 THEN
        RAISE EXCEPTION 'discover.rank: ungueltige Parameter' USING ERRCODE = 'invalid_parameter_value';
    END IF;
    SELECT pf.radius_km, pf.age_min, pf.age_max INTO v_radius, v_min, v_max
    FROM discover.preferences pf WHERE pf.user_id = p_viewer;
    IF NOT FOUND THEN
        v_radius := 50;
        v_min := 18;
        v_max := 99;
    END IF;
    v_mine := coalesce(profile.interests_of(p_viewer), '{}'::smallint[]);
    v_related := ARRAY(SELECT connections.related_ids(p_viewer));
    v_has_block := to_regprocedure('security.is_blocked(uuid,uuid)') IS NOT NULL;

    FOR r IN
        SELECT q.user_id, q.distance_km, q.age, q.shared,
               cardinality(q.shared) * p_w_interest - q.distance_km * p_w_distance AS score
        FROM (
            SELECT n.user_id, n.distance_km, n.age,
                   ARRAY(SELECT x FROM unnest(n.interests) AS x WHERE x = ANY (v_mine) ORDER BY x)::smallint[] AS shared
            FROM profile.nearby(p_viewer, v_radius) n
            WHERE n.user_id <> p_viewer
              AND n.age BETWEEN v_min AND v_max
              AND n.user_id <> ALL (v_related)
              AND NOT EXISTS (SELECT 1 FROM discover.skips s
                              WHERE s.viewer_id = p_viewer AND s.target_id = n.user_id
                                AND s.skipped_at > now() - interval '30 days')
        ) q
        ORDER BY score DESC, q.distance_km, q.user_id
    LOOP
        IF v_has_block AND security.is_blocked(p_viewer, r.user_id) THEN
            CONTINUE;
        END IF;
        user_id := r.user_id;
        distance_km := r.distance_km;
        age := r.age;
        shared := r.shared;
        score := r.score;
        RETURN NEXT;
        v_n := v_n + 1;
        EXIT WHEN v_n >= p_limit;
    END LOOP;
END
$$;
REVOKE EXECUTE ON FUNCTION rank(uuid, integer, integer, integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION rank(uuid, integer, integer, integer) TO discover;

-- Intern (kein Port): Skips älter als 30 Tage aller User löschen (Job discover.skip_cleanup läuft ohne User, die RLS
-- ließe die Rolle nichts sehen). Löscht nur abgelaufene Zeilen, mehr kann die Funktion nicht.
CREATE FUNCTION purge_skips() RETURNS integer
    LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, discover, pg_temp
AS $$
DECLARE
    v_n integer;
BEGIN
    DELETE FROM discover.skips WHERE skipped_at < now() - interval '30 days';
    GET DIAGNOSTICS v_n = ROW_COUNT;
    RETURN v_n;
END
$$;
REVOKE EXECUTE ON FUNCTION purge_skips() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION purge_skips() TO discover;

-- Intern (kein Port): DSGVO-Löschen der Skips, in denen p_user das Ziel ist (Zeilen anderer Viewer, die RLS der Rolle
-- sperrt). Nur für den User der tx.
CREATE FUNCTION forget(p_user uuid) RETURNS void
    LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, discover, pg_temp
AS $$
BEGIN
    IF p_user IS NULL OR p_user IS DISTINCT FROM kernel.current_user_id() THEN
        RAISE EXCEPTION 'discover: user ist nicht der Aufrufer' USING ERRCODE = 'YB040';
    END IF;
    DELETE FROM discover.skips WHERE target_id = p_user OR viewer_id = p_user;
END
$$;
REVOKE EXECUTE ON FUNCTION forget(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION forget(uuid) TO discover;
