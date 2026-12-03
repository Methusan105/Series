const { contextBridge, ipcRenderer } = require('electron');

// The page is the site's own, so this only adds what a browser cannot do:
// keep an episode on disk, and hand a file the bundled Chromium cannot decode
// to a player that can.
const parsed = () => {
  const match = /^\/(?:Series\/)?(.+?)\/S(\d{1,2})\/(\d{1,3})\.html$/.exec(window.location.pathname);
  if (!match) return null;
  return {
    show: decodeURIComponent(match[1].replace(/\+/g, ' ')),
    season: Number(match[2]),
    episode: Number(match[3])
  };
};

function sourceOf() {
  const el = document.querySelector('video#my-video source');
  return el ? el.src : null;
}

function subtitleOf() {
  const el = document.querySelector('video#my-video track');
  return el && el.src ? el.src : null;
}

function addButtons() {
  const footer = document.querySelector('.player-footer');
  const location_ = parsed();
  if (!footer || !location_ || document.getElementById('desktop-download')) return;

  const state = { busy: false };

  const download = document.createElement('button');
  download.id = 'desktop-download';
  download.type = 'button';
  download.className = 'preload-btn';
  download.textContent = 'Save to Disk';
  download.style.marginLeft = '8px';

  const explain = document.createElement('p');
  explain.className = 'hint';
  explain.hidden = true;

  download.addEventListener('click', async () => {
    if (state.busy) return;
    const url = sourceOf();
    if (!url) {
      explain.hidden = false;
      explain.textContent = 'No video source on this page.';
      return;
    }
    state.busy = true;
    download.disabled = true;
    download.textContent = 'Saving…';
    try {
      const file = await ipcRenderer.invoke('download', {
        ...location_,
        url,
        subtitle: subtitleOf()
      });
      download.textContent = 'Saved';
      explain.hidden = false;
      explain.textContent = file;
    } catch (error) {
      download.disabled = false;
      download.textContent = 'Save to Disk';
      explain.hidden = false;
      explain.textContent = error.message;
    } finally {
      state.busy = false;
    }
  });

  const watchOutside = document.createElement('button');
  watchOutside.type = 'button';
  watchOutside.className = 'clear-btn';
  watchOutside.textContent = 'Open in mpv';
  watchOutside.style.marginLeft = '8px';
  watchOutside.addEventListener('click', async () => {
    try {
      await ipcRenderer.invoke('mpv', location_);
    } catch (error) {
      explain.hidden = false;
      explain.textContent = error.message;
    }
  });

  const playLocal = document.createElement('button');
  playLocal.type = 'button';
  playLocal.className = 'preload-btn';
  playLocal.textContent = 'Play downloaded';
  playLocal.style.marginLeft = '8px';
  playLocal.addEventListener('click', async () => {
    try {
      const local = await ipcRenderer.invoke('playable', location_);
      if (!local) {
        explain.hidden = false;
        explain.textContent = 'Not downloaded yet — Save to Disk first.';
        return;
      }
      const video = document.getElementById('my-video');
      video.src = local.video;
      for (const stale of [...video.querySelectorAll('track')]) stale.remove();
      if (local.subtitle) {
        const track = document.createElement('track');
        track.kind = 'subtitles';
        track.src = local.subtitle;
        track.srclang = 'en';
        track.label = 'English';
        track.default = true;
        video.appendChild(track);
      }
      video.load();
      const playing = video.play();
      if (playing && playing.catch) playing.catch(() => {});
      explain.hidden = false;
      explain.textContent = 'Playing the copy on this machine.';
    } catch (error) {
      explain.hidden = false;
      explain.textContent = error.message;
    }
  });

  footer.appendChild(download);
  footer.appendChild(playLocal);
  footer.appendChild(watchOutside);
  footer.parentNode.insertBefore(explain, footer.nextSibling);

  ipcRenderer.on('download-progress', (_event, payload) => {
    if (payload.show !== location_.show || payload.season !== location_.season || payload.episode !== location_.episode) return;
    download.textContent = `Saving ${Math.round(payload.fraction * 100)}%`;
  });
}

// The site rebuilds its footer on navigation between episodes only by reloading
// the page, so a single DOMContentLoaded hook covers each episode page.
window.addEventListener('DOMContentLoaded', () => {
  if (document.querySelector('video#my-video')) addButtons();
});

contextBridge.exposeInMainWorld('series', {
  downloads: () => ipcRenderer.invoke('downloads'),
  downloaded: (episode) => ipcRenderer.invoke('downloaded', episode),
  playable: (filePath) => ipcRenderer.invoke('playable-path', filePath),
  open: (target) => ipcRenderer.invoke('open', target),
  platform: process.platform
});
