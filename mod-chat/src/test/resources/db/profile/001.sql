-- Test-Attrappe von profile. Testtabelle: cards(user_id, display_name, city, age, main_photo_id); View card (Port) darüber
CREATE TABLE cards (
    user_id       uuid PRIMARY KEY,
    display_name  text NOT NULL,
    city          text,
    age           integer,
    main_photo_id uuid
);

CREATE VIEW card WITH (security_barrier) AS
    SELECT user_id, display_name, city, age, main_photo_id FROM profile.cards;
