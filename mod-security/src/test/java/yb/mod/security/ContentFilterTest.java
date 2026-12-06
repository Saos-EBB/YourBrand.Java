package yb.mod.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import yb.kernel.module.ModuleException;
import yb.ports.security.ContentFilter;
import yb.ports.security.Verdict;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Wortfilter: Normalisierung, Wortgrenzen, Reihenfolge block vor flag, Config-Fehler (Vertrag PR A). */
class ContentFilterTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static ContentFilter filter(String json) throws Exception {
        return WordFilter.parse(JSON.readTree(json));
    }

    private static final String CFG = """
            {"filters":[
              {"name":"spam","mode":"flag","words":["gratis coins","kostenlos"]},
              {"name":"drohung","mode":"block","words":["umbringen","abstechen"]},
              {"name":"ass","mode":"flag","words":["ass"]}
            ]}""";

    private static Verdict block(String n) {
        return new Verdict(Verdict.Kind.BLOCK, n);
    }

    private static Verdict flag(String n) {
        return new Verdict(Verdict.Kind.FLAG, n);
    }

    @Test
    void okForNullEmptyAndHarmlessText() throws Exception {
        ContentFilter f = filter(CFG);
        assertEquals(Verdict.OK, f.check(null));
        assertEquals(Verdict.OK, f.check(""));
        assertEquals(Verdict.OK, f.check("   "));
        assertEquals(Verdict.OK, f.check("Hallo, wie geht es dir?"));
        assertEquals(Verdict.Kind.OK, f.check("x").kind());
        assertEquals(null, Verdict.OK.list());
    }

    @Test
    void noFiltersConfiguredIsAlwaysOk() throws Exception {
        assertEquals(Verdict.OK, filter("{}").check("umbringen"));
        assertEquals(Verdict.OK, filter("{\"filters\":[]}").check("umbringen"));
    }

    @Test
    void blockAndFlag() throws Exception {
        ContentFilter f = filter(CFG);
        assertEquals(block("drohung"), f.check("ich werde dich umbringen"));
        assertEquals(flag("spam"), f.check("hol dir kostenlos was"));
    }

    @Test
    void caseAndLeetspeak() throws Exception {
        ContentFilter f = filter(CFG);
        assertEquals(block("drohung"), f.check("UMBRINGEN"));
        assertEquals(block("drohung"), f.check("UMBR1NGEN!"));
        assertEquals(block("drohung"), f.check("umbr1ng3n"));
        assertEquals(block("drohung"), f.check("4bst3ch3n"));
        assertEquals(block("drohung"), f.check("@bstechen"));
        assertEquals(block("drohung"), f.check("abs7ech3n"));
        assertEquals(flag("spam"), f.check("k0st3nl05"));
        assertEquals(flag("spam"), f.check("GRATIS C0INS"));
    }

    @Test
    void leetInFilterWordsIsNormalizedToo() throws Exception {
        ContentFilter f = filter("{\"filters\":[{\"name\":\"aa\",\"mode\":\"block\",\"words\":[\"h4ss\"]}]}");
        assertEquals(block("aa"), f.check("hass"));
        assertEquals(block("aa"), f.check("H4SS"));
    }

    @Test
    void nfkcFullwidthAndCompatibilityForms() throws Exception {
        ContentFilter f = filter(CFG);
        // Vollbreite Buchstaben (U+FF55 ...).
        assertEquals(block("drohung"), f.check("ｕｍｂｒｉｎｇｅｎ"));
        assertEquals(block("drohung"), f.check("ＵＭＢＲＩＮＧＥＮ"));
        // Vollbreite Ziffern werden zu ASCII-Ziffern und dann Leetspeak.
        assertEquals(block("drohung"), f.check("ｕｍｂｒ１ｎｇｅｎ"));
        // Ligatur und Hochstellung.
        assertEquals(flag("spam"), f.check("ｋｏｓｔｅｎｌｏｓ"));
    }

    @Test
    void wordBoundariesTokenBased() throws Exception {
        ContentFilter f = filter(CFG);
        assertEquals(Verdict.OK, f.check("class"));
        assertEquals(Verdict.OK, f.check("Klasse Bassist passt"));
        assertEquals(flag("ass"), f.check("you ass"));
        assertEquals(flag("ass"), f.check("ass."));
        assertEquals(flag("ass"), f.check("(ass)"));
        assertEquals(Verdict.OK, f.check("umbringens"));
        assertEquals(Verdict.OK, f.check("verumbringen"));
        // Trennzeichen mitten im Wort machen zwei Tokens: kein Treffer.
        assertEquals(Verdict.OK, f.check("um-bringen"));
        assertEquals(Verdict.OK, f.check("um bringen"));
        assertEquals(Verdict.OK, f.check("um.bringen"));
        // Satzzeichen am Rand sind Grenzen.
        assertEquals(block("drohung"), f.check("\"umbringen\", sagte er"));
        assertEquals(block("drohung"), f.check("…umbringen…"));
        assertEquals(block("drohung"), f.check("nein/umbringen"));
    }

    @Test
    void multiWordPhrases() throws Exception {
        ContentFilter f = filter(CFG);
        assertEquals(flag("spam"), f.check("Gratis Coins!"));
        assertEquals(flag("spam"), f.check("hol dir gratis   coins jetzt"));
        assertEquals(flag("spam"), f.check("gratis\ncoins"));
        assertEquals(flag("spam"), f.check("gratis-coins"));
        assertEquals(Verdict.OK, f.check("coins gratis"));
        assertEquals(Verdict.OK, f.check("gratis und coins"));
        assertEquals(Verdict.OK, f.check("gratis"));
        assertEquals(Verdict.OK, f.check("coins"));
        assertEquals(Verdict.OK, f.check("gratiscoins"));
    }

    @Test
    void blockBeatsFlagRegardlessOfOrderAndFirstBlockListWins() throws Exception {
        ContentFilter f = filter("""
                {"filters":[
                  {"name":"ff1","mode":"flag","words":["foo"]},
                  {"name":"bb1","mode":"block","words":["bar"]},
                  {"name":"bb2","mode":"block","words":["bar","foo"]},
                  {"name":"ff2","mode":"flag","words":["baz"]}]}""");
        assertEquals(block("bb1"), f.check("foo bar"));
        assertEquals(block("bb1"), f.check("bar foo"));
        assertEquals(block("bb2"), f.check("foo"));
        assertEquals(flag("ff2"), f.check("baz"));
        // zwei Flag-Listen: die erste in Config-Reihenfolge
        ContentFilter g = filter("""
                {"filters":[{"name":"xx","mode":"flag","words":["a1"]},{"name":"yy","mode":"flag","words":["a1"]}]}""");
        assertEquals(flag("xx"), g.check("ai"));
    }

    @Test
    void nonLatinLetters() throws Exception {
        ContentFilter f = filter("{\"filters\":[{\"name\":\"rr\",\"mode\":\"block\",\"words\":[\"Привет\",\"straße\"]}]}");
        assertEquals(block("rr"), f.check("привет, мир"));
        assertEquals(block("rr"), f.check("ПРИВЕТ"));
        // ß und ss sind nach toLowerCase verschieden: bewusst kein Treffer, die Liste nennt beide Schreibweisen.
        assertEquals(Verdict.OK, f.check("Die STRASSE"));
        assertEquals(block("rr"), f.check("Die Straße"));
    }

    @Test
    void badConfigIsStartError() {
        String[] bad = {
                "{\"filters\":{}}",
                "{\"filters\":[1]}",
                "{\"filters\":[{\"mode\":\"block\",\"words\":[\"x\"]}]}",
                "{\"filters\":[{\"name\":\"A\",\"mode\":\"block\",\"words\":[\"x\"]}]}",
                "{\"filters\":[{\"name\":\"1a\",\"mode\":\"block\",\"words\":[\"x\"]}]}",
                "{\"filters\":[{\"name\":\"a\",\"mode\":\"block\",\"words\":[\"x\"]}]}",
                "{\"filters\":[{\"name\":\"ab\",\"words\":[\"x\"]}]}",
                "{\"filters\":[{\"name\":\"ab\",\"mode\":\"warn\",\"words\":[\"x\"]}]}",
                "{\"filters\":[{\"name\":\"ab\",\"mode\":\"block\"}]}",
                "{\"filters\":[{\"name\":\"ab\",\"mode\":\"block\",\"words\":[]}]}",
                "{\"filters\":[{\"name\":\"ab\",\"mode\":\"block\",\"words\":[\"\"]}]}",
                "{\"filters\":[{\"name\":\"ab\",\"mode\":\"block\",\"words\":[\"  \"]}]}",
                "{\"filters\":[{\"name\":\"ab\",\"mode\":\"block\",\"words\":[5]}]}",
                "{\"filters\":[{\"name\":\"ab\",\"mode\":\"block\",\"words\":[\"!!!\"]}]}",
                "{\"filters\":[{\"name\":\"ab\",\"mode\":\"block\",\"words\":[\"x\"]},{\"name\":\"ab\",\"mode\":\"flag\",\"words\":[\"y\"]}]}",
        };
        for (String json : bad) {
            assertThrows(ModuleException.class, () -> filter(json), json);
        }
        assertEquals(List.of("ab"), WordFilter.tokens("ab"));
    }

    @Test
    void invisibleCharactersAndCombiningMarksDoNotSplitWords() throws Exception {
        ContentFilter f = filter(CFG);
        assertEquals(block("drohung"), f.check("umb\u200Bringen"));
        assertEquals(block("drohung"), f.check("umb\u00ADringen"));
        assertEquals(block("drohung"), f.check("um\u2060bri\u200Dngen"));
        assertEquals(block("drohung"), f.check("umb\u0301ringen"));
    }

    @Test
    void cyrillicAndGreekLookalikesAreFolded() throws Exception {
        ContentFilter f = filter(CFG);
        assertEquals(block("drohung"), f.check("umbr\u0456ng\u0435n"));   // kyrillisch і und е
        assertEquals(block("drohung"), f.check("umbringe\u03b7"));          // griechisch η
    }

    @Test
    void manyPhrasesAndLongTextStayFast() throws Exception {
        StringBuilder words = new StringBuilder();
        for (int i = 0; i < 5000; i++) {
            words.append(i == 0 ? "" : ",").append("\"wort").append(Integer.toString(i, 26).replaceAll("[0-9]", "x")).append(" ende\"");
        }
        ContentFilter f = filter("{\"filters\":[{\"name\":\"viel\",\"mode\":\"block\",\"words\":[" + words + "]}]}");
        String text = "a ".repeat(500_000);
        long t0 = System.nanoTime();
        assertEquals(Verdict.OK, f.check(text));
        assertTrue(System.nanoTime() - t0 < 2_000_000_000L, "check dauert zu lange");
    }
}
