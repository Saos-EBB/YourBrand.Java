-- gibt der Rolle profile EXECUTE auf interests_of: die Seiten zeigen damit die Interessen fremder Profile (die RLS auf user_interests verbirgt sie)
GRANT EXECUTE ON FUNCTION interests_of(uuid) TO profile;
