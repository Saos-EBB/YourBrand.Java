package yb.kernel.ws;

/** Behandelt eingehende Nachrichten eines {@code type}. Registriert über {@code ctx.ws(type, handler)}. */
@FunctionalInterface
public interface WsHandler {

    void handle(WsCall call) throws Exception;
}
