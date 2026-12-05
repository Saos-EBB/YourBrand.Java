package yb.kernel.http;

import io.javalin.http.Context;

/** Rendert die HTML-Fehlerseite für Browser. Ohne sie (Tests) antwortet der Kernel immer mit problem+json. */
@FunctionalInterface
public interface ErrorPages {

    /** {@code title} ist der Text zum Code in der Standardsprache, {@code logId} nur bei 500. */
    String html(Context ctx, int status, String title, String logId);
}
