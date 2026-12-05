package yb.kernel.gdpr;

import java.util.UUID;

/**
 * Der Port des Kernels für Export und Löschung ({@code ctx.port(GdprService.class)}), gedacht für das Modul auth.
 * Bewusst schmal: Hooks registriert nur der Kernel für das jeweilige Modul (siehe {@code ModuleContext.gdpr}).
 * Aufrufer prüfen vorher selbst, dass der User das darf.
 */
public interface GdprService {

    /**
     * ZIP mit {@code <modul>.json} pro Modul mit Hook und {@code manifest.json}. Alles entsteht im Speicher,
     * der Export hat also die Größe der Daten des Users. Wirft ein Hook, gibt es keine Bytes. Nicht in einer tx aufrufen.
     */
    byte[] export(UUID user);

    /**
     * Legt eine Löschanfrage an und plant den Job {@code kernel.gdpr_delete} in derselben tx. Gibt es für den User
     * schon eine offene Anfrage, kommt deren Id zurück. Nicht in einer tx aufrufen.
     */
    UUID requestDelete(UUID user, DeleteOptions opts);
}
