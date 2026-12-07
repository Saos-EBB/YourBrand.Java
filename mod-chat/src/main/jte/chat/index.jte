@param yb.kernel.web.Page page
@param yb.mod.chat.ChatViews.Overview model
<link rel="stylesheet" href="${page.asset("chat/chat.css")}">
<div class="page-head">
<h1>${page.t("chat.title")}</h1>
<a class="icon-btn" href="/chat/settings" aria-label="${page.t("chat.settings.link")}" title="${page.t("chat.settings.link")}"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><use href="#i-gear"/></svg></a>
</div>
<div data-chat-index data-text-online="${page.t("chat.online")}">
@if(model.rows().isEmpty())
<div class="empty-card"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M7.9 20A9 9 0 1 0 4 16.1L2 22Z"/></svg><p>${page.t("chat.empty")}</p></div>
@else
<ul class="chat-rows">
@for(var r : model.rows())
    <li class="chat-row" data-conversation="${r.otherId()}">
        <a class="chat-row-link" href="/chat/${r.otherId()}">
            <span class="chat-avatar-wrap"><span class="avatar chat-avatar" aria-hidden="true">@if(r.name() != null && !r.name().isEmpty())${r.name().substring(0, r.name().offsetByCodePoints(0, 1)).toUpperCase()}@else?@endif</span><span class="avatar-dot"></span></span>
            <span class="chat-row-body">
                <span class="chat-row-name">@if(r.name() != null)${r.name()}@else${page.t("chat.deleted_user")}@endif</span>
                <span class="chat-row-last">@if(r.lastDeleted())${page.t("chat.deleted")}@elseif(r.lastUnreadable())${page.t("chat.unreadable")}@elseif(r.last() != null)${r.last()}@endif</span>
                <span class="chat-presence" data-presence="${r.otherId()}"></span>
            </span>
            @if(r.unread() > 0)<span class="chat-unread" data-unread="${r.unread()}">${r.unread()}</span>@endif
        </a>
    </li>
@endfor
</ul>
@endif
</div>
<script src="${page.asset("chat/chat.js")}" defer></script>
