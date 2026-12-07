@param yb.kernel.web.Page page
@param Object model
<section class="hero card">
    <h1>${page.t("kernel.web.welcome", page.tenantName())}</h1>
    <p class="muted">${page.t("kernel.web.start.sub")}</p>
    @if(!page.nav().isEmpty())
        <div class="hero-actions">
            @for(var link : page.nav())
                @if(link.tab() && !link.icon().equals("user"))
                    <a class="btn btn-primary" href="${link.path()}">@template.kernel.icon(name = link.icon())<span>${link.text()}</span>@if(link.badge() != null)<span class="count">${link.badge()}</span>@endif</a>
                @endif
            @endfor
        </div>
    @endif
</section>
@if(!page.nav().isEmpty())
    <h2 class="section-label">${page.t("kernel.web.quick")}</h2>
    <ul class="start-nav">
        @for(var link : page.nav())
            @if(!link.icon().equals("logout"))
                <li><a class="quick-card" href="${link.path()}"><span class="quick-icon">@template.kernel.icon(name = link.icon())@if(link.badge() != null)<span class="count">${link.badge()}</span>@endif</span><span class="quick-chev">@template.kernel.icon(name = "chevron")</span><strong>${link.text()}</strong><small>${page.t("kernel.web.desc." + link.icon())}</small></a></li>
            @endif
        @endfor
    </ul>
@endif
