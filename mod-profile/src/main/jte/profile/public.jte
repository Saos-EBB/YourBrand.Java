@param yb.kernel.web.Page page
@param yb.mod.profile.ProfileViews.Public model
<link rel="stylesheet" href="${page.asset("profile/profile.css")}">
<article class="profile" data-profile="${model.userId()}">
@if(model.photoId() != null)
<div class="hero-photo">
<img src="/media/${model.photoId()}" alt="${page.t("profile.edit.photo")}" data-media="${model.photoId()}">
<div class="hero-caption">
<h1>${model.displayName()}, <span data-age>${model.age()}</span></h1>
@if(model.city() != null)
<p data-city>${model.city()}</p>
@endif
@if(model.distanceKm() != null)
<p data-distance>${page.t("profile.distance", model.distanceKm())}</p>
@endif
</div>
</div>
@else
<div class="group profile-head">
<span class="avatar-circle profile-avatar" aria-hidden="true">${model.displayName().substring(0, model.displayName().offsetByCodePoints(0, 1))}</span>
<div class="row-main">
<h1>${model.displayName()}, <span data-age>${model.age()}</span></h1>
@if(model.city() != null)
<p class="row-sub" data-city>${model.city()}</p>
@endif
@if(model.distanceKm() != null)
<p class="row-sub" data-distance>${page.t("profile.distance", model.distanceKm())}</p>
@endif
</div>
</div>
@endif
@if(model.audioId() != null)
<audio controls src="/media/${model.audioId()}" data-media="${model.audioId()}"></audio>
@endif
@if(model.videoId() != null)
<video controls src="/media/${model.videoId()}" data-media="${model.videoId()}"></video>
@endif
@if(model.quote() != null)
<blockquote class="quote" data-quote>${model.quote()}</blockquote>
@endif
@if(model.bio() != null)
<section class="group">
<h2>${page.t("profile.field.bio")}</h2>
<p class="profile-text" data-bio>${model.bio()}</p>
</section>
@endif
@if(model.aboutMe() != null)
<section class="group">
<h2>${page.t("profile.field.about_me")}</h2>
<p class="profile-text" data-about>${model.aboutMe()}</p>
</section>
@endif
@if(model.music() != null)
<section class="group">
<h2>${page.t("profile.field.music")}</h2>
<p class="profile-text" data-music>${model.music()}</p>
</section>
@endif
@if(model.movies() != null)
<section class="group">
<h2>${page.t("profile.field.movies")}</h2>
<p class="profile-text" data-movies>${model.movies()}</p>
</section>
@endif
@if(!model.interests().isEmpty())
<section class="group">
<h2>${page.t("profile.edit.interests")}</h2>
<ul class="chip-list">
@for(String slug : model.interests())
    <li class="chip" data-interest="${slug}">${page.t("profile.interest." + slug)}</li>
@endfor
</ul>
</section>
@endif
@if(model.self())
<p><a class="btn btn-secondary btn-sm" href="/profile/edit">${page.t("profile.nav.edit")}</a></p>
@else
<section class="group profile-actions">
@if(model.securityActive())
<form method="post" action="/security/block/${model.userId()}" data-action="block">
    <button type="submit" class="btn-sm btn-outline-danger">${page.t("profile.block")}</button>
</form>
<form method="post" action="/security/report" data-action="report" data-report data-ok="${page.t("profile.report.ok")}" data-error="${page.t("profile.report.error")}">
    <input type="hidden" name="module" value="profile">
    <input type="hidden" name="subject_id" value="${model.userId()}">
    <p><label>${page.t("profile.report.category")} <select name="category">
        <option value="spam">${page.t("profile.report.category.spam")}</option>
    </select></label></p>
    <p><label>${page.t("profile.report.note")} <input name="note" maxlength="1000"></label></p>
    <button type="submit" class="btn-sm secondary">${page.t("profile.report")}</button>
    <span class="muted" data-report-result></span>
</form>
<script src="${page.asset("profile/report.js")}" defer></script>
@endif
</section>
@endif
</article>
