package yb.app;

import yb.kernel.Kernel;
import yb.kernel.config.ConfigException;
import yb.kernel.config.ConfigLoader;
import yb.kernel.config.TenantConfig;
import yb.kernel.module.ModuleException;

public final class Main {

    public static void main(String[] args) {
        try {
            TenantConfig cfg = ConfigLoader.load(ConfigLoader.pathFromEnv());
            Kernel.start(cfg);
        } catch (ConfigException e) {
            System.err.println("Konfigurationsfehler: " + e.getMessage());
            System.exit(1);
        } catch (ModuleException e) {
            System.err.println("Modulfehler: " + e.getMessage());
            System.exit(1);
        }
    }
}
