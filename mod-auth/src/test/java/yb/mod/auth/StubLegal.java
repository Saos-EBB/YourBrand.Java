package yb.mod.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import yb.kernel.gdpr.DeleteOptions;
import yb.kernel.gdpr.GdprHook;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.sql.Connection;
import java.util.Set;
import java.util.UUID;

/** Ersatz für mod-legal in Tests (die echten Migrationen liegen in src/test/resources/db/legal). */
public final class StubLegal implements Module {

    @Override
    public String name() {
        return "legal";
    }

    @Override
    public Set<String> dbPorts() {
        return Set.of("legal.current_versions()", "legal.record_consent(uuid, text[])");
    }

    @Override
    public void start(ModuleContext ctx) {
        // Wie das echte legal: Export liefert die Einwilligungen, Löschen lässt sie stehen (Nachweis).
        ctx.gdpr(new GdprHook() {
            @Override
            public JsonNode export(UUID user, Connection c) {
                return JsonNodeFactory.instance.objectNode().put("stub", "legal");
            }

            @Override
            public void delete(UUID user, DeleteOptions opts, Connection c) {
            }
        });
    }
}
