-- Admin-Warteschlange: die Rolle security darf den Status eines Falls ändern (sonst nichts an cases)
GRANT UPDATE (status) ON cases TO security;
