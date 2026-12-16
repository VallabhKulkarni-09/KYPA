import {
  base64UrlDecode,
  decryptEvent,
  deriveMasterKeyBytes,
  deriveSubkeys,
  importAesGcmKey,
  verifyCheck,
} from './crypto.js';

const CODE_RE = /^[23456789ABCDEFGHJKLMNPQRSTUVWXYZ]{8}$/;
const elements = {
  status: document.getElementById('status'),
  landing: document.getElementById('landing'),
  landingForm: document.getElementById('code-form'),
  codeInput: document.getElementById('code-input'),
  landingError: document.getElementById('landing-error'),
  pair: document.getElementById('pair'),
  pairCode: document.getElementById('pair-code'),
  secretForm: document.getElementById('secret-form'),
  secretInput: document.getElementById('secret-input'),
  secretSubmit: document.getElementById('secret-submit'),
  secretCancel: document.getElementById('secret-cancel'),
  pairError: document.getElementById('pair-error'),
  deriveStatus: document.getElementById('derive-status'),
  deriveProgress: document.getElementById('derive-progress'),
  feedPanel: document.getElementById('feed-panel'),
  feedCode: document.getElementById('feed-code'),
  phoneState: document.getElementById('phone-state'),
  viewerCount: document.getElementById('viewer-count'),
  sessionTimer: document.getElementById('session-timer'),
  feed: document.getElementById('feed'),
  emptyFeed: document.getElementById('empty-feed'),
};

const state = {
  code: null,
  info: null,
  eventsKey: null,
  socket: null,
  lastSeq: 0,
  notificationNodes: new Map(),
  timer: null,
  deriveAttempt: 0,
  reconnectAttempt: 0,
  reconnectTimer: null,
  ended: false,
  messageQueue: Promise.resolve(),
};

function displayCode(code) {
  return `${code.slice(0, 4)}-${code.slice(4)}`;
}

function show(section) {
  for (const key of ['landing', 'pair', 'feedPanel']) {
    elements[key].hidden = key !== section;
  }
}

function setStatus(text, kind = '') {
  elements.status.textContent = text;
  elements.status.className = `status ${kind}`.trim();
}

function setError(element, text) {
  element.textContent = text;
}

function normalizeCodeInput(value) {
  return value.toUpperCase().replace(/[^A-Z0-9]/gu, '');
}

function formatTime(timestamp) {
  const date = new Date(timestamp);
  if (Number.isNaN(date.getTime())) return '';
  return date.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
}

function formatDuration(milliseconds) {
  let seconds = Math.max(0, Math.floor(milliseconds / 1000));
  const hours = Math.floor(seconds / 3600);
  seconds -= hours * 3600;
  const minutes = Math.floor(seconds / 60);
  seconds -= minutes * 60;
  if (hours > 0) return `${hours}h ${String(minutes).padStart(2, '0')}m`;
  return `${minutes}m ${String(seconds).padStart(2, '0')}s`;
}

function safeString(value) {
  return typeof value === 'string' ? value : '';
}

function readCodeFromLocation() {
  const segment = location.pathname.split('/').filter(Boolean)[0] ?? '';
  return normalizeCodeInput(decodeURIComponent(segment));
}

function updateEmptyFeed() {
  const hasVisible = [...state.notificationNodes.values()].some((node) => node.isConnected && !node.classList.contains('removed'));
  elements.emptyFeed.hidden = hasVisible;
}

function startTimer() {
  if (state.timer) clearInterval(state.timer);
  const tick = () => {
    if (!state.info) return;
    const remaining = state.info.expiresAt - Date.now();
    if (remaining <= 0) {
      elements.sessionTimer.textContent = 'Session ended';
      if (!state.ended) finish('expired');
      return;
    }
    elements.sessionTimer.textContent = `Session ends in ${formatDuration(remaining)}`;
  };
  tick();
  state.timer = setInterval(tick, 1000);
}

function showPairing() {
  show('pair');
  elements.pairCode.textContent = displayCode(state.code);
  elements.feedCode.textContent = displayCode(state.code);
  setStatus(state.info.phoneOnline ? 'Phone connected — enter your secret' : 'Waiting for the phone…', state.info.phoneOnline ? 'live' : '');
  setError(elements.pairError, '');
  elements.secretSubmit.disabled = false;
  elements.secretInput.disabled = false;
  elements.secretCancel.hidden = true;
  elements.deriveProgress.hidden = true;
  startTimer();
}

function connectSocket() {
  const scheme = location.protocol === 'https:' ? 'wss' : 'ws';
  const socket = new WebSocket(`${scheme}://${location.host}/ws`);
  state.socket = socket;

  socket.addEventListener('open', () => {
    socket.send(JSON.stringify({ type: 'hello', role: 'viewer', code: state.code }));
  });
  socket.addEventListener('message', (event) => {
    let message;
    try {
      message = JSON.parse(event.data);
    } catch {
      return;
    }
    state.messageQueue = state.messageQueue
      .then(() => handleSocketMessage(message))
      .catch(() => {
        setStatus('Could not process an event', 'error');
      });
  });
  socket.addEventListener('close', () => {
    state.socket = null;
    if (!state.ended) {
      elements.phoneState.textContent = 'Connection lost';
      elements.phoneState.className = 'phone-state offline';
      scheduleReconnect();
    }
  });
  socket.addEventListener('error', () => {
    if (!state.ended) setStatus('Connection problem', 'error');
  });
}

function scheduleReconnect() {
  if (state.ended || state.reconnectTimer) return;
  state.reconnectAttempt = Math.min(state.reconnectAttempt + 1, 6);
  const delay = Math.min(15000, 1000 * 2 ** (state.reconnectAttempt - 1));
  setStatus(`Connection lost — reconnecting in ${Math.ceil(delay / 1000)}s`, 'error');
  state.reconnectTimer = setTimeout(() => {
    state.reconnectTimer = null;
    if (!state.ended) connectSocket();
  }, delay);
}

async function handleSocketMessage(message) {
  if (!message || typeof message !== 'object' || typeof message.type !== 'string') return;
  switch (message.type) {
    case 'ready':
      state.reconnectAttempt = 0;
      if (state.reconnectTimer) {
        clearTimeout(state.reconnectTimer);
        state.reconnectTimer = null;
      }
      show('feedPanel');
      elements.feedCode.textContent = displayCode(state.code);
      updatePresence(Boolean(message.phoneOnline), Number(message.viewers) || 0);
      return;
    case 'presence':
      updatePresence(Boolean(message.phoneOnline), Number(message.viewers) || 0);
      return;
    case 'event':
      await handleEvent(message.envelope);
      return;
    case 'closed':
      finish(safeString(message.reason) || 'disconnected');
      return;
    case 'error':
      setStatus(safeString(message.message) || 'Server error', 'error');
      if (message.code === 'invalid_code' || message.code === 'viewer_limit') finish(safeString(message.code));
      return;
    default:
      return;
  }
}

function updatePresence(phoneOnline, viewers) {
  if (phoneOnline) {
    elements.phoneState.textContent = 'Phone connected';
    elements.phoneState.className = 'phone-state online';
    if (!state.ended) setStatus('Live', 'live');
  } else {
    elements.phoneState.textContent = 'Phone offline — waiting for it to return';
    elements.phoneState.className = 'phone-state offline';
    if (!state.ended) setStatus('Phone offline', '');
  }
  elements.viewerCount.textContent = viewers === 1 ? '1 viewer' : `${viewers} viewers`;
}

async function handleEvent(envelope) {
  if (!state.eventsKey || !state.code || state.ended) return;
  if (!envelope || envelope.v !== 1 || !Number.isSafeInteger(envelope.seq) || envelope.seq < 1) return;
  if (envelope.seq <= state.lastSeq) return;

  let value;
  try {
    const decrypted = await decryptEvent(state.eventsKey, state.code, envelope);
    value = decrypted.value;
  } catch {
    setStatus('Could not decrypt an event', 'error');
    return;
  }

  if (envelope.seq > state.lastSeq + 1) addGapMarker();
  state.lastSeq = envelope.seq;
  renderNotification(value);
}

function addGapMarker() {
  const marker = document.createElement('li');
  marker.className = 'gap';
  marker.textContent = 'Some notifications were missed while this page was not connected.';
  elements.feed.prepend(marker);
}

function renderNotification(value) {
  if (!value || typeof value !== 'object') return;
  const kind = value.kind;
  const id = safeString(value.id);
  if (!id) return;

  if (kind === 'removed') {
    const node = state.notificationNodes.get(id);
    if (node) {
      node.classList.add('removed');
      state.notificationNodes.delete(id);
      setTimeout(() => {
        node.remove();
        updateEmptyFeed();
      }, 500);
    }
    updateEmptyFeed();
    return;
  }
  if (kind !== 'posted' && kind !== 'updated') return;

  let node = state.notificationNodes.get(id);
  if (!node) {
    node = document.createElement('li');
    node.className = 'notification';
    node.dataset.notificationId = id;

    const app = document.createElement('p');
    app.className = 'app';
    const title = document.createElement('p');
    title.className = 'title';
    const text = document.createElement('p');
    text.className = 'text';
    const time = document.createElement('p');
    time.className = 'time';

    node.append(app, title, text, time);
    state.notificationNodes.set(id, node);
  }

  const app = node.querySelector('.app');
  const title = node.querySelector('.title');
  const text = node.querySelector('.text');
  const time = node.querySelector('.time');
  const hidden = value.hidden === true;
  const appName = safeString(value.app) || safeString(value.pkg) || 'Unknown app';

  node.classList.toggle('hidden', hidden);
  app.textContent = appName;
  if (hidden) {
    title.textContent = 'Hidden notification';
    text.textContent = 'Content was hidden on the phone, or is hidden for this app.';
  } else {
    title.textContent = safeString(value.title) || '(no title)';
    text.textContent = safeString(value.text) || '(no text)';
  }
  time.textContent = formatTime(value.ts);

  if (!node.isConnected) elements.feed.prepend(node);
  updateEmptyFeed();
}

function finish(reason) {
  if (state.ended) return;
  state.ended = true;
  if (state.timer) {
    clearInterval(state.timer);
    state.timer = null;
  }
  if (state.reconnectTimer) {
    clearTimeout(state.reconnectTimer);
    state.reconnectTimer = null;
  }
  state.deriveAttempt += 1;
  elements.secretCancel.hidden = true;
  elements.deriveProgress.hidden = true;
  const reasons = {
    expired: 'The session expired.',
    disconnected: 'The phone ended the session.',
    idle: 'The session was idle for too long.',
    limit: 'The session hit a limit.',
    shutdown: 'The server restarted. Start a new session from the phone.',
    invalid_code: 'The session is no longer available. Start a new session from the phone.',
    viewer_limit: 'This session already has the maximum of 3 viewers.',
  };
  const message = reasons[reason] ?? 'The session ended.';
  setStatus(message, 'error');
  elements.phoneState.textContent = message;
  elements.phoneState.className = 'phone-state offline';
  if (!elements.pair.hidden) {
    setError(elements.pairError, message);
    elements.secretSubmit.disabled = true;
    elements.secretInput.disabled = true;
  }
  if (state.socket && state.socket.readyState <= WebSocket.OPEN) {
    try {
      state.socket.close();
    } catch {
      // already closed
    }
  }
}

async function handleSecretSubmit(event) {
  event.preventDefault();
  if (state.ended || !state.info || !state.code) return;
  const secret = elements.secretInput.value;
  if (secret.length < 10) {
    setError(elements.pairError, 'Use at least 10 characters.');
    return;
  }

  const attempt = state.deriveAttempt + 1;
  state.deriveAttempt = attempt;
  setError(elements.pairError, '');
  elements.deriveStatus.textContent = 'Deriving the key… this can take a moment.';
  elements.deriveProgress.hidden = false;
  elements.secretSubmit.disabled = true;
  elements.secretInput.disabled = true;
  elements.secretCancel.hidden = false;
  await new Promise((resolve) => requestAnimationFrame(() => resolve()));

  try {
    const salt = base64UrlDecode(state.info.salt);
    const masterKey = await deriveMasterKeyBytes(secret, salt, state.info.kdf.iter);
    if (attempt !== state.deriveAttempt || state.ended) return;
    const { checkKey, eventsKey } = await deriveSubkeys(masterKey);
    const checkKeyObject = await importAesGcmKey(checkKey);
    const checkOk = await verifyCheck(checkKeyObject, base64UrlDecode(state.info.check));
    if (attempt !== state.deriveAttempt || state.ended) return;
    if (!checkOk) {
      setError(elements.pairError, 'Wrong secret. Check the secret shown on your phone and try again.');
      elements.secretInput.select();
      return;
    }
    state.eventsKey = await importAesGcmKey(eventsKey);
    elements.secretInput.value = '';
    show('feedPanel');
    connectSocket();
  } catch {
    if (attempt === state.deriveAttempt) {
      setError(elements.pairError, 'Could not decrypt this session. Check the secret and try again.');
    }
  } finally {
    if (attempt === state.deriveAttempt) {
      elements.deriveStatus.textContent = '';
      elements.deriveProgress.hidden = true;
      elements.secretSubmit.disabled = false;
      elements.secretInput.disabled = false;
      elements.secretCancel.hidden = true;
    }
  }
}

function handleSecretCancel() {
  state.deriveAttempt += 1;
  elements.deriveStatus.textContent = 'Key derivation cancelled.';
  elements.deriveProgress.hidden = true;
  elements.secretCancel.hidden = true;
  elements.secretSubmit.disabled = false;
  elements.secretInput.disabled = false;
  setError(elements.pairError, '');
}

function handleCodeSubmit(event) {
  event.preventDefault();
  const code = normalizeCodeInput(elements.codeInput.value);
  if (!CODE_RE.test(code)) {
    setError(elements.landingError, 'Enter the 8-character code from your phone.');
    return;
  }
  location.assign(`/${encodeURIComponent(code)}`);
}

async function loadRoom(code) {
  state.code = code;
  elements.pairCode.textContent = displayCode(code);
  setStatus('Loading session…');
  try {
    const response = await fetch(`/api/rooms/${encodeURIComponent(code)}`, {
      cache: 'no-store',
      headers: { Accept: 'application/json' },
    });
    if (response.status === 404) {
      setStatus('Session not found', 'error');
      show('landing');
      setError(elements.landingError, 'That code is unknown or has expired. Start a new session on your phone.');
      return;
    }
    if (!response.ok) throw new Error(`HTTP ${response.status}`);
    const info = await response.json();
    if (
      !info ||
      typeof info !== 'object' ||
      !info.kdf ||
      !Number.isSafeInteger(info.kdf.iter) ||
      typeof info.salt !== 'string' ||
      typeof info.check !== 'string' ||
      !Number.isSafeInteger(info.expiresAt)
    ) {
      throw new Error('invalid room info');
    }
    state.info = info;
    showPairing();
  } catch {
    setStatus('Could not load session', 'error');
    show('landing');
    setError(elements.landingError, 'Could not load that session. Check your connection and try again.');
  }
}

async function init() {
  elements.landingForm.addEventListener('submit', handleCodeSubmit);
  elements.secretForm.addEventListener('submit', (event) => {
    void handleSecretSubmit(event);
  });
  elements.secretCancel.addEventListener('click', handleSecretCancel);
  window.addEventListener('beforeunload', () => {
    if (state.timer) clearInterval(state.timer);
    if (state.reconnectTimer) clearTimeout(state.reconnectTimer);
    if (state.socket) state.socket.close();
  });

  const code = readCodeFromLocation();
  if (!code) {
    show('landing');
    setStatus('Ready');
    return;
  }
  if (!CODE_RE.test(code)) {
    show('landing');
    setStatus('Invalid code', 'error');
    setError(elements.landingError, 'That does not look like an 8-character session code.');
    return;
  }
  await loadRoom(code);
}

void init();
