-- kernel.port_grants: vom Kernel vergebene Rechte auf dbPorts anderer Module, zum Abgleich beim Start
-- Nur yb_migrator (Owner) benutzt die Tabelle. Weder Module noch yb_kernel haben Rechte darauf.
-- Der Kernel widerruft nur, was hier steht, nie andere Grants.
CREATE TABLE port_grants (
    grantee text NOT NULL,
    object  text NOT NULL,
    kind    text NOT NULL CHECK (kind IN ('function', 'view', 'schema')),
    PRIMARY KEY (grantee, kind, object)
);

-- FORCE: RLS gilt auch für den Owner yb_migrator, der deshalb eine eigene Policy braucht.
ALTER TABLE port_grants ENABLE ROW LEVEL SECURITY;
ALTER TABLE port_grants FORCE ROW LEVEL SECURITY;
CREATE POLICY migrator_all ON port_grants TO yb_migrator USING (true) WITH CHECK (true);
