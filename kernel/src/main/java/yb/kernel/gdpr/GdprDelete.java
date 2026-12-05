package yb.kernel.gdpr;

import java.util.UUID;

/** Daten des Jobs {@code kernel.gdpr_delete}: nur die Id der Anfrage. User und Optionen stehen in der Tabelle. */
record GdprDelete(UUID requestId) {
}
