@param yb.kernel.web.Page page
@param yb.mod.profile.ProfileViews.Edit model
<link rel="stylesheet" href="${page.asset("profile/profile.css")}">
<div class="page-head"><h1>${page.t("profile.edit.title")}</h1></div>
<div class="group profile-head">
    @if(model.photo().present())
    <img class="avatar profile-avatar" src="/media/${model.photo().id()}" alt="">
    @else
    <span class="avatar-circle profile-avatar" aria-hidden="true">${model.displayName() == null || model.displayName().isEmpty() ? "?" : model.displayName().substring(0, model.displayName().offsetByCodePoints(0, 1))}</span>
    @endif
    <div class="row-main"><span class="row-title">${model.displayName()}</span><span class="row-sub">${model.city()}</span></div>
</div>

<section id="profile-texts" class="group">
<h2>${page.t("profile.edit.texts")}</h2>
<form method="post" action="/profile/edit">
    <p><label>${page.t("profile.field.display_name")} <input name="display_name" maxlength="50" required value="${model.displayName()}"></label></p>
    <p><label>${page.t("profile.field.city")} <input name="city" maxlength="100" value="${model.city()}"></label></p>
    <p><label>${page.t("profile.field.bio")} <textarea name="bio" maxlength="2000" rows="5">${model.bio()}</textarea></label></p>
    <p><label>${page.t("profile.field.about_me")} <textarea name="about_me" maxlength="2000" rows="5">${model.aboutMe()}</textarea></label></p>
    <p><label>${page.t("profile.field.music")} <textarea name="music" maxlength="500" rows="3">${model.music()}</textarea></label></p>
    <p><label>${page.t("profile.field.movies")} <textarea name="movies" maxlength="500" rows="3">${model.movies()}</textarea></label></p>
    <p><label>${page.t("profile.field.quote")} <input name="quote" maxlength="300" value="${model.quote()}"></label></p>
    <p><label><input type="checkbox" name="published" checked="${model.published()}"> ${page.t("profile.field.published")}</label></p>
    <p class="field-hint">${page.t("profile.edit.published_hint")}</p>
    <button type="submit">${page.t("profile.save")}</button>
</form>
</section>

<div class="two-col">
<section id="profile-birth" class="group">
<h2>${page.t("profile.edit.birth")}</h2>
<form method="post" action="/profile/birth">
    <p><label>${page.t("profile.field.birth_date")} <input type="date" name="birth_date" required value="${model.birthDate()}"></label></p>
    <p class="field-hint">${page.t("profile.edit.birth_hint")}</p>
    <button type="submit">${page.t("profile.save")}</button>
</form>
</section>

<section id="profile-location" class="group">
<h2>${page.t("profile.edit.location")}</h2>
<p data-location-set="${model.hasLocation()}">${model.hasLocation() ? page.t("profile.edit.location_set") : page.t("profile.edit.location_unset")}</p>
<form method="post" action="/profile/location">
    <p><label>${page.t("profile.field.lat")} <input id="profile-lat" name="lat" inputmode="decimal" required></label></p>
    <p><label>${page.t("profile.field.lon")} <input id="profile-lon" name="lon" inputmode="decimal" required></label></p>
    <p><button type="button" class="btn-sm secondary" data-geo data-error="${page.t("profile.edit.geo_error")}" hidden>${page.t("profile.edit.geo")}</button></p>
    <p class="field-hint">${page.t("profile.edit.location_hint")}</p>
    <button type="submit">${page.t("profile.save")}</button>
</form>
<script src="${page.asset("profile/geo.js")}" defer></script>
</section>
</div>

<section id="profile-interests" class="group">
<h2>${page.t("profile.edit.interests")}</h2>
<form method="post" action="/profile/interests">
    <ul class="chip-list">
    @for(String slug : model.interests())
        <li><label class="chip-check"><input type="checkbox" name="interest" value="${slug}" checked="${model.selected().contains(slug)}"><span>${page.t("profile.interest." + slug)}</span></label></li>
    @endfor
    </ul>
    <button type="submit">${page.t("profile.save")}</button>
</form>
</section>

<section id="profile-sensitive" class="group">
<h2>${page.t("profile.edit.sensitive")}</h2>
<p class="muted">${page.t("profile.edit.sensitive_hint")}</p>
<form method="post" class="sensitive-form" action="/profile/sensitive" data-field="orientation">
    <input type="hidden" name="field" value="orientation">
    <p><label>${page.t("profile.field.orientation")} <input name="value" maxlength="100" value="${model.orientation()}"></label></p>
    <p><label><input type="checkbox" name="consent"> ${page.t("profile.edit.consent")}</label> <span class="field-hint">${page.t("profile.edit.consent_hint")}</span></p>
    <button type="submit">${page.t("profile.save")}</button>
</form>
<form method="post" class="sensitive-form" action="/profile/sensitive" data-field="religion">
    <input type="hidden" name="field" value="religion">
    <p><label>${page.t("profile.field.religion")} <input name="value" maxlength="100" value="${model.religion()}"></label></p>
    <p><label><input type="checkbox" name="consent"> ${page.t("profile.edit.consent")}</label> <span class="field-hint">${page.t("profile.edit.consent_hint")}</span></p>
    <button type="submit">${page.t("profile.save")}</button>
</form>
<form method="post" class="sensitive-form" action="/profile/sensitive" data-field="health">
    <input type="hidden" name="field" value="health">
    <p><label>${page.t("profile.field.health")} <input name="value" maxlength="100" value="${model.health()}"></label></p>
    <p><label><input type="checkbox" name="consent"> ${page.t("profile.edit.consent")}</label> <span class="field-hint">${page.t("profile.edit.consent_hint")}</span></p>
    <button type="submit">${page.t("profile.save")}</button>
</form>
</section>

<section id="profile-media" class="group">
<h2>${page.t("profile.edit.media")}</h2>
<p class="muted" data-budget data-pattern="${page.t("profile.edit.budget")}"></p>
<p class="muted" data-upload-hint>${page.t("profile.edit.nojs")}</p>
<div id="profile-photo" class="media-slot" data-kind="photo">
    <h3>${page.t("profile.edit.photo")}</h3>
    @if(model.photo().present())
    <img src="/media/${model.photo().id()}" alt="${page.t("profile.edit.photo")}" data-media="${model.photo().id()}">
    <p data-status="${model.photo().status()}">${page.t("profile.status." + model.photo().status())}</p>
    <form method="post" action="/profile/media" data-error="${page.t("profile.edit.remove_error")}" data-remove="${model.photo().id()}"><input type="hidden" name="kind" value="photo"><input type="hidden" name="file_id" value=""><button type="submit" class="btn-sm secondary">${page.t("profile.edit.remove")}</button></form>
    @endif
</div>
<div id="profile-audio" class="media-slot" data-kind="audio">
    <h3>${page.t("profile.edit.audio")}</h3>
    @if(model.audio().present())
    <audio controls src="/media/${model.audio().id()}" data-media="${model.audio().id()}"></audio>
    <p data-status="${model.audio().status()}">${page.t("profile.status." + model.audio().status())}</p>
    <form method="post" action="/profile/media" data-error="${page.t("profile.edit.remove_error")}" data-remove="${model.audio().id()}"><input type="hidden" name="kind" value="audio"><input type="hidden" name="file_id" value=""><button type="submit" class="btn-sm secondary">${page.t("profile.edit.remove")}</button></form>
    @endif
</div>
<div id="profile-video" class="media-slot" data-kind="video">
    <h3>${page.t("profile.edit.video")}</h3>
    @if(model.video().present())
    <video controls src="/media/${model.video().id()}" data-media="${model.video().id()}"></video>
    <p data-status="${model.video().status()}">${page.t("profile.status." + model.video().status())}</p>
    <form method="post" action="/profile/media" data-error="${page.t("profile.edit.remove_error")}" data-remove="${model.video().id()}"><input type="hidden" name="kind" value="video"><input type="hidden" name="file_id" value=""><button type="submit" class="btn-sm secondary">${page.t("profile.edit.remove")}</button></form>
    @endif
</div>
<form method="post" action="/profile/media" data-upload-form>
    <input type="hidden" name="kind" value="">
    <input type="hidden" name="file_id" value="">
    <div data-upload-controls hidden>
    <p><label>${page.t("profile.edit.photo")} <input type="file" accept="image/jpeg,image/png,image/webp" data-upload="photo" data-error="${page.t("profile.edit.upload_error")}"></label></p>
    <p><label>${page.t("profile.edit.audio")} <input type="file" accept="audio/*" data-upload="audio" data-error="${page.t("profile.edit.upload_error")}"></label></p>
    <p><label>${page.t("profile.edit.video")} <input type="file" accept="video/mp4,video/quicktime,video/webm" data-upload="video" data-error="${page.t("profile.edit.upload_error")}"></label></p>
    </div>
</form>
<script src="${page.asset("profile/upload.js")}" defer></script>
</section>
