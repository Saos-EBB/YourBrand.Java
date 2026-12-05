// Progressive Enhancement: Formulare und Links mit data-get / data-post und data-target laden per fetch
// und ersetzen den Inhalt des Ziels durch das HTML-Fragment der Antwort. Ohne JS gehen sie ganz normal.
(() => {
  const swap = async (el, method, url, body) => {
    const target = document.querySelector(el.dataset.target || '');
    if (!target) return false;
    try {
      const res = await fetch(url, {
        method, body, credentials: 'same-origin',
        headers: { 'Accept': 'text/html', 'X-Requested-With': 'fetch' },
      });
      if ((res.headers.get('Content-Type') || '').includes('text/html')) {
        const doc = new DOMParser().parseFromString(await res.text(), 'text/html');
        target.replaceChildren(...doc.body.childNodes);
      } else {
        // Fehler als problem+json: nur der Titel, als Text.
        const problem = await res.json().catch(() => ({}));
        target.textContent = problem.title || String(res.status);
      }
      return true;
    } catch (e) {
      return false; // Netzfehler: der Browser macht es normal
    }
  };

  document.addEventListener('submit', async (ev) => {
    const form = ev.target;
    if (!(form instanceof HTMLFormElement) || !form.dataset.target) return;
    const post = 'post' in form.dataset;
    if (!post && !('get' in form.dataset)) return;
    ev.preventDefault();
    const data = new FormData(form);
    const url = new URL(form.dataset.post || form.dataset.get || form.getAttribute('action') || location.href, location.href);
    if (post) {
      if (!(await swap(form, 'POST', url, data))) form.submit();
    } else {
      url.search = new URLSearchParams(data).toString();
      if (!(await swap(form, 'GET', url))) location.assign(url);
    }
  });

  document.addEventListener('click', async (ev) => {
    const link = ev.target instanceof Element ? ev.target.closest('a[data-get][data-target]') : null;
    if (!link || ev.button !== 0 || ev.metaKey || ev.ctrlKey || ev.shiftKey) return;
    ev.preventDefault();
    const url = link.dataset.get || link.href;
    if (!(await swap(link, 'GET', url))) location.assign(url);
  });
})();
