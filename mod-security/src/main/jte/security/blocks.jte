@param yb.kernel.web.Page page
@param yb.mod.security.SecurityViews.Blocks model
<div class="page-head"><h1>${page.t("security.blocks.title")}</h1></div>
@if(model.blocked().isEmpty())
<div class="empty-card"><p>${page.t("security.blocks.empty")}</p></div>
@else
<div class="group">
<ul class="row-list">
@for(String id : model.blocked())
    <li class="row" data-blocked="${id}">
        <div class="row-main"><span class="row-title">${id}</span></div>
        <form class="row-actions" method="post" action="/security/unblock/${id}">
            <button type="submit" class="btn-sm secondary">${page.t("security.blocks.unblock")}</button>
        </form>
    </li>
@endfor
</ul>
</div>
@endif
