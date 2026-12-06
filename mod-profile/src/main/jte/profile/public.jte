@param yb.kernel.web.Page page
@param yb.mod.profile.ProfileViews.Public model
<link rel="stylesheet" href="${page.asset("profile/profile.css")}">
<article class="profile" data-profile="${model.userId()}">
<h1>${model.displayName()}, <span data-age>${model.age()}</span></h1>
@if(model.city() != null)
<p data-city>${model.city()}</p>
@endif
@if(model.distanceKm() != null)
<p data-distance>${page.t("profile.distance", model.distanceKm())}</p>
@endif
@if(model.photoId() != null)
<img src="/media/${model.photoId()}" alt="${page.t("profile.edit.photo")}" data-media="${model.photoId()}">
@endif
@if(model.audioId() != null)
<audio controls src="/media/${model.audioId()}" data-media="${model.audioId()}"></audio>
@endif
@if(model.videoId() != null)
<video controls src="/media/${model.videoId()}" data-media="${model.videoId()}"></video>
@endif
@if(model.quote() != null)
<blockquote data-quote>${model.quote()}</blockquote>
@endif
@if(model.bio() != null)
<h2>${page.t("profile.field.bio")}</h2>
<p class="profile-text" data-bio>${model.bio()}</p>
@endif
@if(model.aboutMe() != null)
<h2>${page.t("profile.field.about_me")}</h2>
<p class="profile-text" data-about>${model.aboutMe()}</p>
@endif
@if(model.music() != null)
<h2>${page.t("profile.field.music")}</h2>
<p class="profile-text" data-music>${model.music()}</p>
@endif
@if(model.movies() != null)
<h2>${page.t("profile.field.movies")}</h2>
<p class="profile-text" data-movies>${model.movies()}</p>
@endif
@if(!model.interests().isEmpty())
<h2>${page.t("profile.edit.interests")}</h2>
<ul class="profile-interests">
@for(String slug : model.interests())
    <li data-interest="${slug}">${page.t("profile.interest." + slug)}</li>
@endfor
</ul>
@endif
@if(model.self())
<p><a href="/profile/edit">${page.t("profile.nav.edit")}</a></p>
@else
<section class="profile-actions">
<form method="post" action="/security/block/${model.userId()}" data-action="block">
    <button type="submit">${page.t("profile.block")}</button>
</form>
<form method="post" action="/security/report" data-action="report" data-post="/security/report" data-target="#profile-report-result" data-error="${page.t("profile.report.error")}">
    <input type="hidden" name="module" value="profile">
    <input type="hidden" name="subject_id" value="${model.userId()}">
    <input type="hidden" name="category" value="${model.category()}">
    <p><label>${page.t("profile.report.note")} <input name="note" maxlength="1000"></label></p>
    <button type="submit">${page.t("profile.report")}</button>
</form>
<p id="profile-report-result"></p>
</section>
@endif
</article>
