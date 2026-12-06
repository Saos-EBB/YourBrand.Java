// Standort übernehmen: füllt die Felder lat/lon aus navigator.geolocation. Ohne JS bleiben die Zahlenfelder.
(() => {
  const btn = document.querySelector('button[data-geo]');
  if (!btn || !navigator.geolocation) return;
  btn.hidden = false;
  btn.addEventListener('click', () => {
    navigator.geolocation.getCurrentPosition((pos) => {
      document.getElementById('profile-lat').value = String(pos.coords.latitude);
      document.getElementById('profile-lon').value = String(pos.coords.longitude);
    }, () => { btn.textContent = btn.dataset.error || 'Error'; });
  });
})();
