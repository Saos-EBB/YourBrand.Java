@param yb.kernel.web.Page page
@param yb.mod.security.SecurityViews.Cases model
<div class="page-head"><h1>${page.t("security.admin.title")}</h1></div>
<nav class="seg seg-wrap">
    <a href="/admin/cases">${page.t("security.admin.all")}</a>
    <a href="/admin/cases?kind=report">${page.t("security.admin.kind.report")}</a>
    <a href="/admin/cases?kind=media_review">${page.t("security.admin.kind.media_review")}</a>
    <a href="/admin/cases?kind=filter_hit">${page.t("security.admin.kind.filter_hit")}</a>
    <a href="/admin/cases?kind=admin_action">${page.t("security.admin.kind.admin_action")}</a>
</nav>
@if(model.rows().isEmpty())
<div class="empty-card"><p>${page.t("security.admin.empty")}</p></div>
@else
<div class="group">
<ul class="row-list">
@for(yb.mod.security.SecurityViews.CaseRow row : model.rows())
    <li class="row" data-case="${row.id()}" data-kind="${row.kind()}">
        <div class="row-main">
            <a href="/admin/cases/${row.id()}">${page.t("security.admin.kind." + row.kind())}</a>
            <span class="row-sub">${row.category()} · ${row.module()}</span>
        </div>
        <time class="row-sub">${row.createdAt().length() >= 16 ? row.createdAt().substring(0, 16).replace('T', ' ') : row.createdAt()}</time>
    </li>
@endfor
</ul>
</div>
@endif
