@param yb.kernel.web.Page page
@param yb.mod.chat.ChatViews.Conversation model
<h1>@if(model.name() != null)${model.name()}@else${page.t("chat.deleted_user")}@endif</h1>
<p><a href="/chat">${page.t("chat.back")}</a></p>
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
        @if(m.mediaId() != null && "photo".equals(m.mediaKind()))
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
    <textarea name="text" id="chat-text" required></textarea>
    <button type="submit">${page.t("chat.send")}</button>
</form>
