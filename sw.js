/* 小说阅读器 Service Worker · v2.1.32 · 青灵
   只缓存应用外壳（index / manifest / 图标）；书、进度、书签、划线在 IndexedDB，不经这里。
   策略：index.html network-first（有网必拿新版，断网用缓存），静态小文件 cache-first。
   新版本不自动接管：等页面提示「发现新版本，点刷新」后收到 SKIP_WAITING 才切换，
   避免读到一半被刷新；旧缓存 activate 时清掉，不会卡在旧版。 */
const VERSION = "2.1.32";
const CACHE = "xiaoshuo-shell-v" + VERSION;
const SHELL = [
  "./",
  "./index.html",
  "./manifest.webmanifest",
  "./icons/icon-192.png",
  "./icons/icon-512.png",
];

self.addEventListener("install", event => {
  event.waitUntil(
    caches.open(CACHE)
      .then(cache => cache.addAll(SHELL))
      .catch(() => { /* 预缓存失败不阻塞安装，fetch 时再补 */ })
  );
  // 不 skipWaiting：首次安装直接生效；更新时等用户点刷新
});

self.addEventListener("activate", event => {
  event.waitUntil(
    caches.keys()
      // v2.1.25 只清 xiaoshuo-shell-v 前缀缓存（旧版清全部缓存，可能误删别的同域应用）
      .then(keys => Promise.all(keys.filter(k => k !== CACHE && k.startsWith("xiaoshuo-shell-v")).map(k => caches.delete(k))))
      .then(() => self.clients.claim())
  );
});

self.addEventListener("message", event => {
  if (event.data && event.data.type === "SKIP_WAITING") self.skipWaiting();
});

self.addEventListener("fetch", event => {
  const req = event.request;
  if (req.method !== "GET") return;
  const url = new URL(req.url);
  if (url.origin !== self.location.origin) return;

  const isIndex = req.mode === "navigate"
    || url.pathname.endsWith("/")
    || url.pathname.endsWith("/index.html");
  const isChangelog = url.pathname.endsWith("/CHANGELOG.md");
  const isVersionJson = url.pathname.endsWith("/version.json");
  if (isVersionJson) {
    // v2.1.25 检测更新只拉这个文件：直通网络、不读缓存、不兜底，
    // 离线直接失败，页面走失败 sheet，绝不误报“已是最新版本”。
    event.respondWith(fetch(req));
    return;
  }

  if (isChangelog) {
    // 更新日志 network-first：有网拿最新并更新缓存；断网回退缓存（页面另有 localStorage 兜底）
    event.respondWith(
      fetch(req)
        .then(res => {
          if (res && res.ok) {
            const copy = res.clone();
            caches.open(CACHE).then(cache => cache.put("./CHANGELOG.md", copy));
          }
          return res;
        })
        .catch(() => caches.match("./CHANGELOG.md", {ignoreSearch: true})
          .then(hit => hit || new Response("", {status: 504})))
    );
    return;
  }

  if (isIndex) {
    // network-first：有网拿最新 index 并更新缓存；断网回退缓存外壳
    event.respondWith(
      fetch(req)
        .then(res => {
          if (res && res.ok) {
            const copy = res.clone();
            caches.open(CACHE).then(cache => cache.put("./index.html", copy));
          }
          return res;
        })
        .catch(() => caches.match("./index.html", {ignoreSearch: true})
          .then(hit => hit || caches.match("./", {ignoreSearch: true})))
    );
    return;
  }

  // manifest / 图标等静态文件：cache-first，后台更新
  event.respondWith(
    caches.match(req, {ignoreSearch: true}).then(hit => {
      const network = fetch(req)
        .then(res => {
          if (res && res.ok) {
            const copy = res.clone();
            caches.open(CACHE).then(cache => cache.put(req, copy));
          }
          return res;
        })
        .catch(() => hit);
      return hit || network;
    })
  );
});
