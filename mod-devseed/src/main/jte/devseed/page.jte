@param yb.kernel.web.Page page
@param yb.mod.devseed.DevseedView model
<h1>${page.t("devseed.title")}</h1>
<p>${page.t("devseed.intro")}</p>
<p data-seed-users>${page.t("devseed.count", model.found(), model.expected())}</p>
@if(model.connections())
    <form method="post" action="/devseed/like-me">
        <button type="submit">${page.t("devseed.like_me")}</button>
    </form>
    <form method="post" action="/devseed/matches">
        <button type="submit">${page.t(model.chat() ? "devseed.matches_chat" : "devseed.matches")}</button>
    </form>
@else
    <p>${page.t("devseed.no_connections")}</p>
@endif
