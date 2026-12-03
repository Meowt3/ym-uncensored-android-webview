/* Minimal Chrome MV3 API shim for Android WebView -> YmNativeBridge.
 * Allows unmodified Yandex-Music-UnCensored v0.4.7 scripts to run verbatim.
 */
(function () {
  'use strict';
  if (window.__ymChromeShimInstalled) return;
  Object.defineProperty(window, '__ymChromeShimInstalled', { value: true });

  const pending = new Map();
  const storageListeners = new Set();
  const messageListeners = new Set();
  let seq = 0;

  if (!window.__ymNativeResolveHandlers) {
    window.__ymNativeResolveHandlers = new Set();
  }
  const prevNativeResolve = typeof window.__ymNativeResolve === 'function' ? window.__ymNativeResolve : null;

  window.__ymNativeResolve = function (reqId, jsonStr) {
    const entry = pending.get(reqId);
    if (entry) {
      pending.delete(reqId);
      try {
        entry.resolve(JSON.parse(jsonStr));
      } catch (e) {
        entry.resolve({ ok: false, error: 'Invalid bridge response' });
      }
      return;
    }
    if (window.__ymNativeResolveHandlers) {
      for (const fn of window.__ymNativeResolveHandlers) {
        try {
          if (fn(reqId, jsonStr) === true) return;
        } catch (_) {}
      }
    }
    if (prevNativeResolve) {
      try { prevNativeResolve(reqId, jsonStr); } catch (_) {}
    }
  };

  window.__ymNativeStorageChanged = function (changesJson) {
    try {
      const changes = JSON.parse(changesJson);
      for (const fn of storageListeners) {
        try { fn(changes, 'local'); } catch (_) {}
      }
    } catch (_) {}
  };

  window.__ymNativeDispatchMessage = function (msgJson) {
    try {
      const msg = JSON.parse(msgJson);
      const sender = { id: 'ym-uncensored-android', url: 'chrome-extension://ym-uncensored-android/popup.html' };
      for (const fn of messageListeners) {
        try { fn(msg, sender, function () {}); } catch (_) {}
      }
    } catch (_) {}
  };

  function callNative(method, payload) {
    return new Promise(function (resolve) {
      if (!window.YmNativeBridge || typeof window.YmNativeBridge[method] !== 'function') {
        resolve({ ok: false, error: 'Native bridge unavailable' });
        return;
      }
      const id = 'r' + (++seq);
      pending.set(id, { resolve: resolve });
      try {
        window.YmNativeBridge[method](id, JSON.stringify(payload || {}));
      } catch (e) {
        pending.delete(id);
        resolve({ ok: false, error: String(e && e.message ? e.message : e) });
      }
    });
  }

  const chromeObj = {
    runtime: {
      id: 'ym-uncensored-android',
      getURL: function (path) {
        return 'chrome-extension://ym-uncensored-android/' + String(path || '').replace(/^\/+/, '');
      },
      sendMessage: function (msg) {
        return callNative('sendMessage', msg);
      },
      onMessage: {
        addListener: function (fn) {
          if (typeof fn === 'function') messageListeners.add(fn);
        },
        removeListener: function (fn) {
          messageListeners.delete(fn);
        }
      }
    },
    storage: {
      local: {
        get: function (keys) {
          const isDefaultsObj = !!(keys && typeof keys === 'object' && !Array.isArray(keys));
          const list = Array.isArray(keys) ? keys : (typeof keys === 'string' ? [keys] : Object.keys(keys || {}));
          return callNative('storageGet', { keys: list }).then(function (res) {
            if (isDefaultsObj && res && typeof res === 'object') {
              return Object.assign({}, keys, res);
            }
            return res;
          });
        },
        set: function (items) {
          return callNative('storageSet', items || {});
        }
      },
      onChanged: {
        addListener: function (fn) {
          if (typeof fn === 'function') storageListeners.add(fn);
        },
        removeListener: function (fn) {
          storageListeners.delete(fn);
        }
      }
    }
  };

  try {
    Object.defineProperty(window, 'chrome', { value: chromeObj, configurable: true, writable: true });
  } catch (_) {
    window.chrome = chromeObj;
  }
})();
