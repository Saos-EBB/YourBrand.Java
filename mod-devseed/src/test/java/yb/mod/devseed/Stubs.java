package yb.mod.devseed;

import io.javalin.http.Context;
import yb.kernel.http.Principal;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.ports.devseed.SeedAccounts;
import yb.ports.devseed.SeedChat;
import yb.ports.devseed.SeedMedia;
import yb.ports.devseed.SeedProfiles;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Attrappen der Module, die Seed-Ports anbieten (devseed darf kein mod-* kennen). Sie bieten die Ports nur im
 * Mandanten dev an, wie die echten Module. Aufrufe landen in {@link #CALLS}, Konten in der Tabelle {@code auth.users}.
 */
final class Stubs {

    record Publish(UUID user, String name, LocalDate birth, double lat, double lon, List<String> interests, UUID photo) {
    }

    record Message(UUID from, UUID to, String text) {
    }

    static final class Calls {
        final List<String> passwords = new CopyOnWriteArrayList<>();
        final List<Publish> published = new CopyOnWriteArrayList<>();
        final Map<UUID, UUID> photoSet = new ConcurrentHashMap<>();
        final Map<UUID, UUID> photoOwner = new ConcurrentHashMap<>();
        final Map<UUID, byte[]> photos = new ConcurrentHashMap<>();
        final Map<UUID, AtomicInteger> approvalChecks = new ConcurrentHashMap<>();
        final List<Message> messages = new CopyOnWriteArrayList<>();
        final AtomicInteger created = new AtomicInteger();
    }

    static final Calls CALLS = new Calls();

    private Stubs() {
    }

    static final class Auth implements Module {
        @Override
        public String name() {
            return "auth";
        }

        @Override
        public void start(ModuleContext ctx) {
            if ("dev".equals(ctx.tenant().slug())) {
                ctx.provide(SeedAccounts.class, new SeedAccounts() {
                    @Override
                    public UUID createVerified(String handle, String email, String password) {
                        CALLS.passwords.add(password);
                        CALLS.created.incrementAndGet();
                        UUID id = UUID.randomUUID();
                        ctx.db().tx(null, c -> {
                            try (PreparedStatement p = c.prepareStatement("INSERT INTO auth.users (id, handle) VALUES (?, ?)")) {
                                p.setObject(1, id);
                                p.setString(2, handle);
                                p.executeUpdate();
                            }
                            return null;
                        });
                        return id;
                    }

                    @Override
                    public Optional<UUID> findByHandle(String handle) {
                        return ctx.db().tx(null, c -> {
                            try (PreparedStatement p = c.prepareStatement("SELECT id FROM auth.users WHERE handle = ?")) {
                                p.setString(1, handle);
                                try (ResultSet rs = p.executeQuery()) {
                                    return rs.next() ? Optional.of(rs.getObject(1, UUID.class)) : Optional.<UUID>empty();
                                }
                            }
                        });
                    }
                });
            }
            ctx.principalResolver((Context c) -> {
                String raw = c.header("X-Test-User");
                if (raw == null) {
                    return Optional.<Principal>empty();
                }
                UUID id = UUID.fromString(raw);
                return ctx.db().tx(null, conn -> {
                    try (PreparedStatement p = conn.prepareStatement("SELECT role FROM auth.users WHERE id = ?")) {
                        p.setObject(1, id);
                        try (ResultSet rs = p.executeQuery()) {
                            return rs.next() ? Optional.of(new Principal(id, Set.of(rs.getString(1)))) : Optional.<Principal>empty();
                        }
                    }
                });
            });
        }
    }

    static final class Profile implements Module {
        @Override
        public String name() {
            return "profile";
        }

        @Override
        public Set<String> requires() {
            return Set.of("auth", "media");
        }

        @Override
        public void start(ModuleContext ctx) {
            if ("dev".equals(ctx.tenant().slug())) {
                ctx.provide(SeedProfiles.class, new SeedProfiles() {
                    @Override
                    public void publish(UUID user, String displayName, LocalDate birthDate, double lat, double lon,
                                        List<String> interestSlugs, UUID photoIdOrNull) {
                        CALLS.published.add(new Publish(user, displayName, birthDate, lat, lon, interestSlugs, photoIdOrNull));
                    }

                    @Override
                    public boolean isPublished(UUID user) {
                        return CALLS.published.stream().anyMatch(p -> p.user().equals(user));
                    }

                    @Override
                    public boolean hasPhoto(UUID user) {
                        return CALLS.photoSet.containsKey(user);
                    }

                    @Override
                    public void setPhoto(UUID user, UUID photoId) {
                        CALLS.photoSet.put(user, photoId);
                    }
                });
            }
        }
    }

    /** Freigabe erst beim zweiten Abruf: der Wiederholungsweg von {@code devseed.attach_photos} ist so mitgetestet. */
    static final class Media implements Module {
        @Override
        public String name() {
            return "media";
        }

        @Override
        public Set<String> requires() {
            return Set.of("auth");
        }

        @Override
        public void start(ModuleContext ctx) {
            if ("dev".equals(ctx.tenant().slug())) {
                ctx.provide(SeedMedia.class, new SeedMedia() {
                    @Override
                    public UUID importPhoto(UUID owner, byte[] png) {
                        UUID id = UUID.randomUUID();
                        CALLS.photos.put(id, png);
                        CALLS.photoOwner.put(owner, id);
                        return id;
                    }

                    @Override
                    public Optional<UUID> findProfilePhoto(UUID owner) {
                        return Optional.ofNullable(CALLS.photoOwner.get(owner));
                    }

                    @Override
                    public boolean isApproved(UUID file) {
                        return CALLS.approvalChecks.computeIfAbsent(file, k -> new AtomicInteger()).incrementAndGet() >= 2;
                    }
                });
            }
        }
    }

    static final class Connections implements Module {
        @Override
        public String name() {
            return "connections";
        }

        @Override
        public Set<String> requires() {
            return Set.of("auth");
        }

        @Override
        public Set<String> dbPorts() {
            return Set.of("connections.request(uuid, uuid)");
        }

        @Override
        public void start(ModuleContext ctx) {
        }
    }

    static final class Discover implements Module {
        @Override
        public String name() {
            return "discover";
        }

        @Override
        public void start(ModuleContext ctx) {
        }
    }

    static final class Chat implements Module {
        @Override
        public String name() {
            return "chat";
        }

        @Override
        public Set<String> requires() {
            return Set.of("connections");
        }

        @Override
        public void start(ModuleContext ctx) {
            if ("dev".equals(ctx.tenant().slug())) {
                ctx.provide(SeedChat.class, (from, to, text) -> CALLS.messages.add(new Message(from, to, text)));
            }
        }
    }
}
