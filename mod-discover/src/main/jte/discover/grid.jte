@param yb.kernel.web.Page page
@param yb.mod.discover.DiscoverViews.Grid model
<link rel="stylesheet" href="${page.asset("discover/discover.css")}">
<div class="page-head">
<h1>${page.t("discover.title")}</h1>
<a class="icon-btn" href="/discover/preferences" aria-label="${page.t("discover.prefs.link")}" title="${page.t("discover.prefs.link")}"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><use href="#i-gear"/></svg></a>
</div>
<nav class="seg" aria-label="${page.t("discover.title")}"><a href="/discover">${page.t("discover.tab.deck")}</a><a href="/discover/grid" aria-current="page">${page.t("discover.grid.link")}</a></nav>
<h2 class="sr-only">${page.t("discover.grid.title")}</h2>
@if(model.state().equals("no_profile"))
<div class="empty-card" data-no-profile><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M19 21v-2a4 4 0 0 0-4-4H9a4 4 0 0 0-4 4v2"/><circle cx="12" cy="7" r="4"/></svg><p>${page.t("discover.no_profile_hint")}</p><a class="btn" href="/profile/edit">${page.t("discover.no_profile_link")}</a></div>
@else
<form class="filter-bar" method="get" action="/discover/grid" data-filter>
    <div class="filter-row">
    <label>${page.t("discover.grid.age_min")} <input type="number" name="age_min" min="18" max="99" value="${model.ageMin()}"></label>
    <label>${page.t("discover.grid.age_max")} <input type="number" name="age_max" min="18" max="99" value="${model.ageMax()}"></label>
    <label>${page.t("discover.grid.radius")} <input type="number" name="radius" min="5" max="500" value="${model.radius()}"></label>
    <button type="submit">${page.t("discover.grid.apply")}</button>
    </div>
    <ul class="filter-chips">
    @for(String slug : model.allInterests())
        <li><label class="filter-chip"><input type="checkbox" name="interest" value="${slug}" checked="${model.selected().contains(slug)}"> <span>${page.t("discover.interest." + slug)}</span></label></li>
    @endfor
    </ul>
</form>
@if(model.tiles().isEmpty())
<div class="empty-card" data-empty><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><use href="#i-pin"/></svg><p>${page.t("discover.grid.empty")}</p></div>
@else
<ul class="discover-grid">
@for(yb.mod.discover.DiscoverViews.Tile tile : model.tiles())
    <li data-tile="${tile.userId()}"><a class="tile" href="/u/${tile.userId()}">
    @if(tile.photoId() != null)
        <img src="/media/${tile.photoId()}" alt="${tile.name()}">
    @else
        <svg class="icon discover-nophoto" viewBox="0 0 24 24" aria-hidden="true"><path d="M19 21v-2a4 4 0 0 0-4-4H9a4 4 0 0 0-4 4v2"/><circle cx="12" cy="7" r="4"/></svg>
    @endif
        <span class="discover-info"><span class="tile-name"><span data-name>${tile.name()}</span>, <span data-age>${tile.age()}</span></span>
        <span class="discover-where"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><use href="#i-pin"/></svg><span data-distance>${page.t("discover.distance", tile.distanceKm())}</span></span></span>
    </a></li>
@endfor
</ul>
@endif
@endif
