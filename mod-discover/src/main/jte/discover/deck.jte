@param yb.kernel.web.Page page
@param yb.mod.discover.DiscoverViews.Deck model
<link rel="stylesheet" href="${page.asset("discover/discover.css")}">
<div class="page-head">
<h1>${page.t("discover.title")}</h1>
<a class="icon-btn" href="/discover/preferences" aria-label="${page.t("discover.prefs.link")}" title="${page.t("discover.prefs.link")}"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><use href="#i-gear"/></svg></a>
</div>
<nav class="seg" aria-label="${page.t("discover.title")}"><a href="/discover" aria-current="page">${page.t("discover.tab.deck")}</a><a href="/discover/grid">${page.t("discover.grid.link")}</a></nav>
<div class="hint-box"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><use href="#i-sparkles"/></svg><span>${page.t("discover.hint")}</span><a href="/discover/preferences">${page.t("discover.hint_link")}</a></div>
<section class="discover-deck" data-deck>
@if(model.matchId() != null)
<p class="discover-match" data-match="${model.matchId()}"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><use href="#i-heart"/></svg> ${page.t("discover.match")} <a href="/u/${model.matchId()}">${page.t("discover.match_link")}</a></p>
@endif
@if(model.state().equals("no_profile"))
<div class="empty-card" data-no-profile><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M19 21v-2a4 4 0 0 0-4-4H9a4 4 0 0 0-4 4v2"/><circle cx="12" cy="7" r="4"/></svg><p>${page.t("discover.no_profile_hint")}</p><a class="btn" href="/profile/edit">${page.t("discover.no_profile_link")}</a></div>
@elseif(model.state().equals("empty"))
<div class="empty-card" data-empty><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><use href="#i-pin"/></svg><p>${page.t("discover.empty")}</p><p><a href="/discover/preferences">${page.t("discover.empty_link")}</a> ${page.t("discover.empty_hint")} <a href="/profile/edit">${page.t("discover.no_profile_link")}</a></p></div>
@else
<article class="discover-card" data-card="${model.card().userId()}">
<div class="discover-photo">
@if(model.card().photoId() != null)
<img src="/media/${model.card().photoId()}" alt="${model.card().name()}" draggable="false" data-media="${model.card().photoId()}">
@else
<svg class="icon discover-nophoto" viewBox="0 0 24 24" aria-hidden="true"><path d="M19 21v-2a4 4 0 0 0-4-4H9a4 4 0 0 0-4 4v2"/><circle cx="12" cy="7" r="4"/></svg>
@endif
<div class="discover-info">
<h2><span data-name>${model.card().name()}</span> <span class="discover-age" data-age>${model.card().age()}</span></h2>
<p class="discover-where"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><use href="#i-pin"/></svg><span data-distance>${page.t("discover.distance", model.card().distanceKm())}</span></p>
</div>
</div>
@if(!model.card().interests().isEmpty())
<ul class="discover-interests">
@for(String slug : model.card().interests())
    <li class="chip" data-interest="${slug}">${page.t("discover.interest." + slug)}</li>
@endfor
</ul>
@endif
<div class="discover-actions">
<form method="post" action="/discover/skip/${model.card().userId()}" data-action="skip"><button type="submit" class="round-btn round-skip" title="${page.t("discover.skip")}"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><use href="#i-x"/></svg><span class="sr-only">${page.t("discover.skip")}</span></button></form>
<form method="post" action="/discover/like/${model.card().userId()}" data-action="like"><button type="submit" class="round-btn round-like" title="${page.t("discover.like")}"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><use href="#i-heart"/></svg><span class="sr-only">${page.t("discover.like")}</span></button></form>
</div>
</article>
@endif
<p hidden data-deck-error>${page.t("discover.error")}</p>
</section>
<script src="${page.asset("discover/deck.js")}" defer></script>
