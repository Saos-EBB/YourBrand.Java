@param yb.kernel.web.Page page
<h1>${page.t("auth.logout.title")}</h1>
<form method="post" action="/logout">
    <button type="submit">${page.t("auth.logout.submit")}</button>
</form>
