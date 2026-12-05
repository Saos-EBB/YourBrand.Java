-- kernel.gdpr_requests: Nachweis über Export und Löschung, ohne personenbezogene Inhalte
-- Nur yb_kernel hat Rechte. Module haben keinen Zugriff, ihre Daten behandeln sie über den GdprHook.
-- Die Tabelle hält nur: wer (user_id), was (kind), wann, mit welchen Optionen, welche Module fertig sind.
CREATE TABLE gdpr_requests (
    id           uuid PRIMARY KEY,
    user_id      uuid        NOT NULL,
    kind         text        NOT NULL CHECK (kind IN ('export', 'delete')),
    status       text        NOT NULL CHECK (status IN ('pending', 'done')),
    options      jsonb,
    modules_done text[]      NOT NULL DEFAULT '{}',
    created_at   timestamptz NOT NULL DEFAULT now(),
    done_at      timestamptz
);

-- FORCE: RLS gilt auch für den Owner yb_migrator.
ALTER TABLE gdpr_requests ENABLE ROW LEVEL SECURITY;
ALTER TABLE gdpr_requests FORCE ROW LEVEL SECURITY;

GRANT SELECT, INSERT, UPDATE ON gdpr_requests TO yb_kernel;
CREATE POLICY kernel_all ON gdpr_requests TO yb_kernel USING (true) WITH CHECK (true);
