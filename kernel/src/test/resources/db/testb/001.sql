-- Tabelle t für testb
CREATE TABLE t (
    id int PRIMARY KEY,
    v  text NOT NULL
);
GRANT SELECT ON t TO testb;
INSERT INTO t VALUES (1, 'b');
