package yb.kernel.ws;

import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.websocket.WsContext;
import yb.kernel.http.Principal;

/** Eine eingehende Nachricht an einen {@link WsHandler}: wer, was, und der Weg zurück an diese Verbindung. */
public final class WsCall {

    private final String module;
    private final Principal principal;
    private final JsonNode data;
    private final WsContext ctx;

    WsCall(String module, Principal principal, JsonNode data, WsContext ctx) {
        this.module = module;
        this.principal = principal;
        this.data = data;
        this.ctx = ctx;
    }

    /** Der User der Verbindung, nie {@code null}. */
    public Principal principal() {
        return principal;
    }

    /** {@code data} der Nachricht, {@code NullNode} wenn sie keins hat. Eingabe des Clients, also prüfen. */
    public JsonNode data() {
        return data;
    }

    /** Antwortet an diese Verbindung mit {@code {"type":…,"data":…}}. {@code type} trägt das eigene Präfix. */
    public void reply(String type, Object data) {
        WebSockets.checkType(module, type);
        ctx.send(WebSockets.frame(type, data));
    }
}
