@param yb.kernel.web.Page page
@param gg.jte.Content content
<!DOCTYPE html>
<html lang="${page.lang()}">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <title>${page.title()}</title>
    <link rel="stylesheet" href="${page.asset("kernel/base.css")}">
    <link rel="stylesheet" href="${page.themeUrl()}">
    <script src="${page.asset("kernel/app.js")}" defer></script>
</head>
<body>
<svg class="sprite" width="0" height="0" aria-hidden="true" focusable="false"><defs>
    <linearGradient id="yb-grad" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="#FF5FC8"/><stop offset=".55" stop-color="#A77BFF"/><stop offset="1" stop-color="#8FE3F5"/></linearGradient>
    <mask id="yb-mask"><rect width="64" height="64" fill="#fff"/><circle cx="44" cy="32" r="4.2" fill="#000"/><path d="M17 19.5 25 31l8-11.5M25 31v14" fill="none" stroke="#000" stroke-width="5.5" stroke-linecap="round" stroke-linejoin="round"/></mask>
    <symbol id="yb-logo" viewBox="0 0 64 64"><path d="M12 7h27.5L58 32 39.5 57H12a5 5 0 0 1-5-5V12a5 5 0 0 1 5-5z" fill="url(#yb-grad)" mask="url(#yb-mask)"/></symbol>
</defs></svg>
<div class="shell">
    <aside class="sidebar">
        <a class="brand" href="/"><svg class="logo" viewBox="0 0 64 64" aria-hidden="true"><use href="#yb-logo"/></svg><span>${page.tenantName()}</span></a>
        <nav class="side-nav" aria-label="${page.t("kernel.web.menu")}">
            <p class="nav-label">${page.t("kernel.web.navigation")}</p>
            <ul>
                <li><a href="/" class="nav-link@if(page.active("/")) is-active@endif">@template.kernel.icon(name = "home")<span>${page.t("kernel.web.home")}</span></a></li>
                @for(var link : page.nav())
                    @if(!link.bottom())
                        <li><a href="${link.path()}" class="nav-link@if(page.active(link.path())) is-active@endif@if(link.badge() != null) has-unread@endif">@template.kernel.icon(name = link.icon())<span>${link.text()}</span>@if(link.badge() != null)<span class="nav-badge" data-nav-badge>${link.badge()}</span>@endif</a></li>
                    @endif
                @endfor
            </ul>
            <ul class="side-bottom">
                @for(var link : page.nav())
                    @if(link.bottom())
                        <li><a href="${link.path()}" class="nav-link@if(page.active(link.path())) is-active@endif">@template.kernel.icon(name = link.icon())<span>${link.text()}</span></a></li>
                    @endif
                @endfor
            </ul>
        </nav>
    </aside>
    <div class="shell-main">
        <header class="topbar">
            <a class="brand" href="/"><svg class="logo" viewBox="0 0 64 64" aria-hidden="true"><use href="#yb-logo"/></svg><span>${page.tenantName()}</span></a>
            <details class="more">
                <summary aria-label="${page.t("kernel.web.more")}">@template.kernel.icon(name = "menu")</summary>
                <ul>
                    @for(var link : page.nav())
                        @if(!link.tab())
                            <li><a href="${link.path()}">${link.text()}</a></li>
                        @endif
                    @endfor
                </ul>
            </details>
        </header>
        <main id="main">
            ${content}
        </main>
        <footer class="site-footer">
            <a href="/legal/imprint">${page.t("kernel.web.imprint")}</a>
            <a href="/legal/privacy">${page.t("kernel.web.privacy")}</a>
        </footer>
    </div>
    <nav class="tabbar" aria-label="${page.t("kernel.web.menu")}">
        <a href="/" class="tab@if(page.active("/")) is-active@endif">@template.kernel.icon(name = "home")<span>${page.t("kernel.web.home")}</span></a>
        @for(var link : page.nav())
            @if(link.tab())
                <a href="${link.path()}" class="tab@if(page.active(link.path())) is-active@endif">@template.kernel.icon(name = link.icon())<span>${link.text()}</span>@if(link.badge() != null)<span class="nav-badge" data-nav-badge>${link.badge()}</span>@endif</a>
            @endif
        @endfor
    </nav>
</div>
</body>
</html>
