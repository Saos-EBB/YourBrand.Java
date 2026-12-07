@param yb.kernel.web.Page page
@param yb.mod.chat.ChatViews.Overview model
<h1>${page.t("chat.title")}</h1>
<div data-chat-index data-text-online="${page.t("chat.online")}">
<p><a href="/chat/settings">${page.t("chat.settings.link")}</a></p>
@if(model.rows().isEmpty())
<p>${page.t("chat.empty")}</p>
@else
<ul>
@for(var r : model.rows())
    <li data-conversation="${r.otherId()}">
        <a href="/chat/${r.otherId()}">@if(r.name() != null)${r.name()}@else${page.t("chat.deleted_user")}@endif</a>
        @if(r.unread() > 0)<span data-unread="${r.unread()}">${r.unread()}</span>@endif
        <span data-presence="${r.otherId()}"></span>
        <span>@if(r.lastDeleted())${page.t("chat.deleted")}@elseif(r.lastUnreadable())${page.t("chat.unreadable")}@elseif(r.last() != null)${r.last()}@endif</span>
    </li>
@endfor
</ul>
@endif
</div>
<script src="${page.asset("chat/chat.js")}" defer></script>
