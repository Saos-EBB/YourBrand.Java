@param yb.kernel.web.Page page
@param yb.mod.security.SecurityViews.CaseDetail model
<h1>${page.t("security.admin.case")}</h1>
<p><a href="/admin/cases">${page.t("security.admin.back")}</a></p>
<dl>
    <dt>kind</dt><dd>${model.kind()}</dd>
    <dt>category</dt><dd>${model.category()}</dd>
    <dt>source</dt><dd>${model.source()}</dd>
    <dt>module</dt><dd>${model.module()}</dd>
    <dt>ref_id</dt><dd>${model.refId()}</dd>
    <dt>subject_id</dt><dd>${model.subjectId()}</dd>
    <dt>reporter_id</dt><dd>${model.reporterId()}</dd>
    <dt>status</dt><dd>${model.status()}</dd>
    <dt>created_at</dt><dd>${model.createdAt()}</dd>
    @if(model.note() != null)
    <dt>note</dt><dd>${model.note()}</dd>
    @endif
</dl>
@if("photo".equals(model.mediaKind()))
<img data-media="${model.refId()}" src="/media/${model.refId()}" alt="">
@elseif("audio".equals(model.mediaKind()))
<audio data-media="${model.refId()}" controls src="/media/${model.refId()}"></audio>
@elseif("video".equals(model.mediaKind()))
<video data-media="${model.refId()}" controls src="/media/${model.refId()}"></video>
@endif
<h2>${page.t("security.admin.events")}</h2>
<ul>
@for(yb.mod.security.SecurityViews.Event e : model.events())
    <li data-event="${e.action()}">
        <span>${e.action()}</span>
        <span>${e.actorId()}</span>
        <span>${e.reason()}</span>
        <time>${e.at()}</time>
    </li>
@endfor
</ul>
@if(model.open())
<form method="post" action="/admin/cases/${model.id()}/action">
    <label for="admin-action">${page.t("security.admin.action")}</label>
    <select id="admin-action" name="action">
        <option value="strike">${page.t("security.admin.strike")}</option>
        <option value="ban_temp">${page.t("security.admin.ban_temp")}</option>
        <option value="ban_perma">${page.t("security.admin.ban_perma")}</option>
        @if(model.reviewable())
        <option value="approve">${page.t("security.admin.approve")}</option>
        <option value="reject">${page.t("security.admin.reject")}</option>
        @endif
        <option value="close">${page.t("security.admin.close")}</option>
    </select>
    <label for="admin-days">${page.t("security.admin.days")}</label>
    <input id="admin-days" name="days" type="number" min="1" max="3650">
    <label for="admin-reason">${page.t("security.admin.reason")}</label>
    <textarea id="admin-reason" name="reason" maxlength="1000" required></textarea>
    <button type="submit">${page.t("security.admin.submit")}</button>
</form>
@endif
