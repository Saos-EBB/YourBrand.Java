@param yb.kernel.web.Page page
@param yb.mod.demo.DemoView model
<h1>${page.t("demo.title")}</h1>
<p>${page.t("demo.intro")}</p>
<form method="post" action="/demo/greet" data-post="/demo/greet" data-target="#demo-target">
    <label for="demo-name">${page.t("demo.name.label")}</label>
    <input id="demo-name" name="name" type="text" autocomplete="name" maxlength="50" required value="${model.name()}">
    <button type="submit">${page.t("demo.submit")}</button>
</form>
<div id="demo-target" aria-live="polite">
    @if(model.name() != null)
        @template.demo.greet(page = page, model = model)
    @endif
</div>
