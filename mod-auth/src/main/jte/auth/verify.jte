@param yb.kernel.web.Page page
@param yb.mod.auth.AuthViews.Verify model
<h1>${page.t("auth.verify.title")}</h1>
<p>${page.t("auth.verify.intro")}</p>
<form method="post" action="/verify">
    <input type="hidden" name="token" value="${model.token()}">
    <button type="submit">${page.t("auth.verify.submit")}</button>
</form>
