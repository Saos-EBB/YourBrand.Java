package yb.kernel.texts;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.config.TenantConfig;
import yb.kernel.module.ModuleException;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Texte aller Module pro Sprache. Jedes Modul liefert {@code texts/<modul>/<sprache>.properties} im Classpath,
 * der Kernel {@code texts/kernel/}. Ein Mandant überschreibt einzelne Keys in {@code <tenant-dir>/texts/<sprache>.properties}.
 * Platzhalter {@code {0}}, {@code {1}} … werden einfach ersetzt, ohne {@code MessageFormat} (das frisst Apostrophe).
 */
public final class Texts {

    private static final Logger LOG = LoggerFactory.getLogger(Texts.class);
    public static final String KERNEL = "kernel";
    /** Präfixe, die der Kernel vergeben darf. */
    private static final List<String> KERNEL_PREFIXES = List.of("http.", "ws.", "kernel.", "storage.");
    private static final int SHOWN_MISSING = 5;
    private static final String SUFFIX = ".properties";

    private final String defaultLanguage;
    private final Map<String, Map<String, String>> byLanguage;
    private final Set<String> warnedMissing = ConcurrentHashMap.newKeySet();

    private Texts(String defaultLanguage, Map<String, Map<String, String>> byLanguage) {
        this.defaultLanguage = defaultLanguage;
        this.byLanguage = byLanguage;
    }

    /**
     * Lädt und prüft die Texte des Kernels und der {@code modules}, jedes Modul über seinen eigenen ClassLoader
     * (Modulname → Loader). {@code overrides} ist der Ordner mit den Overrides des Mandanten, {@code null} oder nicht
     * vorhanden heißt: keine.
     */
    public static Texts load(Map<String, ClassLoader> modules, TenantConfig.Texts cfg, Path overrides) {
        return load(Texts.class.getClassLoader(), modules, cfg, overrides);
    }

    /** Wie oben, mit eigenem Loader für die Kernel-Texte (Tests). */
    static Texts load(ClassLoader kernel, Map<String, ClassLoader> modules, TenantConfig.Texts cfg, Path overrides) {
        Map<String, ClassLoader> sources = new LinkedHashMap<>();
        sources.put(KERNEL, kernel);
        sources.putAll(modules);
        Map<String, Map<String, String>> byLanguage = new HashMap<>();
        for (String lang : cfg.languages()) {
            Map<String, String> texts = new HashMap<>();
            Map<String, String> owner = new HashMap<>();
            for (Map.Entry<String, ClassLoader> s : sources.entrySet()) {
                String source = s.getKey();
                Properties p = read(s.getValue(), "texts/" + source + "/" + lang + ".properties");
                for (String key : p.stringPropertyNames()) {
                    checkPrefix(source, key);
                    String other = owner.putIfAbsent(key, source);
                    if (other != null) {
                        throw new ModuleException("Text-Key " + key + " ist doppelt: '" + other + "' und '" + source + "'");
                    }
                    texts.put(key, p.getProperty(key));
                }
            }
            byLanguage.put(lang, texts);
        }
        Map<String, String> defaults = byLanguage.get(cfg.defaultLanguage());
        applyOverrides(byLanguage, defaults.keySet(), cfg, overrides);
        for (String lang : cfg.languages()) {
            Map<String, String> texts = byLanguage.get(lang);
            Set<String> notInDefault = new TreeSet<>(texts.keySet());
            notInDefault.removeAll(defaults.keySet());
            if (!notInDefault.isEmpty()) {
                throw new ModuleException("Texte '" + lang + "': " + notInDefault.size() + " Keys fehlen in der Standardsprache '"
                        + cfg.defaultLanguage() + "', z. B. " + first(notInDefault));
            }
            Set<String> missing = new TreeSet<>(defaults.keySet());
            missing.removeAll(texts.keySet());
            if (!missing.isEmpty()) {
                LOG.warn("Texte '{}': {} Keys fehlen gegenüber '{}', z. B. {}", lang, missing.size(), cfg.defaultLanguage(),
                        first(missing));
            }
        }
        Map<String, Map<String, String>> frozen = new HashMap<>();
        byLanguage.forEach((lang, texts) -> frozen.put(lang, Map.copyOf(texts)));
        return new Texts(cfg.defaultLanguage(), Map.copyOf(frozen));
    }

    private static void checkPrefix(String source, String key) {
        boolean ok = source.equals(KERNEL)
                ? KERNEL_PREFIXES.stream().anyMatch(key::startsWith)
                : key.startsWith(source + ".");
        if (!ok) {
            String allowed = source.equals(KERNEL) ? String.join(", ", KERNEL_PREFIXES) : source + ".";
            throw new ModuleException("Texte von '" + source + "': Key '" + key + "' hat ein fremdes Präfix, erlaubt ist "
                    + allowed);
        }
    }

    /** Ein Override gilt nur für Keys, die es in der Standardsprache gibt. Alles andere ist vermutlich ein Tippfehler. */
    private static void applyOverrides(Map<String, Map<String, String>> byLanguage, Set<String> known,
                                       TenantConfig.Texts cfg, Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return;
        }
        try (var files = Files.list(dir)) {
            for (Path file : files.sorted().toList()) {
                String name = file.getFileName().toString();
                if (!name.endsWith(SUFFIX)) {
                    LOG.warn("Text-Overrides: {} endet nicht auf {}, ignoriert", file, SUFFIX);
                    continue;
                }
                String lang = name.substring(0, name.length() - SUFFIX.length());
                Map<String, String> texts = byLanguage.get(lang);
                if (texts == null) {
                    LOG.warn("Text-Overrides {}: Sprache '{}' steht nicht in texts.languages, ignoriert", file, lang);
                    continue;
                }
                Properties p = new Properties();
                try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    p.load(r);
                }
                for (String key : new TreeSet<>(p.stringPropertyNames())) {
                    if (known.contains(key)) {
                        texts.put(key, p.getProperty(key));
                    } else {
                        LOG.warn("Text-Override {}: unbekannter Key '{}', ignoriert", file, key);
                    }
                }
            }
        } catch (IOException e) {
            throw new ModuleException("Text-Overrides in " + dir + " nicht lesbar: " + e.getMessage(), e);
        }
    }

    /** Genau eine Datei pro Pfad: Liegt sie zweimal im Classpath, könnte eine die andere still ersetzen. */
    private static Properties read(ClassLoader loader, String resource) {
        Properties p = new Properties();
        try {
            List<URL> urls = Collections.list(loader.getResources(resource));
            if (urls.isEmpty()) {
                return p;
            }
            if (urls.size() > 1) {
                throw new ModuleException("Texte " + resource + " liegen mehrfach im Classpath: " + urls);
            }
            try (InputStream in = urls.getFirst().openStream(); Reader r = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                p.load(r);
            }
        } catch (IOException e) {
            throw new ModuleException("Texte " + resource + " nicht lesbar: " + e.getMessage(), e);
        }
        return p;
    }

    private static String first(Set<String> keys) {
        return String.join(", ", keys.stream().limit(SHOWN_MISSING).toList()) + (keys.size() > SHOWN_MISSING ? ", …" : "");
    }

    public String defaultLanguage() {
        return defaultLanguage;
    }

    /**
     * Der Text zu {@code key} in {@code lang} ({@code null} = Standardsprache), sonst in der Standardsprache, sonst der Key selbst (mit einer Warnung
     * pro Key). {@code {0}}, {@code {1}} … werden durch {@code args} ersetzt, alles andere bleibt, wie es ist.
     * Ohne {@code args} kommt der Text unverändert, mit Platzhaltern.
     */
    public String get(String lang, String key, Object... args) {
        Objects.requireNonNull(key, "key");
        String text = lang == null ? null : byLanguage.getOrDefault(lang, Map.of()).get(key);
        if (text == null) {
            text = byLanguage.get(defaultLanguage).get(key);
        }
        if (text == null) {
            if (warnedMissing.add(key)) {
                LOG.warn("Text-Key '{}' gibt es nicht, verwendet wird der Key selbst", key);
            }
            text = key;
        }
        return args.length == 0 ? text : format(text, args);
    }

    /**
     * Ersetzt {@code {n}} durch {@code args[n]}, {@code n} ist 0–999 in ASCII-Ziffern ohne führende Null.
     * Ein Index ohne Argument bleibt stehen, alles andere auch.
     */
    static String format(String text, Object... args) {
        StringBuilder out = new StringBuilder(text.length());
        int i = 0;
        while (i < text.length()) {
            char ch = text.charAt(i);
            int close = ch == '{' ? text.indexOf('}', i + 1) : -1;
            if (close > i + 1 && close - i <= 4 && isIndex(text.substring(i + 1, close))) {
                int index = Integer.parseInt(text.substring(i + 1, close));
                if (index < args.length) {
                    out.append(args[index]);
                    i = close + 1;
                    continue;
                }
            }
            out.append(ch);
            i++;
        }
        return out.toString();
    }

    private static boolean isIndex(String s) {
        if (s.length() > 1 && s.charAt(0) == '0') {
            return false;
        }
        return s.chars().allMatch(c -> c >= '0' && c <= '9');
    }
}
