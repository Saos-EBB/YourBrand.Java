package yb.kernel.module;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Was ein Modul über seinen Mandanten wissen darf: Slug, Sprachen und sein eigener Ordner
 * {@code <tenantDir>/<modulname>/} (nie der ganze Mandanten-Ordner). Kein Zugriff auf die restliche Config.
 */
public final class TenantInfo {

    private final String slug;
    private final String defaultLanguage;
    private final List<String> languages;
    private final Path moduleDir;

    /** {@code moduleDir} darf null sein (Tests ohne Ordner). Wird nur vom Kernel erzeugt. */
    public TenantInfo(String slug, String defaultLanguage, List<String> languages, Path moduleDir) {
        this.slug = slug;
        this.defaultLanguage = defaultLanguage;
        this.languages = List.copyOf(languages);
        this.moduleDir = moduleDir;
    }

    public String slug() {
        return slug;
    }

    public String defaultLanguage() {
        return defaultLanguage;
    }

    public List<String> languages() {
        return languages;
    }

    /** Der Ordner {@code <tenantDir>/<modulname>/} des Moduls, leer wenn der Kernel ohne Mandanten-Ordner läuft. */
    public Optional<Path> moduleDir() {
        return Optional.ofNullable(moduleDir);
    }
}
