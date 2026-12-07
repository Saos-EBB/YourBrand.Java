@param yb.kernel.web.Page page
@param yb.mod.legal.LegalView model
<article class="legal">
<h1>${page.t("legal.title." + model.kind())}</h1>
<p class="muted">${page.t("legal.version", model.version(), model.date())}</p>
<div id="legal-body" class="group">
@for(var paragraph : model.paragraphs())
    <p>@for(int i = 0; i < paragraph.size(); i++)@if(i > 0)<br>@endif${paragraph.get(i)}@endfor</p>
@endfor
</div>
</article>
