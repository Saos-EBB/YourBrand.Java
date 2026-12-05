package yb.kernel.module;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Was ein Modul über seinen Mandanten wissen darf: Slug, Sprachen und der Ordner der {@code tenant.json}
 * (leer in Tests ohne Ordner). Kein Zugriff auf die restliche Config.
 */
public record TenantInfo(String slug, String defaultLanguage, List<String> languages, Optional<Path> dir) {

    public TenantInfo {
        languages = List.copyOf(languages);
    }
}
