@param yb.kernel.web.Page page
@param yb.mod.discover.DiscoverViews.Deck model
<link rel="stylesheet" href="${page.asset("discover/discover.css")}">
<section class="discover-deck" data-deck>
@if(model.matchId() != null)
<p class="discover-match" data-match="${model.matchId()}">${page.t("discover.match")} <a href="/u/${model.matchId()}">${page.t("discover.match_link")}</a></p>
@endif
@if(model.state().equals("no_profile"))
<p data-no-profile>${page.t("discover.no_profile_hint")} <a href="/profile/edit">${page.t("discover.no_profile_link")}</a></p>
@elseif(model.state().equals("empty"))
<p data-empty>${page.t("discover.empty")} <a href="/discover/preferences">${page.t("discover.empty_link")}</a> ${page.t("discover.empty_hint")} <a href="/profile/edit">${page.t("discover.no_profile_link")}</a></p>
@else
<article class="discover-card" data-card="${model.card().userId()}">
@if(model.card().photoId() != null)
<img src="/media/${model.card().photoId()}" alt="${model.card().name()}" draggable="false" data-media="${model.card().photoId()}">
@endif
<h1><span data-name>${model.card().name()}</span>, <span data-age>${model.card().age()}</span></h1>
<p data-distance>${page.t("discover.distance", model.card().distanceKm())}</p>
@if(!model.card().interests().isEmpty())
<ul class="discover-interests">
@for(String slug : model.card().interests())
    <li data-interest="${slug}">${page.t("discover.interest." + slug)}</li>
@endfor
</ul>
@endif
<div class="discover-actions">
<form method="post" action="/discover/skip/${model.card().userId()}" data-action="skip"><button type="submit">${page.t("discover.skip")}</button></form>
<form method="post" action="/discover/like/${model.card().userId()}" data-action="like"><button type="submit">${page.t("discover.like")}</button></form>
</div>
</article>
@endif
<p hidden data-deck-error>${page.t("discover.error")}</p>
<p class="discover-links"><a href="/discover/grid">${page.t("discover.grid.link")}</a> <a href="/discover/preferences">${page.t("discover.prefs.link")}</a></p>
</section>
<script src="${page.asset("discover/deck.js")}" defer></script>
