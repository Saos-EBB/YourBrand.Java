package yb.app;

import yb.kernel.Kernel;
import yb.kernel.config.ConfigException;
import yb.kernel.config.ConfigLoader;
import yb.kernel.config.DbSecrets;
import yb.kernel.config.TenantConfig;
import yb.kernel.db.DbException;
import yb.kernel.module.ModuleException;

public final class Main {

    public static void main(String[] args) {
        try {
            TenantConfig cfg = ConfigLoader.load(ConfigLoader.pathFromEnv());
            DbSecrets secrets = ConfigLoader.dbSecrets(System.getenv());
            Kernel.start(cfg, secrets);
        } catch (ConfigException | ModuleException | DbException e) {
            System.err.println("Start abgebrochen: " + e.getMessage());
            System.exit(1);
        }
    }
}
