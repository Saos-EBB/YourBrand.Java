-- erlaubt die Arten art9_orientation, art9_religion, art9_health (ausdrückliche Einwilligung, Art. 9 DSGVO)
ALTER TABLE documents DROP CONSTRAINT documents_kind_check;
ALTER TABLE documents ADD CONSTRAINT documents_kind_check CHECK (kind IN
    ('terms', 'privacy', 'imprint', 'art9_orientation', 'art9_religion', 'art9_health'));
ALTER TABLE consents DROP CONSTRAINT consents_kind_check;
ALTER TABLE consents ADD CONSTRAINT consents_kind_check CHECK (kind IN
    ('terms', 'privacy', 'imprint', 'art9_orientation', 'art9_religion', 'art9_health'));
