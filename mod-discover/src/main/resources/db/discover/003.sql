-- rank liefert zusätzlich alle Interessen-Ids des Kandidaten (für den Interessenfilter im Grid)
DROP FUNCTION rank(uuid, integer, integer, integer);
CREATE FUNCTION rank(p_viewer uuid, p_limit integer, p_w_interest integer, p_w_distance integer)
RETURNS TABLE (user_id uuid, distance_km integer, age integer, shared smallint[], score integer, interests smallint[])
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
    v_has_block := to_regprocedure('security.is_blocked(uuid,uuid)') IS NOT NULL
                   AND has_function_privilege('security.is_blocked(uuid,uuid)', 'EXECUTE');

    FOR r IN
        SELECT q.user_id, q.distance_km, q.age, q.shared, q.interests,
               cardinality(q.shared) * p_w_interest - q.distance_km * p_w_distance AS score
        FROM (
            SELECT n.user_id, n.distance_km, n.age, n.interests,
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
        interests := r.interests;
        RETURN NEXT;
        v_n := v_n + 1;
        EXIT WHEN v_n >= p_limit;
    END LOOP;
END
$$;

REVOKE EXECUTE ON FUNCTION rank(uuid, integer, integer, integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION rank(uuid, integer, integer, integer) TO discover;
