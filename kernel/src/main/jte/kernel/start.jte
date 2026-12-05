@param yb.kernel.web.Page page
@param Object model
<h1>${page.t("kernel.web.welcome", page.tenantName())}</h1>
@if(!page.nav().isEmpty())
    <ul class="start-nav">
        @for(var link : page.nav())
            <li><a href="${link.path()}">${link.text()}</a></li>
        @endfor
    </ul>
@endif
