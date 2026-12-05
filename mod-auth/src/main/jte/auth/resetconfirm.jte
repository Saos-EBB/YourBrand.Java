@param yb.kernel.web.Page page
@param yb.mod.auth.AuthViews.ResetConfirm model
<h1>${page.t("auth.resetconfirm.title")}</h1>
<form method="post" action="/reset/confirm">
    <input type="hidden" name="token" value="${model.token()}">
    <p>
        <label for="auth-reset-password">${page.t("auth.resetconfirm.password")}</label>
        <input id="auth-reset-password" name="password" type="password" autocomplete="new-password" maxlength="1024" required>
    </p>
    <button type="submit">${page.t("auth.resetconfirm.submit")}</button>
</form>
