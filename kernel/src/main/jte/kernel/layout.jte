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
    <symbol id="i-back" viewBox="0 0 24 24"><path d="m15 18-6-6 6-6"/></symbol>
    <symbol id="i-send" viewBox="0 0 24 24"><path d="m22 2-7 20-4-9-9-4Z"/><path d="M22 2 11 13"/></symbol>
    <symbol id="i-clip" viewBox="0 0 24 24"><path d="m21.44 11.05-9.19 9.19a6 6 0 0 1-8.49-8.49l8.57-8.57A4 4 0 1 1 18 8.84l-8.59 8.57a2 2 0 0 1-2.83-2.83l8.49-8.48"/></symbol>
    <symbol id="i-more" viewBox="0 0 24 24"><circle cx="12" cy="5" r="1"/><circle cx="12" cy="12" r="1"/><circle cx="12" cy="19" r="1"/></symbol>
    <symbol id="i-x" viewBox="0 0 24 24"><path d="M18 6 6 18M6 6l12 12"/></symbol>
    <symbol id="i-heart" viewBox="0 0 24 24"><path d="M19 14c1.49-1.46 3-3.21 3-5.5A5.5 5.5 0 0 0 16.5 3c-1.76 0-3 .5-4.5 2-1.5-1.5-2.74-2-4.5-2A5.5 5.5 0 0 0 2 8.5c0 2.3 1.5 4.05 3 5.5l7 7Z"/></symbol>
    <symbol id="i-gear" viewBox="0 0 24 24"><path d="M12.22 2h-.44a2 2 0 0 0-2 2v.18a2 2 0 0 1-1 1.73l-.43.25a2 2 0 0 1-2 0l-.15-.08a2 2 0 0 0-2.73.73l-.22.38a2 2 0 0 0 .73 2.73l.15.1a2 2 0 0 1 1 1.72v.51a2 2 0 0 1-1 1.74l-.15.09a2 2 0 0 0-.73 2.73l.22.38a2 2 0 0 0 2.73.73l.15-.08a2 2 0 0 1 2 0l.43.25a2 2 0 0 1 1 1.73V20a2 2 0 0 0 2 2h.44a2 2 0 0 0 2-2v-.18a2 2 0 0 1 1-1.73l.43-.25a2 2 0 0 1 2 0l.15.08a2 2 0 0 0 2.73-.73l.22-.39a2 2 0 0 0-.73-2.73l-.15-.08a2 2 0 0 1-1-1.74v-.5a2 2 0 0 1 1-1.74l.15-.09a2 2 0 0 0 .73-2.73l-.22-.38a2 2 0 0 0-2.73-.73l-.15.08a2 2 0 0 1-2 0l-.43-.25a2 2 0 0 1-1-1.73V4a2 2 0 0 0-2-2z"/><circle cx="12" cy="12" r="3"/></symbol>
    <symbol id="i-pin" viewBox="0 0 24 24"><path d="M20 10c0 6-8 12-8 12S4 16 4 10a8 8 0 0 1 16 0Z"/><circle cx="12" cy="10" r="3"/></symbol>
    <symbol id="i-sparkles" viewBox="0 0 24 24"><path d="m12 3-1.9 5.8a2 2 0 0 1-1.3 1.3L3 12l5.8 1.9a2 2 0 0 1 1.3 1.3L12 21l1.9-5.8a2 2 0 0 1 1.3-1.3L21 12l-5.8-1.9a2 2 0 0 1-1.3-1.3Z"/></symbol>
    <symbol id="i-edit" viewBox="0 0 24 24"><path d="M12 20h9"/><path d="M16.4 3.6a2.1 2.1 0 0 1 3 3L7 19l-4 1 1-4Z"/></symbol>
    <symbol id="i-trash" viewBox="0 0 24 24"><path d="M3 6h18M8 6V4a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"/></symbol>
    <symbol id="i-eye-off" viewBox="0 0 24 24"><path d="M9.9 4.2A10 10 0 0 1 12 4c7 0 10 8 10 8a13 13 0 0 1-1.7 2.7M6.6 6.6A13 13 0 0 0 2 12s3 8 10 8a9.7 9.7 0 0 0 5.4-1.6M2 2l20 20"/></symbol>
</defs></svg>
@if(page.authLayout())
<div class="auth-shell">
    <main id="main" class="auth-main">
        <a class="brand auth-brand" href="/"><svg class="logo" viewBox="0 0 64 64" aria-hidden="true"><use href="#yb-logo"/></svg><span>${page.tenantName()}</span></a>
        ${content}
    </main>
    <footer class="site-footer">
        <a href="/legal/imprint">${page.t("kernel.web.imprint")}</a>
        <a href="/legal/privacy">${page.t("kernel.web.privacy")}</a>
        <a href="/legal/terms">${page.t("kernel.web.terms")}</a>
    </footer>
</div>
@else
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
            <div class="top-actions">
                @for(var link : page.nav())
                    @if(link.icon().equals("settings"))
                        <a class="icon-btn" href="${link.path()}" aria-label="${link.text()}"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><use href="#i-gear"/></svg></a>
                    @endif
                @endfor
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
            </div>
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
@endif
</body>
</html>
