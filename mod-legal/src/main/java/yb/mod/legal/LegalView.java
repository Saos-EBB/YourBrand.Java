package yb.mod.legal;

import java.util.List;

/** Model der Dokument-Seite: {@code paragraphs} sind Absätze, jeder eine Liste von Zeilen (reiner Text, kein HTML). */
public record LegalView(String kind, int version, String date, List<List<String>> paragraphs) {
}
