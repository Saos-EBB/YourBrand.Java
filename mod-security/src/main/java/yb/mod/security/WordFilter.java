package yb.mod.security;

import com.fasterxml.jackson.databind.JsonNode;
import yb.kernel.module.ModuleException;
import yb.ports.security.ContentFilter;
import yb.ports.security.Verdict;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Wortfilter. Text und Wörter werden gleich normalisiert (NFKC, klein, Leetspeak) und in Tokens aus Buchstaben zerlegt,
 * alles andere trennt. Ein Filterwort ist eine Token-Folge und trifft nur ganze Tokens ("ass" nicht in "class").
 */
final class WordFilter implements ContentFilter {

    private static final Pattern NAME = Pattern.compile("^[a-z][a-z0-9_]{1,30}$");

    /** {@code byFirst}: Phrasen nach ihrem ersten Token, damit {@code check} linear in der Textlänge bleibt. */
    private record Filter(String name, boolean block, Map<String, List<List<String>>> byFirst) {
    }

    private final List<Filter> filters;

    private WordFilter(List<Filter> filters) {
        this.filters = filters;
    }

    /** Liest {@code config.security}. Fehler sind Startfehler. */
    static WordFilter parse(JsonNode cfg) {
        JsonNode list = cfg.get("filters");
        if (list == null || list.isNull()) {
            return new WordFilter(List.of());
        }
        if (!list.isArray()) {
            throw new ModuleException("security.filters muss eine Liste sein");
        }
        List<Filter> out = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (JsonNode f : list) {
            if (!f.isObject()) {
                throw new ModuleException("security.filters: jeder Eintrag muss ein Objekt sein");
            }
            JsonNode n = f.get("name");
            if (n == null || !n.isTextual() || !NAME.matcher(n.asText()).matches()) {
                throw new ModuleException("security.filters: name fehlt oder passt nicht auf " + NAME.pattern());
            }
            String name = n.asText();
            if (!names.add(name)) {
                throw new ModuleException("security.filters: name '" + name + "' kommt doppelt vor");
            }
            JsonNode m = f.get("mode");
            if (m == null || !m.isTextual() || !(m.asText().equals("block") || m.asText().equals("flag"))) {
                throw new ModuleException("security.filters '" + name + "': mode muss \"block\" oder \"flag\" sein");
            }
            JsonNode w = f.get("words");
            if (w == null || !w.isArray() || w.isEmpty()) {
                throw new ModuleException("security.filters '" + name + "': words muss eine nicht leere Liste sein");
            }
            List<List<String>> phrases = new ArrayList<>();
            for (JsonNode word : w) {
                if (!word.isTextual() || word.asText().isBlank()) {
                    throw new ModuleException("security.filters '" + name + "': jedes Wort muss ein nicht leerer Text sein");
                }
                List<String> tokens = tokens(word.asText());
                if (tokens.isEmpty()) {
                    throw new ModuleException("security.filters '" + name + "': das Wort enthält keinen Buchstaben");
                }
                phrases.add(tokens);
            }
            Map<String, List<List<String>>> byFirst = new HashMap<>();
            for (List<String> ph : phrases) {
                byFirst.computeIfAbsent(ph.get(0), k -> new ArrayList<>()).add(List.copyOf(ph));
            }
            out.add(new Filter(name, m.asText().equals("block"), Map.copyOf(byFirst)));
        }
        return new WordFilter(List.copyOf(out));
    }

    @Override
    public Verdict check(String text) {
        if (text == null || text.isEmpty() || filters.isEmpty()) {
            return Verdict.OK;
        }
        List<String> tokens = tokens(text);
        if (tokens.isEmpty()) {
            return Verdict.OK;
        }
        for (Filter f : filters) {
            if (f.block() && hits(f, tokens)) {
                return new Verdict(Verdict.Kind.BLOCK, f.name());
            }
        }
        for (Filter f : filters) {
            if (!f.block() && hits(f, tokens)) {
                return new Verdict(Verdict.Kind.FLAG, f.name());
            }
        }
        return Verdict.OK;
    }

    private static boolean hits(Filter f, List<String> tokens) {
        for (int i = 0; i < tokens.size(); i++) {
            List<List<String>> candidates = f.byFirst().get(tokens.get(i));
            if (candidates == null) {
                continue;
            }
            for (List<String> phrase : candidates) {
                if (startsAt(tokens, i, phrase)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean startsAt(List<String> tokens, int i, List<String> phrase) {
        if (i + phrase.size() > tokens.size()) {
            return false;
        }
        for (int j = 1; j < phrase.size(); j++) {
            if (!tokens.get(i + j).equals(phrase.get(j))) {
                return false;
            }
        }
        return true;
    }

    /**
     * NFKC, klein, unsichtbare Zeichen und Kombinationszeichen raus (Zero-Width, Soft Hyphen, Akzente ohne
     * zusammengesetzte Form), kyrillische und griechische Doppelgänger auf Latein, Leetspeak, dann Tokens aus Buchstaben.
     */
    static List<String> tokens(String text) {
        String s = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < s.length(); ) {
            int raw = s.codePointAt(i);
            i += Character.charCount(raw);
            int type = Character.getType(raw);
            if (type == Character.FORMAT || type == Character.NON_SPACING_MARK || type == Character.ENCLOSING_MARK) {
                continue;
            }
            int cp = leet(confusable(raw));
            if (Character.isLetter(cp)) {
                cur.appendCodePoint(cp);
            } else if (cur.length() > 0) {
                out.add(cur.toString());
                cur.setLength(0);
            }
        }
        if (cur.length() > 0) {
            out.add(cur.toString());
        }
        return out;
    }

    private static int leet(int cp) {
        return switch (cp) {
            case '0' -> 'o';
            case '1' -> 'i';
            case '3' -> 'e';
            case '4' -> 'a';
            case '5' -> 's';
            case '7' -> 't';
            case '@' -> 'a';
            default -> cp;
        };
    }

    /** Kleine Auswahl kyrillischer und griechischer Kleinbuchstaben, die wie lateinische aussehen. */
    private static int confusable(int cp) {
        return switch (cp) {
            case 'а', 'α' -> 'a';
            case 'в' -> 'b';
            case 'с', 'ϲ' -> 'c';
            case 'е', 'ε' -> 'e';
            case 'һ' -> 'h';
            case 'і', 'ι' -> 'i';
            case 'ј' -> 'j';
            case 'к', 'κ' -> 'k';
            case 'м' -> 'm';
            case 'н', 'η' -> 'n';
            case 'о', 'ο' -> 'o';
            case 'р', 'ρ' -> 'p';
            case 'ѕ' -> 's';
            case 'т', 'τ' -> 't';
            case 'у', 'υ' -> 'y';
            case 'х', 'χ' -> 'x';
            case 'ν' -> 'v';
            default -> cp;
        };
    }
}
