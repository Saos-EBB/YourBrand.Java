@param yb.kernel.web.Page page
<h1>${page.t("auth.reset.title")}</h1>
<p class="auth-intro">${page.t("auth.reset.intro")}</p>
<form method="post" action="/reset">
    <p>
        <label for="auth-reset-email">${page.t("auth.reset.email")}</label>
        <input id="auth-reset-email" name="email" type="email" autocomplete="email" maxlength="254" required>
    </p>
    <button type="submit">${page.t("auth.reset.submit")}</button>
</form>
<p class="auth-switch"><a href="/login">${page.t("auth.reset.back")}</a></p>
