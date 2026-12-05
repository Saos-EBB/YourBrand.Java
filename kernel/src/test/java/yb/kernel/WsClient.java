package yb.kernel;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Test-Client auf {@code java.net.http.WebSocket}: sammelt Text-Frames und den Close-Code. */
final class WsClient implements WebSocket.Listener {

    final BlockingQueue<String> frames = new LinkedBlockingQueue<>();
    final CompletableFuture<Integer> closed = new CompletableFuture<>();
    private final StringBuilder partial = new StringBuilder();
    WebSocket socket;

    /** Verbindet als {@code user} (Test-Resolver, Header X-Test-User) mit {@code origin}. */
    static WsClient connect(HttpClient http, int port, String origin, UUID user) {
        WsClient c = new WsClient();
        WebSocket.Builder b = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5));
        if (origin != null) {
            b.header("Origin", origin);
        }
        if (user != null) {
            b.header("X-Test-User", user.toString());
        }
        c.socket = b.buildAsync(URI.create("ws://localhost:" + port + "/ws"), c).join();
        return c;
    }

    /** Status der abgelehnten Handshake-Antwort. Wirft, wenn das Upgrade klappt. */
    static int rejected(HttpClient http, int port, String origin, UUID user) {
        try {
            WsClient c = connect(http, port, origin, user);
            c.socket.abort();
            throw new AssertionError("Upgrade hätte abgelehnt werden müssen");
        } catch (CompletionException e) {
            if (e.getCause() instanceof WebSocketHandshakeException h) {
                return h.getResponse().statusCode();
            }
            throw e;
        }
    }

    void send(String text) {
        socket.sendText(text, true).join();
    }

    /** Nächster Frame, höchstens 5 s warten. */
    String next() throws InterruptedException {
        String f = frames.poll(5, TimeUnit.SECONDS);
        if (f == null) {
            throw new AssertionError("Kein Frame innerhalb von 5 s");
        }
        return f;
    }

    /** Close-Code vom Server, höchstens 5 s warten. */
    int closeCode() throws Exception {
        return closed.get(5, TimeUnit.SECONDS);
    }

    void close() {
        socket.abort();
    }

    @Override
    public CompletableFuture<?> onText(WebSocket ws, CharSequence data, boolean last) {
        partial.append(data);
        if (last) {
            frames.add(partial.toString());
            partial.setLength(0);
        }
        ws.request(1);
        return null;
    }

    @Override
    public CompletableFuture<?> onClose(WebSocket ws, int statusCode, String reason) {
        closed.complete(statusCode);
        return null;
    }

    @Override
    public void onError(WebSocket ws, Throwable error) {
        closed.completeExceptionally(error);
    }
}
