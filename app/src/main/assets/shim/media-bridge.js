/* Early document_start bridge:
 * 1) Hooks/polyfills navigator.mediaSession + DOM/<audio> fallback -> Android WebPlaybackService (with Like/Dislike).
 * 2) Hides "Слушать в приложении" / "Скачать в Google Play" promo banners & empty unloaded mini-player skeleton.
 * 3) Optimizes WebView FPS (disables costly backdrop-filter blurs) & integrates with native mobile nav.
 * 4) Prevents audio stalls (AudioContext auto-resume + fast 1.5s 00:00 stall recovery).
 * 5) Handles Android Back button to close in-page menus, modals, lyrics overlay, restored panel, and fullscreen player.
 * 6) Provides LRCLIB synced lyrics fallback for replaced/uncensored tracks when Yandex lyrics fail or are unavailable.
 */
(function () {
  'use strict';
  if (window.__ymMediaBridgeInstalled) return;
  Object.defineProperty(window, '__ymMediaBridgeInstalled', { value: true });

  const handlers = new Map();
  let lastMeta = {
    title: '',
    artist: '',
    album: '',
    artwork: '',
    durationMs: 0,
    positionMs: 0,
    playing: false,
    liked: false
  };
  let hasMediaSessionMeta = false;
  let lastPushedJson = '';
  let lastPushTime = 0;

  function pushState(force) {
    try {
      if (!window.YmNativeBridge || typeof window.YmNativeBridge.onMediaUpdate !== 'function') return;
      if (!lastMeta.title) return;
      const now = Date.now();
      const json = JSON.stringify(lastMeta);
      if (!force && json === lastPushedJson) return;
      if (!force && now - lastPushTime < 500 && lastPushedJson) {
        try {
          const prev = JSON.parse(lastPushedJson);
          if (prev.title === lastMeta.title && prev.playing === lastMeta.playing && prev.liked === lastMeta.liked && prev.artwork === lastMeta.artwork) {
            return;
          }
        } catch (_) {}
      }
      lastPushedJson = json;
      lastPushTime = now;
      window.YmNativeBridge.onMediaUpdate(json);
    } catch (_) {}
  }

  function normalizeArtworkUrl(url) {
    if (!url || typeof url !== 'string') return '';
    let u = url.trim();
    if (u.startsWith('//')) u = 'https:' + u;
    if (/avatars\.yandex\.net|avatars\.mds\.yandex/i.test(u)) {
      u = u.replace(/\/(?:50x50|100x100|200x200)(?:$|\?)/, '/400x400');
    }
    return u;
  }

  function pickArtwork(artworks) {
    if (!Array.isArray(artworks) || !artworks.length) return '';
    let best = artworks[artworks.length - 1];
    for (const item of artworks) {
      if (item && typeof item.src === 'string' && /400x400|600x600|1000x1000/.test(item.src)) {
        best = item;
        break;
      }
    }
    return best && typeof best.src === 'string' ? normalizeArtworkUrl(best.src) : '';
  }

  function currentTrackKey() {
    return (lastMeta.title || '').trim().toLowerCase() + '|' + (lastMeta.artist || '').trim().toLowerCase();
  }

  function onMetadataChanged() {
    syncLikeStateFromDom();
    updateEmptyPlayerBarVisibility();
    pushState(true);
    handleTrackChangeForLyrics();
  }

  // 1. Hook or polyfill navigator.mediaSession at document_start BEFORE Yandex Music initializes
  try {
    if (typeof window.MediaMetadata !== 'function') {
      window.MediaMetadata = function MediaMetadata(init) {
        init = init || {};
        this.title = init.title || '';
        this.artist = init.artist || '';
        this.album = init.album || '';
        this.artwork = Array.isArray(init.artwork) ? init.artwork : [];
      };
    }

    const ms = navigator.mediaSession;
    if (!ms) {
      let _meta = null;
      let _state = 'none';
      const polyfill = {
        get metadata() { return _meta; },
        set metadata(val) {
          _meta = val;
          if (val) {
            hasMediaSessionMeta = !!String(val.title || '').trim();
            lastMeta.title = String(val.title || '').trim();
            lastMeta.artist = String(val.artist || '').trim();
            lastMeta.album = String(val.album || '').trim();
            const art = pickArtwork(val.artwork);
            if (art) lastMeta.artwork = art;
            onMetadataChanged();
          }
        },
        get playbackState() { return _state; },
        set playbackState(val) {
          _state = String(val || 'none');
          lastMeta.playing = (_state === 'playing');
          updateEmptyPlayerBarVisibility();
          pushState(true);
        },
        setActionHandler: function (action, handler) {
          if (handler) handlers.set(action, handler);
          else handlers.delete(action);
        },
        setPositionState: function (state) {
          if (state && typeof state === 'object') {
            if (Number.isFinite(state.duration) && state.duration > 0) {
              lastMeta.durationMs = Math.round(state.duration * 1000);
            }
            if (Number.isFinite(state.position) && state.position >= 0) {
              lastMeta.positionMs = Math.round(state.position * 1000);
            }
            pushState(false);
          }
        }
      };
      try { Object.defineProperty(navigator, 'mediaSession', { value: polyfill, configurable: true }); } catch (_) {}
    } else {
      const origSetAction = typeof ms.setActionHandler === 'function' ? ms.setActionHandler.bind(ms) : null;
      if (origSetAction) {
        ms.setActionHandler = function (action, handler) {
          if (handler) handlers.set(action, handler);
          else handlers.delete(action);
          try { return origSetAction(action, handler); } catch (_) {}
        };
      }

      const origSetPos = typeof ms.setPositionState === 'function' ? ms.setPositionState.bind(ms) : null;
      if (origSetPos) {
        ms.setPositionState = function (state) {
          if (state && typeof state === 'object') {
            if (Number.isFinite(state.duration) && state.duration > 0) {
              lastMeta.durationMs = Math.round(state.duration * 1000);
            }
            if (Number.isFinite(state.position) && state.position >= 0) {
              lastMeta.positionMs = Math.round(state.position * 1000);
            }
            pushState(false);
          }
          try { return origSetPos(state); } catch (_) {}
        };
      }

      try {
        const metaDesc = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ms), 'metadata');
        if (metaDesc && metaDesc.set) {
          Object.defineProperty(ms, 'metadata', {
            configurable: true,
            get: function () { return metaDesc.get ? metaDesc.get.call(this) : null; },
            set: function (val) {
              if (val) {
                hasMediaSessionMeta = !!String(val.title || '').trim();
                lastMeta.title = String(val.title || '').trim();
                lastMeta.artist = String(val.artist || '').trim();
                lastMeta.album = String(val.album || '').trim();
                const art = pickArtwork(val.artwork);
                if (art) lastMeta.artwork = art;
                onMetadataChanged();
              }
              return metaDesc.set.call(this, val);
            }
          });
        }
      } catch (_) {}

      try {
        const stateDesc = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ms), 'playbackState');
        if (stateDesc && stateDesc.set) {
          Object.defineProperty(ms, 'playbackState', {
            configurable: true,
            get: function () { return stateDesc.get ? stateDesc.get.call(this) : 'none'; },
            set: function (val) {
              lastMeta.playing = (val === 'playing');
              updateEmptyPlayerBarVisibility();
              pushState(true);
              return stateDesc.set.call(this, val);
            }
          });
        }
      } catch (_) {}
    }
  } catch (_) {}

  // 2. AudioContext auto-resume on first gesture
  const trackedAudioContexts = new Set();
  try {
    const OrigAC = window.AudioContext || window.webkitAudioContext;
    if (typeof OrigAC === 'function') {
      const WrappedAC = function (...args) {
        const ctx = new OrigAC(...args);
        trackedAudioContexts.add(ctx);
        return ctx;
      };
      WrappedAC.prototype = OrigAC.prototype;
      try { window.AudioContext = WrappedAC; } catch (_) {}
      if (window.webkitAudioContext) {
        try { window.webkitAudioContext = WrappedAC; } catch (_) {}
      }
    }
  } catch (_) {}

  function resumeSuspendedContexts() {
    for (const ctx of trackedAudioContexts) {
      try {
        if (ctx && ctx.state === 'suspended' && typeof ctx.resume === 'function') {
          ctx.resume().catch(function () {});
        }
      } catch (_) {}
    }
  }

  // 2b. Track ALL <audio> elements (including detached new Audio(), player.js fallback & Shadow DOM audio)
  const trackedAudios = new Set();
  const audioListenersBound = new WeakSet();
  let activeAudioEl = null;
  let fkReplacedAudioFlag = false;
  let fkReplacedAudioAt = 0;

  function isAudioUrlReplaced(src) {
    if (!src) return false;
    return src.includes('/__ym_uc_audio/') || src.startsWith('blob:');
  }

  function isAudioElReplaced(a) {
    if (!a) return false;
    if (a.dataset && a.dataset.fkRestored === 'true') return true;
    const src = String(a.currentSrc || a.src || '');
    return isAudioUrlReplaced(src);
  }

  function registerAudioElement(a) {
    if (!a || String(a.tagName || '').toUpperCase() !== 'AUDIO') return;
    trackedAudios.add(a);
    if (trackedAudios.size > 24) {
      for (const old of trackedAudios) {
        if (old !== a && old !== activeAudioEl && (old.paused || old.ended)) {
          trackedAudios.delete(old);
          if (trackedAudios.size <= 16) break;
        }
      }
    }
    if (!audioListenersBound.has(a)) {
      audioListenersBound.add(a);
      watchAudioStall(a);
      a.addEventListener('play', function () {
        if (!a.muted || isAudioElReplaced(a)) {
          syncFromAudioElement(a);
          pushState(true);
        }
      });
      a.addEventListener('playing', function () {
        if (!a.muted || isAudioElReplaced(a)) {
          syncFromAudioElement(a);
          pushState(true);
        }
      });
      a.addEventListener('pause', function () {
        if (a === activeAudioEl) {
          syncFromAudioElement(a);
          pushState(true);
        }
      });
      a.addEventListener('loadedmetadata', function () {
        if (a === activeAudioEl || !activeAudioEl || isAudioElReplaced(a)) {
          syncFromAudioElement(a);
        }
      });
    }
  }

  // Hook HTMLMediaElement.prototype.play BEFORE Yandex Music and player.js so detached <audio> is captured
  try {
    const mediaProto = window.HTMLMediaElement && window.HTMLMediaElement.prototype;
    if (mediaProto && typeof mediaProto.play === 'function') {
      const origMediaPlay = mediaProto.play;
      mediaProto.play = function (...args) {
        try {
          if (this && String(this.tagName || '').toUpperCase() === 'AUDIO') {
            registerAudioElement(this);
            const src = String(this.currentSrc || this.src || '');
            if (isAudioElReplaced(this)) {
              fkReplacedAudioFlag = true;
              fkReplacedAudioAt = Date.now();
              activeAudioEl = this;
            } else if (!this.muted && src && !isAudioUrlReplaced(src)) {
              // Playing a normal Yandex CDN track (unless player.js fallback takes over)
              const fbStatus = (typeof window.__fkBrowserStatus === 'function') ? window.__fkBrowserStatus().fallback : 'idle';
              if (fbStatus !== 'playing' && fbStatus !== 'loading') {
                fkReplacedAudioFlag = false;
              }
              activeAudioEl = this;
            }
          }
        } catch (_) {}
        return origMediaPlay.apply(this, args);
      };
    }
  } catch (_) {}

  // Listen for fk-browser-v1 extension audio replacement messages
  window.addEventListener('message', function (e) {
    try {
      const d = e.data;
      if (!d || d.channel !== 'fk-browser-v1' || d.side !== 'extension') return;
      if (d.type === 'audio' && d.ok === true && (d.url || d.base64)) {
        fkReplacedAudioFlag = true;
        fkReplacedAudioAt = Date.now();
      }
    } catch (_) {}
  });

  function getBestAudioElement() {
    let playingReplaced = null;
    let playingUnmuted = null;
    let playingAny = null;
    let anyWithSrc = null;

    function inspect(a) {
      if (!a) return;
      const src = String(a.currentSrc || a.src || '');
      if (!src) return;
      if (!anyWithSrc) anyWithSrc = a;
      if (!a.paused && !a.ended) {
        if (isAudioElReplaced(a) && !a.muted) playingReplaced = a;
        else if (!a.muted && !playingUnmuted) playingUnmuted = a;
        if (!playingAny) playingAny = a;
      }
    }

    for (const a of trackedAudios) inspect(a);
    try {
      const domAudios = document.querySelectorAll('audio');
      for (let i = 0; i < domAudios.length; i++) {
        registerAudioElement(domAudios[i]);
        inspect(domAudios[i]);
      }
    } catch (_) {}

    if (playingReplaced) return playingReplaced;
    if (playingUnmuted) return playingUnmuted;
    if (playingAny) return playingAny;
    if (activeAudioEl && (activeAudioEl.currentSrc || activeAudioEl.src)) return activeAudioEl;
    return anyWithSrc || activeAudioEl || null;
  }

  // 3. DOM extraction fallback for track title, artist, artwork, Like & Dislike
  function findPlayerScope() {
    const fs = document.querySelector(
      '[class*="FullscreenPlayerMobile_root"], [class*="FullscreenPlayerDesktop_root"], ' +
      '[class*="FullscreenPlayer_root"], [data-test-id="FULLSCREEN_PLAYER"], [data-test-id="FULLSCREEN_PLAYER_MODAL"]'
    );
    if (fs && isVisibleElement(fs)) return fs;
    return document.querySelector(
      '[data-test-id="PLAYERBAR_DESKTOP"], [data-test-id="PLAYERBAR_MOBILE"], ' +
      '[data-testid="player-bar" i], [class*="PlayerBarMobile_root"], ' +
      '[class*="PlayerBarDesktop_root"], [class*="PlayerBar_root"], [class*="VibePlayerBar_root"]'
    ) || document;
  }

  function extractDomMetadata() {
    const scope = findPlayerScope();
    const isScoped = scope !== document;
    let title = '';
    let artist = '';
    let artwork = '';

    // Never grab arbitrary page links when scope fell back to document and MediaSession already has metadata
    if (isScoped || !hasMediaSessionMeta || !lastMeta.title) {
      const titleSelector = isScoped
        ? '[data-test-id*="TRACK_TITLE" i], [data-testid*="track-title" i], ' +
          '[class*="Meta_title__"], [class*="TrackTitle"], [class*="PlayerBarTitle"], ' +
          '[class*="FullscreenPlayer"][class*="title" i], a[href*="/track/"]'
        : '[data-test-id*="TRACK_TITLE" i], [data-testid*="track-title" i], ' +
          '[class*="PlayerBarTitle"], [class*="FullscreenPlayer"][class*="title" i]';
      const titleEl = scope.querySelector(titleSelector);
      if (titleEl && titleEl.textContent) title = titleEl.textContent.trim();

      const artistSelector = isScoped
        ? '[data-test-id*="ARTIST" i], [data-testid*="artist" i], ' +
          '[class*="Meta_artist"], [class*="Meta_artists"], [class*="SeparatedArtists"], a[href*="/artist/"]'
        : '[data-test-id*="ARTIST" i], [data-testid*="artist" i], [class*="SeparatedArtists"]';
      const artistEl = scope.querySelector(artistSelector);
      if (artistEl && artistEl.textContent) artist = artistEl.textContent.trim();
    }

    const imgEl = scope.querySelector(
      'img[src*="avatars.yandex.net"], img[src*="avatars.mds.yandex"], img[class*="Cover"], img[class*="Poster"]'
    );
    if (imgEl && (imgEl.currentSrc || imgEl.src)) {
      artwork = normalizeArtworkUrl(imgEl.currentSrc || imgEl.src);
    }

    if (!title && !lastMeta.title && document.title && !/^Яндекс Музыка|^Yandex Music/i.test(document.title.trim())) {
      const parts = document.title.split(/\s+[—–-]\s+/);
      if (parts.length >= 2) {
        title = parts[0].trim();
        if (!artist) artist = parts[1].replace(/\s*\|\s*Яндекс.*$/i, '').trim();
      }
    }

    let changed = false;
    if (title && (isScoped || !lastMeta.title) && title !== lastMeta.title) { lastMeta.title = title; changed = true; }
    if (artist && (isScoped || !lastMeta.artist) && artist !== lastMeta.artist) { lastMeta.artist = artist; changed = true; }
    if (artwork && artwork !== lastMeta.artwork) { lastMeta.artwork = artwork; changed = true; }
    return changed;
  }

  function findLikeButton() {
    const scope = findPlayerScope();
    return scope.querySelector(
      'button[data-test-id*="LIKE_BUTTON" i], button[data-testid*="like" i], ' +
      'button[class*="LikeButton" i], ' +
      'button[aria-label*="Нравится" i], button[aria-label*="Мне нравится" i], ' +
      'button[aria-label*="Убрать из" i], button[aria-label*="Удалить из" i], ' +
      'button[aria-label*="Like" i]'
    );
  }

  function findDislikeButton() {
    const scope = findPlayerScope();
    return scope.querySelector(
      'button[data-test-id*="DISLIKE_BUTTON" i], button[data-testid*="dislike" i], ' +
      'button[class*="DislikeButton" i], ' +
      'button[aria-label*="Не нравится" i], button[aria-label*="Не рекомендовать" i], ' +
      'button[aria-label*="Dislike" i]'
    );
  }

  function findTransportButton(kind) {
    const scope = findPlayerScope();
    if (kind === 'next') {
      return scope.querySelector(
        'button[data-test-id*="NEXT" i], button[aria-label*="Следующий" i], button[aria-label*="Next" i]'
      );
    }
    if (kind === 'prev') {
      return scope.querySelector(
        'button[data-test-id*="PREV" i], button[aria-label*="Предыдущий" i], button[aria-label*="Previous" i]'
      );
    }
    if (kind === 'play' || kind === 'pause') {
      return scope.querySelector(
        'button[data-test-id*="PLAY_BUTTON" i], button[data-test-id*="PAUSE_BUTTON" i], ' +
        'button[aria-label*="Воспроизвести" i], button[aria-label*="Пауза" i], ' +
        'button[aria-label*="Play" i], button[aria-label*="Pause" i]'
      );
    }
    return null;
  }

  function isButtonLiked(btn) {
    if (!btn) return false;
    if (btn.getAttribute('aria-pressed') === 'true') return true;
    const label = String(btn.getAttribute('aria-label') || '').toLowerCase();
    if (label.includes('убрать') || label.includes('удалить из') || label.includes('unlike') || label.includes('remove from')) {
      return true;
    }
    const cls = String(btn.className || '').toLowerCase();
    // Avoid false positives on class names containing "interactive" or "inactive"
    if (/(?:^|[\s_-])(?:liked|active|filled)(?:$|[\s_-])/.test(cls)) return true;
    const svg = btn.querySelector('svg[data-test-id*="LIKED" i], svg[class*="liked" i], use[href*="liked" i]');
    return !!svg;
  }

  function syncLikeStateFromDom() {
    const btn = findLikeButton();
    if (!btn) return;
    const liked = isButtonLiked(btn);
    if (liked !== lastMeta.liked) {
      lastMeta.liked = liked;
      pushState(true);
    }
  }

  // 4. Hide empty/unloaded skeleton mini-player bar until a real track is loaded
  function updateEmptyPlayerBarVisibility() {
    try {
      const bars = document.querySelectorAll(
        '[class*="PlayerBarMobile_root"], [data-test-id="PLAYERBAR_MOBILE"]'
      );
      if (!bars.length) return;
      const bestAudio = getBestAudioElement();
      const hasActiveAudio = !!(bestAudio && (bestAudio.currentSrc || bestAudio.src));
      for (let i = 0; i < bars.length; i++) {
        const bar = bars[i];
        const text = (bar.textContent || '').trim();
        const hasRealCover = !!bar.querySelector('img[src*="avatars"], img[src*="http"]');
        const hasTrack = hasActiveAudio || text.length > 0 || hasRealCover || lastMeta.title.length > 0;
        bar.classList.toggle('ym-empty-playerbar', !hasTrack);
      }
    } catch (_) {}
  }

  // 5. Synced Lyrics Fallback Overlay (LRCLIB) for replaced/uncensored tracks
  let lyricsOverlay = null;
  let lyricsLines = [];
  let lyricsSyncTimer = null;
  let lyricsReqSeq = 0;
  let lyricsOpenTrackKey = '';
  let autoOpenedTrackKey = '';
  let lyricsFabBtn = null;
  const lyricsPending = new Map();

  function handleLyricsNativeResolve(id, jsonStr) {
    if (typeof id === 'string' && lyricsPending.has(id)) {
      const cb = lyricsPending.get(id);
      lyricsPending.delete(id);
      try { cb(JSON.parse(jsonStr)); } catch (_) { cb({ ok: false, error: 'Ошибка ответа' }); }
      return true;
    }
    return false;
  }

  // Register cleanly with chrome-shim.js regardless of script load order
  if (!window.__ymNativeResolveHandlers) {
    window.__ymNativeResolveHandlers = new Set();
  }
  window.__ymNativeResolveHandlers.add(handleLyricsNativeResolve);

  function ensureNativeResolveHook() {
    if (window.__ymLyricsResolveHooked) return;
    if (typeof window.__ymNativeResolve === 'function') {
      if (window.__ymNativeResolveHandlers && window.__ymNativeResolveHandlers.has(handleLyricsNativeResolve)) {
        // chrome-shim.js already dispatches to __ymNativeResolveHandlers; keep wrapper only if shim wasn't installed
        if (window.__ymChromeShimInstalled) {
          window.__ymLyricsResolveHooked = true;
          return;
        }
      }
      window.__ymLyricsResolveHooked = true;
      const origResolve = window.__ymNativeResolve;
      window.__ymNativeResolve = function (id, jsonStr) {
        if (handleLyricsNativeResolve(id, jsonStr)) return;
        return origResolve(id, jsonStr);
      };
    } else {
      window.__ymNativeResolve = function (id, jsonStr) {
        handleLyricsNativeResolve(id, jsonStr);
      };
    }
  }

  function fetchLyricsNative(title, artist, durationSec) {
    return new Promise(function (resolve) {
      if (!window.YmNativeBridge || typeof window.YmNativeBridge.fetchLyrics !== 'function') {
        resolve({ ok: false, error: 'Мост текстов недоступен' });
        return;
      }
      ensureNativeResolveHook();
      const reqId = 'lyr_' + (++lyricsReqSeq);
      lyricsPending.set(reqId, resolve);
      try {
        window.YmNativeBridge.fetchLyrics(reqId, title, artist, Math.round(durationSec || 0));
      } catch (_) {
        lyricsPending.delete(reqId);
        resolve({ ok: false, error: 'Ошибка вызова' });
      }
      setTimeout(function () {
        if (lyricsPending.has(reqId)) {
          const cb = lyricsPending.get(reqId);
          lyricsPending.delete(reqId);
          cb({ ok: false, error: 'Таймаут загрузки текста' });
        }
      }, 9500);
    });
  }

  function cleanTrackTitleForLyrics(raw) {
    return String(raw || '')
      .replace(/\s*[\(\[]\s*(?:feat\.?|ft\.?|prod\.?|explicit|clean|radio edit|uncensored|remaster(?:ed)?|bonus track|album version|original mix)[^\)\]]*[\)\]]/gi, '')
      .replace(/\s+(?:feat\.?|ft\.?)\s+.*$/i, '')
      .replace(/\s*[-—–]\s*(?:single|explicit|clean|remastered).*$/i, '')
      .replace(/\s+/g, ' ')
      .trim();
  }

  function cleanPrimaryArtistForLyrics(raw) {
    return String(raw || '')
      .split(/\s*(?:,|;|&|\bfeat\.?\b|\bft\.?\b|\bx\b|×)\s*/i)[0]
      .replace(/\s+/g, ' ')
      .trim();
  }

  async function fetchLyricsWithFallback(title, artist, durSec) {
    let res = await fetchLyricsNative(title, artist, durSec);
    if (res && res.ok && (res.synced || res.plain)) return res;

    const cleanTitle = cleanTrackTitleForLyrics(title);
    const primaryArtist = cleanPrimaryArtistForLyrics(artist);

    // Retry with cleaned title / primary artist (e.g. stripped feat./Explicit tags) and relaxed duration
    if (cleanTitle && (cleanTitle !== title || primaryArtist !== artist)) {
      res = await fetchLyricsNative(cleanTitle, primaryArtist, 0);
      if (res && res.ok && (res.synced || res.plain)) return res;
    }

    // Replaced uncensored audio can differ in duration from Yandex metadata, causing strict /api/get miss
    if (durSec > 0) {
      res = await fetchLyricsNative(cleanTitle || title, primaryArtist || artist, 0);
      if (res && res.ok && (res.synced || res.plain)) return res;
    }

    return res;
  }

  function parseLrc(lrcText) {
    const out = [];
    const lines = String(lrcText || '').split(/\r?\n/);
    const tagRe = /\[(\d{1,2}):(\d{2})(?:[.,](\d{1,3}))?\]/g;
    for (let i = 0; i < lines.length; i++) {
      const rawLine = lines[i].trim();
      if (!rawLine) continue;
      tagRe.lastIndex = 0;
      const times = [];
      let m;
      let lastEnd = 0;
      while ((m = tagRe.exec(rawLine)) !== null) {
        if (m.index > lastEnd && rawLine.slice(lastEnd, m.index).trim()) break;
        const min = parseInt(m[1], 10);
        const sec = parseInt(m[2], 10);
        const msRaw = m[3] || '0';
        const ms = parseInt(msRaw.padEnd(3, '0').slice(0, 3), 10);
        times.push(min * 60 + sec + ms / 1000);
        lastEnd = tagRe.lastIndex;
      }
      if (!times.length) continue;
      const text = rawLine.slice(lastEnd).trim();
      if (!text) continue;
      for (let j = 0; j < times.length; j++) {
        out.push({ time: times[j], text: text });
      }
    }
    out.sort(function (a, b) { return a.time - b.time; });
    return out;
  }

  function closeLyricsOverlay() {
    if (lyricsSyncTimer !== null) {
      clearInterval(lyricsSyncTimer);
      lyricsSyncTimer = null;
    }
    if (lyricsOverlay && lyricsOverlay.parentNode) {
      lyricsOverlay.parentNode.removeChild(lyricsOverlay);
    }
    lyricsOverlay = null;
    lyricsLines = [];
    lyricsOpenTrackKey = '';
  }

  function handleTrackChangeForLyrics() {
    const key = currentTrackKey();
    if (!key || key === '|') return;
    if (lyricsOverlay && lyricsOverlay.isConnected && lyricsOpenTrackKey && lyricsOpenTrackKey !== key) {
      openFallbackLyricsOverlay();
    }
    updateFloatingLyricsButton();
  }

  async function openFallbackLyricsOverlay() {
    extractDomMetadata();
    const title = lastMeta.title;
    const artist = lastMeta.artist;
    if (!title) return;

    const trackKey = currentTrackKey();
    closeLyricsOverlay();

    const overlay = document.createElement('div');
    overlay.id = 'ym-fallback-lyrics-overlay';
    overlay.style.cssText = [
      'position:fixed;inset:0;z-index:2147483645;',
      'background:rgba(10,10,12,0.96);color:#fff;',
      'display:flex;flex-direction:column;',
      'font-family:system-ui,-apple-system,sans-serif;'
    ].join('');

    const header = document.createElement('div');
    header.style.cssText = 'display:flex;align-items:center;justify-content:space-between;padding:16px 18px 12px;border-bottom:1px solid #242428;flex:none;';

    const titleBox = document.createElement('div');
    titleBox.style.cssText = 'min-width:0;flex:1;padding-right:12px;';
    const hTitle = document.createElement('div');
    hTitle.textContent = title;
    hTitle.style.cssText = 'font-size:16px;font-weight:700;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;color:#fff;';
    const hArtist = document.createElement('div');
    hArtist.textContent = artist || 'Текст песни';
    hArtist.style.cssText = 'font-size:12px;color:#8e8e93;margin-top:2px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;';
    titleBox.append(hTitle, hArtist);

    const closeBtn = document.createElement('button');
    closeBtn.type = 'button';
    closeBtn.textContent = '✕';
    closeBtn.setAttribute('aria-label', 'Закрыть текст');
    closeBtn.style.cssText = 'width:36px;height:36px;border-radius:50%;border:0;background:#1f1f24;color:#fff;font-size:16px;display:grid;place-items:center;flex:none;cursor:pointer;';
    closeBtn.addEventListener('click', closeLyricsOverlay);
    header.append(titleBox, closeBtn);

    const body = document.createElement('div');
    body.style.cssText = 'flex:1;overflow-y:auto;padding:24px 20px 64px;-webkit-overflow-scrolling:touch;';
    const status = document.createElement('div');
    status.textContent = 'Загрузка текста…';
    status.style.cssText = 'color:#fed42b;font-size:14px;text-align:center;margin-top:40px;';
    body.appendChild(status);

    overlay.append(header, body);
    document.body.appendChild(overlay);
    lyricsOverlay = overlay;
    lyricsOpenTrackKey = trackKey;
    autoOpenedTrackKey = trackKey;

    const bestAudio = getBestAudioElement();
    const audioDurSec = (bestAudio && Number.isFinite(bestAudio.duration) && bestAudio.duration > 0)
      ? Math.round(bestAudio.duration)
      : 0;
    const durSec = audioDurSec || (lastMeta.durationMs > 0 ? Math.round(lastMeta.durationMs / 1000) : 0);

    const res = await fetchLyricsWithFallback(title, artist, durSec);
    if (lyricsOverlay !== overlay) return;

    if (!res || !res.ok || (!res.synced && !res.plain)) {
      status.textContent = (res && res.error) ? res.error : 'Текст для этого трека не найден';
      status.style.color = '#8e8e93';
      return;
    }

    body.innerHTML = '';
    const parsed = res.synced ? parseLrc(res.synced) : [];
    if (parsed.length > 0) {
      lyricsLines = parsed.map(function (item) {
        const p = document.createElement('div');
        p.textContent = item.text;
        p.style.cssText = 'font-size:20px;line-height:1.45;font-weight:700;color:rgba(255,255,255,0.42);padding:8px 0;transition:color 0.2s ease;cursor:pointer;';
        p.addEventListener('click', function () {
          window.__ymNativeCommand('seek', Math.round(item.time * 1000));
        });
        body.appendChild(p);
        return { time: item.time, el: p };
      });

      let lastActiveIdx = -1;
      function syncHighlight() {
        if (lyricsOverlay !== overlay) return;
        const audio = getBestAudioElement();
        const cur = (audio && Number.isFinite(audio.currentTime) && (audio.currentTime > 0 || !audio.paused))
          ? audio.currentTime
          : (lastMeta.positionMs / 1000);
        let idx = -1;
        for (let i = 0; i < lyricsLines.length; i++) {
          if (cur + 0.15 >= lyricsLines[i].time) idx = i;
          else break;
        }
        if (idx !== lastActiveIdx) {
          if (lastActiveIdx >= 0 && lyricsLines[lastActiveIdx]) {
            lyricsLines[lastActiveIdx].el.style.color = 'rgba(255,255,255,0.42)';
          }
          if (idx >= 0 && lyricsLines[idx]) {
            lyricsLines[idx].el.style.color = '#fed42b';
            try { lyricsLines[idx].el.scrollIntoView({ behavior: 'smooth', block: 'center' }); } catch (_) {}
          }
          lastActiveIdx = idx;
        }
      }
      syncHighlight();
      lyricsSyncTimer = setInterval(syncHighlight, 250);
    } else {
      const lines = String(res.plain || '').split(/\r?\n/);
      for (let i = 0; i < lines.length; i++) {
        const p = document.createElement('div');
        p.textContent = lines[i] || '\u00A0';
        p.style.cssText = 'font-size:18px;line-height:1.5;font-weight:600;color:rgba(255,255,255,0.88);padding:4px 0;';
        body.appendChild(p);
      }
    }
  }

  function isLyricsControlNode(node) {
    if (!node || node.nodeType !== 1) return false;
    if (node.id === 'ym-fallback-lyrics-fab') return false;
    const hint = [
      node.getAttribute('data-test-id'),
      node.getAttribute('data-testid'),
      node.getAttribute('aria-label'),
      node.getAttribute('title'),
      typeof node.className === 'string' ? node.className : ''
    ].filter(Boolean).join(' ').toLowerCase();
    if (/lyric|текст|слова/.test(hint)) return true;

    const text = (node.textContent || '').trim();
    if (text.length > 0 && text.length <= 32 && /^(?:текст(?:\s+песни)?|слова(?:\s+песни)?|lyrics?)$/i.test(text)) {
      return true;
    }

    const svg = node.querySelector && node.querySelector(
      'svg[data-test-id*="LYRIC" i], svg[class*="lyric" i], use[href*="lyric" i], use[xlink\\:href*="lyric" i]'
    );
    if (svg) return true;

    const parent = node.parentElement;
    if (parent) {
      const pHint = [
        parent.getAttribute('data-test-id'),
        parent.getAttribute('data-testid'),
        typeof parent.className === 'string' ? parent.className : ''
      ].filter(Boolean).join(' ').toLowerCase();
      if (/lyricsbutton|synclyricsbutton|lyrics_button|lyrics-button/.test(pHint)) return true;
    }
    return false;
  }

  function findLyricsControl(el) {
    if (!el || !el.closest) return null;
    const ctrl = el.closest('button, [role="button"], [role="tab"], a');
    if (ctrl && isLyricsControlNode(ctrl)) return ctrl;
    return null;
  }

  // Disabled <button disabled> elements suppress click events in Chromium/WebView,
  // so hit-test lyrics controls by bounding box on pointer/touch coordinates.
  function findLyricsControlAtPoint(x, y) {
    if (!Number.isFinite(x) || !Number.isFinite(y)) return null;
    const candidates = document.querySelectorAll('button, [role="button"], [role="tab"]');
    const pad = 6;
    for (let i = 0; i < candidates.length; i++) {
      const btn = candidates[i];
      if (!isLyricsControlNode(btn)) continue;
      if (btn.hidden || btn.getAttribute('aria-hidden') === 'true') continue;
      const r = btn.getBoundingClientRect();
      if (r.width < 10 || r.height < 10) continue;
      if (x >= r.left - pad && x <= r.right + pad && y >= r.top - pad && y <= r.bottom + pad) {
        return btn;
      }
    }
    return null;
  }

  const LYRICS_ERROR_RE = /не удалось|недоступ|нет текста|не найден|пока нет|ошибка|unavailable|no lyrics|couldn't load/i;

  function hasNativeLyricsRendered() {
    const lines = document.querySelectorAll(
      '[class*="SyncLyricsLine"], [data-test-id*="SYNC_LYRICS_LINE"]'
    );
    let visibleLines = 0;
    for (let i = 0; i < lines.length; i++) {
      const el = lines[i];
      if (!isVisibleElement(el)) continue;
      const t = (el.textContent || '').trim();
      if (t.length > 0 && !LYRICS_ERROR_RE.test(t)) {
        visibleLines++;
        if (visibleLines >= 2) return true;
      }
    }

    const blocks = document.querySelectorAll(
      '[class*="SyncLyrics_content"], [class*="Lyrics_text"], [class*="TrackLyricsModal_content"]'
    );
    for (let i = 0; i < blocks.length; i++) {
      const el = blocks[i];
      if (!isVisibleElement(el)) continue;
      const t = (el.textContent || '').trim();
      if (t.length > 25 && !LYRICS_ERROR_RE.test(t)) return true;
    }
    return false;
  }

  function hasVisibleNativeLyricsError() {
    const containers = document.querySelectorAll(
      '[class*="SyncLyrics"], [class*="Lyrics_"], [class*="TrackLyricsModal"]'
    );
    for (let i = 0; i < containers.length; i++) {
      const el = containers[i];
      if (!isVisibleElement(el)) continue;
      const t = (el.textContent || '').trim();
      if (t && LYRICS_ERROR_RE.test(t)) return true;
    }
    return false;
  }

  function isReplacedAudioActive() {
    try {
      if (typeof window.__fkBrowserStatus === 'function') {
        const st = window.__fkBrowserStatus();
        if (st && st.fallback === 'playing') return true;
      }
    } catch (_) {}

    for (const a of trackedAudios) {
      if (!a.ended && (!a.paused || a === activeAudioEl) && isAudioElReplaced(a)) return true;
    }
    try {
      const domAudios = document.querySelectorAll('audio');
      for (let i = 0; i < domAudios.length; i++) {
        const a = domAudios[i];
        if (!a.ended && isAudioElReplaced(a)) return true;
      }
    } catch (_) {}

    if (fkReplacedAudioFlag && Date.now() - fkReplacedAudioAt < 10 * 60 * 1000) return true;
    return false;
  }

  let lastLyricsTriggerTs = 0;
  function triggerLyricsControl(btn, e) {
    const now = Date.now();
    if (now - lastLyricsTriggerTs < 400) return;
    lastLyricsTriggerTs = now;

    const wasDisabled = !!(
      btn.disabled ||
      btn.getAttribute('aria-disabled') === 'true' ||
      btn.hasAttribute('disabled') ||
      (window.getComputedStyle && window.getComputedStyle(btn).pointerEvents === 'none')
    );

    if (wasDisabled) {
      if (e) {
        try { e.preventDefault(); e.stopPropagation(); } catch (_) {}
      }
      openFallbackLyricsOverlay();
      return;
    }

    // Let Yandex try first; if it fails to render lyrics (especially for replaced tracks), fall back to LRCLIB
    function checkFallback() {
      if (lyricsOverlay) return;
      if (hasNativeLyricsRendered()) return;
      if (isReplacedAudioActive() || hasVisibleNativeLyricsError()) {
        openFallbackLyricsOverlay();
      }
    }
    setTimeout(checkFallback, 1200);
    setTimeout(checkFallback, 2400);
  }

  // Capture normal clicks on Lyrics button
  document.addEventListener('click', function (e) {
    const btn = findLyricsControl(e.target) || findLyricsControlAtPoint(e.clientX, e.clientY);
    if (!btn) return;
    triggerLyricsControl(btn, e);
  }, true);

  // Capture taps on disabled Lyrics buttons (which never fire click in Chromium/WebView)
  document.addEventListener('pointerup', function (e) {
    if (e.button && e.button !== 0) return;
    const btn = findLyricsControl(e.target) || findLyricsControlAtPoint(e.clientX, e.clientY);
    if (!btn) return;
    const isDisabled = !!(btn.disabled || btn.getAttribute('aria-disabled') === 'true' || btn.hasAttribute('disabled'));
    if (isDisabled) {
      triggerLyricsControl(btn, e);
    }
  }, true);

  // Floating fallback "Текст" pill when FullscreenPlayer is open on a replaced track and Yandex hid the lyrics button
  function updateFloatingLyricsButton() {
    try {
      const fs = document.querySelector(
        '[class*="FullscreenPlayerMobile_root"], [class*="FullscreenPlayerDesktop_root"], ' +
        '[class*="FullscreenPlayer_root"], [data-test-id="FULLSCREEN_PLAYER"], [data-test-id="FULLSCREEN_PLAYER_MODAL"]'
      );
      const fsVisible = !!(fs && isVisibleElement(fs));
      const replaced = isReplacedAudioActive();

      if (fsVisible && replaced && !lyricsOverlay && !hasNativeLyricsRendered()) {
        // Auto-open LRCLIB if Yandex's lyrics view is already open with an error on a replaced track
        const key = currentTrackKey();
        if (hasVisibleNativeLyricsError() && key && key !== '|' && autoOpenedTrackKey !== key) {
          autoOpenedTrackKey = key;
          openFallbackLyricsOverlay();
          return;
        }

        // Check if FullscreenPlayer already has any visible lyrics button
        let hasLyricsBtn = false;
        const btns = fs.querySelectorAll('button, [role="button"], [role="tab"]');
        for (let i = 0; i < btns.length; i++) {
          if (isLyricsControlNode(btns[i]) && isVisibleElement(btns[i])) {
            hasLyricsBtn = true;
            break;
          }
        }

        if (!hasLyricsBtn && lastMeta.title) {
          if (!lyricsFabBtn || !lyricsFabBtn.isConnected) {
            const fab = document.createElement('button');
            fab.id = 'ym-fallback-lyrics-fab';
            fab.type = 'button';
            fab.textContent = 'Текст';
            fab.setAttribute('aria-label', 'Открыть текст песни');
            fab.style.cssText = [
              'position:fixed;right:16px;top:max(14px, env(safe-area-inset-top, 14px));',
              'z-index:2147483644;padding:7px 14px;border-radius:999px;',
              'border:1px solid rgba(255,255,255,0.18);background:rgba(20,20,24,0.85);',
              'color:#fed42b;font:600 13px/1.2 system-ui,-apple-system,sans-serif;',
              'cursor:pointer;box-shadow:0 4px 14px rgba(0,0,0,0.45);'
            ].join('');
            fab.addEventListener('click', function (ev) {
              ev.preventDefault();
              ev.stopPropagation();
              openFallbackLyricsOverlay();
            });
            document.body.appendChild(fab);
            lyricsFabBtn = fab;
          }
          return;
        }
      }

      if (lyricsFabBtn && lyricsFabBtn.parentNode) {
        lyricsFabBtn.parentNode.removeChild(lyricsFabBtn);
        lyricsFabBtn = null;
      }
    } catch (_) {}
  }

  // 6. Native -> Web media control dispatcher
  window.__ymNativeCommand = function (cmd, arg) {
    try {
      resumeSuspendedContexts();
      if (cmd === 'play') {
        const h = handlers.get('play');
        if (h) h({ action: 'play' });
        else {
          const a = getBestAudioElement();
          if (a) a.play().catch(function () {});
          else {
            const btn = findTransportButton('play');
            if (btn) btn.click();
          }
        }
      } else if (cmd === 'pause') {
        const h = handlers.get('pause');
        if (h) h({ action: 'pause' });
        else {
          let pausedAny = false;
          for (const a of trackedAudios) {
            try { if (!a.paused) { a.pause(); pausedAny = true; } } catch (_) {}
          }
          document.querySelectorAll('audio').forEach(function (a) {
            try { if (!a.paused) { a.pause(); pausedAny = true; } } catch (_) {}
          });
          if (!pausedAny) {
            const btn = findTransportButton('pause');
            if (btn) btn.click();
          }
        }
      } else if (cmd === 'toggle') {
        window.__ymNativeCommand(lastMeta.playing ? 'pause' : 'play', 0);
      } else if (cmd === 'next') {
        const h = handlers.get('nexttrack');
        if (h) h({ action: 'nexttrack' });
        else {
          const btn = findTransportButton('next');
          if (btn) btn.click();
        }
      } else if (cmd === 'prev') {
        const h = handlers.get('previoustrack');
        if (h) h({ action: 'previoustrack' });
        else {
          const btn = findTransportButton('prev');
          if (btn) btn.click();
        }
      } else if (cmd === 'seek') {
        const sec = Number(arg) / 1000;
        const h = handlers.get('seekto');
        if (h && Number.isFinite(sec)) h({ action: 'seekto', seekTime: sec });
        else {
          const a = getBestAudioElement();
          if (a && Number.isFinite(sec)) a.currentTime = sec;
        }
      } else if (cmd === 'like') {
        const btn = findLikeButton();
        if (btn) {
          btn.click();
          setTimeout(syncLikeStateFromDom, 200);
          setTimeout(syncLikeStateFromDom, 650);
        }
      } else if (cmd === 'dislike') {
        const btn = findDislikeButton();
        if (btn) {
          btn.click();
          setTimeout(function () {
            extractDomMetadata();
            syncLikeStateFromDom();
            pushState(true);
          }, 400);
        }
      }
    } catch (_) {}
  };

  // 7. Android Back button handler
  function isVisibleElement(el) {
    if (!el || !el.isConnected) return false;
    if (el.hidden || el.getAttribute('aria-hidden') === 'true') return false;
    const st = window.getComputedStyle(el);
    if (!st || st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
    const r = el.getBoundingClientRect();
    return r.width > 10 && r.height > 10;
  }

  function dispatchEscape(target) {
    try {
      const ev = new KeyboardEvent('keydown', {
        key: 'Escape',
        code: 'Escape',
        keyCode: 27,
        which: 27,
        bubbles: true,
        cancelable: true
      });
      (target || document.activeElement || document.body || document).dispatchEvent(ev);
      document.dispatchEvent(ev);
      window.dispatchEvent(ev);
    } catch (_) {}
  }

  window.__ymHandleBack = function () {
    try {
      // 0) Close fallback lyrics overlay if open
      if (lyricsOverlay && lyricsOverlay.isConnected) {
        closeLyricsOverlay();
        return 'handled';
      }

      // A) Close open context menus, popovers, bottom sheets, modals, drawers
      const overlaySelectors = [
        '[role="menu"]',
        '[role="dialog"]',
        '[aria-modal="true"]',
        '[data-test-id*="CONTEXT_MENU"]',
        '[data-test-id*="MODAL"]',
        '[class*="ContextMenu_root"]',
        '[class*="BottomSheet_root"]',
        '[class*="Drawer_root"]',
        '[class*="Modal_root"]',
        '[class*="Popover_content"]',
        '[class*="Popup_root"]'
      ];
      const overlays = document.querySelectorAll(overlaySelectors.join(', '));
      for (let i = overlays.length - 1; i >= 0; i--) {
        const ov = overlays[i];
        if (!isVisibleElement(ov)) continue;
        const cls = String(ov.className || '');
        if (/FullscreenPlayer/i.test(cls)) continue;

        const closeBtn = ov.querySelector(
          'button[aria-label*="Закрыть" i], button[aria-label*="Close" i], ' +
          'button[aria-label*="Отмена" i], button[data-test-id*="CLOSE" i], [class*="close" i]'
        );
        if (closeBtn && typeof closeBtn.click === 'function') {
          closeBtn.click();
          return 'handled';
        }
        dispatchEscape(ov);
        const backdrop = document.querySelector('[class*="Backdrop"], [class*="Overlay_root"], [data-floating-ui-portal] > div');
        if (backdrop && backdrop !== ov && isVisibleElement(backdrop)) {
          try { backdrop.click(); } catch (_) {}
        }
        return 'handled';
      }

      // B) Collapse Fullscreen Player if open
      const fsPlayer = document.querySelector(
        '[class*="FullscreenPlayerMobile_root"], [class*="FullscreenPlayerDesktop_root"], ' +
        '[class*="FullscreenPlayer_root"], [data-test-id="FULLSCREEN_PLAYER"]'
      );
      if (fsPlayer && isVisibleElement(fsPlayer)) {
        const collapseBtn = fsPlayer.querySelector(
          'button[aria-label*="Свернуть" i], button[aria-label*="Закрыть" i], ' +
          'button[aria-label*="Close" i], button[aria-label*="Minimize" i], ' +
          'button[data-test-id*="CLOSE" i], button[data-test-id*="COLLAPSE" i], ' +
          '[class*="Header"] button, header button'
        );
        if (collapseBtn && typeof collapseBtn.click === 'function') {
          collapseBtn.click();
          return 'handled';
        }
        dispatchEscape(fsPlayer);
        return 'handled';
      }

      // C) Close restored-tracks shadow panel if open
      const restoreRoot = document.querySelector('[data-fk-restore-root="true"]');
      if (restoreRoot && !restoreRoot.hidden) {
        const r = restoreRoot.getBoundingClientRect();
        if (r.height > 120) {
          dispatchEscape(restoreRoot);
          return 'handled';
        }
      }
    } catch (_) {}
    return 'unhandled';
  };

  // 8. SPA-safe mobile navigation helper
  window.__ymNavigate = function (targetPath) {
    try {
      closeLyricsOverlay();
      const fsPlayer = document.querySelector(
        '[class*="FullscreenPlayerMobile_root"], [class*="FullscreenPlayer_root"], [data-test-id="FULLSCREEN_PLAYER"]'
      );
      if (fsPlayer && isVisibleElement(fsPlayer)) {
        const btn = fsPlayer.querySelector(
          'button[aria-label*="Свернуть" i], button[aria-label*="Закрыть" i], button[data-test-id*="CLOSE" i], header button'
        );
        if (btn) btn.click();
      }

      const normalized = String(targetPath || '/').replace(/\/+$/, '') || '/';
      const candidates = document.querySelectorAll('a[href]');
      for (let i = 0; i < candidates.length; i++) {
        const a = candidates[i];
        try {
          const u = new URL(a.href, location.origin);
          if (u.origin !== location.origin) continue;
          const p = u.pathname.replace(/\/+$/, '') || '/';
          if (p === normalized ||
              (normalized === '/' && (p === '/home' || p === '/')) ||
              (normalized === '/collection' && (p === '/collection' || p === '/mylibrary' || p === '/library'))) {
            a.click();
            return true;
          }
        } catch (_) {}
      }
      location.assign('https://music.yandex.ru' + normalized);
      return true;
    } catch (_) {
      return false;
    }
  };

  function notifyRoute() {
    try {
      if (window.YmNativeBridge && typeof window.YmNativeBridge.onRouteChanged === 'function') {
        window.YmNativeBridge.onRouteChanged(location.href);
      }
    } catch (_) {}
  }

  try {
    const origPush = history.pushState;
    if (typeof origPush === 'function') {
      history.pushState = function (...args) {
        const res = origPush.apply(this, args);
        notifyRoute();
        setTimeout(function () {
          sweepPromoInRoot(document.body);
          updateEmptyPlayerBarVisibility();
          updateFloatingLyricsButton();
        }, 300);
        return res;
      };
    }
    const origReplace = history.replaceState;
    if (typeof origReplace === 'function') {
      history.replaceState = function (...args) {
        const res = origReplace.apply(this, args);
        notifyRoute();
        return res;
      };
    }
    window.addEventListener('popstate', function () {
      notifyRoute();
      setTimeout(function () {
        sweepPromoInRoot(document.body);
        updateEmptyPlayerBarVisibility();
        updateFloatingLyricsButton();
      }, 300);
    });
  } catch (_) {}

  // 9. Zero-jank promo banner remover
  const PROMO_PHRASES = [
    'слушать в приложении',
    'продолжить в приложении',
    'открыть в приложении',
    'скачать в google play',
    'скачать приложение',
    'установить приложение',
    'скачать в app store',
    'скачать в rustore',
    'скачать в appgallery',
    'listen in app',
    'continue in app',
    'open in app',
    'download app'
  ];

  function isPromoText(text) {
    if (!text) return false;
    const t = text.trim().toLowerCase().replace(/\s+/g, ' ');
    if (t.length === 0 || t.length > 60) return false;
    for (let i = 0; i < PROMO_PHRASES.length; i++) {
      if (t.includes(PROMO_PHRASES[i])) return true;
    }
    return false;
  }

  function hideNode(el) {
    if (!el || el.dataset.ymPromoHidden === '1') return;
    el.dataset.ymPromoHidden = '1';
    el.style.setProperty('display', 'none', 'important');
    el.style.setProperty('visibility', 'hidden', 'important');
    el.style.setProperty('pointer-events', 'none', 'important');
  }

  function checkPromoElement(el) {
    if (!el || el.nodeType !== 1 || el.dataset.ymPromoHidden === '1') return;
    const tag = el.tagName;
    if (tag !== 'A' && tag !== 'BUTTON') return;
    const href = String(el.getAttribute('href') || '').toLowerCase();
    const isStoreHref =
      href.includes('play.google.com') ||
      href.includes('onelink.me') ||
      href.includes('appmetrica.yandex') ||
      href.startsWith('yandexmusic://') ||
      href.includes('apps.rustore.ru') ||
      href.includes('appgallery.huawei');

    if (isStoreHref || isPromoText(el.textContent)) {
      hideNode(el);
      const parent = el.parentElement;
      if (parent && parent !== document.body && parent !== document.documentElement) {
        const interactive = parent.querySelectorAll('a, button');
        let allHidden = interactive.length > 0 && interactive.length <= 3;
        for (let j = 0; j < interactive.length && allHidden; j++) {
          if (interactive[j].dataset.ymPromoHidden !== '1' && !isPromoText(interactive[j].textContent)) {
            allHidden = false;
          }
        }
        if (allHidden) hideNode(parent);
      }
    }
  }

  function sweepPromoInRoot(root) {
    if (!root || root.nodeType !== 1) return;
    try {
      checkPromoElement(root);
      const nodes = root.querySelectorAll('a, button');
      for (let i = 0; i < nodes.length; i++) {
        checkPromoElement(nodes[i]);
      }
    } catch (_) {}
  }

  // 10. Fast playback stall recovery watchdog
  const nudgedSrcs = new Map();
  function watchAudioStall(audio) {
    if (!audio || audio.dataset.ymStallWatched === '1') return;
    audio.dataset.ymStallWatched = '1';
    let stallTimer = null;

    function clearStall() {
      if (stallTimer !== null) {
        clearTimeout(stallTimer);
        stallTimer = null;
      }
    }

    function armStallCheck() {
      clearStall();
      const src = audio.currentSrc || audio.src || '';
      if (!src || audio.paused || audio.ended || audio.muted) return;
      if (audio.currentTime > 0.25) return;
      const attempts = nudgedSrcs.get(src) || 0;
      if (attempts >= 2) return;
      stallTimer = setTimeout(function () {
        stallTimer = null;
        const curSrc = audio.currentSrc || audio.src || '';
        if (!curSrc || curSrc !== src || audio.paused || audio.ended || audio.muted) return;
        if (audio.currentTime <= 0.05) {
          nudgedSrcs.set(curSrc, (nudgedSrcs.get(curSrc) || 0) + 1);
          if (nudgedSrcs.size > 20) nudgedSrcs.clear();
          resumeSuspendedContexts();
          try {
            if (audio.readyState === 0) {
              audio.load();
            } else {
              try { audio.currentTime = 0.01; } catch (_) {}
            }
            const p = audio.play();
            if (p && typeof p.catch === 'function') p.catch(function () {});
          } catch (_) {}
        }
      }, 1500);
    }

    audio.addEventListener('play', armStallCheck);
    audio.addEventListener('waiting', armStallCheck);
    audio.addEventListener('canplay', function () {
      if (!audio.paused && !audio.ended && !audio.muted && audio.currentTime <= 0.05) {
        try {
          const p = audio.play();
          if (p && typeof p.catch === 'function') p.catch(function () {});
        } catch (_) {}
      }
    });
    audio.addEventListener('timeupdate', function () {
      if (audio.currentTime > 0.25) clearStall();
    });
    audio.addEventListener('pause', clearStall);
    audio.addEventListener('ended', clearStall);
  }

  function syncFromAudioElement(a) {
    if (!a) return;
    registerAudioElement(a);
    activeAudioEl = a;
    const isPlaying = !a.paused && !a.ended;
    lastMeta.playing = isPlaying;
    if (Number.isFinite(a.currentTime) && a.currentTime >= 0) {
      lastMeta.positionMs = Math.round(a.currentTime * 1000);
    }
    if (Number.isFinite(a.duration) && a.duration > 0) {
      lastMeta.durationMs = Math.round(a.duration * 1000);
    }
    extractDomMetadata();
    syncLikeStateFromDom();
    updateEmptyPlayerBarVisibility();
    updateFloatingLyricsButton();
    pushState(false);
  }

  document.addEventListener('pointerdown', resumeSuspendedContexts, { capture: true, passive: true });
  document.addEventListener('touchstart', resumeSuspendedContexts, { capture: true, passive: true });
  document.addEventListener('click', function () {
    resumeSuspendedContexts();
    setTimeout(syncLikeStateFromDom, 220);
    setTimeout(updateEmptyPlayerBarVisibility, 300);
    setTimeout(updateFloatingLyricsButton, 350);
  }, { capture: true, passive: true });

  document.addEventListener('play', function (e) {
    if (e.target && e.target.tagName === 'AUDIO') {
      syncFromAudioElement(e.target);
      pushState(true);
    }
  }, true);

  document.addEventListener('playing', function (e) {
    if (e.target && e.target.tagName === 'AUDIO') {
      syncFromAudioElement(e.target);
      pushState(true);
    }
  }, true);

  document.addEventListener('pause', function (e) {
    if (e.target && e.target.tagName === 'AUDIO') {
      syncFromAudioElement(e.target);
      pushState(true);
    }
  }, true);

  document.addEventListener('loadedmetadata', function (e) {
    if (e.target && e.target.tagName === 'AUDIO') {
      syncFromAudioElement(e.target);
    }
  }, true);

  // 11. Inject high-FPS CSS optimizations, empty playerbar hiding & promo hiding
  function initDomFixes() {
    if (!document.getElementById('ym-mobile-fixes-css')) {
      const cssRules = [
        '*, *::before, *::after {',
        '  backdrop-filter: none !important;',
        '  -webkit-backdrop-filter: none !important;',
        '}',
        /* Kill GPU-heavy blur halos, animated shaders & skeleton shimmers on the site itself */
        '[class*="Blur"], [class*="Glow"], [class*="Backdrop"], [class*="VibeAnimation"], [class*="VibeWidgetAnimation"] {',
        '  filter: none !important; -webkit-filter: none !important;',
        '}',
        '[class*="Shimmer"], [class*="Skeleton"] { animation: none !important; }',
        /* Isolate layout/paint per track/card row for smooth 60/120fps scrolling */
        '[class*="Track_root"], [class*="HorizontalCard"], [class*="AlbumCard"], [class*="PlaylistCard"] {',
        '  contain: layout style paint;',
        '}',
        '[class*="Track_root"], [class*="Track_root"] * { transition: none !important; }',
        /* Pause non-essential CSS animations while actively scrolling */
        'html.ym-scrolling *, html.ym-scrolling *::before, html.ym-scrolling *::after {',
        '  animation-play-state: paused !important;',
        '}',
        '.ym-empty-playerbar {',
        '  display: none !important;',
        '}',
        '[class*="DownloadApp"], [class*="MobileAppBanner"], [class*="AppBanner"],',
        '[class*="OpenInApp"], [class*="SmartBanner"], [class*="InstallApp"],',
        '[class*="ContinueInApp"], [class*="StoreBanner"], [class*="AppPromo"],',
        '[data-test-id="MOBILE_APP_BANNER"], [data-test-id*="APP_BANNER"],',
        '[data-test-id*="DOWNLOAD_APP"], [data-test-id*="OPEN_IN_APP"],',
        'a[href*="play.google.com"], a[href*="onelink.me"], a[href*="appmetrica.yandex"],',
        'a[href^="yandexmusic://"], a[href*="apps.rustore.ru"], a[href*="appgallery.huawei"] {',
        '  display: none !important; visibility: hidden !important; pointer-events: none !important;',
        '}',
        'html, body {',
        '  overscroll-behavior: none;',
        '  -webkit-text-size-adjust: 100% !important;',
        '  background-color: #000000;',
        '}'
      ];

      if (window.__ymNativeNavEnabled) {
        cssRules.push(
          '[class*="NavbarMobile_root"], [class*="MobileNavbar_root"], [data-test-id="NAVBAR_MOBILE"] {',
          '  height: 0 !important; min-height: 0 !important; max-height: 0 !important;',
          '  padding: 0 !important; margin: 0 !important; border: 0 !important;',
          '  overflow: hidden !important; opacity: 0 !important; pointer-events: none !important;',
          '}',
          '[class*="PlayerBarMobile_root"], [data-test-id="PLAYERBAR_MOBILE"] {',
          '  bottom: 0 !important; margin-bottom: 0 !important;',
          '}'
        );
      }

      const style = document.createElement('style');
      style.id = 'ym-mobile-fixes-css';
      style.textContent = cssRules.join('\n');
      (document.head || document.documentElement).appendChild(style);
    }

    sweepPromoInRoot(document.body);
    updateEmptyPlayerBarVisibility();
    updateFloatingLyricsButton();
    notifyRoute();

    // Zero MutationObserver overhead during scrolling! Promo banners are hidden via CSS + hydration sweeps.
    setTimeout(function () { sweepPromoInRoot(document.body); updateEmptyPlayerBarVisibility(); updateFloatingLyricsButton(); }, 1000);
    setTimeout(function () { sweepPromoInRoot(document.body); updateEmptyPlayerBarVisibility(); updateFloatingLyricsButton(); }, 2800);

    // Pause CSS animations during active scroll flings for silky-smooth WebView rendering
    let scrollPauseTimer = null;
    window.addEventListener('scroll', function () {
      const root = document.documentElement;
      if (root && !root.classList.contains('ym-scrolling')) {
        root.classList.add('ym-scrolling');
      }
      if (scrollPauseTimer !== null) clearTimeout(scrollPauseTimer);
      scrollPauseTimer = setTimeout(function () {
        scrollPauseTimer = null;
        if (document.documentElement) document.documentElement.classList.remove('ym-scrolling');
      }, 140);
    }, { capture: true, passive: true });

    setInterval(function () {
      updateEmptyPlayerBarVisibility();
      updateFloatingLyricsButton();
      const best = getBestAudioElement();
      if (best && !best.paused && !best.ended) {
        syncFromAudioElement(best);
        return;
      }
      if (lastMeta.playing) {
        if (!navigator.mediaSession || navigator.mediaSession.playbackState !== 'playing') {
          lastMeta.playing = false;
          pushState(true);
        }
      }
    }, 2000);
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initDomFixes, { once: true });
  } else {
    initDomFixes();
  }
})();
