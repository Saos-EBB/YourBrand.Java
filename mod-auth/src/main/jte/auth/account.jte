@param yb.kernel.web.Page page
@param yb.mod.auth.AuthViews.Account model
<h1>${page.t("auth.account.title")}</h1>
<p id="auth-account-handle">${model.handle()}</p>

<h2>${page.t("auth.account.devices")}</h2>
<ul id="auth-devices">
@for(var d : model.devices())
    <li data-device="${d.id()}" data-current="${d.current() ? "true" : null}">
        <span>${d.label() == null ? "" : d.label()}</span>
        <span>${page.t("auth.account.lastseen")} ${d.lastSeen()}</span>
        @if(d.current())<strong>${page.t("auth.account.current")}</strong>@endif
        <form method="post" action="/account/devices/${d.id()}/logout">
            <button type="submit">${page.t("auth.account.device_logout")}</button>
        </form>
    </li>
@endfor
</ul>

<h2>${page.t("auth.account.password")}</h2>
<form method="post" action="/account/password">
    <p>
        <label for="auth-old-password">${page.t("auth.account.old_password")}</label>
        <input id="auth-old-password" name="old" type="password" autocomplete="current-password" maxlength="1024" required>
    </p>
    <p>
        <label for="auth-new-password">${page.t("auth.account.new_password")}</label>
        <input id="auth-new-password" name="password" type="password" autocomplete="new-password" maxlength="1024" required>
    </p>
    <button type="submit">${page.t("auth.account.password_submit")}</button>
</form>

<h2>${page.t("auth.account.export")}</h2>
<p><a href="/account/export">${page.t("auth.account.export_link")}</a></p>

<h2>${page.t("auth.account.delete")}</h2>
<p>${page.t("auth.account.delete_intro")}</p>
<form method="post" action="/account/delete">
    <p>
        <label for="auth-delete-password">${page.t("auth.account.delete_password")}</label>
        <input id="auth-delete-password" name="password" type="password" autocomplete="current-password" maxlength="1024" required>
    </p>
    <p>
        <label><input type="checkbox" name="delete_content" checked> ${page.t("auth.account.delete_content")}</label>
    </p>
    <button type="submit">${page.t("auth.account.delete_submit")}</button>
</form>
@if(model.owner())

<h2>${page.t("auth.account.admin")}</h2>
<form method="post" action="/account/admin">
    <p>
        <label for="auth-admin-handle">${page.t("auth.account.admin_handle")}</label>
        <input id="auth-admin-handle" name="handle" type="text" maxlength="24" required>
    </p>
    <p>
        <label><input type="radio" name="action" value="grant" checked> ${page.t("auth.account.admin_grant")}</label>
        <label><input type="radio" name="action" value="revoke"> ${page.t("auth.account.admin_revoke")}</label>
    </p>
    <button type="submit">${page.t("auth.account.admin_submit")}</button>
</form>
@endif
