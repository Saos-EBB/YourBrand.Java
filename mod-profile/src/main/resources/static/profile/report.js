// Melden ohne Seitenwechsel: zeigt nach Erfolg einen Text statt der JSON-Antwort. Ohne JS geht das Formular normal.
(() => {
  const form = document.querySelector('form[data-report]');
  if (!form) return;
  form.addEventListener('submit', async (ev) => {
    ev.preventDefault();
    const out = form.querySelector('[data-report-result]');
    try {
      const res = await fetch(form.action, {
        method: 'POST', credentials: 'same-origin', headers: { 'Accept': 'application/json' },
        body: new URLSearchParams(new FormData(form)),
      });
      out.textContent = res.ok ? form.dataset.ok : form.dataset.error;
    } catch (e) {
      out.textContent = form.dataset.error;
    }
  });
})();
