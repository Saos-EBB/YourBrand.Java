package yb.kernel.module;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Was ein Modul über seinen Mandanten wissen darf: Slug, Sprachen und sein eigener Ordner
 * {@code <tenantDir>/<modulname>/} (nie der ganze Mandanten-Ordner). Kein Zugriff auf die restliche Config.
 */
public final class TenantInfo {

    private final String slug;
    private final String defaultLanguage;
    private final List<String> languages;
    private final Path moduleDir;
    private final String origin;
    private final List<String> trustedProxies;
    private final Set<String> activeModules;

    /** {@code moduleDir} darf null sein (Tests ohne Ordner). Wird nur vom Kernel erzeugt. */
    public TenantInfo(String slug, String defaultLanguage, List<String> languages, Path moduleDir) {
        this(slug, defaultLanguage, languages, moduleDir, null);
    }

    /** Mit dem öffentlichen Origin (erster Eintrag aus {@code http.allowedOrigins}), {@code origin} darf null sein. */
    public TenantInfo(String slug, String defaultLanguage, List<String> languages, Path moduleDir, String origin) {
        this(slug, defaultLanguage, languages, moduleDir, origin, List.of());
    }

    /** Zusätzlich mit {@code http.trustedProxies} (nur zur Information, z. B. für Warnungen beim Start). */
    public TenantInfo(String slug, String defaultLanguage, List<String> languages, Path moduleDir, String origin,
                      List<String> trustedProxies) {
        this(slug, defaultLanguage, languages, moduleDir, origin, trustedProxies, Set.of());
    }

    /** Zusätzlich mit den Namen aller aktiven Module (für {@link #isModuleActive}). */
    public TenantInfo(String slug, String defaultLanguage, List<String> languages, Path moduleDir, String origin,
                      List<String> trustedProxies, Set<String> activeModules) {
        this.activeModules = Set.copyOf(activeModules);
        this.trustedProxies = List.copyOf(trustedProxies);
        this.origin = origin;
        this.slug = slug;
        this.defaultLanguage = defaultLanguage;
        this.languages = List.copyOf(languages);
        this.moduleDir = moduleDir;
    }

    /**
     * Ob Module ihre Seed-Ports (Paket {@code yb.ports.devseed}) anbieten dürfen: nur im Mandanten {@code dev}.
     * Eine Stelle für auth, profile, media, chat und devseed.
     */
    public boolean seedPortsAllowed() {
        return "dev".equals(slug);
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

    /** Der erste Eintrag aus {@code http.allowedOrigins} (ohne Slash am Ende), z. B. für Links in Mails. Leer ohne Eintrag. */
    public Optional<String> origin() {
        if (origin == null) {
            return Optional.empty();
        }
        return Optional.of(origin.endsWith("/") ? origin.substring(0, origin.length() - 1) : origin);
    }

    /** Die Einträge aus {@code http.trustedProxies}, leer wenn keine konfiguriert sind. */
    public List<String> trustedProxies() {
        return trustedProxies;
    }

    /** Ob das Modul in diesem Mandanten aktiv ist (z. B. ein {@code uses()}-Modul). */
    public boolean isModuleActive(String module) {
        return activeModules.contains(module);
    }
}
