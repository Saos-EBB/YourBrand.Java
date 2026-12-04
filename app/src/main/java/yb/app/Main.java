package yb.app;

import yb.kernel.Kernel;
import yb.kernel.config.ConfigException;
import yb.kernel.config.ConfigLoader;
import yb.kernel.config.TenantConfig;

public final class Main {

    public static void main(String[] args) {
        TenantConfig cfg;
        try {
            cfg = ConfigLoader.load(ConfigLoader.pathFromEnv());
        } catch (ConfigException e) {
            System.err.println("Konfigurationsfehler: " + e.getMessage());
            System.exit(1);
            return;
        }
        Kernel.start(cfg);
    }
}
