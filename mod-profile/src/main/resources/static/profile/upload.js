// Medien: Datei roh nach /media/upload (purpose=profile), dann das Formular [data-upload-form] (POST /profile/media)
// mit kind und file_id. Beim Ersetzen wird zuerst die alte Datei gelöst und bei media gelöscht (POST /media/<id>/delete),
// dann hochgeladen: Profil-Dateien zählen ins Budget, ein Upload vor dem Löschen sprengte es. Scheitert der Upload, ist
// der Platz leer. Scheitert das Verknüpfen, wird die neue Datei gelöscht. Ohne JS bleibt nur der Hinweistext.
(() => {
  const form = document.querySelector('form[data-upload-form]');
  if (!form) return;
  const hint = document.querySelector('[data-upload-hint]');
  if (hint) hint.hidden = true;
  const controls = form.querySelector('[data-upload-controls]');
  if (controls) controls.hidden = false;

  const post = (url, body, manual) => fetch(url, {
    method: 'POST', credentials: 'same-origin', body, headers: { 'Accept': 'application/json' },
    redirect: manual ? 'manual' : 'follow',
  });
  // POSTs an /profile/* antworten 303: mit redirect 'manual' ist Erfolg opaqueredirect, 303 oder 2xx. Nie dem
  // Redirect folgen (ein fehlgeschlagenes GET danach darf nichts bedeuten).
  const linked = (res) => res.type === 'opaqueredirect' || res.status === 303 || res.ok;
  const drop = (id) => (id ? post('/media/' + encodeURIComponent(id) + '/delete').catch(() => {}) : Promise.resolve());
  const link = (kind, id) => {
    form.elements.kind.value = kind;
    form.elements.file_id.value = id;
    return post(form.action, new URLSearchParams(new FormData(form)), true);
  };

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

  // Entfernen: erst lösen, nur bei Erfolg die Datei bei media löschen.
  document.querySelectorAll('form[data-remove]').forEach((f) => {
    f.addEventListener('submit', async (ev) => {
      ev.preventDefault();
      try {
        const res = await post(f.action, new URLSearchParams(new FormData(f)), true);
        if (!linked(res)) throw new Error(String(res.status));
        await drop(f.dataset.remove);
        location.reload();
      } catch (e) {
        f.insertAdjacentText('beforeend', f.dataset.error || 'Error');
      }
    });
  });

  form.querySelectorAll('input[data-upload]').forEach((input) => {
    input.addEventListener('change', async () => {
      const file = input.files && input.files[0];
      if (!file) return;
      const kind = input.dataset.upload;
      const old = document.querySelector('#profile-' + kind + ' [data-media]');
      const oldId = old ? old.dataset.media : null;
      let newId = null;
      try {
        if (oldId) {
          // Ersetzen: alte Datei zuerst lösen und löschen, sonst sprengt der Upload das Budget.
          const res = await link(kind, '');
          if (!linked(res)) throw new Error(String(res.status));
          await drop(oldId);
        }
        const up = await post('/media/upload?kind=' + encodeURIComponent(kind) + '&purpose=profile', file);
        if (!up.ok) throw new Error(String(up.status));
        newId = (await up.json()).id;
        const res = await link(kind, newId);
        if (!linked(res)) {
          await drop(newId);   // sicher nicht verknüpft: die Antwort kam und war ein Fehler
          newId = null;
          throw new Error(String(res.status));
        }
        location.reload();
      } catch (e) {
        input.insertAdjacentText('afterend', input.dataset.error || 'Error');
      }
    });
  });
})();
