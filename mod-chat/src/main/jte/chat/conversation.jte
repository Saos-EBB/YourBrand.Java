@param yb.kernel.web.Page page
@param yb.mod.chat.ChatViews.Conversation model
<link rel="stylesheet" href="${page.asset("chat/chat.css")}">
<div data-chat="${model.otherId()}" data-me="${model.me()}" data-text-deleted="${page.t("chat.js.deleted")}" data-text-typing="${page.t("chat.js.typing")}" data-text-uploaded="${page.t("chat.js.uploaded")}" data-text-not_approved="${page.t("chat.js.not_approved")}" data-text-unsupported="${page.t("chat.js.unsupported")}" data-text-failed="${page.t("chat.js.failed")}" data-text-uploading="${page.t("chat.js.uploading")}" data-text-too_large="${page.t("chat.js.too_large")}" data-text-unsupported_type="${page.t("chat.js.unsupported_type")}" data-text-rate_limited="${page.t("chat.js.rate_limited")}">
<header class="chat-head">
<a class="icon-btn" href="/chat" aria-label="${page.t("chat.back")}" title="${page.t("chat.back")}"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><use href="#i-back"/></svg></a>
<span class="avatar chat-avatar" data-chat-initial aria-hidden="true">@if(model.name() != null && !model.name().isEmpty())${model.name().substring(0, model.name().offsetByCodePoints(0, 1)).toUpperCase()}@else?@endif</span>
<div class="chat-head-text">
<h1>@if(model.name() != null)${model.name()}@else${page.t("chat.deleted_user")}@endif</h1>
<p class="chat-status"><span class="presence-dot"></span><span class="chat-presence" data-presence="${model.otherId()}" data-text-online="${page.t("chat.online")}"></span> <span class="chat-typing" data-typing aria-live="polite"></span></p>
</div>
</header>
@if(model.olderBefore() != null)
<p class="chat-older"><a class="btn btn-secondary" href="/chat/${model.otherId()}?before=${model.olderBefore()}" data-older="${model.olderBefore()}">${page.t("chat.older")}</a></p>
@endif
<ul id="chat-messages" class="chat-messages" data-read-upto="${model.readUpto()}">
@for(var m : model.messages())
    <li class="msg" data-message="${m.id()}" data-at="${m.at()}" data-mine="${m.mine() ? "1" : null}">
        @if(!m.mine())<span class="avatar chat-avatar chat-avatar-sm" aria-hidden="true">@if(model.name() != null && !model.name().isEmpty())${model.name().substring(0, model.name().offsetByCodePoints(0, 1)).toUpperCase()}@else?@endif</span>@endif
        <div class="msg-col">
        <div class="bubble">
        @if(m.deleted())
        <em class="chat-deleted">${page.t("chat.deleted")}</em>
        @elseif(m.unreadable())
        <em class="chat-deleted">${page.t("chat.unreadable")}</em>
        @else
        <span class="chat-text">${m.text()}</span>
        @if(m.edited())<small>${page.t("chat.edited")}</small>@endif
        @if(m.mediaExpired())
        <span data-media-expired>${page.t("chat.media.expired")}</span>
        @elseif(m.mediaId() != null && "photo".equals(m.mediaKind()))
        <img src="/media/${m.mediaId()}" alt="${page.t("chat.media.photo")}" loading="lazy">
        @elseif(m.mediaId() != null && "audio".equals(m.mediaKind()))
        <audio controls src="/media/${m.mediaId()}"></audio>
        @elseif(m.mediaId() != null && "video".equals(m.mediaKind()))
        <video controls src="/media/${m.mediaId()}"></video>
        @endif
        @endif
        </div>
        <div class="msg-foot">
        <time class="chat-time" datetime="${m.at()}">${m.at().substring(5, 10)} ${m.at().substring(11, 16)}</time>
        @if(!m.deleted())
        <details class="msg-menu">
            <summary class="icon-btn" aria-label="${page.t("chat.menu")}" title="${page.t("chat.menu")}"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><use href="#i-more"/></svg></summary>
            <div class="msg-menu-pop">
        @if(m.mine() && !m.unreadable())
        <form method="post" action="/chat/messages/${m.id()}/edit">
            <textarea name="text" rows="2" required>${m.text()}</textarea>
            <button type="submit" class="btn-mini">${page.t("chat.edit")}</button>
        </form>
        @endif
        @if(m.mine())
        <form method="post" action="/chat/messages/${m.id()}/delete">
            <input type="hidden" name="scope" value="all">
            <button type="submit" class="btn-mini btn-mini-danger">${page.t("chat.delete.all")}</button>
        </form>
        @endif
        <form method="post" action="/chat/messages/${m.id()}/delete">
            <input type="hidden" name="scope" value="me">
            <button type="submit" class="btn-mini">${page.t("chat.delete.me")}</button>
        </form>
            </div>
        </details>
        @endif
        </div>
        </div>
    </li>
@endfor
</ul>
<form class="composer" method="post" action="/chat/${model.otherId()}/send">
    <label class="icon-btn chat-clip" title="${page.t("chat.upload.label")}"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><use href="#i-clip"/></svg><span class="sr-only">${page.t("chat.upload.label")}</span>
        <input type="file" class="sr-only" data-chat-upload accept="image/jpeg,image/png,image/webp,audio/*,video/mp4,video/quicktime,video/webm">
    </label>
    <textarea name="text" id="chat-text" rows="1" maxlength="2000" placeholder="${page.t("chat.placeholder")}" aria-label="${page.t("chat.placeholder")}"></textarea>
    <input type="hidden" name="media_id" id="chat-media-id" value="">
    <button type="submit" class="send-btn" aria-label="${page.t("chat.send")}" title="${page.t("chat.send")}"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><use href="#i-send"/></svg></button>
</form>
<p class="chat-note"><span data-upload-status aria-live="polite"></span><noscript>${page.t("chat.upload.nojs")}</noscript></p>
</div>
<script src="${page.asset("chat/chat.js")}" defer></script>
