package yb.mod.auth;

/**
 * Daten des Jobs {@code auth.mail}. Adresse und Link stehen nicht im Klartext in {@code kernel.scheduled_tasks}:
 * {@code payload} ist {@code to + "\n" + url}, AES-GCM-verschlüsselt (AAD {@code auth.mail.payload:<id>}), Base64.
 */
public record MailJob(String id, String lang, String kind, String payload) {

    static final String VERIFY = "verify";
    static final String EXISTS = "exists";
    static final String DEVICE = "device";
}
