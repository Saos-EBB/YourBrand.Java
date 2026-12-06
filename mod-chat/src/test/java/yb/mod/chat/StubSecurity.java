package yb.mod.chat;

import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.ports.security.ContentFilter;
import yb.ports.security.Verdict;

import java.util.Locale;
import java.util.Set;

/**
 * Ersatz für mod-security (Tabellen und Ports in {@code db/security/001.sql}). Der {@link ContentFilter} kennt zwei
 * Testwörter: "verboten" ergibt BLOCK (Liste {@code drohung}), "werbung" ergibt FLAG (Liste {@code spam}).
 */
public final class StubSecurity implements Module {

    @Override
    public String name() {
        return "security";
    }

    @Override
    public Set<String> dbPorts() {
        return Set.of("security.is_blocked(uuid, uuid)", "security.create_case(text, text, text, uuid, uuid, uuid, jsonb)");
    }

    @Override
    public void start(ModuleContext ctx) {
        ctx.provide(ContentFilter.class, text -> {
            String t = text == null ? "" : text.toLowerCase(Locale.ROOT);
            if (t.contains("verboten")) {
                return new Verdict(Verdict.Kind.BLOCK, "drohung");
            }
            if (t.contains("werbung")) {
                return new Verdict(Verdict.Kind.FLAG, "spam");
            }
            return Verdict.OK;
        });
    }
}
