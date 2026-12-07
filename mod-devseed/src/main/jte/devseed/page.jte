@param yb.kernel.web.Page page
@param yb.mod.devseed.DevseedView model
<div class="page-head"><h1>${page.t("devseed.title")}</h1></div>
<section class="group">
<p>${page.t("devseed.intro")}</p>
<p class="muted" data-seed-users>${page.t("devseed.count", model.found(), model.expected())}</p>
<div class="stack-actions">
@if(model.connections())
    <form method="post" action="/devseed/like-me">
        <button type="submit" class="btn-sm">${page.t("devseed.like_me")}</button>
    </form>
    <form method="post" action="/devseed/matches">
        <button type="submit" class="btn-sm">${page.t(model.chat() ? "devseed.matches_chat" : "devseed.matches")}</button>
    </form>
@else
    <p class="muted">${page.t("devseed.no_connections")}</p>
@endif
</div>
</section>
