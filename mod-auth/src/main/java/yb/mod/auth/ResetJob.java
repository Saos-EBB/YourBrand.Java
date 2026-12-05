package yb.mod.auth;

/**
 * Daten des Jobs {@code auth.reset_request}. Die Adresse steht nicht im Klartext in {@code kernel.scheduled_tasks}:
 * {@code payload} ist die Adresse, AES-GCM-verschlüsselt (AAD {@code auth.reset.payload:<id>}), Base64.
 */
public record ResetJob(String id, String lang, String payload) {
}
