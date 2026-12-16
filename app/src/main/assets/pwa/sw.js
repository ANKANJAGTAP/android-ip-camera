// Cache just the app shell. Camera pages, credentials, sessions and recordings
// always use the network.
const shellCache = 'camera-viewer-shell-v4';
const shellPaths = new Set([
  '/viewer/', '/pwa/viewer.css', '/pwa/viewer.js',
  '/pwa/icon-180.png', '/pwa/icon-192.png', '/pwa/icon-512.png',
]);

self.addEventListener('install', event => {
  event.waitUntil(caches.open(shellCache).then(cache => cache.addAll([...shellPaths])).then(() => self.skipWaiting()));
});
self.addEventListener('activate', event => {
  event.waitUntil(caches.keys().then(keys => Promise.all(
    keys.filter(key => key.startsWith('camera-viewer-shell-') && key !== shellCache).map(key => caches.delete(key)),
  )).then(() => self.clients.claim()));
});
// Theft alarm alerts sent by the cameras (Web Push). Alarms stay on screen until dismissed.
self.addEventListener('push', event => {
  let data = {};
  try { data = event.data ? event.data.json() : {}; } catch { data = { body: event.data?.text() || '' }; }
  const urgent = !!data.urgent;
  event.waitUntil(self.registration.showNotification(data.title || 'Camera alert', {
    body: data.body || '',
    tag: data.tag || undefined,
    renotify: !!data.tag,
    requireInteraction: urgent,
    silent: !urgent,
    vibrate: urgent ? [400, 150, 400, 150, 400] : undefined,
    timestamp: data.at || Date.now(),
    icon: '/pwa/icon-192.png',
    badge: '/pwa/icon-192.png',
    data: { url: '/viewer/' },
  }));
});

self.addEventListener('notificationclick', event => {
  event.notification.close();
  event.waitUntil((async () => {
    const windows = await self.clients.matchAll({ type: 'window', includeUncontrolled: true });
    const open = windows.find(client => new URL(client.url).pathname.startsWith('/viewer'));
    if (open) return open.focus();
    return self.clients.openWindow('/viewer/');
  })());
});

self.addEventListener('fetch', event => {
  const url = new URL(event.request.url);
  if (event.request.method !== 'GET' || url.origin !== self.location.origin || url.search || !shellPaths.has(url.pathname)) return;
  event.respondWith((async () => {
    try {
      const response = await fetch(event.request);
      if (response.ok) {
        const cache = await caches.open(shellCache);
        await cache.put(url.pathname, response.clone());
      }
      return response;
    } catch {
      const cached = await caches.match(url.pathname, { cacheName: shellCache });
      return cached || Response.error();
    }
  })());
});
