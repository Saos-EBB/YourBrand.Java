-- peer_flags ohne Unterhaltung als Voraussetzung: liefert immer genau eine Zeile (ohne settings-Zeile alles true)
-- Fremde Schalter nur über diese interne DEFINER-Funktion (kein Port, nur chat). Der Schutz kommt von den Aufrufern:
-- jeder prüft vorher connected() (angenommene Verbindung, kein Block).
CREATE OR REPLACE FUNCTION peer_flags(p_other uuid)
RETURNS TABLE (read_receipts boolean, typing boolean, online boolean)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, chat, pg_temp
AS $$
    SELECT COALESCE(s.read_receipts, true), COALESCE(s.typing, true), COALESCE(s.online, true)
    FROM (SELECT 1) x LEFT JOIN chat.settings s ON s.user_id = p_other
    WHERE kernel.current_user_id() IS NOT NULL AND p_other IS NOT NULL AND p_other <> kernel.current_user_id()
$$;
REVOKE EXECUTE ON FUNCTION peer_flags(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION peer_flags(uuid) TO chat;
