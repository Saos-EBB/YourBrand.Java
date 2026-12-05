@param yb.kernel.web.Page page
@param yb.mod.auth.AuthViews.Message model
<h1>${page.t(model.titleKey())}</h1>
<p id="auth-device-removed">${page.t(model.textKey())}</p>
<p><a href="/">${page.t("auth.deviceremoved.continue")}</a></p>
