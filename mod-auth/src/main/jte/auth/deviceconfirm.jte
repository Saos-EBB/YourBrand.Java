@param yb.kernel.web.Page page
@param yb.mod.auth.AuthViews.DeviceConfirm model
<h1>${page.t("auth.deviceconfirm.title")}</h1>
<p>${page.t("auth.deviceconfirm.intro")}</p>
<form method="post" action="/device/confirm">
    <input type="hidden" name="token" value="${model.token()}">
    <button type="submit">${page.t("auth.deviceconfirm.submit")}</button>
</form>
