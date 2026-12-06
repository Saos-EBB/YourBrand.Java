-- Port related_ids: alle Ids, mit denen der User schon verbunden ist oder eine offene eigene Anfrage hat (für discover)
-- Nur für den User der tx (sonst leer): die Liste verrät sonst Verbindungen beliebiger User. Liefert die andere Seite
-- aller angenommenen Zeilen und aller offenen Zeilen mit requested_by = p_user. Eine offene Anfrage der Gegenseite
-- an p_user zählt nicht (die Person darf in discover erscheinen, ein Like darauf ergibt das Match).
CREATE FUNCTION related_ids(p_user uuid) RETURNS SETOF uuid
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, connections, pg_temp
AS $$
    SELECT CASE WHEN c.a_id = p_user THEN c.b_id ELSE c.a_id END
    FROM connections.connections c
    WHERE p_user IS NOT NULL AND p_user = kernel.current_user_id()
      AND (c.a_id = p_user OR c.b_id = p_user)
      AND (c.status = 'accepted' OR c.requested_by = p_user)
$$;
REVOKE EXECUTE ON FUNCTION related_ids(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION related_ids(uuid) TO connections;
