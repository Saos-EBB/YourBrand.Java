@param yb.kernel.web.Page page
@param yb.mod.chat.ChatViews.Settings model
<link rel="stylesheet" href="${page.asset("chat/chat.css")}">
<div class="page-head">
<h1>${page.t("chat.settings.title")}</h1>
<a class="icon-btn" href="/chat" aria-label="${page.t("chat.back")}" title="${page.t("chat.back")}"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><use href="#i-back"/></svg></a>
</div>
<div class="form-card">
<form method="post" action="/chat/settings">
    <p><label><input type="checkbox" name="read_receipts" value="on" checked="${model.readReceipts()}"> ${page.t("chat.settings.read_receipts")}</label></p>
    <p><label><input type="checkbox" name="typing" value="on" checked="${model.typing()}"> ${page.t("chat.settings.typing")}</label></p>
    <p><label><input type="checkbox" name="online" value="on" checked="${model.online()}"> ${page.t("chat.settings.online")}</label></p>
    <p class="muted">${page.t("chat.settings.hint")}</p>
    <button type="submit">${page.t("chat.settings.save")}</button>
</form>
</div>
