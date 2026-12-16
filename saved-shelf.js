// ============================================================
// What is saved, in one place you can reach from anywhere.
//
// Adds a "Saved" button to the player footer of an episode page and to the
// progress panel on the catalogue, and opens a panel listing every position
// the account's gist (or this browser, when signed out) is holding: the title,
// how far in, when it moved, a link back to it and a way to forget it.
//
// Filtered to this site's own prefix, because the series and the films share
// one gist and one localStorage key under the same origin.
// ============================================================
(function () {
  'use strict';

  if (!window.SeriesAuth) return;

  var prefix = window.location.pathname.indexOf('/Movies/') === 0 ? '/Movies/' : '/Series/';
  var overlay = null;

  var STYLE = [
    '.shelf-btn{padding:9px 14px;background:transparent;color:var(--text);border:1px solid var(--glass-border);',
    'border-radius:8px;cursor:pointer;font-size:13px;font-weight:600;transition:all 0.2s}',
    '.shelf-btn:hover{color:#fff;border-color:#fff;background:rgba(255,255,255,0.07)}',
    '.shelf-toggle{margin:12px 0 0;padding:9px 16px;background:transparent;color:var(--text);',
    'border:1px solid var(--glass-border);border-radius:8px;cursor:pointer;font-size:13px;font-weight:600}',
    '.shelf-overlay{position:fixed;inset:0;z-index:120;display:flex;align-items:center;justify-content:center;',
    'padding:16px;background:rgba(0,0,0,0.72);backdrop-filter:blur(6px);-webkit-backdrop-filter:blur(6px)}',
    '.shelf-card{width:min(680px,100%);max-height:min(80vh,720px);overflow:auto;padding:20px 20px 14px;',
    'border-radius:14px;background:rgba(16,16,18,0.96);border:1px solid var(--glass-border);color:var(--text)}',
    '.shelf-head{display:flex;align-items:baseline;gap:10px;flex-wrap:wrap;margin-bottom:4px}',
    '.shelf-head h2{margin:0;font-size:17px;font-weight:700}',
    '.shelf-where{margin:0 0 14px;font-size:12px;opacity:.75}',
    '.shelf-where a{color:var(--text);text-decoration:underline}',
    '.shelf-list{list-style:none;margin:0;padding:0;display:flex;flex-direction:column;gap:8px}',
    '.shelf-row{display:flex;align-items:center;gap:10px;padding:10px 12px;border-radius:10px;',
    'border:1px solid var(--glass-border);background:rgba(255,255,255,0.03)}',
    '.shelf-title{flex:1 1 auto;min-width:0}',
    '.shelf-title a{color:var(--text);text-decoration:none;font-weight:600;font-size:14px;display:block;',
    'white-space:nowrap;overflow:hidden;text-overflow:ellipsis}',
    '.shelf-title a:hover{text-decoration:underline}',
    '.shelf-meta{font-size:12px;opacity:.7;font-family:var(--mono)}',
    '.shelf-forget{flex:0 0 auto;padding:6px 10px;background:transparent;color:var(--text);',
    'border:1px solid var(--glass-border);border-radius:8px;cursor:pointer;font-size:12px}',
    '.shelf-forget:hover{color:#fff;border-color:#fff}',
    '.shelf-empty{margin:8px 0 4px;opacity:.75;font-size:13px}',
    '.shelf-close{position:sticky;top:0;float:right;margin:-6px -6px 0 0;padding:6px 12px;background:transparent;',
    'color:var(--text);border:1px solid var(--glass-border);border-radius:999px;cursor:pointer;font-size:13px}',
    '.shelf-close:hover{color:#fff;border-color:#fff}'
  ].join('');

  function injectStyle() {
    if (document.getElementById('shelf-style')) return;
    var style = document.createElement('style');
    style.id = 'shelf-style';
    style.textContent = STYLE;
    document.head.appendChild(style);
  }

  function clock(seconds) {
    var total = Math.max(0, Math.round(seconds || 0));
    var h = Math.floor(total / 3600);
    var m = Math.floor((total % 3600) / 60);
    var s = total % 60;
    var pad = function (n) { return (n < 10 ? '0' : '') + n; };
    return h ? h + ':' + pad(m) + ':' + pad(s) : m + ':' + pad(s);
  }

  function ago(stamp) {
    if (!stamp) return '';
    var seconds = Math.max(0, (Date.now() - stamp) / 1000);
    if (seconds < 90) return 'just now';
    var minutes = seconds / 60;
    if (minutes < 60) return Math.round(minutes) + ' min ago';
    var hours = minutes / 60;
    if (hours < 24) return Math.round(hours) + (Math.round(hours) === 1 ? ' hour ago' : ' hours ago');
    var days = Math.round(hours / 24);
    if (days < 30) return days + (days === 1 ? ' day ago' : ' days ago');
    var months = Math.round(days / 30);
    return months + (months === 1 ? ' month ago' : ' months ago');
  }

  // "Supernatural · S03E08" for an episode, "Venom" for a film.
  function titleFor(url) {
    var path = new URL(url, window.location.href).pathname;
    var parts = path.split('/').filter(Boolean);
    if (parts[0] === 'Movies') {
      return parts[1] ? decodeURIComponent(parts[1]) : 'A film';
    }
    var season = parts[2] || '';
    var episode = (parts[3] || '').replace('.html', '');
    var show = parts[1] ? decodeURIComponent(parts[1]) : 'A series';
    if (season && episode) return show + ' \u00b7 ' + season + 'E' + (episode.length === 1 ? '0' + episode : episode);
    return show;
  }

  function inThisSite(url) {
    try {
      return new URL(url, window.location.href).pathname.indexOf(prefix) === 0;
    } catch (e) {
      return false;
    }
  }

  function signInLink() {
    var a = document.createElement('a');
    a.href = '#';
    a.textContent = 'Sign in to save it to your account';
    a.addEventListener('click', function (event) {
      event.preventDefault();
      close();
      if (typeof window.SeriesAuth.openSignIn === 'function') window.SeriesAuth.openSignIn();
    });
    return a;
  }

  function close() {
    if (!overlay) return;
    overlay.remove();
    overlay = null;
    document.removeEventListener('keydown', onKey);
  }

  function onKey(event) {
    if (event.key === 'Escape') close();
  }

  function open() {
    injectStyle();
    if (overlay) { close(); return; }

    overlay = document.createElement('div');
    overlay.className = 'shelf-overlay';
    overlay.setAttribute('role', 'dialog');
    overlay.setAttribute('aria-modal', 'true');
    overlay.addEventListener('click', function (event) {
      if (event.target === overlay) close();
    });

    var card = document.createElement('div');
    card.className = 'shelf-card';

    var closeBtn = document.createElement('button');
    closeBtn.type = 'button';
    closeBtn.className = 'shelf-close';
    closeBtn.textContent = 'Close';
    closeBtn.addEventListener('click', close);
    card.appendChild(closeBtn);

    var head = document.createElement('div');
    head.className = 'shelf-head';
    var title = document.createElement('h2');
    title.textContent = 'What\u2019s saved';
    head.appendChild(title);
    card.appendChild(head);

    var where = document.createElement('p');
    where.className = 'shelf-where';
    card.appendChild(where);

    var list = document.createElement('ul');
    list.className = 'shelf-list';
    card.appendChild(list);

    list.innerHTML = '';
    var loading = document.createElement('li');
    loading.className = 'shelf-empty';
    loading.textContent = 'Reading your places\u2026';
    list.appendChild(loading);

    overlay.appendChild(card);
    document.body.appendChild(overlay);
    document.addEventListener('keydown', onKey);

    var creds = window.SeriesAuth.get();

    window.SeriesAuth.fetchLibrary(creds, function (all) {
      var items = (all || []).filter(function (item) { return inThisSite(item.url); });

      where.textContent = '';
      if (window.SeriesAuth.progressSource && window.SeriesAuth.progressSource() === 'gist') {
        where.appendChild(document.createTextNode('From your account\u2019s gist'));
      } else if (creds) {
        where.appendChild(document.createTextNode('Signed in, but the gist could not be read \u2014 showing this browser'));
      } else {
        where.appendChild(document.createTextNode('Saved in this browser. '));
        where.appendChild(signInLink());
      }

      list.textContent = '';
      if (!items.length) {
        var empty = document.createElement('li');
        empty.className = 'shelf-empty';
        empty.textContent = 'Nothing is saved yet. Play something and it will appear here.';
        list.appendChild(empty);
        return;
      }

      items.forEach(function (item) {
        var row = document.createElement('li');
        row.className = 'shelf-row';

        var wrap = document.createElement('span');
        wrap.className = 'shelf-title';
        var link = document.createElement('a');
        link.href = item.url;
        link.textContent = titleFor(item.url);
        wrap.appendChild(link);

        var meta = document.createElement('span');
        meta.className = 'shelf-meta';
        var bits = [];
        if (item.progress) {
          bits.push(item.duration ? clock(item.progress) + ' of ' + clock(item.duration) : clock(item.progress) + ' in');
        }
        if (item.updatedAt) bits.push(ago(item.updatedAt));
        meta.textContent = bits.join(' \u00b7 ');
        wrap.appendChild(meta);
        row.appendChild(wrap);

        var forget = document.createElement('button');
        forget.type = 'button';
        forget.className = 'shelf-forget';
        forget.textContent = 'Forget';
        forget.addEventListener('click', function () {
          forget.disabled = true;
          forget.textContent = 'Forgetting\u2026';
          window.SeriesAuth.removeSeries(creds, item.url).then(function () {
            row.remove();
            if (!list.children.length) {
              var none = document.createElement('li');
              none.className = 'shelf-empty';
              none.textContent = 'Nothing is saved yet.';
              list.appendChild(none);
            }
            document.dispatchEvent(new CustomEvent('seriesprogresschange'));
          }).catch(function () {
            forget.disabled = false;
            forget.textContent = 'Try again';
          });
        });
        row.appendChild(forget);
        list.appendChild(row);
      });
    });
  }

  window.SavedShelf = { open: open, close: close };

  function addButton(mount, className, label) {
    if (!mount || document.getElementById('saved-shelf-btn')) return;
    var button = document.createElement('button');
    button.id = 'saved-shelf-btn';
    button.type = 'button';
    button.className = className;
    button.textContent = label;
    button.addEventListener('click', open);
    mount.appendChild(button);
  }

  function mount() {
    injectStyle();
    // Player pages: a button in the footer, beside Refresh Video.
    var footer = document.querySelector('.player-footer');
    if (footer) { addButton(footer, 'shelf-btn', 'See what\u2019s saved'); return; }
    // Catalogue: a button under the progress panel's own controls. The page's
    // older "Show what's saved" list only counted positions and could not open
    // them, so the shelf takes its place rather than sitting beside it.
    var panel = document.getElementById('progressPanel') || document.querySelector('.progress-panel');
    if (panel) {
      var legacy = document.getElementById('savedToggle');
      if (legacy) legacy.hidden = true;
      var legacyList = document.getElementById('savedList');
      if (legacyList) legacyList.hidden = true;
      addButton(panel, 'shelf-toggle', 'See everything saved');
    }
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', mount);
  else mount();
})();
