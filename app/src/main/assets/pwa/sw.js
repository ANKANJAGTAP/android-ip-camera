// Cache just the app shell. Camera pages, credentials, sessions and recordings
// always use the network.
const shellCache = 'camera-viewer-shell-v3';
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
