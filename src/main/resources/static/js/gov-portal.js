/**
 * ChitChat Portal Script
 * Multi-theme controller (Dark, Light, Cyberpunk), Mobile Drawer, and UX interactions.
 * Adapted directly from ChitChat (https://github.com/raj-krr/ChitChat.git)
 */

(function () {
  'use strict';

  var THEME_KEY = 'chitchat_theme';
  var THEMES = ['dark', 'light', 'cyberpunk'];
  var THEME_META = {
    dark: { icon: '🌙', label: 'Dark' },
    light: { icon: '☀️', label: 'Light' },
    cyberpunk: { icon: '⚡', label: 'Cyber' }
  };

  /**
   * Get current active theme
   */
  function getCurrentTheme() {
    try {
      var saved = localStorage.getItem(THEME_KEY);
      if (THEMES.indexOf(saved) !== -1) {
        return saved;
      }
    } catch (e) {}
    return 'dark';
  }

  /**
   * Apply theme to DOM and persist
   */
  function applyTheme(theme) {
    if (THEMES.indexOf(theme) === -1) {
      theme = 'dark';
    }

    var root = document.documentElement;
    var body = document.body;

    // Remove old classes
    root.classList.remove('dark', 'light', 'cyberpunk');
    if (body) {
      body.classList.remove('dark-theme', 'light-theme', 'cyberpunk-theme');
    }

    // Set attributes
    root.setAttribute('data-theme', theme);
    if (body) {
      body.setAttribute('data-theme', theme);
    }

    // Add theme class
    root.classList.add(theme);
    if (body) {
      body.classList.add(theme + '-theme');
    }

    // Update toggle button icon and label
    var iconEl = document.getElementById('chitchatThemeIcon');
    var labelEl = document.getElementById('chitchatThemeLabel');
    if (iconEl && THEME_META[theme]) {
      iconEl.textContent = THEME_META[theme].icon;
    }
    if (labelEl && THEME_META[theme]) {
      labelEl.textContent = THEME_META[theme].label;
    }

    // Persist
    try {
      localStorage.setItem(THEME_KEY, theme);
    } catch (e) {}
  }

  /**
   * Cycle to next theme
   */
  function cycleTheme() {
    var cur = getCurrentTheme();
    var idx = THEMES.indexOf(cur);
    var next = THEMES[(idx + 1) % THEMES.length];
    applyTheme(next);
  }

  // Expose global function so footer or other components can set theme directly
  window.setChitChatTheme = function (theme) {
    applyTheme(theme);
  };

  document.addEventListener('DOMContentLoaded', function () {
    // 1. Initialize theme
    applyTheme(getCurrentTheme());

    // 2. Wire theme toggle button in floating navbar
    var themeToggleBtn = document.getElementById('chitchatThemeToggle');
    if (themeToggleBtn) {
      themeToggleBtn.addEventListener('click', function (e) {
        e.preventDefault();
        cycleTheme();
      });
    }

    // 3. Mobile Sidebar Drawer logic
    var toggle = document.getElementById('govSidebarToggle');
    var sidebar = document.getElementById('govSidebar');
    var backdrop = document.getElementById('govSidebarBackdrop');

    function isSidebarOpen() {
      return sidebar && sidebar.classList.contains('is-open');
    }

    function openSidebar() {
      if (sidebar) sidebar.classList.add('is-open');
      if (backdrop) backdrop.classList.add('is-open');
      if (toggle) toggle.setAttribute('aria-expanded', 'true');
      document.body.style.overflow = 'hidden';
      var first = sidebar && sidebar.querySelector('.gov-nav a');
      if (first) {
        try { first.focus({ preventScroll: true }); } catch (e) { first.focus(); }
      }
    }

    function closeSidebar() {
      if (sidebar) sidebar.classList.remove('is-open');
      if (backdrop) backdrop.classList.remove('is-open');
      if (toggle) toggle.setAttribute('aria-expanded', 'false');
      document.body.style.overflow = '';
      if (toggle && document.activeElement && sidebar && sidebar.contains(document.activeElement)) {
        toggle.focus();
      }
    }

    if (toggle) {
      toggle.addEventListener('click', function (e) {
        e.preventDefault();
        isSidebarOpen() ? closeSidebar() : openSidebar();
      });
    }

    if (backdrop) {
      backdrop.addEventListener('click', closeSidebar);
    }

    document.addEventListener('keydown', function (e) {
      if (e.key === 'Escape' && isSidebarOpen()) {
        e.preventDefault();
        closeSidebar();
      }
    });

    // Close drawer on nav item click on mobile
    if (sidebar) {
      sidebar.addEventListener('click', function (e) {
        var a = e.target.closest('a');
        if (a && window.innerWidth < 992 && isSidebarOpen()) {
          closeSidebar();
        }
      });
    }

    // 4. Form double-submit prevention with animated spinner
    document.querySelectorAll('form[data-gov-prevent-double]').forEach(function (f) {
      f.addEventListener('submit', function () {
        var btn = f.querySelector('button[type=submit]');
        if (btn && !btn.disabled) {
          btn.disabled = true;
          var orig = btn.innerHTML;
          btn.dataset.orig = orig;
          btn.innerHTML = '<span class="spinner-border spinner-border-sm me-2" role="status" aria-hidden="true"></span> Processing…';
          btn.setAttribute('aria-busy', 'true');
          setTimeout(function () {
            btn.disabled = false;
            btn.innerHTML = orig;
            btn.removeAttribute('aria-busy');
          }, 8000);
        }
      });
    });
    // 5. Highlight active top navbar link from current path
    var path = window.location.pathname || '/live';
    document.querySelectorAll('.gov-header-nav-link[data-nav-path]').forEach(function (link) {
      var target = link.getAttribute('data-nav-path');
      if (target === '/live' && (path === '/' || path.indexOf('/live') === 0)) {
        link.classList.add('is-active');
      } else if (target !== '/live' && path.indexOf(target) === 0) {
        link.classList.add('is-active');
      }
    });

    // 6. Lightweight live DB status pill sync in navbar
    var navDbText = document.getElementById('navbarLiveDbText');
    var navDbDot = document.getElementById('navbarLiveDbDot');
    if (navDbText) {
      fetch('/api/realtime/status')
        .then(function (r) { return r.ok ? r.json() : null; })
        .then(function (data) {
          if (!data) return;
          navDbText.textContent = data.engineDisplay || 'Live DB';
          if (navDbDot) {
            navDbDot.style.backgroundColor = data.healthy === false ? '#ef4444' : '#22c55e';
            navDbDot.style.boxShadow = data.healthy === false ? '0 0 8px #ef4444' : '0 0 8px #22c55e';
          }
        })
        .catch(function () {});
    }
  });
})();
