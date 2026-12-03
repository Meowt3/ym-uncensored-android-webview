/* Native-styled "UnCensored" settings entry integrated into Yandex Music's own navigation bar. */
(function () {
  'use strict';
  if (window.__ymSettingsEntryInstalled) return;
  Object.defineProperty(window, '__ymSettingsEntryInstalled', { value: true });

  const BTN_ATTR = 'data-ym-uncensored-settings';
  const STYLE_ID = 'ym-uncensored-settings-entry-css';

  function injectStyle() {
    if (document.getElementById(STYLE_ID)) return;
    const st = document.createElement('style');
    st.id = STYLE_ID;
    st.textContent = [
      '[' + BTN_ATTR + '="true"] {',
      '  display: inline-flex; align-items: center; gap: 10px;',
      '  background: transparent; border: 0; border-radius: var(--ym-radius-size-l, 12px);',
      '  color: var(--ym-controls-color-secondary-text-enabled, rgba(255,255,255,0.65));',
      '  font: inherit; font-size: 14px; font-weight: 500; line-height: 1.2;',
      '  padding: 8px 12px; cursor: pointer; width: 100%; text-align: left;',
      '  transition: background-color 0.15s ease, color 0.15s ease;',
      '  -webkit-tap-highlight-color: transparent;',
      '}',
      '[' + BTN_ATTR + '="true"]:hover, [' + BTN_ATTR + '="true"]:active {',
      '  background: var(--ym-background-color-secondary-enabled-hover, rgba(255,255,255,0.08));',
      '  color: var(--ym-controls-color-secondary-text-hovered, #ffffff);',
      '}',
      '[' + BTN_ATTR + '="true"].ym-uc-compact {',
      '  width: 36px; height: 36px; padding: 0; justify-content: center; border-radius: 50%;',
      '}',
      '[' + BTN_ATTR + '="true"].ym-uc-compact .ym-uc-label { display: none; }',
      '[' + BTN_ATTR + '="true"] svg { width: 20px; height: 20px; flex: none; opacity: 0.9; }'
    ].join('\n');
    (document.head || document.documentElement).appendChild(st);
  }

  function createButton(compact) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.setAttribute(BTN_ATTR, 'true');
    btn.setAttribute('aria-label', 'Настройки UnCensored');
    btn.title = 'Настройки UnCensored';
    if (compact) btn.className = 'ym-uc-compact';

    const svgNS = 'http://www.w3.org/2000/svg';
    const svg = document.createElementNS(svgNS, 'svg');
    svg.setAttribute('viewBox', '0 0 24 24');
    svg.setAttribute('fill', 'none');
    svg.setAttribute('stroke', 'currentColor');
    svg.setAttribute('stroke-width', '2');
    svg.setAttribute('stroke-linecap', 'round');
    svg.setAttribute('stroke-linejoin', 'round');
    svg.setAttribute('aria-hidden', 'true');
    for (const d of [
      'M4 21v-7', 'M4 10V3', 'M12 21v-9', 'M12 8V3', 'M20 21v-5', 'M20 12V3',
      'M1 14h6', 'M9 8h6', 'M17 16h6'
    ]) {
      const p = document.createElementNS(svgNS, 'path');
      p.setAttribute('d', d);
      svg.appendChild(p);
    }

    const label = document.createElement('span');
    label.className = 'ym-uc-label';
    label.textContent = 'UnCensored';

    btn.appendChild(svg);
    btn.appendChild(label);
    btn.addEventListener('click', function (e) {
      e.preventDefault();
      e.stopPropagation();
      try {
        if (window.YmNativeBridge && typeof window.YmNativeBridge.openSettings === 'function') {
          window.YmNativeBridge.openSettings();
        }
      } catch (_) {}
    });
    return btn;
  }

  function mountIntoNav() {
    if (document.querySelector('[' + BTN_ATTR + '="true"]')) return;
    injectStyle();

    const sidebarNav = document.querySelector(
      '[class*="NavbarDesktop_navigation__"], [class*="Navbar_navigation__"], [class*="NavbarDesktop_root__"] nav'
    );
    if (sidebarNav) {
      const rect = sidebarNav.getBoundingClientRect();
      const compact = rect.width > 0 && rect.width < 110;
      sidebarNav.appendChild(createButton(compact));
      return;
    }

    const headerActions = document.querySelector(
      '[class*="UserWidget_root__"], [class*="Header_actions__"], [class*="Navbar_user__"]'
    );
    if (headerActions && headerActions.parentElement) {
      headerActions.parentElement.insertBefore(createButton(true), headerActions);
    }
  }

  let timer = null;
  function scheduleMount() {
    if (timer !== null) return;
    timer = setTimeout(function () {
      timer = null;
      try { mountIntoNav(); } catch (_) {}
    }, 350);
  }

  if (document.documentElement) {
    const mo = new MutationObserver(scheduleMount);
    mo.observe(document.documentElement, { childList: true, subtree: true });
    scheduleMount();
  }
})();
