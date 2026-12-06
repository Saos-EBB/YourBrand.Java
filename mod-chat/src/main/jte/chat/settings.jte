@param yb.kernel.web.Page page
@param yb.mod.chat.ChatViews.Settings model
<h1>${page.t("chat.settings.title")}</h1>
<p><a href="/chat">${page.t("chat.back")}</a></p>
<form method="post" action="/chat/settings">
    <p><label><input type="checkbox" name="read_receipts" value="on" checked="${model.readReceipts()}"> ${page.t("chat.settings.read_receipts")}</label></p>
    <p><label><input type="checkbox" name="typing" value="on" checked="${model.typing()}"> ${page.t("chat.settings.typing")}</label></p>
    <p><label><input type="checkbox" name="online" value="on" checked="${model.online()}"> ${page.t("chat.settings.online")}</label></p>
    <p>${page.t("chat.settings.hint")}</p>
    <button type="submit">${page.t("chat.settings.save")}</button>
</form>
