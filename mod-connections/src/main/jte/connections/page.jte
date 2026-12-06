@param yb.kernel.web.Page page
@param yb.mod.connections.ConnectionsViews.Lists model
<h1>${page.t("connections.title")}</h1>
<div id="connections-notice" role="status" aria-live="polite" data-text-request="${page.t("connections.notice.request")}" data-text-match="${page.t("connections.notice.match")}" hidden></div>
<script src="${page.asset("connections/notify.js")}" defer></script>

<h2>${page.t("connections.incoming")}</h2>
@if(model.incoming().isEmpty())
<p>${page.t("connections.incoming.empty")}</p>
@else
<ul>
@for(var r : model.incoming())
    <li data-incoming="${r.id()}">
        <a href="/u/${r.id()}">${r.name()}</a>
        <form method="post" action="/connections/${r.id()}/accept">
            <button type="submit">${page.t("connections.accept")}</button>
        </form>
        <form method="post" action="/connections/${r.id()}/decline">
            <button type="submit">${page.t("connections.decline")}</button>
        </form>
    </li>
@endfor
</ul>
@endif

<h2>${page.t("connections.outgoing")}</h2>
@if(model.outgoing().isEmpty())
<p>${page.t("connections.outgoing.empty")}</p>
@else
<ul>
@for(var r : model.outgoing())
    <li data-outgoing="${r.id()}">
        <a href="/u/${r.id()}">${r.name()}</a>
        <form method="post" action="/connections/${r.id()}/withdraw">
            <button type="submit">${page.t("connections.withdraw")}</button>
        </form>
    </li>
@endfor
</ul>
@endif

<h2>${page.t("connections.connected")}</h2>
@if(model.connected().isEmpty())
<p>${page.t("connections.connected.empty")}</p>
@else
<ul>
@for(var r : model.connected())
    <li data-connected="${r.id()}">
        <a href="/u/${r.id()}">${r.name()}</a>
        <a href="/chat/${r.id()}">${page.t("connections.chat")}</a>
        <form method="post" action="/connections/${r.id()}/remove">
            <button type="submit">${page.t("connections.remove")}</button>
        </form>
    </li>
@endfor
</ul>
@endif
