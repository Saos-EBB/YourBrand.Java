@param yb.kernel.web.Page page
@param yb.mod.chat.ChatViews.Conversation model
<div data-chat="${model.otherId()}" data-me="${model.me()}" data-text-deleted="${page.t("chat.js.deleted")}" data-text-typing="${page.t("chat.js.typing")}" data-text-uploaded="${page.t("chat.js.uploaded")}" data-text-not_approved="${page.t("chat.js.not_approved")}" data-text-unsupported="${page.t("chat.js.unsupported")}" data-text-failed="${page.t("chat.js.failed")}" data-text-uploading="${page.t("chat.js.uploading")}" data-text-too_large="${page.t("chat.js.too_large")}" data-text-unsupported_type="${page.t("chat.js.unsupported_type")}" data-text-rate_limited="${page.t("chat.js.rate_limited")}">
<h1>@if(model.name() != null)${model.name()}@else${page.t("chat.deleted_user")}@endif</h1>
<p><a href="/chat">${page.t("chat.back")}</a> <span data-presence="${model.otherId()}" data-text-online="${page.t("chat.online")}"></span> <span data-typing aria-live="polite"></span></p>
@if(model.olderBefore() != null)
<p><a href="/chat/${model.otherId()}?before=${model.olderBefore()}" data-older="${model.olderBefore()}">${page.t("chat.older")}</a></p>
@endif
<ul id="chat-messages" data-read-upto="${model.readUpto()}">
@for(var m : model.messages())
    <li data-message="${m.id()}" data-at="${m.at()}" data-mine="${m.mine() ? "1" : null}">
        @if(m.deleted())
        <em>${page.t("chat.deleted")}</em>
        @elseif(m.unreadable())
        <em>${page.t("chat.unreadable")}</em>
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
        @if(!m.deleted())
        @if(m.mine() && !m.unreadable())
        <form method="post" action="/chat/messages/${m.id()}/edit">
            <textarea name="text" required>${m.text()}</textarea>
            <button type="submit">${page.t("chat.edit")}</button>
        </form>
        @endif
        @if(m.mine())
        <form method="post" action="/chat/messages/${m.id()}/delete">
            <input type="hidden" name="scope" value="all">
            <button type="submit">${page.t("chat.delete.all")}</button>
        </form>
        @endif
        <form method="post" action="/chat/messages/${m.id()}/delete">
            <input type="hidden" name="scope" value="me">
            <button type="submit">${page.t("chat.delete.me")}</button>
        </form>
        @endif
    </li>
@endfor
</ul>
<form method="post" action="/chat/${model.otherId()}/send">
    <textarea name="text" id="chat-text" maxlength="2000"></textarea>
    <input type="hidden" name="media_id" id="chat-media-id" value="">
    <button type="submit">${page.t("chat.send")}</button>
</form>
<p>
    <label>${page.t("chat.upload.label")}
        <input type="file" data-chat-upload accept="image/jpeg,image/png,image/webp,audio/*,video/mp4,video/quicktime,video/webm">
    </label>
    <span data-upload-status aria-live="polite"></span>
    <noscript>${page.t("chat.upload.nojs")}</noscript>
</p>
</div>
<script src="${page.asset("chat/chat.js")}" defer></script>
