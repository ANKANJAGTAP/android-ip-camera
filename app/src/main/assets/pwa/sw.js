// Keep the dashboard, Basic Auth challenges, API and media on the browser's
// normal network path. Only the public app icons are eligible for this worker.
self.addEventListener('fetch', event => {
  const url = new URL(event.request.url);
  if (event.request.method === 'GET' && url.origin === self.location.origin &&
      /^\/pwa\/icon-(180|192|512)\.png$/.test(url.pathname)) {
    event.respondWith(fetch(event.request));
  }
});
