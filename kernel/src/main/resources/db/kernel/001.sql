-- kernel.current_user_id() liest den User der laufenden Transaktion
-- Bewusste Ausnahme: EXECUTE bleibt bei PUBLIC, die Funktion ist für alle ausführbar.
-- Sie liest nur die transaktionslokale Einstellung app.user_id, die tx() selbst setzt,
-- und gibt damit nichts preis, was die aufrufende Session nicht ohnehin kennt.
CREATE FUNCTION kernel.current_user_id() RETURNS uuid
    LANGUAGE sql
    STABLE
AS $$
    SELECT nullif(current_setting('app.user_id', true), '')::uuid
$$;
