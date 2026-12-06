@param yb.kernel.web.Page page
@param yb.mod.security.SecurityViews.Cases model
<h1>${page.t("security.admin.title")}</h1>
<nav>
    <a href="/admin/cases">${page.t("security.admin.all")}</a>
    <a href="/admin/cases?kind=report">report</a>
    <a href="/admin/cases?kind=media_review">media_review</a>
    <a href="/admin/cases?kind=filter_hit">filter_hit</a>
    <a href="/admin/cases?kind=admin_action">admin_action</a>
</nav>
@if(model.rows().isEmpty())
<p>${page.t("security.admin.empty")}</p>
@else
<ul>
@for(yb.mod.security.SecurityViews.CaseRow row : model.rows())
    <li data-case="${row.id()}">
        <a href="/admin/cases/${row.id()}">${row.kind()}</a>
        <span>${row.category()}</span>
        <span>${row.module()}</span>
        <time>${row.createdAt()}</time>
    </li>
@endfor
</ul>
@endif
