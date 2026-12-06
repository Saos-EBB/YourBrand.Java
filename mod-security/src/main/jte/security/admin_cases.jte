@param yb.kernel.web.Page page
@param yb.mod.security.SecurityViews.Cases model
<h1>${page.t("security.admin.title")}</h1>
<nav>
    <a href="/admin/cases">${page.t("security.admin.all")}</a>
    <a href="/admin/cases?kind=report">${page.t("security.admin.kind.report")}</a>
    <a href="/admin/cases?kind=media_review">${page.t("security.admin.kind.media_review")}</a>
    <a href="/admin/cases?kind=filter_hit">${page.t("security.admin.kind.filter_hit")}</a>
    <a href="/admin/cases?kind=admin_action">${page.t("security.admin.kind.admin_action")}</a>
</nav>
@if(model.rows().isEmpty())
<p>${page.t("security.admin.empty")}</p>
@else
<ul>
@for(yb.mod.security.SecurityViews.CaseRow row : model.rows())
    <li data-case="${row.id()}" data-kind="${row.kind()}">
        <a href="/admin/cases/${row.id()}">${page.t("security.admin.kind." + row.kind())}</a>
        <span>${row.category()}</span>
        <span>${row.module()}</span>
        <time>${row.createdAt()}</time>
    </li>
@endfor
</ul>
@endif
