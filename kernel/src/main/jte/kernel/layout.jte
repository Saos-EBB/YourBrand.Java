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
<header class="site-header">
    <a class="brand" href="/">${page.tenantName()}</a>
    <nav aria-label="${page.t("kernel.web.menu")}">
        <ul>
            @for(var link : page.nav())
                <li><a href="${link.path()}">${link.text()}</a>@if(link.badge() != null) <span class="nav-badge" data-nav-badge>${link.badge()}</span>@endif</li>
            @endfor
        </ul>
    </nav>
</header>
<main id="main">
    ${content}
</main>
<footer class="site-footer">
    <a href="/legal/imprint">${page.t("kernel.web.imprint")}</a>
    <a href="/legal/privacy">${page.t("kernel.web.privacy")}</a>
</footer>
</body>
</html>
