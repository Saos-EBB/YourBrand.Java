@param yb.kernel.web.Page page
@param yb.mod.discover.DiscoverViews.Prefs model
<link rel="stylesheet" href="${page.asset("discover/discover.css")}">
<div class="page-head">
<h1>${page.t("discover.prefs.title")}</h1>
<a class="icon-btn" href="/discover" aria-label="${page.t("discover.nav")}" title="${page.t("discover.nav")}"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><use href="#i-back"/></svg></a>
</div>
<div class="form-card">
<form method="post" action="/discover/preferences">
    <p><label>${page.t("discover.prefs.radius")} <input type="number" name="radius_km" min="5" max="500" required value="${model.radiusKm()}"></label></p>
    <p><label>${page.t("discover.prefs.age_min")} <input type="number" name="age_min" min="18" max="120" required value="${model.ageMin()}"></label>
    <label>${page.t("discover.prefs.age_max")} <input type="number" name="age_max" min="18" max="120" required value="${model.ageMax()}"></label></p>
    <fieldset>
    <legend>${page.t("discover.prefs.wants")}</legend>
    <ul>
    @for(String w : model.wants())
        <li><label><input type="checkbox" name="wants" value="${w}" checked> ${w}</label></li>
    @endfor
    </ul>
    <p><label>${page.t("discover.prefs.wants_new")} <input name="wants" maxlength="30" pattern="[a-z_]{1,30}"></label></p>
    </fieldset>
    <button type="submit">${page.t("discover.prefs.save")}</button>
</form>
</div>
