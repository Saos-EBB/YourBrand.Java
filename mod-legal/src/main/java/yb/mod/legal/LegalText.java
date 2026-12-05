package yb.mod.legal;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Zerlegt einen Dokumenttext in Absätze (Leerzeile) und Zeilen. Kein Markdown, die Ausgabe maskiert jte. */
final class LegalText {

    private static final Pattern BLANK_LINE = Pattern.compile("\n(?:[ \t]*\n)+");

    private LegalText() {
    }

    static List<List<String>> paragraphs(String body) {
        String text = body.replace("\r\n", "\n").replace('\r', '\n').strip();
        List<List<String>> result = new ArrayList<>();
        if (text.isEmpty()) {
            return result;
        }
        for (String block : BLANK_LINE.split(text)) {
            List<String> lines = new ArrayList<>();
            for (String line : block.split("\n", -1)) {
                lines.add(line.stripTrailing());
            }
            result.add(lines);
        }
        return result;
    }
}
