package yb.kernel.events;

/** Event-Zugang eines Moduls, mit fest eingebautem Modulnamen. */
public final class ModuleEvents {

    private final Events events;
    private final String module;

    /** Wird nur vom Kernel erzeugt. */
    public ModuleEvents(Events events, String module) {
        this.events = events;
        this.module = module;
    }

    /** Abonniert einen Event-Typ. Nur in {@code start(ctx)}. */
    public <E extends Record> void on(Class<E> type, EventHandler<E> handler) {
        events.on(module, type, handler);
    }

    /**
     * Synchron in der laufenden {@code db().tx(...)}, auf derselben Verbindung und unter der Rolle dieses Moduls,
     * auch für Abonnenten anderer Module. Wirft ein Abonnent, wird die ganze tx zurückgerollt.
     */
    public <E extends Record> void emit(E event) {
        events.emit(module, event);
    }

    /**
     * Später als Job, eingeplant in der laufenden {@code db().tx(...)}: Bei Rollback passiert nichts.
     * Jeder Abonnent läuft in eigener tx unter eigener Rolle. Abonnenten müssen idempotent sein:
     * Wirft einer, laufen beim Retry alle noch einmal.
     */
    public <E extends Record> void later(E event) {
        events.later(module, event);
    }
}
