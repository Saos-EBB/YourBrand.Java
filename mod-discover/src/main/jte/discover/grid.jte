@param yb.kernel.web.Page page
@param yb.mod.discover.DiscoverViews.Grid model
<link rel="stylesheet" href="${page.asset("discover/discover.css")}">
<h1>${page.t("discover.grid.title")}</h1>
@if(model.state().equals("no_profile"))
<p data-no-profile>${page.t("discover.no_profile_hint")} <a href="/profile/edit">${page.t("discover.no_profile_link")}</a></p>
@else
<form method="get" action="/discover/grid" data-filter>
    <p><label>${page.t("discover.grid.age_min")} <input type="number" name="age_min" min="18" max="99" value="${model.ageMin()}"></label>
    <label>${page.t("discover.grid.age_max")} <input type="number" name="age_max" min="18" max="99" value="${model.ageMax()}"></label>
    <label>${page.t("discover.grid.radius")} <input type="number" name="radius" min="5" max="500" value="${model.radius()}"></label></p>
    <ul class="discover-interests">
    @for(String slug : model.allInterests())
        <li><label><input type="checkbox" name="interest" value="${slug}" checked="${model.selected().contains(slug)}"> ${page.t("discover.interest." + slug)}</label></li>
    @endfor
    </ul>
    <button type="submit">${page.t("discover.grid.apply")}</button>
</form>
@if(model.tiles().isEmpty())
<p data-empty>${page.t("discover.grid.empty")}</p>
@else
<ul class="discover-grid">
@for(yb.mod.discover.DiscoverViews.Tile tile : model.tiles())
    <li data-tile="${tile.userId()}"><a href="/u/${tile.userId()}">
    @if(tile.photoId() != null)
        <img src="/media/${tile.photoId()}" alt="${tile.name()}">
    @endif
        <span data-name>${tile.name()}</span>, <span data-age>${tile.age()}</span>
        <span data-distance>${page.t("discover.distance", tile.distanceKm())}</span>
    </a></li>
@endfor
</ul>
@endif
@endif
<p><a href="/discover">${page.t("discover.nav")}</a></p>
