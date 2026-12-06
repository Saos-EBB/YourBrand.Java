// Medien-Upload: Datei roh nach /media/upload (purpose=profile), danach POST /profile/media mit der Id.
// Ohne JS bleibt nur der Hinweistext. Zeigt außerdem das Restbudget (GET /media/budget).
(() => {
  const inputs = document.querySelectorAll('input[data-upload]');
  if (!inputs.length) return;
  const hint = document.querySelector('[data-upload-hint]');
  if (hint) hint.hidden = true;

  const budget = document.querySelector('[data-budget]');
  if (budget) {
    fetch('/media/budget', { credentials: 'same-origin', headers: { 'Accept': 'application/json' } })
      .then((r) => (r.ok ? r.json() : null))
      .then((b) => {
        if (!b) return;
        const mb = (n) => (n / 1048576).toFixed(1);
        const s = (n) => Math.round(n / 1000);
        const vals = [mb(b.usedBytes), mb(b.budgetBytes), s(b.audioMs), s(b.audioMaxMs), s(b.videoMs), s(b.videoMaxMs)];
        budget.textContent = (budget.dataset.pattern || '').replace(/\{(\d)\}/g, (m, i) => vals[Number(i)] ?? m);
      })
      .catch(() => {});
  }

  inputs.forEach((input) => {
    input.hidden = false;
    input.addEventListener('change', async () => {
      const file = input.files && input.files[0];
      if (!file) return;
      const kind = input.dataset.upload;
      try {
        const up = await fetch('/media/upload?kind=' + encodeURIComponent(kind) + '&purpose=profile', {
          method: 'POST', body: file, credentials: 'same-origin', headers: { 'Accept': 'application/json' },
        });
        if (!up.ok) throw new Error(String(up.status));
        const { id } = await up.json();
        const res = await fetch('/profile/media', {
          method: 'POST', credentials: 'same-origin',
          body: new URLSearchParams({ kind, file_id: id }),
        });
        if (!res.ok) throw new Error(String(res.status));
        location.reload();
      } catch (e) {
        input.insertAdjacentText('afterend', input.dataset.error || 'Error');
      }
    });
  });
})();
