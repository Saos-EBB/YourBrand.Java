package yb.mod.demo;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

/** Vorlage für neue Module: liest seinen Config-Block und loggt eine Zeile. */
public final class DemoModule implements Module {

    private static final Logger LOG = LoggerFactory.getLogger(DemoModule.class);

    @Override
    public String name() {
        return "demo";
    }

    @Override
    public void start(ModuleContext ctx) {
        String greeting = ctx.config().path("greeting").asText("hallo");
        LOG.info("{} sagt {}", ctx.moduleName(), greeting);
    }
}
