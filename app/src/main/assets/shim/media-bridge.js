/* Bridges navigator.mediaSession + live Like/Dislike DOM state to Android WebPlaybackService.
 * Also suppresses "Download App" promo banners on music.yandex.ru.
 */
(function () {
  'use strict';
  if (window.__ymMediaBridgeInstalled) return;
  Object.defineProperty(window, '__ymMediaBridgeInstalled', { value: true });

  const handlers = new Map();
  let lastMeta = { title: '', artist: '', album: '', artwork: '', durationMs: 0, positionMs: 0, playing: false, liked: false };

  function pushState() {
    try {
      if (window.YmNativeBridge && typeof window.YmNativeBridge.onMediaUpdate === 'function') {
        window.YmNativeBridge.onMediaUpdate(JSON.stringify(lastMeta));
      }
    } catch (_) {}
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
    return best && typeof best.src === 'string' ? best.src : '';
  }

  // Hook navigator.mediaSession cleanly
  const ms = navigator.mediaSession;
  if (ms) {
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
          pushState();
        }
        try { return origSetPos(state); } catch (_) {}
      };
    }

    try { const metaDesc = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ms), 'metadata');
    if (metaDesc && metaDesc.set) {
      Object.defineProperty(ms, 'metadata', {
        configurable: true,
        get: function () { return metaDesc.get ? metaDesc.get.call(this) : null; },
        set: function (val) {
          if (val) {
            lastMeta.title = String(val.title || '');
            lastMeta.artist = String(val.artist || '');
            lastMeta.album = String(val.album || '');
            lastMeta.artwork = pickArtwork(val.artwork);
            syncLikeStateFromDom();
            pushState();
          }
          return metaDesc.set.call(this, val);
        }
      });
    }

    } catch (_) {}
    try { const stateDesc = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ms), 'playbackState');
    if (stateDesc && stateDesc.set) {
      Object.defineProperty(ms, 'playbackState', {
        configurable: true,
        get: function () { return stateDesc.get ? stateDesc.get.call(this) : 'none'; },
        set: function (val) {
          lastMeta.playing = (val === 'playing');
          pushState();
          return stateDesc.set.call(this, val);
        }
      });
    } } catch (_) {}
  }

  function findPlayerBar() {
    return document.querySelector(
      '[data-test-id="PLAYERBAR_DESKTOP"], [data-testid="player-bar" i], [class*="PlayerBarDesktop_root"], [class*="PlayerBar_root"], [class*="VibePlayerBar_root"]'
    ) || document;
  }

  function findLikeButton() {
    const scope = findPlayerBar();
    return scope.querySelector(
      'button[data-test-id*="LIKE_BUTTON" i], button[data-testid*="like" i], button[aria-label*="Нравится" i], button[aria-label*="Мне нравится" i], button[aria-label*="Убрать из" i], button[aria-label*="Like" i]'
    );
  }

  function findDislikeButton() {
    const scope = findPlayerBar();
    return scope.querySelector(
      'button[data-test-id*="DISLIKE_BUTTON" i], button[data-testid*="dislike" i], button[aria-label*="Не нравится" i], button[aria-label*="Не рекомендовать" i], button[aria-label*="Dislike" i]'
    );
  }

  function isButtonLiked(btn) {
    if (!btn) return false;
    if (btn.getAttribute('aria-pressed') === 'true') return true;
    const label = String(btn.getAttribute('aria-label') || '').toLowerCase();
    if (label.includes('убрать') || label.includes('удалить из') || label.includes('unlike') || label.includes('remove from')) {
      return true;
    }
    const cls = String(btn.className || '').toLowerCase();
    if (cls.includes('liked') || cls.includes('active') || cls.includes('filled')) return true;
    const svg = btn.querySelector('svg[data-test-id*="LIKED" i], svg[class*="liked" i], use[href*="liked" i]');
    return !!svg;
  }

  function syncLikeStateFromDom() {
    const btn = findLikeButton();
    const liked = isButtonLiked(btn);
    if (liked !== lastMeta.liked) {
      lastMeta.liked = liked;
      pushState();
    }
  }

  // Native -> Web control dispatcher
  window.__ymNativeCommand = function (cmd, arg) {
    try {
      if (cmd === 'play') {
        const h = handlers.get('play');
        if (h) h({ action: 'play' });
        else {
          const a = document.querySelector('audio');
          if (a) a.play().catch(function () {});
        }
      } else if (cmd === 'pause') {
        const h = handlers.get('pause');
        if (h) h({ action: 'pause' });
        else {
          document.querySelectorAll('audio').forEach(function (a) { try { a.pause(); } catch (_) {} });
        }
      } else if (cmd === 'next') {
        const h = handlers.get('nexttrack');
        if (h) h({ action: 'nexttrack' });
      } else if (cmd === 'prev') {
        const h = handlers.get('previoustrack');
        if (h) h({ action: 'previoustrack' });
      } else if (cmd === 'seek') {
        const sec = Number(arg) / 1000;
        const h = handlers.get('seekto');
        if (h && Number.isFinite(sec)) {
          h({ action: 'seekto', seekTime: sec });
        } else {
          const a = document.querySelector('audio');
          if (a && Number.isFinite(sec)) a.currentTime = sec;
        }
      } else if (cmd === 'like') {
        const btn = findLikeButton();
        if (btn) {
          btn.click();
          setTimeout(syncLikeStateFromDom, 180);
          setTimeout(syncLikeStateFromDom, 600);
        }
      } else if (cmd === 'dislike') {
        const btn = findDislikeButton();
        if (btn) btn.click();
      }
    } catch (_) {}
  };

  // Periodic position + Like state sync (lightweight, runs only when DOM ready)
  function startObservers() {
    // Hide "Download mobile app" promo banners
    const style = document.createElement('style');
    style.textContent = [
      '[class*="DownloadAppBanner"], [class*="MobileAppBanner"], [data-test-id="MOBILE_APP_BANNER"], [class*="SmartBanner"] { display: none !important; }'
    ].join('\n');
    (document.head || document.documentElement).appendChild(style);

    let likeSyncTimer = null;
    const mo = new MutationObserver(function () {
      if (likeSyncTimer !== null) return;
      likeSyncTimer = setTimeout(function () {
        likeSyncTimer = null;
        syncLikeStateFromDom();
      }, 250);
    });
    mo.observe(document.documentElement, { subtree: true, childList: true, attributes: true, attributeFilter: ['aria-pressed', 'aria-label', 'class'] });

    setInterval(function () {
      syncLikeStateFromDom();
      const audios = document.querySelectorAll('audio');
      for (const a of audios) {
        if (!a.paused && Number.isFinite(a.currentTime)) {
          lastMeta.playing = true;
          lastMeta.positionMs = Math.round(a.currentTime * 1000);
          if (Number.isFinite(a.duration) && a.duration > 0) {
            lastMeta.durationMs = Math.round(a.duration * 1000);
          }
          pushState();
          break;
        }
      }
    }, 2500);
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', startObservers, { once: true });
  } else {
    startObservers();
  }
})();
