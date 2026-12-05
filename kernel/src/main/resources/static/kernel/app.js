// Progressive Enhancement: Formulare und Links mit data-get / data-post und data-target laden per fetch
// und ersetzen den Inhalt des Ziels durch das HTML-Fragment der Antwort. Ohne JS gehen sie ganz normal.
// Nicht abgefangen wird, was kein gültiges Ziel hat oder auf eine andere Origin zeigt.
(() => {
  const running = new WeakMap(); // Ziel -> AbortController der letzten Anfrage

  const targetOf = (el) => {
    try { return document.querySelector(el.dataset.target || ''); } catch (e) { return null; }
  };
  const sameOrigin = (url) => {
    try { return new URL(url, location.href).origin === location.origin; } catch (e) { return false; }
  };

  const swap = async (target, method, url, body, errorText) => {
    running.get(target)?.abort();
    const ctrl = new AbortController();
    running.set(target, ctrl);
    try {
      const res = await fetch(url, {
        method, body, credentials: 'same-origin', signal: ctrl.signal,
        headers: { 'Accept': 'text/html', 'X-Requested-With': 'fetch' },
      });
      if ((res.headers.get('Content-Type') || '').includes('text/html')) {
        const doc = new DOMParser().parseFromString(await res.text(), 'text/html');
        target.replaceChildren(...doc.body.childNodes);
      } else {
        const problem = await res.json().catch(() => ({})); // problem+json: nur der Titel, als Text
        target.textContent = problem.title || String(res.status);
      }
    } catch (e) {
      // Kein automatisches Wiederholen: ein zweiter POST könnte doppelt wirken.
      if (e.name !== 'AbortError') target.textContent = errorText || 'Error';
    }
  };

  document.addEventListener('submit', (ev) => {
    const form = ev.target, sub = ev.submitter;
    if (!(form instanceof HTMLFormElement)) return;
    const attr = (name) => (sub && sub.getAttribute(name)) || '';
    const method = (attr('formmethod') || ('post' in form.dataset ? 'POST' : 'get' in form.dataset ? 'GET' : '')).toUpperCase();
    const url = new URL(attr('formaction') || form.dataset.post || form.dataset.get || form.getAttribute('action') || location.href, location.href);
    const target = targetOf(form);
    if (!target || !['GET', 'POST'].includes(method) || !sameOrigin(url)) return;
    ev.preventDefault();
    const data = new FormData(form);
    if (method === 'GET') {
      url.search = new URLSearchParams(data).toString();
      swap(target, 'GET', url, undefined, form.dataset.error);
    } else {
      const multipart = (attr('formenctype') || form.enctype).includes('multipart');
      swap(target, 'POST', url, multipart ? data : new URLSearchParams(data), form.dataset.error);
    }
  });

  document.addEventListener('click', (ev) => {
    const link = ev.target instanceof Element ? ev.target.closest('a[data-get][data-target]') : null;
    if (!link || ev.button !== 0 || ev.metaKey || ev.ctrlKey || ev.shiftKey) return;
    const url = link.dataset.get || link.href, target = targetOf(link);
    if (!target || !sameOrigin(url)) return;
    ev.preventDefault();
    swap(target, 'GET', url, undefined, link.dataset.error);
  });
})();
