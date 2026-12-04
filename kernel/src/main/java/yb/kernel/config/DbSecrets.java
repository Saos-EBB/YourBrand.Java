package yb.kernel.config;

/** DB-Secrets aus Env-Variablen. {@link #toString()} zeigt sie nie. */
public record DbSecrets(String migratorPassword, String kernelPassword, String moduleSecret) {

    @Override
    public String toString() {
        return "DbSecrets[***]";
    }
}
