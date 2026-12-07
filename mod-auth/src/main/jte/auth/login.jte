@param yb.kernel.web.Page page
<h1>${page.t("auth.login.title")}</h1>
<form method="post" action="/login">
    <p>
        <label for="auth-login">${page.t("auth.login.login")}</label>
        <input id="auth-login" name="login" type="text" autocomplete="username" maxlength="254" required>
    </p>
    <p>
        <span class="label-row"><label for="auth-password">${page.t("auth.login.password")}</label><a href="/reset">${page.t("auth.login.forgot")}</a></span>
        <input id="auth-password" name="password" type="password" autocomplete="current-password" maxlength="1024" required>
    </p>
    <button type="submit">${page.t("auth.login.submit")}</button>
</form>
<p class="auth-switch">${page.t("auth.login.noaccount")} <a href="/register">${page.t("auth.login.register")}</a></p>
