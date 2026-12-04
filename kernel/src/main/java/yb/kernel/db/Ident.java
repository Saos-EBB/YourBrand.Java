package yb.kernel.db;

import yb.kernel.module.ModuleLoader;

/** SQL-Bezeichner (Modul- = Schema- = Rollenname). Kommen nie aus Eingaben, werden trotzdem geprüft und gequotet. */
final class Ident {

    private Ident() {
    }

    static String quote(String name) {
        if (name == null || !ModuleLoader.NAME.matcher(name).matches()) {
            throw new DbException("Ungültiger SQL-Bezeichner: '" + name + "'");
        }
        return "\"" + name + "\"";
    }
}
