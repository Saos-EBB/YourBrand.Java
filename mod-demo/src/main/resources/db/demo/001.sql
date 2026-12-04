-- Beispiel-Tabelle
CREATE TABLE hello (
    id   bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    text text NOT NULL
);

-- Explizit: Owner der Tabelle ist yb_migrator. Die Modul-Rolle demo hat ohne diesen
-- GRANT keinen Zugriff, und yb_app bekommt ihn nur über SET ROLE demo in tx().
GRANT SELECT, INSERT ON hello TO demo;
