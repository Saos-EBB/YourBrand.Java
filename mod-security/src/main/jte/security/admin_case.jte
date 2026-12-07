@param yb.kernel.web.Page page
@param yb.mod.security.SecurityViews.CaseDetail model
<div class="page-head"><h1>${page.t("security.admin.case")}</h1><a class="btn btn-secondary btn-sm" href="/admin/cases">${page.t("security.admin.back")}</a></div>
<section class="group">
<dl class="kv kv-wide">
    <dt>${page.t("security.admin.f.kind")}</dt><dd>${model.kind()}</dd>
    <dt>${page.t("security.admin.f.category")}</dt><dd>${model.category()}</dd>
    <dt>${page.t("security.admin.f.source")}</dt><dd>${model.source()}</dd>
    <dt>${page.t("security.admin.f.module")}</dt><dd>${model.module()}</dd>
    <dt>${page.t("security.admin.f.ref_id")}</dt><dd>${model.refId()}</dd>
    <dt>${page.t("security.admin.f.subject_id")}</dt><dd>${model.subjectId()}</dd>
    <dt>${page.t("security.admin.f.reporter_id")}</dt><dd>${model.reporterId()}</dd>
    <dt>${page.t("security.admin.f.status")}</dt><dd>${model.status()}</dd>
    <dt>${page.t("security.admin.f.created_at")}</dt><dd>${model.createdAt()}</dd>
    @if(model.note() != null)
    <dt>${page.t("security.admin.f.note")}</dt><dd>${model.note()}</dd>
    @endif
</dl>
</section>
@if("photo".equals(model.mediaKind()))
<div class="group media-preview"><img data-media="${model.refId()}" src="/media/${model.refId()}" alt=""></div>
@elseif("audio".equals(model.mediaKind()))
<div class="group media-preview"><audio data-media="${model.refId()}" controls src="/media/${model.refId()}"></audio></div>
@elseif("video".equals(model.mediaKind()))
<div class="group media-preview"><video data-media="${model.refId()}" controls src="/media/${model.refId()}"></video></div>
@endif
<section class="group">
<h2>${page.t("security.admin.events")}</h2>
<ul class="row-list">
@for(yb.mod.security.SecurityViews.Event e : model.events())
    <li class="row" data-event="${e.action()}">
        <div class="row-main"><span class="row-title">${e.action()}</span><span class="row-sub">${e.actorId()}</span><span>${e.reason()}</span></div>
        <time class="row-sub">${e.at()}</time>
    </li>
@endfor
</ul>
</section>
@if(model.open())
<section class="group">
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
</section>
@endif
