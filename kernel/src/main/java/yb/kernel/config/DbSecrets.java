package yb.kernel.config;

/** DB-Passwörter aus Env-Variablen. {@link #toString()} zeigt sie nie. */
public record DbSecrets(String migratorPassword, String appPassword) {

    @Override
    public String toString() {
        return "DbSecrets[***]";
    }
}
