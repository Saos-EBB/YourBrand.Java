package yb.mod.chat;

import io.javalin.http.HandlerType;
import yb.kernel.http.Access;
import yb.kernel.http.RouteClass;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.util.Set;

/**
 * Chat 1:1: Unterhaltungen und verschlüsselte Nachrichten (AES-GCM mit Server-Key, AAD enthält die Nachrichten-Id).
 * Nur mit angenommener Verbindung (connections) und ohne Blockierung (security). Gelesen-Marken, Tippen und Online
 * über WebSocket, Schalter pro User in {@code chat.settings}.
 */
public final class ChatModule implements Module {

    private volatile ChatPresence presence;

    /** Paket-privater Test-Hook: Online-Speicher und Tipp-Limit ({@code forget(user)}, {@code resetTyping(user)}). */
    ChatPresence presence() {
        return presence;
    }

    @Override
    public String name() {
        return "chat";
    }

    @Override
    public Set<String> requires() {
        return Set.of("connections", "profile", "media");
    }

    @Override
    public Set<String> uses() {
        return Set.of("security");
    }

    /**
     * {@code media.share} und {@code media.unshare} geben der Gegenseite Zugriff auf eine eigene Chat-Datei oder nehmen ihn zurück (nur chat darf sie nennen, Review-Regel),
     * {@code media.file_info} liefert die Art der Datei für die Anzeige. Die security-Einträge gelten nur mit aktivem security.
     */
    @Override
    public Set<String> dbUses() {
        return Set.of("connections.is_accepted(uuid, uuid)", "profile.card", "media.claim(uuid, uuid, text)",
                "media.file_info(uuid)", "media.share(uuid, uuid)", "media.unshare(uuid, uuid)", "security.is_blocked(uuid, uuid)",
                "security.create_case(text, text, text, uuid, uuid, uuid, jsonb)");
    }

    @Override
    public void start(ModuleContext ctx) {
        ChatConfig cfg = ChatConfig.parse(ctx.config());
        ChatRoutes routes = new ChatRoutes(ctx, cfg);
        if (ctx.tenant().seedPortsAllowed()) {
            // Nur dev: Nachrichten für das Modul devseed (Review-Regel: nur devseed nutzt den Port).
            ctx.provide(yb.ports.devseed.SeedChat.class, (from, to, text) -> routes.deliver(from, to, null, text));
        }
        ctx.events().on(yb.ports.security.UserBlocked.class, (e, c) -> routes.onBlocked(c, e.blocker(), e.blocked()));
        ctx.gdpr(new ChatGdpr(ctx.crypto().fields()));

        ctx.nav("chat.nav", "/chat", Access.USER, 650, routes::unreadTotal);
        ctx.route(HandlerType.GET, "/chat", RouteClass.NORMAL, Access.USER, routes::overview);
        ChatPresence pr = new ChatPresence();
        this.presence = pr;
        ChatLive live = new ChatLive(ctx, routes, pr);
        ctx.ws("chat.read", live::read);
        ctx.ws("chat.typing", live::typing);
        ctx.ws("chat.ping", live::ping);
        ctx.ws("chat.presence", live::presence);
        ctx.route(HandlerType.GET, "/chat/settings", RouteClass.NORMAL, Access.USER, live::settingsPage);
        ctx.route(HandlerType.POST, "/chat/settings", RouteClass.NORMAL, Access.USER, live::settingsSave);
        ctx.route(HandlerType.GET, "/chat/{otherId}", RouteClass.NORMAL, Access.USER, routes::conversation);
        ctx.route(HandlerType.POST, "/chat/{otherId}/send", RouteClass.NORMAL, Access.USER, routes::send);
        ctx.route(HandlerType.POST, "/chat/messages/{id}/edit", RouteClass.NORMAL, Access.USER, routes::edit);
        ctx.route(HandlerType.POST, "/chat/messages/{id}/delete", RouteClass.NORMAL, Access.USER, routes::delete);
    }
}
