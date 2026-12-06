// Medien: Datei roh nach /media/upload (purpose=profile), dann das Formular [data-upload-form] (POST /profile/media)
// mit kind und file_id. Die alte Datei wird danach bei media gelöscht (POST /media/<id>/delete), sonst bliebe sie im
// Budget. Scheitert das Verknüpfen, wird die neue Datei gelöscht. Ohne JS bleibt nur der Hinweistext.
(() => {
  const form = document.querySelector('form[data-upload-form]');
  if (!form) return;
  const hint = document.querySelector('[data-upload-hint]');
  if (hint) hint.hidden = true;

  const post = (url, body) => fetch(url, {
    method: 'POST', credentials: 'same-origin', body, headers: { 'Accept': 'application/json' },
  });
  const drop = (id) => (id ? post('/media/' + encodeURIComponent(id) + '/delete').catch(() => {}) : Promise.resolve());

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

  // Entfernen: erst lösen, dann die Datei bei media löschen (gibt das Budget frei).
  document.querySelectorAll('form[data-remove]').forEach((f) => {
    f.addEventListener('submit', async (ev) => {
      ev.preventDefault();
      const res = await post(f.action, new URLSearchParams(new FormData(f)));
      if (res.ok) await drop(f.dataset.remove);
      location.reload();
    });
  });

  form.querySelectorAll('input[data-upload]').forEach((input) => {
    input.hidden = false;
    input.addEventListener('change', async () => {
      const file = input.files && input.files[0];
      if (!file) return;
      const kind = input.dataset.upload;
      const old = document.querySelector('#profile-' + kind + ' [data-media]');
      const oldId = old ? old.dataset.media : null;
      let newId = null;
      try {
        const up = await post('/media/upload?kind=' + encodeURIComponent(kind) + '&purpose=profile', file);
        if (!up.ok) throw new Error(String(up.status));
        newId = (await up.json()).id;
        form.elements.kind.value = kind;
        form.elements.file_id.value = newId;
        const res = await post(form.action, new URLSearchParams(new FormData(form)));
        if (!res.ok) throw new Error(String(res.status));
        await drop(oldId);
        location.reload();
      } catch (e) {
        await drop(newId);
        input.insertAdjacentText('afterend', input.dataset.error || 'Error');
      }
    });
  });
})();
