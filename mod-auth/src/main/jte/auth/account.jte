@param yb.kernel.web.Page page
@param yb.mod.auth.AuthViews.Account model
<div class="page-head"><h1>${page.t("auth.account.title")}</h1></div>
<p id="auth-account-handle" class="muted">${model.handle()}</p>

<section class="group">
<h2>${page.t("auth.account.devices")}</h2>
<ul id="auth-devices" class="row-list">
@for(var d : model.devices())
    <li class="row" data-device="${d.id()}" data-current="${d.current() ? "true" : null}">
        <div class="row-main">
            <span class="row-title">${d.label() == null ? "" : d.label()}</span>
            <span class="row-sub">${page.t("auth.account.lastseen")} <time>${d.lastSeen().length() >= 16 ? d.lastSeen().substring(0, 16).replace('T', ' ') : d.lastSeen()}</time></span>
        </div>
        @if(d.current())<strong class="badge">${page.t("auth.account.current")}</strong>@endif
        <div class="row-actions">
            <form method="post" action="/account/devices/${d.id()}/logout">
                <button type="submit" class="btn-sm btn-ghost">${page.t("auth.account.device_logout")}</button>
            </form>
        </div>
    </li>
@endfor
</ul>
</section>

<section class="group">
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
</section>

<section class="group">
<h2>${page.t("auth.account.export")}</h2>
<p><a class="btn btn-secondary btn-sm" href="/account/export">${page.t("auth.account.export_link")}</a></p>
</section>

@if(model.owner())
<section class="group">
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
</section>
@endif

<section class="group danger">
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
    <button type="submit" class="btn-outline-danger">${page.t("auth.account.delete_submit")}</button>
</form>
</section>
