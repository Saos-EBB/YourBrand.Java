-- legt chat.conversations, messages, hidden und settings mit RLS an (nur Teilnehmer sehen und ändern ihre Zeilen)
CREATE TABLE conversations (
    a_id        uuid NOT NULL REFERENCES auth.users (id),
    b_id        uuid NOT NULL REFERENCES auth.users (id),
    a_read_upto uuid,
    b_read_upto uuid,
    created_at  timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (a_id, b_id),
    CHECK (a_id < b_id)
);
CREATE INDEX conversations_b_id_idx ON conversations (b_id);

-- id ist eine uuidv7 aus Java (die AAD des Textes enthält sie). body_enc NULL = für alle gelöscht (deleted_at gesetzt).
CREATE TABLE messages (
    id         uuid PRIMARY KEY,
    a_id       uuid NOT NULL,
    b_id       uuid NOT NULL,
    sender_id  uuid NOT NULL REFERENCES auth.users (id),
    body_enc   bytea,
    media_id   uuid REFERENCES media.files (id) ON DELETE SET NULL,
    edited_at  timestamptz,
    deleted_at timestamptz,
    FOREIGN KEY (a_id, b_id) REFERENCES conversations (a_id, b_id),
    CHECK (sender_id IN (a_id, b_id)),
    CHECK ((deleted_at IS NULL) = (body_enc IS NOT NULL))
);
CREATE INDEX messages_conv_idx ON messages (a_id, b_id, id DESC);
CREATE INDEX messages_sender_idx ON messages (sender_id);
CREATE INDEX messages_media_idx ON messages (media_id) WHERE media_id IS NOT NULL;

CREATE TABLE hidden (
    user_id    uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,
    message_id uuid NOT NULL REFERENCES messages (id) ON DELETE CASCADE,
    PRIMARY KEY (user_id, message_id)
);

CREATE TABLE settings (
    user_id       uuid PRIMARY KEY REFERENCES auth.users (id) ON DELETE CASCADE,
    read_receipts boolean NOT NULL DEFAULT true,
    typing        boolean NOT NULL DEFAULT true,
    online        boolean NOT NULL DEFAULT true
);

-- Rechte: so wenig wie möglich. Geändert werden nur Lesemarken, Text, Bild und Löschmarke einer Nachricht.
GRANT SELECT, INSERT ON conversations TO chat;
GRANT UPDATE (a_read_upto, b_read_upto) ON conversations TO chat;
GRANT SELECT, INSERT ON messages TO chat;
GRANT UPDATE (body_enc, media_id, edited_at, deleted_at) ON messages TO chat;
GRANT SELECT, INSERT, DELETE ON hidden TO chat;
GRANT SELECT, INSERT, UPDATE, DELETE ON settings TO chat;

-- RLS: Teilnehmer sehen die Unterhaltung, nur der Absender ändert eine Nachricht. Der Eigentümer ist ausgenommen.
ALTER TABLE conversations ENABLE ROW LEVEL SECURITY;
CREATE POLICY conversations_select ON conversations FOR SELECT TO chat
    USING (kernel.current_user_id() IN (a_id, b_id));
CREATE POLICY conversations_insert ON conversations FOR INSERT TO chat
    WITH CHECK (kernel.current_user_id() IN (a_id, b_id));
CREATE POLICY conversations_update ON conversations FOR UPDATE TO chat
    USING (kernel.current_user_id() IN (a_id, b_id)) WITH CHECK (kernel.current_user_id() IN (a_id, b_id));

ALTER TABLE messages ENABLE ROW LEVEL SECURITY;
CREATE POLICY messages_select ON messages FOR SELECT TO chat
    USING (kernel.current_user_id() IN (a_id, b_id));
CREATE POLICY messages_insert ON messages FOR INSERT TO chat
    WITH CHECK (sender_id = kernel.current_user_id() AND kernel.current_user_id() IN (a_id, b_id));
CREATE POLICY messages_update ON messages FOR UPDATE TO chat
    USING (sender_id = kernel.current_user_id()) WITH CHECK (sender_id = kernel.current_user_id());

ALTER TABLE hidden ENABLE ROW LEVEL SECURITY;
CREATE POLICY hidden_select ON hidden FOR SELECT TO chat USING (user_id = kernel.current_user_id());
-- Ausblenden nur für Nachrichten, die der User selbst sehen darf (RLS von messages gilt in der Unterabfrage).
CREATE POLICY hidden_insert ON hidden FOR INSERT TO chat
    WITH CHECK (user_id = kernel.current_user_id() AND EXISTS (SELECT 1 FROM chat.messages m WHERE m.id = message_id));
CREATE POLICY hidden_delete ON hidden FOR DELETE TO chat USING (user_id = kernel.current_user_id());

ALTER TABLE settings ENABLE ROW LEVEL SECURITY;
CREATE POLICY settings_select ON settings FOR SELECT TO chat USING (user_id = kernel.current_user_id());
CREATE POLICY settings_insert ON settings FOR INSERT TO chat WITH CHECK (user_id = kernel.current_user_id());
CREATE POLICY settings_update ON settings FOR UPDATE TO chat
    USING (user_id = kernel.current_user_id()) WITH CHECK (user_id = kernel.current_user_id());
CREATE POLICY settings_delete ON settings FOR DELETE TO chat USING (user_id = kernel.current_user_id());
