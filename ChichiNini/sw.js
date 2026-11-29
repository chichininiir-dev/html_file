const CACHE_NAME = "dastchin-offline-v1";
const ASSETS = [
  "./",
  "./index.html",
  "./style.css",
  "./script.js",
  "./manifest.json",
  "./images/horizontal/card-01.jpg",
  "./images/horizontal/card-02.jpg",
  "./images/horizontal/card-03.jpg",
  "./images/horizontal/card-04.jpg",
  "./images/horizontal/card-05.jpg",
  "./images/horizontal/card-06.jpg",
  "./images/horizontal/card-07.jpg",
  "./images/horizontal/card-08.jpg",
  "./images/horizontal/card-09.jpg",
  "./images/horizontal/card-10.jpg",
  "./images/horizontal/card-11.jpg",
  "./images/horizontal/card-12.jpg",
  "./images/horizontal/card-13.jpg",
  "./images/horizontal/card-14.jpg",
  "./images/horizontal/card-15.jpg",
  "./images/horizontal/card-16.jpg",
  "./images/horizontal/card-17.jpg",
  "./images/horizontal/card-18.jpg",
  "./images/horizontal/card-19.jpg",
  "./images/horizontal/card-20.jpg",
  "./images/horizontal/card-21.jpg",
  "./images/horizontal/card-22.jpg",
  "./images/horizontal/card-23.jpg",
  "./images/horizontal/card-24.jpg",
  "./images/horizontal/card-25.jpg",
  "./images/vertical/card-26.jpg",
  "./images/vertical/card-27.jpg",
  "./images/vertical/card-28.jpg",
  "./images/vertical/card-29.jpg",
  "./images/vertical/card-30.jpg",
  "./images/vertical/card-31.jpg",
  "./images/vertical/card-32.jpg",
  "./images/vertical/card-33.jpg",
  "./images/vertical/card-34.jpg",
  "./images/vertical/card-35.jpg",
  "./images/vertical/card-36.jpg",
  "./images/vertical/card-37.jpg",
  "./images/vertical/card-38.jpg",
  "./images/vertical/card-39.jpg",
  "./images/vertical/card-40.jpg",
  "./images/vertical/card-41.jpg",
  "./images/vertical/card-42.jpg",
  "./images/vertical/card-43.jpg",
  "./images/vertical/card-44.jpg",
  "./images/vertical/card-45.jpg",
  "./images/vertical/card-46.jpg",
  "./images/vertical/card-47.jpg",
  "./images/vertical/card-48.jpg",
  "./images/vertical/card-49.jpg",
  "./images/vertical/card-50.jpg"
];
self.addEventListener("install", event => {
  event.waitUntil(caches.open(CACHE_NAME).then(cache => cache.addAll(ASSETS)).then(() => self.skipWaiting()));
});
self.addEventListener("activate", event => {
  event.waitUntil(caches.keys().then(keys => Promise.all(keys.filter(k => k.startsWith("dastchin-offline-") && k !== CACHE_NAME).map(k => caches.delete(k)))).then(() => self.clients.claim()));
});
self.addEventListener("fetch", event => {
  if (event.request.method !== "GET") return;
  event.respondWith(caches.match(event.request).then(cached => cached || fetch(event.request).then(response => {
    if (response.ok && new URL(event.request.url).origin === self.location.origin) {
      const copy = response.clone(); caches.open(CACHE_NAME).then(cache => cache.put(event.request, copy));
    }
    return response;
  }).catch(() => caches.match("./index.html"))));
});
