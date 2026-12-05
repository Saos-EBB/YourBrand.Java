package yb.kernel.http;

import io.javalin.http.Context;

import java.util.Locale;

/** Entscheidet, ob ein Request eine HTML-Seite oder JSON erwartet. */
public final class Negotiation {

    /** Marker-Header, den {@code app.js} bei jedem fetch sendet. Solche Requests bekommen nie eine Fehlerseite. */
    public static final String FETCH_HEADER = "X-Requested-With";
    public static final String FETCH_VALUE = "fetch";

    private Negotiation() {
    }

    /** {@code true}, wenn der Request von {@code app.js} per fetch kommt (Fragment statt ganzer Seite). */
    public static boolean isFetch(Context ctx) {
        return FETCH_VALUE.equals(ctx.header(FETCH_HEADER));
    }

    /**
     * {@code true}, wenn {@code Accept} {@code text/html} ausdrücklich nennt, mit q &gt; 0, und höher einordnet als JSON
     * ({@code application/json}, {@code *+json}): höheres q, bei gleichem q wer zuerst steht. Ein bloßes
     * {@code *}{@code /*} zählt nicht, curl und API-Clients bekommen also problem+json. fetch-Requests nie.
     */
    static boolean prefersHtml(Context ctx) {
        if (isFetch(ctx)) {
            return false;
        }
        String accept = ctx.header("Accept");
        if (accept == null) {
            return false;
        }
        double htmlQ = -1;
        double jsonQ = -1;
        int htmlPos = -1;
        int jsonPos = -1;
        String[] parts = accept.split(",");
        for (int i = 0; i < parts.length; i++) {
            String[] fields = parts[i].split(";");
            String type = fields[0].strip().toLowerCase(Locale.ROOT);
            double q = 1;
            for (int f = 1; f < fields.length; f++) {
                String p = fields[f].strip().toLowerCase(Locale.ROOT);
                if (p.startsWith("q=")) {
                    try {
                        q = Double.parseDouble(p.substring(2));
                    } catch (NumberFormatException e) {
                        q = 0;
                    }
                }
            }
            if (type.equals("text/html") && htmlQ < 0) {
                htmlQ = q;
                htmlPos = i;
            } else if ((type.equals("application/json") || type.endsWith("+json")) && jsonQ < 0) {
                jsonQ = q;
                jsonPos = i;
            }
        }
        if (htmlQ <= 0) {
            return false;
        }
        return jsonQ <= 0 || htmlQ > jsonQ || (htmlQ == jsonQ && htmlPos < jsonPos);
    }
}
