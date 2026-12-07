@param yb.kernel.web.Page page
@param yb.mod.auth.AuthViews.Register model
<h1>${page.t("auth.register.title")}</h1>
<form method="post" action="/register">
    <p>
        <label for="auth-handle">${page.t("auth.register.handle")}</label>
        <input id="auth-handle" name="handle" type="text" autocomplete="username" minlength="3" maxlength="24" pattern="[a-zA-Z0-9_]{3,24}" required>
    </p>
    <p>
        <label for="auth-email">${page.t("auth.register.email")}</label>
        <input id="auth-email" name="email" type="email" autocomplete="email" maxlength="254" required>
    </p>
    <p>
        <label for="auth-password">${page.t("auth.register.password")}</label>
        <input id="auth-password" name="password" type="password" autocomplete="new-password" minlength="12" maxlength="128" required>
    </p>
    <p class="auth-consent">
        <input id="auth-consent" name="consent" type="checkbox" value="on" required>
        <label for="auth-consent">${page.t("auth.register.consent")} <a href="/legal/terms">${page.t("auth.register.terms")}</a>, <a href="/legal/privacy">${page.t("auth.register.privacy")}</a></label>
    </p>
    @if(model.setup() != null)
        <input type="hidden" name="setup" value="${model.setup()}">
    @endif
    <button type="submit">${page.t("auth.register.submit")}</button>
</form>
<p class="auth-switch">${page.t("auth.register.haveaccount")} <a href="/login">${page.t("auth.register.login")}</a></p>
