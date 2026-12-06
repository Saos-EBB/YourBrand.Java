package yb.mod.chat;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import java.time.Duration;
import java.util.UUID;

/**
 * Wer zuletzt gepingt hat (TTL 70 s) und das Tipp-Limit (1 pro 2 s pro Absender). Nur im Speicher, pro JVM.
 * Paket-privater Test-Hook über {@code ChatModule.presence()}: {@link #forget(UUID)} lässt einen User sofort "offline" werden.
 */
final class ChatPresence {

    static final Duration TTL = Duration.ofSeconds(70);
    static final Duration PRESENCE_GAP = Duration.ofSeconds(3);
    static final Duration TYPING_GAP = Duration.ofSeconds(2);

    private final Cache<UUID, Boolean> online = Caffeine.newBuilder().maximumSize(200_000).expireAfterWrite(TTL).build();
    private final Cache<UUID, Boolean> typing = Caffeine.newBuilder().maximumSize(200_000).expireAfterWrite(TYPING_GAP).build();

    private final Cache<UUID, Boolean> asked = Caffeine.newBuilder().maximumSize(200_000).expireAfterWrite(PRESENCE_GAP).build();

    /** true, wenn der User jetzt eine Presence-Abfrage stellen darf (1 pro 3 s). */
    boolean allowPresence(UUID user) {
        return asked.asMap().putIfAbsent(user, Boolean.TRUE) == null;
    }

    /** Test-Hook: das Presence-Limit des Users zurücksetzen. */
    void resetPresence(UUID user) {
        asked.invalidate(user);
    }

    /** Nicht verbrauchende Vorprüfung: läuft das 2-s-Fenster noch? */
    boolean typingBlocked(UUID user) {
        return typing.getIfPresent(user) != null;
    }

    void ping(UUID user) {
        online.put(user, Boolean.TRUE);
    }

    boolean isOnline(UUID user) {
        return online.getIfPresent(user) != null;
    }

    /** Test-Hook: der User gilt ab sofort als nicht gepingt (TTL abgelaufen). */
    void forget(UUID user) {
        online.invalidate(user);
    }

    /** Test-Hook: das Tipp-Limit des Absenders zurücksetzen (statt 2 s zu warten). */
    void resetTyping(UUID user) {
        typing.invalidate(user);
    }

    /** true, wenn der Absender jetzt ein Tipp-Signal senden darf (und merkt sich das). */
    boolean allowTyping(UUID user) {
        return typing.asMap().putIfAbsent(user, Boolean.TRUE) == null;
    }
}
