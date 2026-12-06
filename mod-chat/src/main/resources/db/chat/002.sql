-- Einstellungen der Gegenseite: interne Funktion peer_flags
-- Fremde Flags: nur über diese interne DEFINER-Funktion (kein Port), und nur, wenn es eine Unterhaltung der beiden gibt.
-- Ohne Zeile in settings gilt alles an. RLS auf settings bleibt "nur eigene Zeile".
CREATE FUNCTION peer_flags(p_other uuid)
RETURNS TABLE (read_receipts boolean, typing boolean, online boolean)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, chat, pg_temp
AS $$
    SELECT COALESCE(s.read_receipts, true), COALESCE(s.typing, true), COALESCE(s.online, true)
    FROM (SELECT 1) x LEFT JOIN chat.settings s ON s.user_id = p_other
    WHERE kernel.current_user_id() IS NOT NULL AND p_other IS NOT NULL AND p_other <> kernel.current_user_id()
      AND EXISTS (SELECT 1 FROM chat.conversations c
                  WHERE c.a_id = least(kernel.current_user_id(), p_other)
                    AND c.b_id = greatest(kernel.current_user_id(), p_other))
$$;
REVOKE EXECUTE ON FUNCTION peer_flags(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION peer_flags(uuid) TO chat;

