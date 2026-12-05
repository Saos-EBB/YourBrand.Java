package yb.kernel.web;

import gg.jte.CodeResolver;
import gg.jte.ContentType;
import gg.jte.TemplateEngine;
import gg.jte.output.StringOutput;
import gg.jte.resolve.DirectoryCodeResolver;
import yb.kernel.config.ConfigException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Die jte-Engine des Kernels, HTML-escaped ({@code ContentType.Html}). Prod: die beim Bauen erzeugten Klassen
 * ({@code jte-maven-plugin}, Pfad {@code <modul>/…}). Dev ({@code http.devTemplates}): Quellen aus dem Arbeitsordner
 * ({@code kernel/src/main/jte}, {@code mod-<name>/src/main/jte}), bei Änderung neu übersetzt.
 */
final class Templates {

    private final TemplateEngine engine;

    private Templates(TemplateEngine engine) {
        this.engine = engine;
    }

    /** Die vorübersetzten Templates aus dem Classpath, die von allen Modulen und dem Kernel in einem Loader. */
    static Templates precompiled() {
        return new Templates(TemplateEngine.createPrecompiled(ContentType.Html));
    }

    /**
     * Templates aus den Quellordnern, relativ zu {@code workDir}: {@code kernel} nach {@code kernel/src/main/jte},
     * Modul X nach {@code mod-X/src/main/jte}. Die Klassen landen in einem temporären Ordner (Temp-Verzeichnis des Systems, ein Shutdown-Hook löscht ihn rekursiv). Der Kernel-Ordner muss
     * existieren, sonst wurde nicht im Repo-Root gestartet.
     */
    static Templates dev(Path workDir, Collection<String> modules) {
        Map<String, CodeResolver> roots = new HashMap<>();
        Path kernelDir = workDir.resolve("kernel/src/main/jte");
        if (!Files.isDirectory(kernelDir)) {
            throw new ConfigException("http.devTemplates: " + kernelDir.toAbsolutePath()
                    + " fehlt, devTemplates braucht das Repo-Root als Arbeitsordner");
        }
        roots.put("kernel", new DirectoryCodeResolver(kernelDir));
        for (String m : modules) {
            Path dir = workDir.resolve("mod-" + m + "/src/main/jte");
            if (Files.isDirectory(dir)) {
                roots.put(m, new DirectoryCodeResolver(dir));
            }
        }
        try {
            Path classes = Files.createTempDirectory("yb-jte-");
            // deleteOnExit löscht keine gefüllten Ordner, deshalb ein Shutdown-Hook, der rekursiv aufräumt.
            Runtime.getRuntime().addShutdownHook(new Thread(() -> deleteRecursively(classes)));
            return new Templates(TemplateEngine.create(new ByModule(roots), classes, ContentType.Html,
                    Templates.class.getClassLoader()));
        } catch (IOException e) {
            throw new ConfigException("http.devTemplates: temporärer Ordner nicht anlegbar: " + e.getMessage());
        }
    }

    private static void deleteRecursively(Path dir) {
        try (var files = Files.walk(dir)) {
            files.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException | RuntimeException e) {
            // beim Beenden nichts mehr zu tun
        }
    }

    /** Rendert das Template {@code name} ({@code <modul>/….jte}) mit den benannten Parametern zu HTML. */
    String render(String name, Map<String, Object> params) {
        StringOutput out = new StringOutput();
        engine.render(name, params, out);
        return out.toString();
    }

    /** Wählt über das erste Pfadsegment (den Modulnamen) den Quellordner des Moduls. */
    private record ByModule(Map<String, CodeResolver> roots) implements CodeResolver {

        private CodeResolver root(String name) {
            int slash = name.indexOf('/');
            return slash < 0 ? null : roots.get(name.substring(0, slash));
        }

        @Override
        public String resolve(String name) {
            CodeResolver r = root(name);
            return r == null ? null : r.resolve(name);
        }

        @Override
        public boolean exists(String name) {
            CodeResolver r = root(name);
            return r != null && r.exists(name);
        }

        @Override
        public long getLastModified(String name) {
            CodeResolver r = root(name);
            return r == null ? 0 : r.getLastModified(name);
        }

        @Override
        public List<String> resolveAllTemplateNames() {
            return roots.values().stream().flatMap(r -> r.resolveAllTemplateNames().stream()).toList();
        }
    }
}
