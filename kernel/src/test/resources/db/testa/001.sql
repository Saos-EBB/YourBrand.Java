-- Tabelle t für testa
CREATE TABLE t (
    id int PRIMARY KEY,
    v  text NOT NULL
);
GRANT SELECT, INSERT, DELETE ON t TO testa;
INSERT INTO t VALUES (1, 'a');
