var CACHE_NAME='gerson-player-v1';
var APP_FILES=['./','./index.html','./manifest.webmanifest'];
self.addEventListener('install',function(event){
 event.waitUntil(caches.open(CACHE_NAME).then(function(cache){return cache.addAll(APP_FILES);}).then(function(){return self.skipWaiting();}));
});
self.addEventListener('activate',function(event){
 event.waitUntil(caches.keys().then(function(keys){return Promise.all(keys.map(function(key){if(key!==CACHE_NAME)return caches.delete(key);}));}).then(function(){return self.clients.claim();}));
});
self.addEventListener('fetch',function(event){
 if(event.request.method!=='GET')return;
 event.respondWith(caches.match(event.request).then(function(cached){
  if(cached)return cached;
  return fetch(event.request).then(function(response){
   if(response&&response.status===200&&new URL(event.request.url).origin===self.location.origin){
    var copy=response.clone();caches.open(CACHE_NAME).then(function(cache){cache.put(event.request,copy);});
   }
   return response;
  }).catch(function(){return caches.match('./index.html');});
 }));
});