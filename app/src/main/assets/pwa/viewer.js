'use strict';

const el = id => document.getElementById(id);
const storageKey = 'ip-camera-viewer-devices-v1';
const maxDevices = 12;
const rememberedKey = 'ip-camera-viewer-logins-v1';
const remembered = new Map();
const validToken = value => typeof value === 'string' && /^[0-9a-f]{64}$/.test(value);
const connections = new Map();
const states = {
  loading: 'Connecting',
  signin: 'Sign-in required',
  online: 'Connected',
  offline: 'Unavailable',
};

function cameraOrigin(value) {
  try {
    const url = new URL(value.trim());
    const loopback = ['localhost', '127.0.0.1', '[::1]'].includes(url.hostname);
    if ((url.protocol !== 'https:' && !(url.protocol === 'http:' && loopback)) ||
        url.username || url.password || url.origin.length > 255) return null;
    return url.origin;
  } catch {
    return null;
  }
}

function validateDevices(items) {
  const devices = [];
  if (!Array.isArray(items)) return devices;
  for (const item of items.slice(0, maxDevices)) {
    if (typeof item?.name !== 'string' || typeof item.origin !== 'string') continue;
    const origin = cameraOrigin(item.origin);
    const name = item.name.trim().slice(0, 48);
    if (name && origin && !devices.some(device => device.origin === origin)) devices.push({ name, origin });
  }
  return devices;
}

let saved;
try { saved = JSON.parse(localStorage.getItem(storageKey)); } catch { saved = null; }
let devices = validateDevices(saved?.devices);
let selected = devices.some(device => device.origin === saved?.selected) ? saved.selected : devices[0]?.origin;
let editing = null;
let installPrompt = null;

try {
  const savedLogins = JSON.parse(localStorage.getItem(rememberedKey));
  for (const device of devices) {
    if (validToken(savedLogins?.[device.origin])) remembered.set(device.origin, savedLogins[device.origin]);
  }
} catch { /* Browser storage can be unavailable. */ }

function storeLogin(origin, token) {
  if (validToken(token)) remembered.set(origin, token);
  else remembered.delete(origin);
  try {
    localStorage.setItem(rememberedKey, JSON.stringify(Object.fromEntries(remembered)));
  } catch { /* Keep the sign-in for this launch. */ }
}

function save() {
  try {
    localStorage.setItem(storageKey, JSON.stringify({ devices, selected }));
  } catch {
    // Devices still work for this launch if the browser disallows persistent storage.
  }
}

function importDevices() {
  const parameter = new URLSearchParams(location.hash.slice(1)).get('devices');
  if (!parameter || parameter.length > 4000) return;
  try {
    for (const device of validateDevices(JSON.parse(parameter))) {
      if (devices.length < maxDevices && !devices.some(saved => saved.origin === device.origin)) devices.push(device);
    }
    selected ||= devices[0]?.origin;
    save();
    history.replaceState(null, '', location.pathname);
  } catch {
    // Ignore malformed setup links.
  }
}

function tell(connection, active) {
  connection.frame.contentWindow?.postMessage({
    type: 'viewer-active',
    active,
    remembered: active ? remembered.get(connection.origin) : undefined,
  }, connection.origin);
}

// Two letters for the landscape rail: "Front door" → FD, "Redmi" → RE, "Mi 11X" → MI.
function initials(name) {
  const words = name.trim().split(/[\s_-]+/).filter(Boolean);
  const second = words[1] || '';
  const letters = words.length > 1 && /^\p{L}/u.test(second) ? words[0][0] + second[0] : (words[0] || '').slice(0, 2);
  return letters.toUpperCase();
}

function describeChip(button, name, state) {
  button.dataset.state = state || '';
  const label = state ? name + ', ' + states[state] : name;
  button.title = label;
  button.setAttribute('aria-label', label);
}

function setState(connection, state) {
  clearTimeout(connection.timeout);
  connection.state = state;
  const button = [...el('devices').children].find(node => node.dataset.origin === connection.origin);
  const device = devices.find(item => item.origin === connection.origin);
  if (button && device) describeChip(button, device.name, state);
  if (connection.origin === selected) showState(connection);
}

function showState(connection) {
  const device = devices.find(item => item.origin === connection.origin);
  el('status').dataset.state = connection.state;
  el('status').textContent = (device ? device.name + ': ' : '') + states[connection.state];
  const offline = connection.state === 'offline';
  el('retry').hidden = !offline;
  el('unavailable').hidden = !offline;
  el('frames').hidden = offline;
}

function connect(device) {
  const origin = device.origin;
  const frame = document.createElement('iframe');
  frame.title = device.name + ' camera';
  frame.referrerPolicy = 'no-referrer';
  frame.allow = 'autoplay ' + origin + '; microphone ' + origin + '; fullscreen ' + origin;
  frame.allowFullscreen = true;
  frame.src = origin + '/pwa/connect?parent=' + encodeURIComponent(location.origin);
  const connection = { origin, frame, state: 'loading', timeout: null };
  connection.timeout = setTimeout(() => setState(connection, 'offline'), 12000);
  connections.set(origin, connection);
  el('frames').append(frame);
  return connection;
}

function disconnect(origin) {
  const connection = connections.get(origin);
  if (!connection) return;
  clearTimeout(connection.timeout);
  connection.frame.remove();
  connections.delete(origin);
}

function render() {
  const list = el('devices');
  list.replaceChildren();
  for (const device of devices) {
    const button = document.createElement('button');
    const avatar = document.createElement('span');
    const text = document.createElement('span');
    button.className = 'device';
    button.type = 'button';
    button.dataset.origin = device.origin;
    button.setAttribute('aria-pressed', String(device.origin === selected));
    describeChip(button, device.name, connections.get(device.origin)?.state);
    avatar.className = 'avatar';
    avatar.setAttribute('aria-hidden', 'true');
    avatar.textContent = initials(device.name);
    text.className = 'device-name';
    text.textContent = device.name;
    button.append(avatar, text);
    button.addEventListener('click', () => {
      if (selected === device.origin) return;
      selected = device.origin;
      save();
      render();
      [...list.children].find(item => item.dataset.origin === selected)?.focus();
    });
    list.append(button);
  }

  for (const connection of connections.values()) {
    const active = connection.origin === selected;
    connection.frame.hidden = !active;
    tell(connection, active);
  }

  const device = devices.find(item => item.origin === selected);
  el('empty').hidden = !!device;
  el('selection').hidden = !device;
  el('edit').hidden = !device;
  if (!device) return;
  el('name').textContent = device.name;
  el('edit').title = 'Manage ' + device.name;
  el('edit').setAttribute('aria-label', 'Manage ' + device.name);
  el('direct').href = device.origin + '/';
  const connection = connections.get(device.origin) || connect(device);
  connection.frame.title = device.name + ' camera';
  showState(connection);
}

// ---- Theft alarm notifications on this device ----
// The camera that serves this app provides the key; paired cameras share it, so one subscription
// receives alerts from both. Each signed-in camera is told about the subscription through its frame.
const pushSupported = 'serviceWorker' in navigator && 'PushManager' in window && 'Notification' in window && isSecureContext;
let pushSubscription = null;
let toastTimer = null;
let alertsAsked = false;

function toast(text) {
  el('toast').textContent = text;
  el('toast').hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { el('toast').hidden = true; }, 6000);
}

function bytesFromB64url(text) {
  const padded = text.replace(/-/g, '+').replace(/_/g, '/') + '='.repeat((4 - text.length % 4) % 4);
  return Uint8Array.from(atob(padded), c => c.charCodeAt(0));
}

function b64urlFromBytes(buffer) {
  return btoa(String.fromCharCode(...new Uint8Array(buffer))).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

async function ensureSubscription(ask) {
  if (!pushSupported) return null;
  if (Notification.permission !== 'granted') {
    if (!ask || await Notification.requestPermission() !== 'granted') return null;
  }
  const response = await fetch('/pwa/push-key', { cache: 'no-store' });
  if (!response.ok) throw new Error('This camera has no alert key yet');
  const { key } = await response.json();
  const registration = await navigator.serviceWorker.ready;
  let subscription = await registration.pushManager.getSubscription();
  const current = subscription?.options?.applicationServerKey;
  if (subscription && (!current || b64urlFromBytes(current) !== key)) {
    await subscription.unsubscribe().catch(() => {});
    subscription = null;
  }
  subscription ||= await registration.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: bytesFromB64url(key) });
  pushSubscription = { subscription: subscription.toJSON(), key };
  el('alerts').setAttribute('aria-pressed', 'true');
  return pushSubscription;
}

function sharePush(connection) {
  if (!pushSubscription) return;
  connection.frame.contentWindow?.postMessage({ type: 'viewer-push', ...pushSubscription }, connection.origin);
}

el('alerts').hidden = !pushSupported;
el('alerts').addEventListener('click', async () => {
  try {
    alertsAsked = true;
    if (!(await ensureSubscription(true))) {
      toast('Notifications are blocked for Camera Viewer. Allow them in this browser\'s site settings, then tap the bell again.');
      return;
    }
    toast('Turning on theft alarm alerts…');
    for (const connection of connections.values()) sharePush(connection);
  } catch {
    toast('Could not turn on alerts. Check the connection to the camera and try again.');
  }
});

window.addEventListener('message', event => {
  const connection = connections.get(event.origin);
  if (!connection || event.source !== connection.frame.contentWindow) return;
  if (event.data?.type === 'camera-ready') {
    tell(connection, connection.origin === selected);
    sharePush(connection);
  } else if (event.data?.type === 'camera-remembered') {
    storeLogin(connection.origin, event.data.token);
  } else if (event.data?.type === 'camera-state' && Object.hasOwn(states, event.data.state)) {
    setState(connection, event.data.state);
    if (event.data.state === 'online') sharePush(connection);
  } else if (event.data?.type === 'camera-push' && alertsAsked) {
    const name = devices.find(device => device.origin === connection.origin)?.name || 'this camera';
    if (event.data.result === 'added') {
      toast('Alerts are on for this device. ' + name + ' sends them to ' + (event.data.subscribers || 1) + ' device(s).');
    } else if (event.data.result === 'wrong_key') {
      toast(name + ' is not paired with the camera this app came from. Pair them under Theft alarm to get its alerts.');
    } else {
      toast('Could not turn on alerts for ' + name + '. Try again.');
    }
  }
});

if (pushSupported && Notification.permission === 'granted') {
  ensureSubscription(false).then(() => {
    for (const connection of connections.values()) sharePush(connection);
  }).catch(() => {});
}

function editDevice(origin, useLocal = false) {
  const device = devices.find(item => item.origin === origin);
  editing = device?.origin || null;
  el('device-heading').textContent = device ? 'Manage ' + device.name : 'Add camera';
  el('device-name').value = device?.name || (useLocal ? 'This camera' : '');
  el('device-url').value = device?.origin || (useLocal ? location.origin : '');
  el('remove').hidden = !device;
  el('sign-out').hidden = !device || (!remembered.has(device.origin) && connections.get(device.origin)?.state !== 'online');
  el('device-error').hidden = true;
  el('device-dialog').showModal();
  el('device-name').focus();
}

function formError(text) {
  el('device-error').textContent = text;
  el('device-error').hidden = false;
}

el('device-form').addEventListener('submit', event => {
  event.preventDefault();
  const origin = cameraOrigin(el('device-url').value);
  const name = el('device-name').value.trim();
  if (!name || !origin) return formError('Enter a device name and a valid HTTPS camera address.');
  if (devices.some(device => device.origin === origin && device.origin !== editing)) {
    return formError('This camera is already on your device list.');
  }
  if (!editing && devices.length >= maxDevices) return formError('Remove a device before adding another.');
  if (editing) {
    devices = devices.map(device => device.origin === editing ? { name, origin } : device);
    if (origin !== editing) {
      storeLogin(editing, null);
      disconnect(editing);
    }
  } else {
    devices.push({ name, origin });
  }
  selected = origin;
  save();
  el('device-dialog').close();
  render();
});

el('sign-out').addEventListener('click', () => {
  const connection = connections.get(editing);
  const token = remembered.get(editing);
  storeLogin(editing, null);
  connection?.frame.contentWindow?.postMessage({ type: 'viewer-signout', remembered: token }, editing);
  el('device-dialog').close();
});

el('remove').addEventListener('click', () => {
  if (!editing) return;
  devices = devices.filter(device => device.origin !== editing);
  storeLogin(editing, null);
  disconnect(editing);
  if (selected === editing) selected = devices[0]?.origin;
  save();
  el('device-dialog').close();
  render();
});

el('add').addEventListener('click', () => editDevice(null));
el('first').addEventListener('click', () => editDevice(null, true));
el('edit').addEventListener('click', () => editDevice(selected));
el('cancel').addEventListener('click', () => el('device-dialog').close());
el('retry').addEventListener('click', () => { disconnect(selected); render(); });
window.addEventListener('beforeinstallprompt', event => { event.preventDefault(); installPrompt = event; });
window.addEventListener('appinstalled', () => { el('install').hidden = true; });
el('install').hidden = matchMedia('(display-mode: standalone)').matches || !!navigator.standalone;
el('install').addEventListener('click', async () => {
  if (!installPrompt) {
    el('install-dialog').showModal();
    return;
  }
  const prompt = installPrompt;
  installPrompt = null;
  await prompt.prompt();
});
if ('serviceWorker' in navigator && isSecureContext) navigator.serviceWorker.register('/sw.js').catch(() => {});
importDevices();
render();
