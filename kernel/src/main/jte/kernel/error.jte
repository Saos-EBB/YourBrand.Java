@param yb.kernel.web.Page page
@param yb.kernel.web.ErrorView model
<h1>${model.status()} ${model.title()}</h1>
@if(model.logId() != null)
    <p>${page.t("kernel.web.log_id")}: <code>${model.logId()}</code></p>
@endif
<p><a href="/">${page.t("kernel.web.error_home")}</a></p>
