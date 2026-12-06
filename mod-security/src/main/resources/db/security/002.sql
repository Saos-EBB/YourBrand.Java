-- Fälle, Fall-Protokoll (nur anhängen), Strikes, Sperren, Port create_case
CREATE TABLE cases (
    id          uuid PRIMARY KEY DEFAULT uuidv7(),
    kind        text NOT NULL CHECK (kind IN ('report', 'media_review', 'filter_hit', 'admin_action')),
    category    text,
    module      text NOT NULL CHECK (module ~ '^[a-z][a-z0-9_]{1,30}$'),
    source      text NOT NULL,   -- session_user beim Anlegen: welche Modul-Rolle den Fall angelegt hat, nicht fälschbar
    ref_id      uuid,
    subject_id  uuid REFERENCES auth.users (id) ON DELETE SET NULL,
    reporter_id uuid REFERENCES auth.users (id) ON DELETE SET NULL,
    status      text NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'decided', 'appealed', 'closed')),
    details     jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(details) = 'object'),
    created_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX cases_reporter_idx ON cases (reporter_id, created_at) WHERE kind = 'report';
CREATE INDEX cases_subject_idx ON cases (subject_id);
CREATE INDEX cases_open_idx ON cases (created_at DESC) WHERE status = 'open';

-- actor_id ohne Fremdschlüssel: ein FK mit SET NULL wäre ein UPDATE und liefe gegen den Trigger.
CREATE TABLE case_events (
    id       uuid PRIMARY KEY DEFAULT uuidv7(),
    case_id  uuid NOT NULL REFERENCES cases (id),
    actor_id uuid,
    action   text NOT NULL,
    reason   text,
    at       timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX case_events_case_idx ON case_events (case_id, at);

CREATE FUNCTION case_events_append_only() RETURNS trigger
    LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    RAISE EXCEPTION 'security.case_events ist nur zum Anhängen' USING ERRCODE = 'YB014';
END
$$;
CREATE TRIGGER case_events_no_change BEFORE UPDATE OR DELETE ON case_events
    FOR EACH ROW EXECUTE FUNCTION case_events_append_only();
CREATE TRIGGER case_events_no_truncate BEFORE TRUNCATE ON case_events
    FOR EACH STATEMENT EXECUTE FUNCTION case_events_append_only();

CREATE TABLE strikes (
    user_id uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,
    case_id uuid NOT NULL REFERENCES cases (id),
    at      timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, case_id)
);
CREATE INDEX strikes_user_at_idx ON strikes (user_id, at);

CREATE TABLE bans (
    user_id    uuid PRIMARY KEY REFERENCES auth.users (id) ON DELETE CASCADE,
    case_id    uuid REFERENCES cases (id),
    until      timestamptz,   -- NULL = dauerhaft
    created_at timestamptz NOT NULL DEFAULT now()
);

GRANT SELECT, INSERT ON cases TO security;
GRANT SELECT, INSERT ON case_events TO security;
GRANT SELECT, INSERT ON strikes TO security;
GRANT SELECT, INSERT, UPDATE ON bans TO security;

-- Port: Fall anlegen. source ist die Rolle des Aufrufers (session_user), kein Parameter.
CREATE FUNCTION create_case(p_kind text, p_category text, p_module text, p_ref_id uuid, p_subject_id uuid,
                            p_reporter_id uuid, p_details jsonb) RETURNS uuid
    LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, security, pg_temp
AS $$
DECLARE
    v_id uuid;
BEGIN
    IF p_kind IS NULL OR p_kind NOT IN ('report', 'media_review', 'filter_hit', 'admin_action') THEN
        RAISE EXCEPTION 'create_case: kind ungültig';
    END IF;
    IF p_module IS NULL OR p_module !~ '^[a-z][a-z0-9_]{1,30}$' THEN
        RAISE EXCEPTION 'create_case: module ungültig';
    END IF;
    -- report und admin_action legt nur security selbst an, fremde Module nur media_review und filter_hit, ohne Melder
    IF session_user <> 'security' THEN
        IF p_kind NOT IN ('media_review', 'filter_hit') THEN
            RAISE EXCEPTION 'create_case: kind % ist für diesen Aufrufer nicht erlaubt', p_kind;
        END IF;
        IF p_reporter_id IS NOT NULL THEN
            RAISE EXCEPTION 'create_case: reporter_id ist für diesen Aufrufer nicht erlaubt';
        END IF;
    END IF;
    IF p_subject_id IS NOT NULL AND auth.role_of(p_subject_id) IS NULL THEN
        RAISE EXCEPTION 'create_case: subject unbekannt' USING ERRCODE = 'YB011';
    END IF;
    IF p_reporter_id IS NOT NULL AND auth.role_of(p_reporter_id) IS NULL THEN
        RAISE EXCEPTION 'create_case: reporter unbekannt' USING ERRCODE = 'YB011';
    END IF;
    IF p_category IS NOT NULL AND char_length(p_category) > 100 THEN
        RAISE EXCEPTION 'create_case: category zu lang';
    END IF;
    IF p_details IS NOT NULL AND (jsonb_typeof(p_details) <> 'object' OR pg_column_size(p_details) > 16384) THEN
        RAISE EXCEPTION 'create_case: details ungültig';
    END IF;
    INSERT INTO security.cases (kind, category, module, source, ref_id, subject_id, reporter_id, details)
    VALUES (p_kind, p_category, p_module, session_user, p_ref_id, p_subject_id, p_reporter_id,
            coalesce(p_details, '{}'::jsonb))
    RETURNING id INTO v_id;
    INSERT INTO security.case_events (case_id, actor_id, action) VALUES (v_id, p_reporter_id, 'created');
    RETURN v_id;
END
$$;
REVOKE EXECUTE ON FUNCTION create_case(text, text, text, uuid, uuid, uuid, jsonb) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION create_case(text, text, text, uuid, uuid, uuid, jsonb) TO security;

-- Intern (nicht in dbPorts, läuft mit den Rechten des Aufrufers, also nur der Rolle security):
-- Sperre. Owner sind geschützt (YB010), unbekannte oder gelöschte User ebenso (YB011), ohne Fall oder mit until in der
-- Vergangenheit gibt es YB013, ein Fall gegen einen anderen User YB012.
CREATE FUNCTION ban(p_user uuid, p_case uuid, p_until timestamptz, p_actor uuid, p_reason text) RETURNS void
    LANGUAGE plpgsql VOLATILE SET search_path = pg_catalog, security, pg_temp
AS $$
DECLARE
    v_role  text;
    v_until timestamptz;
BEGIN
    -- pro User serialisiert, damit parallele Strikes und Sperren sich nicht überholen
    PERFORM pg_advisory_xact_lock(hashtextextended('security.user:' || p_user::text, 0));
    IF p_case IS NULL OR (p_until IS NOT NULL AND p_until <= now()) THEN
        RAISE EXCEPTION 'ban: case fehlt oder until liegt nicht in der Zukunft' USING ERRCODE = 'YB013';
    END IF;
    v_role := auth.role_of(p_user);
    IF v_role IS NULL THEN
        RAISE EXCEPTION 'ban: user unbekannt' USING ERRCODE = 'YB011';
    END IF;
    IF v_role = 'owner' THEN
        RAISE EXCEPTION 'ban: owner ist geschützt' USING ERRCODE = 'YB010';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM security.cases c WHERE c.id = p_case AND c.subject_id = p_user) THEN
        RAISE EXCEPTION 'ban: Fall gehört nicht zu diesem User' USING ERRCODE = 'YB012';
    END IF;
    -- dauerhaft (until NULL) gewinnt immer, sonst die spätere Frist; eine kürzere Sperre ersetzt nie eine längere
    INSERT INTO security.bans (user_id, case_id, until) VALUES (p_user, p_case, p_until)
    ON CONFLICT (user_id) DO UPDATE SET
        case_id = CASE WHEN security.bans.until IS NULL THEN security.bans.case_id
                       WHEN excluded.until IS NULL OR excluded.until > security.bans.until THEN excluded.case_id
                       ELSE security.bans.case_id END,
        until = CASE WHEN security.bans.until IS NULL OR excluded.until IS NULL THEN NULL
                     ELSE greatest(security.bans.until, excluded.until) END;
    SELECT b.until INTO v_until FROM security.bans b WHERE b.user_id = p_user;
    INSERT INTO security.case_events (case_id, actor_id, action, reason) VALUES (p_case, p_actor, 'ban', p_reason);
    PERFORM auth.set_ban(p_user, coalesce(v_until, 'infinity'::timestamptz));
    PERFORM auth.revoke_sessions(p_user);
END
$$;
REVOKE EXECUTE ON FUNCTION ban(uuid, uuid, timestamptz, uuid, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION ban(uuid, uuid, timestamptz, uuid, text) TO security;

-- Intern: Strike anlegen. Perma-Kategorie sperrt sofort dauerhaft, sonst zählt das Fenster. Die Werte kommen aus der
-- Config (Java). Rückgabe: Sperre bis ('infinity' = dauerhaft), NULL = keine Sperre ausgelöst.
CREATE FUNCTION add_strike(p_user uuid, p_case uuid, p_actor uuid, p_reason text, p_perma boolean,
                           p_count integer, p_days integer, p_ban_days integer) RETURNS timestamptz
    LANGUAGE plpgsql VOLATILE SET search_path = pg_catalog, security, pg_temp
AS $$
DECLARE
    v_role  text;
    v_new   integer;
    v_n     integer;
    v_until timestamptz;
    v_subject uuid;
BEGIN
    PERFORM pg_advisory_xact_lock(hashtextextended('security.user:' || p_user::text, 0));
    IF p_count < 1 OR p_days < 1 OR p_ban_days < 1 THEN
        RAISE EXCEPTION 'add_strike: Config ungültig' USING ERRCODE = 'YB015';   -- Serverfehler, kein Client-Fehler
    END IF;
    v_role := auth.role_of(p_user);
    IF v_role IS NULL THEN
        RAISE EXCEPTION 'add_strike: user unbekannt' USING ERRCODE = 'YB011';
    END IF;
    IF v_role = 'owner' THEN
        RAISE EXCEPTION 'add_strike: owner ist geschützt' USING ERRCODE = 'YB010';
    END IF;
    -- der Strike gehört zu einem Fall gegen genau diesen User
    SELECT c.subject_id INTO v_subject FROM security.cases c WHERE c.id = p_case;
    IF p_case IS NULL OR NOT FOUND OR v_subject IS DISTINCT FROM p_user THEN
        RAISE EXCEPTION 'add_strike: case fehlt oder gehört nicht zum User' USING ERRCODE = 'YB012';
    END IF;
    INSERT INTO security.strikes (user_id, case_id) VALUES (p_user, p_case) ON CONFLICT DO NOTHING;
    GET DIAGNOSTICS v_new = ROW_COUNT;
    IF v_new = 0 THEN
        RETURN NULL;
    END IF;
    INSERT INTO security.case_events (case_id, actor_id, action, reason) VALUES (p_case, p_actor, 'strike', p_reason);
    IF p_perma THEN
        PERFORM security.ban(p_user, p_case, NULL, p_actor, p_reason);
        RETURN 'infinity'::timestamptz;
    END IF;
    SELECT count(*) INTO v_n FROM security.strikes
     WHERE user_id = p_user AND at > now() - make_interval(days => p_days);
    IF v_n >= p_count THEN
        v_until := now() + make_interval(days => p_ban_days);
        PERFORM security.ban(p_user, p_case, v_until, p_actor, p_reason);
        RETURN v_until;
    END IF;
    RETURN NULL;
END
$$;
REVOKE EXECUTE ON FUNCTION add_strike(uuid, uuid, uuid, text, boolean, integer, integer, integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION add_strike(uuid, uuid, uuid, text, boolean, integer, integer, integer) TO security;
