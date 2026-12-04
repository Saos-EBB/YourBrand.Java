package yb.kernel.db;

import java.util.UUID;

/** DB-Zugang eines Moduls: tx immer unter der eigenen Rolle, ein fremder Modulname ist nicht möglich. */
public final class ModuleDb {

    private final Db db;
    private final String module;

    /** Wird nur vom Kernel erzeugt. */
    public ModuleDb(Db db, String module) {
        this.db = db;
        this.module = module;
    }

    /** {@code user} landet in {@code app.user_id} (lesbar über {@code kernel.current_user_id()}), darf null sein. */
    public <T> T tx(UUID user, SqlFn<T> fn) {
        return db.tx(module, user, fn);
    }
}
