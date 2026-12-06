-- Test-Attrappe des Moduls profile: Tabelle cards und die View card (gleiche Spalten wie im echten Modul)
CREATE TABLE cards (
    user_id       uuid PRIMARY KEY,
    display_name  text NOT NULL,
    city          text,
    age           integer,
    main_photo_id uuid
);

CREATE VIEW card WITH (security_barrier) AS
    SELECT user_id, display_name, city, age, main_photo_id FROM profile.cards;
