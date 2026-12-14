'use strict';

const parentOrigin = new URLSearchParams(location.search).get('parent');
const el = id => document.getElementById(id);
let sessionPath = null;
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

async function get(path, options = {}) {
  return fetch(path, {
    credentials: 'omit',
    cache: 'no-store',
    redirect: 'error',
    signal: AbortSignal.timeout(8000),
    ...options,
  });
}

async function checkSession(generation) {
  try {
    const response = await get(sessionPath + 'pwa/check');
    if (!active || generation !== action) return false;
    if (response.ok) return true;
    if (response.status !== 401) throw new Error('Camera unavailable');
    sessionPath = null;
    showSignIn('Sign in again to reconnect.');
  } catch {
    if (active && generation === action) {
      clearPlayer();
      state('offline');
    }
  }
  return false;
}

function scheduleCheck(generation) {
  clearTimeout(poll);
  poll = setTimeout(async () => {
    if (await checkSession(generation)) scheduleCheck(generation);
  }, 30000);
}

async function activate() {
  if (active) return;
  active = true;
  const generation = ++action;
  if (!sessionPath) {
    showSignIn();
    return;
  }

  el('connect').hidden = true;
  state('loading');
  if (!(await checkSession(generation))) return;
  player = document.createElement('iframe');
  player.title = 'Live camera controls';
  player.allow = 'autoplay; microphone; fullscreen';
  player.allowFullscreen = true;
  player.referrerPolicy = 'no-referrer';
  player.src = sessionPath;
  player.addEventListener('load', () => state('online'), { once: true });
  el('camera-view').append(player);
  el('camera-view').hidden = false;
  scheduleCheck(generation);
}

function deactivate() {
  active = false;
  action++;
  clearPlayer();
  el('password').value = '';
}

window.addEventListener('message', event => {
  if (event.source !== parent || event.origin !== parentOrigin || event.data?.type !== 'viewer-active') return;
  if (event.data.active) activate();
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
    const result = await get('/pwa/session', {
      method: 'POST',
      headers: { Authorization: 'Basic ' + encoded, 'X-Camera-Viewer': parentOrigin },
    });
    if (!active || generation !== action) return;
    if (result.status === 401) return message('The camera username or password was incorrect.');
    if (result.status === 403) return message('Check that camera authentication is enabled.');
    if (!result.ok) throw new Error('Sign-in unavailable');
    const body = await result.json();
    if (!/^\/viewer-session\/[0-9a-f]{64}\/$/.test(body.path)) throw new Error('Invalid session');
    sessionPath = body.path;
    active = false;
    await activate();
  } catch {
    if (active && generation === action) message('Could not connect. Check the camera link and try again.');
  } finally {
    submit.disabled = false;
  }
});

el('camera-host').textContent = location.host;
announce('camera-ready');
