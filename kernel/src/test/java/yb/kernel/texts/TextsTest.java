package yb.kernel.texts;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import yb.kernel.config.TenantConfig;
import yb.kernel.module.ModuleException;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Texte aus einem eigenen Classpath-Ordner, damit jeder Test seine Dateien selbst schreibt. */
class TextsTest {

    private static final TenantConfig.Texts DE_EN = new TenantConfig.Texts("de", List.of("de", "en"));

    @TempDir
    Path dir;
    private ListAppender<ILoggingEvent> log;

    @BeforeEach
    void captureLog() {
        log = new ListAppender<>();
        log.start();
        ((Logger) LoggerFactory.getLogger(Texts.class)).addAppender(log);
    }

    @AfterEach
    void releaseLog() {
        ((Logger) LoggerFactory.getLogger(Texts.class)).detachAppender(log);
    }

    @Test
    void foreignPrefixFailsStart() throws Exception {
        write("texts/chat/de.properties", "chat.send=Senden\nshop.buy=Kaufen\n");

        ModuleException e = assertThrows(ModuleException.class, () -> load(List.of("chat"), null));
        assertTrue(e.getMessage().contains("Texte von 'chat': Key 'shop.buy' hat ein fremdes Präfix, erlaubt ist chat."),
                e.getMessage());
    }

    @Test
    void kernelMayOnlyUseItsPrefixes() throws Exception {
        write("texts/kernel/de.properties", "http.x=X\nws.y=Y\nkernel.z=Z\n");
        assertEquals("X", load(List.of(), null).get("de", "http.x"));

        write("texts/kernel/de.properties", "chat.x=X\n");
        ModuleException e = assertThrows(ModuleException.class, () -> load(List.of(), null));
        assertTrue(e.getMessage().contains("Texte von 'kernel': Key 'chat.x' hat ein fremdes Präfix"), e.getMessage());
    }

    @Test
    void overrideReplacesKeyAndUnknownOverrideWarns() throws Exception {
        write("texts/chat/de.properties", "chat.send=Senden\nchat.cancel=Abbrechen\n");
        write("texts/chat/en.properties", "chat.send=Send\nchat.cancel=Cancel\n");
        Path overrides = Files.createDirectories(dir.resolve("tenant/texts"));
        Files.writeString(overrides.resolve("de.properties"), "chat.send=Abschicken\nchat.sedn=Tippfehler\n",
                StandardCharsets.UTF_8);

        Texts texts = load(List.of("chat"), overrides);

        assertEquals("Abschicken", texts.get("de", "chat.send"));
        assertEquals("Abbrechen", texts.get("de", "chat.cancel"));
        assertEquals("Send", texts.get("en", "chat.send"));
        assertEquals("chat.sedn", texts.get("de", "chat.sedn"), "unbekannter Override darf keinen Key anlegen");
        assertTrue(warnings().stream().anyMatch(w -> w.contains("unbekannter Key 'chat.sedn'")), warnings().toString());
    }

    @Test
    void missingInLanguageFallsBackToDefaultWithOneWarning() throws Exception {
        write("texts/chat/de.properties", "chat.a=A\nchat.b=B\nchat.c=C\n");
        write("texts/chat/en.properties", "chat.a=A-en\n");

        Texts texts = load(List.of("chat"), null);

        assertEquals("A-en", texts.get("en", "chat.a"));
        assertEquals("B", texts.get("en", "chat.b"));
        assertEquals("C", texts.get("fr", "chat.c"), "unbekannte Sprache → Standardsprache");
        List<String> missing = warnings().stream().filter(w -> w.startsWith("Texte 'en'")).toList();
        assertEquals(List.of("Texte 'en': 2 Keys fehlen gegenüber 'de', z. B. chat.b, chat.c"), missing);
    }

    @Test
    void keyMissingInDefaultFailsStart() throws Exception {
        write("texts/chat/de.properties", "chat.a=A\n");
        write("texts/chat/en.properties", "chat.a=A\nchat.only_en=Only\n");

        ModuleException e = assertThrows(ModuleException.class, () -> load(List.of("chat"), null));
        assertTrue(e.getMessage().contains("Texte 'en': 1 Keys fehlen in der Standardsprache 'de', z. B. chat.only_en"),
                e.getMessage());
    }

    @Test
    void unknownKeyReturnsKeyAndWarnsOnce() throws Exception {
        Texts texts = load(List.of(), null);

        assertEquals("chat.nope", texts.get("de", "chat.nope"));
        assertEquals("chat.nope", texts.get("en", "chat.nope"));
        assertEquals(1, warnings().stream().filter(w -> w.contains("'chat.nope'")).count());
    }

    /** UTF-8 und Apostroph: Properties.load(Reader) mit UTF-8, kein MessageFormat. */
    @Test
    void placeholdersKeepApostrophesAndUmlauts() throws Exception {
        write("texts/chat/de.properties", "chat.hello=Grüß dich, {0}! Gib's {1} – {0} hat {2} nicht.\n");

        Texts texts = load(List.of("chat"), null);

        assertEquals("Grüß dich, Anna! Gib's Bert – Anna hat {2} nicht.", texts.get("de", "chat.hello", "Anna", "Bert"));
        assertEquals("Grüß dich, {0}! Gib's {1} – {0} hat {2} nicht.", texts.get("de", "chat.hello"));
    }

    @Test
    void formatOnlyReplacesNumericPlaceholders() {
        assertEquals("a {x} {} {-1} {00} {01} b", Texts.format("a {x} {} {-1} {00} {01} {0}", "b"));
        assertEquals("{0", Texts.format("{0", "b"));
        assertEquals("$1\\", Texts.format("{0}", "$1\\"));
    }

    @Test
    void sameKeyFromTwoSourcesFailsStart() throws Exception {
        // Ein Modul namens http darf http.* vergeben und kollidiert dann mit dem Kernel.
        write("texts/kernel/de.properties", "http.x=X\n");
        write("texts/http/de.properties", "http.x=Y\n");

        ModuleException e = assertThrows(ModuleException.class, () -> load(List.of("http"), null));
        assertTrue(e.getMessage().contains("Text-Key http.x ist doppelt: 'kernel' und 'http'"), e.getMessage());
    }

    @Test
    void sameFileTwiceOnClasspathFailsStart() throws Exception {
        Path a = Files.createDirectories(dir.resolve("a/texts/chat"));
        Path b = Files.createDirectories(dir.resolve("b/texts/chat"));
        Files.writeString(a.resolve("de.properties"), "chat.a=A\n");
        Files.writeString(b.resolve("de.properties"), "chat.a=B\n");
        try (URLClassLoader loader = new URLClassLoader(
                new URL[]{dir.resolve("a").toUri().toURL(), dir.resolve("b").toUri().toURL()}, null)) {
            ModuleException e = assertThrows(ModuleException.class,
                    () -> Texts.load(loader, Map.of("chat", loader), DE_EN, null));
            assertTrue(e.getMessage().contains("texts/chat/de.properties liegen mehrfach im Classpath"), e.getMessage());
        }
    }

    @Test
    void overrideFilesForUnknownLanguageOrWithoutSuffixWarn() throws Exception {
        write("texts/chat/de.properties", "chat.a=A\n");
        Path overrides = Files.createDirectories(dir.resolve("tenant/texts"));
        Files.writeString(overrides.resolve("fr.properties"), "chat.a=Le A\n");
        Files.writeString(overrides.resolve("de.property"), "chat.a=Tippfehler\n");

        Texts texts = load(List.of("chat"), overrides);

        assertEquals("A", texts.get("de", "chat.a"));
        assertTrue(warnings().stream().anyMatch(w -> w.contains("Sprache 'fr' steht nicht in texts.languages")),
                warnings().toString());
        assertTrue(warnings().stream().anyMatch(w -> w.contains("de.property endet nicht auf .properties")),
                warnings().toString());
    }

    @Test
    void nullLanguageMeansDefault() throws Exception {
        write("texts/chat/de.properties", "chat.a=A\n");
        write("texts/chat/en.properties", "chat.a=A-en\n");

        assertEquals("A", load(List.of("chat"), null).get(null, "chat.a"));
    }

    /** Die echten Kernel-Texte: de und en haben dieselben Keys, und jeder Code, den der Kernel ausgibt, hat einen Text. */
    @Test
    void kernelTextsCoverAllCodesInBothLanguages() throws Exception {
        Set<String> de = keys("texts/kernel/de.properties");
        Set<String> en = keys("texts/kernel/en.properties");
        assertEquals(de, en);
        assertTrue(de.containsAll(Set.of("http.bad_request", "http.unauthorized", "http.forbidden", "http.not_found",
                "http.method_not_allowed", "http.conflict", "http.too_large", "http.internal", "http.overloaded",
                "ws.origin_forbidden", "ws.too_many_connections", "ws.restarting", "ws.bad_message", "ws.unknown_type",
                "ws.internal", "ws.rate_limited", "ws.text_only", "ws.disconnected", "ws.idle")), de.toString());
        Texts.load(Map.of(), DE_EN, null); // lädt ohne Fehler
    }

    private static Set<String> keys(String resource) throws Exception {
        Properties p = new Properties();
        try (var in = Texts.class.getClassLoader().getResourceAsStream(resource)) {
            p.load(new java.io.InputStreamReader(in, StandardCharsets.UTF_8));
        }
        return p.stringPropertyNames();
    }

    private Texts load(List<String> modules, Path overrides) throws Exception {
        try (URLClassLoader loader = new URLClassLoader(new URL[]{dir.resolve("cp").toUri().toURL()}, null)) {
            Map<String, ClassLoader> loaders = new LinkedHashMap<>();
            modules.forEach(m -> loaders.put(m, loader));
            return Texts.load(loader, loaders, DE_EN, overrides);
        }
    }

    private void write(String resource, String content) throws Exception {
        Path file = dir.resolve("cp").resolve(resource);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private List<String> warnings() {
        return log.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }
}
