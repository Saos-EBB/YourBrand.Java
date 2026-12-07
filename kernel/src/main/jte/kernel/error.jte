@param yb.kernel.web.Page page
@param yb.kernel.web.ErrorView model
<section class="error-page">
    <h1>${model.status()} ${model.title()}</h1>
    @if(model.logId() != null)
        <p class="muted">${page.t("kernel.web.log_id")}: <code>${model.logId()}</code></p>
    @endif
    <p><a class="btn btn-primary" href="/">${page.t("kernel.web.error_home")}</a></p>
</section>
