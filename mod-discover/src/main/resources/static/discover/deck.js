// Deck: Wischen (rechts = Like, links = Skip), Pfeiltasten und Absenden per fetch. Ohne JS gehen die Formulare normal.
// Nach jeder Aktion kommt das Deck als Fragment vom Server (X-Requested-With: fetch) und ersetzt [data-deck].
(() => {
  const deck = () => document.querySelector('[data-deck]');
  let busy = false;

  const reload = async (url) => {
    const res = await fetch(url, { credentials: 'same-origin', headers: { 'Accept': 'text/html', 'X-Requested-With': 'fetch' } });
    if (!res.ok) throw new Error('reload ' + res.status);
    const doc = new DOMParser().parseFromString(await res.text(), 'text/html');
    const fresh = doc.querySelector('[data-deck]');
    if (!fresh) throw new Error('no deck');
    deck().replaceWith(fresh);
  };

  const showError = () => deck()?.querySelector('[data-deck-error]')?.removeAttribute('hidden');

  const act = async (form) => {
    if (busy) return;
    busy = true;
    try {
      const res = await fetch(form.action, {
        method: 'POST', credentials: 'same-origin', body: new URLSearchParams(),
        headers: { 'Accept': 'application/json', 'X-Requested-With': 'fetch' },
      });
      let url = '/discover';
      if (res.ok) {
        const data = await res.json().catch(() => ({}));
        if (data.result === 'accepted') {
          const id = form.closest('[data-card]')?.dataset.card;
          if (id) url = '/discover?match=' + encodeURIComponent(id);
        }
      }
      await reload(url);
      if (!res.ok) showError();
    } catch (e) {
      showError();
    } finally {
      busy = false;
    }
  };

  const press = (kind) => {
    const form = deck()?.querySelector('form[data-action="' + kind + '"]');
    if (form) act(form);
  };

  document.addEventListener('submit', (ev) => {
    const form = ev.target;
    if (form instanceof HTMLFormElement && form.dataset.action && form.closest('[data-deck]')) {
      ev.preventDefault();
      act(form);
    }
  });

  document.addEventListener('keydown', (ev) => {
    if (ev.altKey || ev.ctrlKey || ev.metaKey || ev.shiftKey) return;
    if (ev.target instanceof Element && ev.target.closest('button, a, input, textarea, select')) return;
    if (ev.key === 'ArrowRight') press('like');
    else if (ev.key === 'ArrowLeft') press('skip');
  });

  // Wischen per Touch und Maus (Pointer Events): ab 80 px, überwiegend waagrecht.
  let start = null;
  document.addEventListener('pointerdown', (ev) => {
    if (ev.button !== 0 || !(ev.target instanceof Element) || ev.target.closest('button, a, input')) return;
    start = ev.target.closest('[data-card]') ? { x: ev.clientX, y: ev.clientY } : null;
  });
  document.addEventListener('pointerup', (ev) => {
    if (!start) return;
    const dx = ev.clientX - start.x, dy = ev.clientY - start.y;
    start = null;
    if (Math.abs(dx) >= 80 && Math.abs(dx) > 2 * Math.abs(dy)) press(dx > 0 ? 'like' : 'skip');
  });
  document.addEventListener('pointercancel', () => { start = null; });
})();
