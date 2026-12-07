// Chat-Client: WebSocket /ws mit Reconnect (Backoff 1 s, 2 s, 4 s ... höchstens 30 s, plus 0-1 s Zufall), neue Nachrichten
// per DOM-Knoten und textContent (nie als HTML), Gelesen-Marken, Tippen, Ping, Presence und Medien-Upload.
// Ohne JS bleibt das normale Formular (POST /chat/<id>/send) und die Seite wird beim Laden gerendert.
// Texte kommen aus data-text-*-Attributen der Seite. Keine Abhängigkeiten.
(() => {
  const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
  const MAX_BACKOFF_MS = 30000;
  const PING_MS = 30000;
  const PRESENCE_MS = 60000;
  const root = document.querySelector('[data-chat]');
  const index = document.querySelector('[data-chat-index]');
  if (!root && !index) return;

  const text = (attr) => {
    const el = root || index;
    return el.getAttribute(attr) || '';
  };
  const me = root ? root.getAttribute('data-me') : null;
  const other = root ? root.getAttribute('data-chat') : null;
  const list = document.getElementById('chat-messages');
  const form = root ? root.querySelector('form[action$="/send"]') : null;
  const area = document.getElementById('chat-text');
  const mediaField = document.getElementById('chat-media-id');
  const status = document.querySelector('[data-upload-status]');
  const typingEl = document.querySelector('[data-typing]');

  // ---------------------------------------------------------------- WebSocket mit Backoff
  let ws = null;
  let attempt = 0;
  let stableTimer = null;
  const open = () => ws && ws.readyState === WebSocket.OPEN;
  const send = (type, data) => {
    if (open()) ws.send(JSON.stringify({ type, data }));
  };
  const connect = () => {
    const url = (location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/ws';
    ws = new WebSocket(url);
    ws.addEventListener('open', () => {
      // Backoff erst zurücksetzen, wenn die Verbindung hält (10 s offen oder erste Nachricht), sonst flattert sie.
      clearTimeout(stableTimer);
      stableTimer = setTimeout(() => { attempt = 0; }, 10000);
      askPresence();
      if (other) {
        sendRead();
      }
    });
    ws.addEventListener('message', (ev) => {
      attempt = 0;
      let frame;
      try {
        frame = JSON.parse(ev.data);
      } catch (e) {
        return;
      }
      if (frame && typeof frame.type === 'string') handle(frame.type, frame.data || {});
    });
    // Auch bei 1008/1009 neu verbinden (mit Backoff), nie in einer engen Schleife.
    ws.addEventListener('close', () => {
      clearTimeout(stableTimer);
      const delay = Math.min(MAX_BACKOFF_MS, 1000 * Math.pow(2, attempt)) + Math.random() * 1000;
      attempt = Math.min(attempt + 1, 16);
      setTimeout(connect, delay);
    });
  };

  // ---------------------------------------------------------------- Ping und Presence
  const askPresence = () => {
    const ids = [];
    document.querySelectorAll('[data-presence]').forEach((el) => {
      const id = el.getAttribute('data-presence');
      if (UUID.test(id) && ids.indexOf(id) < 0 && ids.length < 100) ids.push(id);
    });
    if (ids.length) send('chat.presence', { ids });
  };
  const showPresence = (online) => {
    document.querySelectorAll('[data-presence]').forEach((el) => {
      const on = online.indexOf(el.getAttribute('data-presence')) >= 0;
      if (on) {
        el.setAttribute('data-online', '1');
        el.textContent = text('data-text-online');
      } else {
        el.removeAttribute('data-online');
        el.textContent = '';
      }
    });
  };
  setInterval(() => send('chat.ping', {}), PING_MS);
  setInterval(askPresence, PRESENCE_MS);

  // ---------------------------------------------------------------- Nachrichten
  const find = (id) => (list && UUID.test(id) ? list.querySelector('li[data-message="' + id + '"]') : null);

  const el = (tag, cls) => {
    const n = document.createElement(tag);
    if (cls) n.className = cls;
    return n;
  };
  const formatTime = (iso) => {
    const t = new Date(iso);
    return isNaN(t.getTime()) ? '' : t.toLocaleString([], { day: '2-digit', month: '2-digit', hour: '2-digit', minute: '2-digit' });
  };
  const scrollDown = () => window.scrollTo(0, document.body.scrollHeight);

  // Gleiche Struktur wie in conversation.jte: li.msg > (Avatar) + div.msg-col > div.bubble + div.msg-foot.
  const addMessage = (d) => {
    if (!list || !UUID.test(d.id) || find(d.id)) return;
    const at = typeof d.at === 'string' ? d.at : new Date().toISOString();
    const mine = d.from === me;
    const li = el('li', 'msg');
    li.setAttribute('data-message', d.id);
    li.setAttribute('data-at', at);
    if (mine) li.setAttribute('data-mine', '1');
    const head = document.querySelector('[data-chat-initial]');
    if (!mine && head) {
      const av = el('span', 'avatar chat-avatar chat-avatar-sm');
      av.setAttribute('aria-hidden', 'true');
      av.textContent = head.textContent;
      li.appendChild(av);
    }
    const col = el('div', 'msg-col');
    const bubble = el('div', 'bubble');
    const span = el('span', 'chat-text');
    span.textContent = typeof d.text === 'string' ? d.text : '';
    bubble.appendChild(span);
    const media = typeof d.mediaId === 'string' && UUID.test(d.mediaId) ? mediaElement(d.mediaKind, d.mediaId) : null;
    if (media) bubble.appendChild(media);
    col.appendChild(bubble);
    const foot = el('div', 'msg-foot');
    const time = el('time', 'chat-time');
    time.setAttribute('datetime', at);
    time.textContent = formatTime(at);
    foot.appendChild(time);
    col.appendChild(foot);
    li.appendChild(col);
    list.appendChild(li);
    scrollDown();
  };

  // Genau ein Element nach der Art im Frame (photo|audio|video), alles andere wird ignoriert.
  const mediaElement = (kind, id) => {
    const tag = { photo: 'img', audio: 'audio', video: 'video' }[kind];
    if (!tag) return null;
    const el = document.createElement(tag);
    if (tag === 'img') {
      el.alt = '';
      el.loading = 'lazy';
    } else {
      el.controls = true;
    }
    el.src = '/media/' + id;
    return el;
  };

  const editMessage = (d) => {
    const li = find(d.id);
    const span = li && li.querySelector('.chat-text');
    if (span && typeof d.text === 'string') span.textContent = d.text;
  };

  const deleteMessage = (d) => {
    const li = find(d.id);
    if (!li) return;
    const bubble = li.querySelector('.bubble');
    if (bubble) {
      while (bubble.firstChild) bubble.removeChild(bubble.firstChild);
      const em = el('em', 'chat-deleted');
      em.textContent = text('data-text-deleted');
      bubble.appendChild(em);
    }
    const menu = li.querySelector('.msg-menu');
    if (menu) menu.remove();
  };

  const inThisChat = (d) => (d.from === me && d.to === other) || (d.from === other && d.to === me);

  let typingTimer = null;
  const showTyping = () => {
    if (!typingEl) return;
    typingEl.textContent = text('data-text-typing');
    clearTimeout(typingTimer);
    typingTimer = setTimeout(() => { typingEl.textContent = ''; }, 3000);
  };

  const handle = (type, d) => {
    if (type === 'chat.presence' && Array.isArray(d.online)) {
      showPresence(d.online);
    } else if (!root) {
      return;
    } else if (type === 'chat.message.new' && inThisChat(d)) {
      addMessage(d);
      if (d.from === other) sendRead();
    } else if (type === 'chat.message.edited' && inThisChat(d)) {
      editMessage(d);
    } else if (type === 'chat.message.deleted' && inThisChat(d)) {
      deleteMessage(d);
    } else if (type === 'chat.typing' && d.from === other) {
      showTyping();
    } else if (type === 'chat.read' && d.by === other && list && typeof d.upto === 'string') {
      list.setAttribute('data-read-upto', d.upto);
    }
  };

  // ---------------------------------------------------------------- Gelesen (höchstens 1 pro Sekunde)
  let lastRead = 0;
  let readTimer = null;
  let sentUpto = null;
  const sendRead = () => {
    if (!list || document.visibilityState !== 'visible') return;
    const wait = lastRead + 1000 - Date.now();
    if (wait > 0) {
      if (!readTimer) {
        readTimer = setTimeout(() => { readTimer = null; sendRead(); }, wait);
      }
      return;
    }
    const theirs = list.querySelectorAll('li[data-message]:not([data-mine])');
    const last = theirs.length ? theirs[theirs.length - 1].getAttribute('data-message') : null;
    if (!last || last === sentUpto || !open()) return;
    sentUpto = last;
    lastRead = Date.now();
    send('chat.read', { other, upto: last });
  };
  document.addEventListener('visibilitychange', sendRead);

  // ---------------------------------------------------------------- Tippen (höchstens 1 pro 2 s)
  let lastTyping = 0;
  if (area) {
    area.addEventListener('input', () => {
      if (Date.now() - lastTyping < 2000) return;
      lastTyping = Date.now();
      send('chat.typing', { to: other });
    });
  }

  // ---------------------------------------------------------------- Senden
  const say = (msg) => { if (status) status.textContent = msg; };
  if (form) {
    const button = form.querySelector('button[type="submit"]');
    let sending = false;
    form.addEventListener('submit', async (ev) => {
      ev.preventDefault();
      const hasMedia = !!(mediaField && mediaField.value);
      const sentText = area ? area.value : '';
      if (sending || (!sentText.trim() && !hasMedia)) return;
      sending = true;
      if (button) button.disabled = true;
      const body = new URLSearchParams(new FormData(form));
      try {
        const res = await fetch(form.action, {
          method: 'POST', credentials: 'same-origin', body, redirect: 'manual',
          headers: { 'X-Requested-With': 'fetch', 'Accept': 'application/json' },
        });
        if (res.ok) {
          if (area) area.value = '';
          if (mediaField) mediaField.value = '';
          say('');
          if (!open()) {
            // Kein WebSocket: die Nachricht kommt nicht per Frame, also selbst anhängen (Medien: neu laden).
            let id = null;
            try {
              id = (await res.json()).id;
            } catch (e) {
              id = null;
            }
            if (hasMedia || !id) {
              location.reload();
            } else {
              addMessage({ id, from: me, to: other, text: sentText.trim(), at: new Date().toISOString() });
            }
          }
        } else if (hasMedia && res.status === 400) {
          say(text('data-text-not_approved'));
        } else if (res.status === 429) {
          say(text('data-text-rate_limited'));
        } else {
          say(text('data-text-failed'));
        }
      } catch (e) {
        form.submit();   // Fallback: normaler POST ohne JS-Logik
        return;
      } finally {
        sending = false;
        if (button) button.disabled = false;
      }
    });
  }

  // ---------------------------------------------------------------- Upload
  const input = document.querySelector('input[data-chat-upload]');
  if (input) {
    input.addEventListener('change', async () => {
      const file = input.files && input.files[0];
      if (!file) return;
      const prefix = (file.type || '').split('/')[0];
      if (prefix !== 'image' && prefix !== 'audio' && prefix !== 'video') {
        say(text('data-text-unsupported'));
        return;
      }
      const kind = prefix === 'image' ? 'photo' : prefix;
      say(text('data-text-uploading'));
      try {
        const res = await fetch('/media/upload?kind=' + kind + '&purpose=chat', {
          method: 'POST', credentials: 'same-origin', body: file, headers: { 'Accept': 'application/json' },
        });
        const json = res.ok ? await res.json() : null;
        if (json && typeof json.id === 'string' && UUID.test(json.id) && mediaField) {
          mediaField.value = json.id;
          say(text('data-text-uploaded'));
        } else if (res.status === 413) {
          say(text('data-text-too_large'));
        } else if (res.status === 415) {
          say(text('data-text-unsupported_type'));
        } else if (res.status === 429) {
          say(text('data-text-rate_limited'));
        } else {
          say(text('data-text-failed'));
        }
      } catch (e) {
        say(text('data-text-failed'));
      }
      input.value = '';
    });
  }

  document.querySelectorAll('time.chat-time[datetime]').forEach((t) => {
    const f = formatTime(t.getAttribute('datetime'));
    if (f) t.textContent = f;
  });
  if (list && other) {
    scrollDown();
    sendRead();
  }
  connect();
})();
