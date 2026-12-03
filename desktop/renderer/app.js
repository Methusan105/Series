// The desktop app mirrors the site's behaviour against the same gist: the same
// absolute page URLs key the progress entries, so an episode started in the
// browser resumes here and the other way round.

const view = document.getElementById('view');
const where = document.getElementById('where');

let library = [];
let screen = { name: 'library' };
let settings = { username: '', gistId: '', token: '' };
const progress = new Map();

function api() {
  return window.series;
}

function siteUrl(page) {
  return 'https://methusan105.github.io/Series/' + page.split('/').map(encodeURIComponent).join('/');
}

function clock(seconds) {
  const total = Math.max(0, Math.round(seconds || 0));
  const h = Math.floor(total / 3600);
  const m = Math.floor((total % 3600) / 60);
  const s = total % 60;
  const pad = (n) => String(n).padStart(2, '0');
  return h ? `${h}:${pad(m)}:${pad(s)}` : `${m}:${pad(s)}`;
}

function el(tag, options = {}, children = []) {
  const node = document.createElement(tag);
  Object.entries(options).forEach(([key, value]) => {
    if (key === 'class') node.className = value;
    else if (key === 'text') node.textContent = value;
    else if (key.startsWith('on')) node.addEventListener(key.slice(2).toLowerCase(), value);
    else node.setAttribute(key, value);
  });
  children.forEach((child) => node.appendChild(child));
  return node;
}

async function boot() {
  settings = await api().settings();
  try {
    const data = await api().library();
    library = data.shows || [];
  } catch (error) {
    renderLibraryError(error.message);
    return;
  }
  await pullProgress();
  render();
}

function entryFor(page) {
  return progress.get(siteUrl(page)) || null;
}

async function pullProgress() {
  if (!settings.gistId || !settings.token) return;
  const result = await api().syncPull().catch((error) => `pull failed: ${error.message}`);
  const store = await api().settings();
  window.lastSync = result;
  // The store itself lives in the main process; read it back through a push-free
  // path by asking once more for what pull wrote.
  const entries = await api().progressEntries();
  progress.clear();
  entries.forEach((entry) => progress.set(entry.url, entry));
  return store;
}

async function pushProgress() {
  if (!settings.gistId || !settings.token) return 'no gist configured';
  return api().syncPush().catch((error) => `push failed: ${error.message}`);
}

function remember(page, seconds, duration) {
  progress.set(siteUrl(page), { progress: seconds, duration, updatedAt: Date.now() });
}

function renderLibraryError(message) {
  where.textContent = 'Series';
  view.replaceChildren(
    el('p', { text: "Couldn't read the library" }),
    el('p', { class: 'small', text: message }),
    el('button', { text: 'Retry', onclick: boot })
  );
}

function render() {
  if (screen.name === 'library') renderLibrary();
  if (screen.name === 'seasons') renderSeasons();
  if (screen.name === 'episodes') renderEpisodes();
  if (screen.name === 'watch') renderWatch();
  if (screen.name === 'continue') renderContinue();
  if (screen.name === 'downloads') renderDownloads();
  if (screen.name === 'account') renderAccount();
}

function renderLibrary() {
  where.textContent = 'Series';
  const grid = el('div', { class: 'grid' });
  library.forEach((show) => {
    grid.appendChild(
      el('div', { class: 'card', onclick: () => { screen = { name: 'seasons', show }; render(); } }, [
        el('img', { src: show.poster || '', alt: show.title }),
        el('span', { text: show.title })
      ])
    );
  });
  view.replaceChildren(grid);
}

function renderSeasons() {
  const show = screen.show;
  where.textContent = show.title;
  const list = el('div');
  show.seasons.forEach((season) => {
    list.appendChild(
      el('div', { class: 'row', onclick: () => { screen = { name: 'episodes', show, season }; render(); } }, [
        el('div', { class: 'grow', text: `Season ${season.season}` }),
        el('span', { class: 'small', text: `${season.episodes.length} episodes` })
      ])
    );
  });
  view.replaceChildren(list);
}

function renderEpisodes() {
  const { show, season } = screen;
  where.textContent = `${show.title} · S${String(season.season).padStart(2, '0')}`;
  const list = el('div');

  season.episodes.forEach((episode) => {
    const entry = entryFor(episode.page);
    const bar = el('i');
    const holder = el('div', { class: 'bar' }, [bar]);
    const status = el('div', { class: 'small', text: entry ? `saved at ${clock(entry.progress)}` : 'stream' });
    const actions = el('div', { style: 'display:flex;gap:8px' });

    const download = el('button', {
      text: 'Download',
      onclick: async (event) => {
        event.stopPropagation();
        download.disabled = true;
        download.textContent = 'Starting…';
        try {
          await api().download({
            show: show.title,
            season: season.season,
            episode: episode.episode,
            sources: episode.sources,
            subtitle: episode.subtitle
          });
          download.textContent = 'Downloaded';
          bar.style.width = '100%';
        } catch (error) {
          download.disabled = false;
          download.textContent = 'Download';
          status.textContent = error.message;
        }
      }
    });
    actions.appendChild(download);

    list.appendChild(
      el('div', { class: 'row', onclick: () => { watch(show, season, episode); } }, [
        el('div', { class: 'small', style: 'width:52px', text: `E${episode.episode}` }),
        el('div', { class: 'grow' }, [status, holder]),
        actions
      ])
    );
  });

  view.replaceChildren(list);
}

async function renderWatch() {
  const { show, season, episode } = screen;
  where.textContent = `${show.title} · S${String(season.season).padStart(2, '0')}E${String(episode.episode).padStart(2, '0')}`;

  const local = await api().playable({
    show: show.title,
    season: season.season,
    episode: episode.episode
  });
  const source = local ? local.video : (episode.sources || [])[0];
  const subtitle = local ? local.subtitle : episode.subtitle;

  const video = el('video', { controls: '', autoplay: '', playsinline: '' });
  video.src = source || '';
  if (subtitle) {
    const track = el('track', { kind: 'subtitles', srclang: 'en', label: 'English', default: '' });
    track.src = subtitle;
    video.appendChild(track);
  }

  const badge = el('div', { class: 'badge', hidden: '' });
  const entry = entryFor(episode.page);
  if (entry && entry.progress > 0) video.currentTime = entry.progress;

  video.addEventListener('loadedmetadata', () => {
    if (entry && entry.progress > 0 && entry.progress < (video.duration || 0) - 10) {
      video.currentTime = entry.progress;
    }
    const played = video.play();
    if (played && played.catch) played.catch(() => {});
  });
  video.addEventListener('error', () => {
    notice.textContent =
      'This episode would not play. If it is HEVC, the system player can decode it — use Open in mpv.';
  });

  const timer = setInterval(() => {
    if (!video.paused) remember(episode.page, video.currentTime, video.duration || 0);
  }, 10000);

  const index = season.episodes.indexOf(episode);
  const controls = el('div', { class: 'controls' }, [
    el('button', {
      text: 'Prev',
      ...(index <= 0 ? { disabled: '' } : {}),
      onclick: () => watch(show, season, season.episodes[index - 1])
    }),
    el('button', {
      text: 'Next',
      ...(index >= season.episodes.length - 1 ? { disabled: '' } : {}),
      onclick: () => watch(show, season, season.episodes[index + 1])
    }),
    el('button', {
      text: 'Refresh',
      onclick: () => {
        const at = video.currentTime;
        video.load();
        video.currentTime = at;
        const played = video.play();
        if (played && played.catch) played.catch(() => {});
      }
    }),
    el('button', {
      text: 'Progress',
      onclick: () => {
        badge.hidden = !badge.hidden;
      }
    }),
    el('button', {
      text: 'Open in mpv',
      onclick: () => api().mpv({
        show: show.title,
        season: season.season,
        episode: episode.episode,
        subtitle
      }).catch((error) => { notice.textContent = error.message; })
    }),
    el('button', {
      text: 'Back',
      onclick: () => {
        clearInterval(timer);
        remember(episode.page, video.currentTime, video.duration || 0);
        pushProgress();
        screen = { name: 'episodes', show, season };
        render();
      }
    })
  ]);

  const notice = el('p', { class: 'notice' });
  const player = el('div', { class: 'player' }, [video, badge]);
  view.replaceChildren(player, controls, notice);

  const tick = setInterval(() => {
    if (badge.hidden) return;
    const total = video.duration || 0;
    badge.textContent = total
      ? `${clock(video.currentTime)} of ${clock(total)} · ${Math.round((video.currentTime / total) * 100)}%`
      : clock(video.currentTime);
  }, 500);
  window.addEventListener('beforeunload', () => clearInterval(tick), { once: true });
}

function watch(show, season, episode) {
  screen = { name: 'watch', show, season, episode };
  render();
}

function renderContinue() {
  where.textContent = 'Continue watching';
  const rows = [...progress.entries()]
    .filter(([, entry]) => entry.progress > 0)
    .sort((a, b) => (b[1].updatedAt || 0) - (a[1].updatedAt || 0));

  if (!rows.length) {
    view.replaceChildren(el('p', { class: 'small', text: 'No saved progress yet.' }));
    return;
  }

  const list = el('div');
  rows.forEach(([url, entry]) => {
    const located = locateByUrl(url);
    list.appendChild(
      el('div', { class: 'row' }, [
        el('div', { class: 'grow' }, [
          el('div', { text: located ? `${located.show.title} S${located.season.season}E${located.episode.episode}` : url }),
          el('div', { class: 'small', text: `at ${clock(entry.progress)}` })
        ]),
        el('button', {
          text: 'Resume',
          ...(located ? {} : { disabled: '' }),
          onclick: () => located && watch(located.show, located.season, located.episode)
        })
      ])
    );
  });
  view.replaceChildren(list);
}

function locateByUrl(url) {
  for (const show of library) {
    for (const season of show.seasons) {
      for (const episode of season.episodes) {
        if (siteUrl(episode.page) === url) return { show, season, episode };
      }
    }
  }
  return null;
}

async function renderDownloads() {
  where.textContent = 'Downloaded';
  const files = await api().downloaded();
  if (!files.length) {
    view.replaceChildren(el('p', { class: 'small', text: 'Nothing downloaded yet.' }));
    return;
  }
  const list = el('div');
  files.forEach((file) => {
    list.appendChild(
      el('div', { class: 'row' }, [
        el('div', { class: 'grow' }, [
          el('div', { text: file.title }),
          el('div', { class: 'small', text: `${Math.round(file.size / (1024 * 1024))} MB` })
        ]),
        el('button', { text: 'Show in folder', onclick: () => api().openExternal(`file://${file.path}`) })
      ])
    );
  });
  view.replaceChildren(list);
}

function renderAccount() {
  where.textContent = 'Gist login';
  const username = el('input', { value: settings.username || '', placeholder: 'GitHub username' });
  const gistId = el('input', { value: settings.gistId || '', placeholder: 'Gist id' });
  const token = el('input', { value: settings.token || '', placeholder: 'Token', type: 'password' });
  const status = el('p', { class: 'small', text: window.lastSync || '' });

  const save = el('button', {
    class: 'primary',
    text: 'Save',
    onclick: async () => {
      settings = { username: username.value.trim(), gistId: gistId.value.trim(), token: token.value.trim() };
      await api().saveSettings(settings);
      const pulled = await api().syncPull().catch((error) => error.message);
      status.textContent = String(pulled);
      await pullProgress();
    }
  });

  view.replaceChildren(
    el('div', {}, [
      el('p', { class: 'small', text: 'The same gist the website uses: saved here once, read at every start.' }),
      el('label', { text: 'GitHub username' }), username,
      el('label', { text: 'Gist id' }), gistId,
      el('label', { text: 'Token' }), token,
      el('div', { style: 'margin-top:14px;display:flex;gap:8px' }, [save]),
      status
    ])
  );
}

document.getElementById('navContinue').addEventListener('click', () => { screen = { name: 'continue' }; render(); });
document.getElementById('navDownloads').addEventListener('click', () => { screen = { name: 'downloads' }; render(); });
document.getElementById('navAccount').addEventListener('click', () => { screen = { name: 'account' }; render(); });

boot();
