'use strict';

const parentOrigin = new URLSearchParams(location.search).get('parent');
const el = id => document.getElementById(id);
const validToken = value => typeof value === 'string' && /^[0-9a-f]{64}$/.test(value);
let sessionPath = null;
let remembered = null;
let player = null;
let active = false;
let action = 0;
let poll = null;

function announce(type, extra) {
  parent.postMessage({ type, ...extra }, parentOrigin);
}

function state(value) { announce('camera-state', { state: value }); }

function clearPlayer() {
  clearTimeout(poll);
  player?.remove();
  player = null;
  el('camera-view').hidden = true;
}

function message(text = '') {
  el('error').textContent = text;
  el('error').hidden = !text;
}

function showSignIn(text) {
  clearPlayer();
  message(text);
  el('connect').hidden = !active;
  if (active) state('signin');
}

async function request(path, options = {}) {
  const abort = new AbortController();
  const timer = setTimeout(() => abort.abort(), 8000);
  try {
    return await fetch(path, {
      credentials: 'omit',
      cache: 'no-store',
      redirect: 'error',
      signal: abort.signal,
      ...options,
    });
  } finally { clearTimeout(timer); }
}

function useSession(body) {
  if (!/^\/viewer-session\/[0-9a-f]{64}\/$/.test(body.path || '')) throw new Error('Invalid session');
  sessionPath = body.path;
}

async function restoreSession(generation) {
  if (sessionPath) {
    const response = await request(sessionPath + 'pwa/check');
    if (!active || generation !== action) return false;
    if (response.ok) return true;
    if (response.status !== 401) throw new Error('Camera unavailable');
    sessionPath = null;
  }
  if (remembered) {
    const response = await request('/pwa/session', {
      method: 'POST',
      headers: { 'X-Camera-Viewer': parentOrigin, 'X-Camera-Remembered': remembered },
    });
    if (!active || generation !== action) return false;
    if (response.ok) {
      const body = await response.json();
      if (!active || generation !== action) return false;
      useSession(body);
      return true;
    }
    if (response.status !== 401) throw new Error('Camera unavailable');
    remembered = null;
    announce('camera-remembered', { token: null });
  }
  showSignIn('Sign in to reconnect.');
  return false;
}

function openPlayer() {
  if (player?.getAttribute('src') === sessionPath) return;
  clearPlayer();
  el('connect').hidden = true;
  player = document.createElement('iframe');
  player.title = 'Live camera controls';
  player.allow = 'autoplay; microphone; fullscreen';
  player.allowFullscreen = true;
  player.referrerPolicy = 'no-referrer';
  player.src = sessionPath;
  player.addEventListener('load', () => state('online'), { once: true });
  el('camera-view').append(player);
  el('camera-view').hidden = false;
}

async function connect(generation) {
  try {
    if (!(await restoreSession(generation))) return;
    openPlayer();
    poll = setTimeout(() => connect(generation), 30000);
  } catch {
    if (!active || generation !== action) return;
    clearPlayer();
    state('offline');
    poll = setTimeout(() => connect(generation), 5000);
  }
}

function activate(token) {
  if (validToken(token)) remembered = token;
  if (active) return;
  active = true;
  const generation = ++action;
  if (!sessionPath && !remembered) {
    showSignIn();
    return;
  }
  el('connect').hidden = true;
  state('loading');
  connect(generation);
}

function deactivate() {
  active = false;
  action++;
  clearPlayer();
  el('password').value = '';
}

function signOut(token) {
  const currentToken = sessionPath?.split('/')[2];
  sessionPath = null;
  remembered = null;
  action++;
  showSignIn();
  if (!validToken(token)) return;
  const headers = { 'X-Camera-Viewer': parentOrigin, 'X-Camera-Remembered': token };
  if (validToken(currentToken)) headers['X-Camera-Session'] = currentToken;
  request('/pwa/logout', { method: 'POST', headers, keepalive: true }).catch(() => {});
}

// Camera Viewer asks this camera to send theft alarm alerts to the viewer's device.
async function registerPush(data) {
  if (!sessionPath || typeof data.key !== 'string' || typeof data.subscription?.endpoint !== 'string') return;
  try {
    const response = await request(sessionPath + 'guard/subscribe', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ subscription: data.subscription, key: data.key }),
    });
    const body = await response.json().catch(() => ({}));
    announce('camera-push', { result: body.result || (response.ok ? 'added' : 'error'), subscribers: body.subscribers });
  } catch {
    announce('camera-push', { result: 'error' });
  }
}

window.addEventListener('message', event => {
  if (event.source !== parent || event.origin !== parentOrigin) return;
  if (event.data?.type === 'viewer-signout') signOut(event.data.remembered);
  if (event.data?.type === 'viewer-push') registerPush(event.data);
  if (event.data?.type !== 'viewer-active') return;
  if (event.data.active) activate(event.data.remembered);
  else deactivate();
});

el('sign-in').addEventListener('submit', async event => {
  event.preventDefault();
  if (!active) return;
  const generation = ++action;
  const submit = event.submitter || el('sign-in').querySelector('button');
  const username = el('username').value;
  const password = el('password').value;
  const bytes = new TextEncoder().encode(username + ':' + password);
  const encoded = btoa(String.fromCharCode(...bytes));
  el('password').value = '';
  submit.disabled = true;
  message();
  try {
    const result = await request('/pwa/session', {
      method: 'POST',
      headers: {
        Authorization: 'Basic ' + encoded,
        'X-Camera-Viewer': parentOrigin,
        'X-Camera-Remember': el('remember').checked ? '1' : '0',
      },
    });
    if (!active || generation !== action) return;
    if (result.status === 401) return message('The camera username or password was incorrect.');
    if (result.status === 403) return message('Check that camera authentication is enabled.');
    if (!result.ok) throw new Error('Sign-in unavailable');
    const body = await result.json();
    if (!active || generation !== action) return;
    useSession(body);
    if (validToken(body.remembered)) {
      remembered = body.remembered;
      announce('camera-remembered', { token: remembered });
    }
    openPlayer();
    poll = setTimeout(() => connect(generation), 30000);
  } catch {
    if (active && generation === action) message('Could not connect. Check the camera link and try again.');
  } finally {
    submit.disabled = false;
  }
});

el('camera-host').textContent = location.host;
announce('camera-ready');
