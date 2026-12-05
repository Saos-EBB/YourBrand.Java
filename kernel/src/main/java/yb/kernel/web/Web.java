package yb.kernel.web;

import io.javalin.http.Context;
import yb.kernel.http.Http;
import yb.kernel.module.ModuleException;

/**
 * Seiten aus Handlern von Modulen. Das Template liegt in {@code src/main/jte/<modul>/…} und bekommt zwei Parameter:
 *
 * <pre>{@code
 * @param yb.kernel.web.Page page
 * @param demo.HelloModel model
 * <h1>${page.t("demo.hello")} ${model.name()}</h1>
 * }</pre>
 *
 * <pre>{@code
 * ctx.route(HandlerType.GET, "/demo/page", RouteClass.NORMAL, Access.PUBLIC,
 *         c -> Web.render(c, "demo/page.jte", new HelloModel("Welt")));
 * }</pre>
 */
public final class Web {

    private Web() {
    }

    /**
     * Rendert {@code template} ({@code <modul>/<name>.jte}, das Modul der Route muss das Präfix sein) mit {@code model}
     * und setzt die Antwort. Ein normaler Aufruf bekommt die Seite im Layout des Kernels (Navigation, Fußzeile), ein
     * Request von {@code app.js} ({@code X-Requested-With: fetch}) nur das Fragment. Der Status bleibt, wie der Handler
     * ihn gesetzt hat. jte maskiert jede {@code ${…}}-Ausgabe für HTML, {@code $unsafe{…}} nie mit Modeldaten benutzen.
     *
     * @throws ModuleException außerhalb einer Modul-Route oder bei einem Template mit fremdem Präfix
     */
    public static void render(Context ctx, String template, Object model) {
        WebRuntime web = ctx.attribute(WebRuntime.ATTR);
        String module = Http.module(ctx).orElse(null);
        if (web == null || module == null) {
            throw new ModuleException("Web.render geht nur in einem Handler einer Modul-Route");
        }
        web.render(ctx, module, template, model);
    }
}
