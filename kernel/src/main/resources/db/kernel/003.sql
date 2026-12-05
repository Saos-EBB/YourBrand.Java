-- kernel.settings und kernel.settings_audit, beide mit Row Level Security, Audit per Trigger
CREATE TABLE settings (
    module     text        NOT NULL,
    key        text        NOT NULL,
    value      jsonb       NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now(),
    updated_by uuid,
    PRIMARY KEY (module, key)
);

CREATE TABLE settings_audit (
    id     bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    module text        NOT NULL,
    key    text        NOT NULL,
    old    jsonb,
    new    jsonb       NOT NULL,
    by     uuid,
    at     timestamptz NOT NULL DEFAULT now()
);

-- FORCE: RLS gilt auch für den Owner yb_migrator.
ALTER TABLE settings ENABLE ROW LEVEL SECURITY;
ALTER TABLE settings FORCE ROW LEVEL SECURITY;
ALTER TABLE settings_audit ENABLE ROW LEVEL SECURITY;
ALTER TABLE settings_audit FORCE ROW LEVEL SECURITY;

-- yb_kernel liest alle Settings (Settings.get liest über den Kernel-Pool), schreibt aber keine.
GRANT SELECT ON settings TO yb_kernel;
CREATE POLICY kernel_read ON settings FOR SELECT TO yb_kernel USING (true);

-- Module: SELECT, INSERT, UPDATE vergibt der Migrator pro Modul. Die Policies lassen nur die eigenen Zeilen zu.
CREATE POLICY module_select ON settings FOR SELECT TO PUBLIC USING (module = current_user);
CREATE POLICY module_insert ON settings FOR INSERT TO PUBLIC WITH CHECK (module = current_user);
CREATE POLICY module_update ON settings FOR UPDATE TO PUBLIC
    USING (module = current_user) WITH CHECK (module = current_user);

-- Audit: Kein Modul hat Rechte auf settings_audit. Geschrieben wird nur über den Trigger, dessen Funktion
-- yb_migrator gehört (SECURITY DEFINER). Ein Modul kann das Audit also weder fälschen noch auslassen.
-- Wegen FORCE braucht auch der Owner eine Policy, und zwar nur zum Einfügen.
CREATE POLICY audit_insert ON settings_audit FOR INSERT TO yb_migrator WITH CHECK (true);

CREATE FUNCTION settings_audit_write() RETURNS trigger
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    INSERT INTO kernel.settings_audit (module, key, old, new, by)
    VALUES (NEW.module, NEW.key, CASE WHEN TG_OP = 'UPDATE' THEN OLD.value END, NEW.value, NEW.updated_by);
    RETURN NULL;
END
$$;

-- Ausführen kann sie nur der Trigger: EXECUTE wird nur beim Anlegen des Triggers geprüft, nicht beim Feuern.
REVOKE EXECUTE ON FUNCTION settings_audit_write() FROM PUBLIC;

CREATE TRIGGER settings_audit AFTER INSERT OR UPDATE ON settings
    FOR EACH ROW EXECUTE FUNCTION settings_audit_write();
