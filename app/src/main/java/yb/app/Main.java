package yb.app;

import yb.kernel.Kernel;
import yb.kernel.config.ConfigException;
import yb.kernel.config.ConfigLoader;
import yb.kernel.config.DbSecrets;
import yb.kernel.config.TenantConfig;
import yb.kernel.crypto.Crypto;
import yb.kernel.db.DbException;
import yb.kernel.module.ModuleException;

import java.nio.file.Path;

public final class Main {

    public static void main(String[] args) {
        try {
            Path path = ConfigLoader.pathFromEnv();
            TenantConfig cfg = ConfigLoader.load(path);
            DbSecrets secrets = ConfigLoader.dbSecrets(System.getenv());
            Crypto crypto = Crypto.fromEnv(System.getenv());
            Kernel.start(cfg, secrets, crypto, path.toAbsolutePath().getParent());
        } catch (ConfigException | ModuleException | DbException e) {
            System.err.println("Start abgebrochen: " + e.getMessage());
            System.exit(1);
        }
    }
}
