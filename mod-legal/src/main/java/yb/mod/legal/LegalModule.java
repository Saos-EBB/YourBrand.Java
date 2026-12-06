package yb.mod.legal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.javalin.http.HandlerType;
import yb.kernel.gdpr.DeleteOptions;
import yb.kernel.gdpr.GdprHook;
import yb.kernel.http.Access;
import yb.kernel.http.ApiError;
import yb.kernel.http.RouteClass;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.ModuleException;
import yb.kernel.module.TenantInfo;
import yb.kernel.web.Web;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;

/**
 * Versionierte Rechtsdokumente (terms, privacy, imprint) und anhängbare Einwilligungen. Die Dokumente liegen als
 * {@code <tenantDir>/legal/<kind>.<lang>.md} im Repo, der Import legt beim Start neue Versionen an.
 */
public final class LegalModule implements Module {

    static final String CURRENT_VERSIONS = "legal.current_versions()";
    static final String RECORD_CONSENT = "legal.record_consent(uuid, text[])";
    static final String RECORD_OWN_CONSENT = "legal.record_own_consent(text[])";

    @Override
    public String name() {
        return "legal";
    }

    @Override
    public Set<String> dbPorts() {
        return Set.of(CURRENT_VERSIONS, RECORD_CONSENT, RECORD_OWN_CONSENT);
    }

    @Override
    public void start(ModuleContext ctx) {
        TenantInfo tenant = ctx.tenant();
        var dir = tenant.moduleDir().orElseThrow(() -> new ModuleException("Modul legal braucht den Mandanten-Ordner (tenants/<slug>/legal/)"));
        String lang = tenant.defaultLanguage();
        LegalImport.run(ctx.db(), dir, tenant.slug(), lang, tenant.languages());

        for (String kind : LegalImport.KINDS) {
            ctx.route(HandlerType.GET, "/legal/" + kind, RouteClass.LIGHT, Access.PUBLIC, c -> {
                LegalView view = ctx.db().tx(null, con -> load(con, kind, lang));
                if (view == null) {
                    throw new ApiError(404, "legal.not_found");
                }
                Web.render(c, "legal/page.jte", view);
            });
        }

        ctx.gdpr(new GdprHook() {
            @Override
            public JsonNode export(UUID user, Connection c) throws SQLException {
                ArrayNode out = JsonNodeFactory.instance.arrayNode();
                try (PreparedStatement p = c.prepareStatement(
                        "SELECT kind, version, given_at FROM legal.consents WHERE user_id = ? ORDER BY given_at, id")) {
                    p.setObject(1, user);
                    try (ResultSet rs = p.executeQuery()) {
                        while (rs.next()) {
                            out.addObject().put("kind", rs.getString(1)).put("version", rs.getInt(2))
                                    .put("given_at", rs.getObject(3, OffsetDateTime.class).toString());
                        }
                    }
                }
                return out;
            }

            /** Einwilligungen bleiben als Nachweis (Art. 7 Abs. 1 DSGVO), sie hängen nur an der UUID. */
            @Override
            public void delete(UUID user, DeleteOptions opts, Connection c) {
            }
        });
    }

    private static LegalView load(Connection c, String kind, String lang) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "SELECT version, body, published_at FROM legal.documents WHERE kind = ? AND lang = ? "
                        + "ORDER BY version DESC LIMIT 1")) {
            p.setString(1, kind);
            p.setString(2, lang);
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                String date = rs.getObject(3, OffsetDateTime.class).withOffsetSameInstant(ZoneOffset.UTC)
                        .toLocalDate().toString();
                return new LegalView(kind, rs.getInt(1), date, LegalText.paragraphs(rs.getString(2)));
            }
        }
    }
}
