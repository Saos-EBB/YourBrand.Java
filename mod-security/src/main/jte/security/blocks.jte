@param yb.kernel.web.Page page
@param yb.mod.security.SecurityViews.Blocks model
<h1>${page.t("security.blocks.title")}</h1>
@if(model.blocked().isEmpty())
<p>${page.t("security.blocks.empty")}</p>
@else
<ul>
@for(String id : model.blocked())
    <li data-blocked="${id}">
        <span>${id}</span>
        <form method="post" action="/security/unblock/${id}">
            <button type="submit">${page.t("security.blocks.unblock")}</button>
        </form>
    </li>
@endfor
</ul>
@endif
