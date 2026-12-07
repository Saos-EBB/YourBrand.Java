@param yb.kernel.web.Page page
@param yb.mod.connections.ConnectionsViews.Lists model
<div class="page-head"><h1>${page.t("connections.title")}</h1></div>
<div id="connections-notice" role="status" aria-live="polite" data-text-request="${page.t("connections.notice.request")}" data-text-match="${page.t("connections.notice.match")}" hidden></div>
<script src="${page.asset("connections/notify.js")}" defer></script>

<section class="group">
<h2>${page.t("connections.incoming")}</h2>
@if(model.incoming().isEmpty())
<p class="muted">${page.t("connections.incoming.empty")}</p>
@else
<ul class="row-list">
@for(var r : model.incoming())
    <li class="row" data-incoming="${r.id()}">
        <span class="avatar-circle" aria-hidden="true">${r.name().substring(0, r.name().offsetByCodePoints(0, 1))}</span>
        <div class="row-main"><a href="/u/${r.id()}">${r.name()}</a></div>
        <div class="row-actions">
            <form method="post" action="/connections/${r.id()}/accept">
                <button type="submit" class="btn-sm">${page.t("connections.accept")}</button>
            </form>
            <form method="post" action="/connections/${r.id()}/decline">
                <button type="submit" class="btn-sm secondary">${page.t("connections.decline")}</button>
            </form>
        </div>
    </li>
@endfor
</ul>
@endif
</section>

<section class="group">
<h2>${page.t("connections.outgoing")}</h2>
@if(model.outgoing().isEmpty())
<p class="muted">${page.t("connections.outgoing.empty")}</p>
@else
<ul class="row-list">
@for(var r : model.outgoing())
    <li class="row" data-outgoing="${r.id()}">
        <span class="avatar-circle" aria-hidden="true">${r.name().substring(0, r.name().offsetByCodePoints(0, 1))}</span>
        <div class="row-main"><a href="/u/${r.id()}">${r.name()}</a></div>
        <div class="row-actions">
            <form method="post" action="/connections/${r.id()}/withdraw">
                <button type="submit" class="btn-sm secondary">${page.t("connections.withdraw")}</button>
            </form>
        </div>
    </li>
@endfor
</ul>
@endif
</section>

<section class="group">
<h2>${page.t("connections.connected")}</h2>
@if(model.connected().isEmpty())
<p class="muted">${page.t("connections.connected.empty")}</p>
@else
<ul class="row-list">
@for(var r : model.connected())
    <li class="row" data-connected="${r.id()}">
        <span class="avatar-circle" aria-hidden="true">${r.name().substring(0, r.name().offsetByCodePoints(0, 1))}</span>
        <div class="row-main"><a href="/u/${r.id()}">${r.name()}</a></div>
        <div class="row-actions">
            <a class="btn btn-sm" href="/chat/${r.id()}">${page.t("connections.chat")}</a>
            <form method="post" action="/connections/${r.id()}/remove">
                <button type="submit" class="btn-sm btn-ghost">${page.t("connections.remove")}</button>
            </form>
        </div>
    </li>
@endfor
</ul>
@endif
</section>
