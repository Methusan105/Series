const { app, BrowserWindow, ipcMain, shell } = require('electron');
const http = require('http');
const fs = require('fs');
const os = require('os');
const path = require('path');
const https = require('https');
const { spawn } = require('child_process');
const { URL } = require('url');

const SITE = 'https://methusan105.github.io/Series/';

const userDir = () => app.getPath('userData');
const downloadsDir = () => path.join(userDir(), 'downloads');

let window = null;

function episodePath(show, season, episode) {
  return path.join(downloadsDir(), show, `S${String(season).padStart(2, '0')}`, `${String(episode).padStart(2, '0')}.mp4`);
}

function subtitlePath(show, season, episode) {
  return path.join(downloadsDir(), show, `S${String(season).padStart(2, '0')}`, `${String(episode).padStart(2, '0')}.vtt`);
}

function downloadFile(url, target, onProgress) {
  return new Promise((resolve, reject) => {
    const partial = `${target}.part`;
    fs.mkdirSync(path.dirname(target), { recursive: true });
    const already = fs.existsSync(partial) ? fs.statSync(partial).size : 0;

    const fetchInto = (address) => {
      const headers = { 'User-Agent': 'SeriesDesktop/0.1' };
      if (already > 0) headers.Range = `bytes=${already}-`;
      https.get(address, { headers }, (response) => {
        if (response.statusCode >= 300 && response.statusCode < 400 && response.headers.location) {
          response.resume();
          fetchInto(new URL(response.headers.location, address).href);
          return;
        }
        if (response.statusCode !== 200 && response.statusCode !== 206) {
          response.resume();
          reject(new Error(`HTTP ${response.statusCode}`));
          return;
        }
        const total = Number(response.headers['content-length'] || 0) + (response.statusCode === 206 ? already : 0);
        let copied = already;
        const out = fs.createWriteStream(partial, { flags: already > 0 ? 'a' : 'w' });
        response.on('data', (chunk) => {
          copied += chunk.length;
          if (total > 0) onProgress(copied / total);
        });
        response.pipe(out);
        out.on('finish', () => out.close(() => {
          const size = fs.existsSync(partial) ? fs.statSync(partial).size : 0;
          if (total > 0 && size !== total) {
            reject(new Error(`stopped at ${Math.round(size / 1048576)} of ${Math.round(total / 1048576)} MB`));
            return;
          }
          if (fs.existsSync(target)) fs.unlinkSync(target);
          fs.renameSync(partial, target);
          resolve(target);
        }));
        out.on('error', reject);
      }).on('error', reject);
    };

    fetchInto(url);
  });
}

function fetchText(url) {
  return new Promise((resolve, reject) => {
    https.get(url, { headers: { 'User-Agent': 'SeriesDesktop/0.1' } }, (response) => {
      if (response.statusCode >= 300 && response.statusCode < 400 && response.headers.location) {
        response.resume();
        resolve(fetchText(new URL(response.headers.location, url).href));
        return;
      }
      if (response.statusCode !== 200) {
        response.resume();
        reject(new Error(`HTTP ${response.statusCode}`));
        return;
      }
      let body = '';
      response.setEncoding('utf8');
      response.on('data', (chunk) => { body += chunk; });
      response.on('end', () => resolve(body));
    }).on('error', reject);
  });
}

ipcMain.handle('download', async (event, { show, season, episode, url, subtitle }) => {
  const sender = event.sender;
  const target = episodePath(show, season, episode);
  await downloadFile(url, target, (fraction) => {
    sender.send('download-progress', { show, season, episode, fraction });
  });
  if (subtitle) {
    await fetchText(subtitle)
      .then((text) => { if (text.trim()) fs.writeFileSync(subtitlePath(show, season, episode), text); })
      .catch((error) => console.warn('subtitle skipped:', error.message));
  }
  return target;
});

ipcMain.handle('playable-path', async (_event, filePath) => {
  const port = await startMediaServer();
  return `http://127.0.0.1:${port}/?path=${encodeURIComponent(filePath)}`;
});

ipcMain.handle('downloaded', async (_event, { show, season, episode }) => {
  const file = episodePath(show, season, episode);
  return fs.existsSync(file);
});

ipcMain.handle('downloads', async () => {
  const out = [];
  const walk = (dir) => {
    if (!fs.existsSync(dir)) return;
    for (const name of fs.readdirSync(dir)) {
      const full = path.join(dir, name);
      if (fs.statSync(full).isDirectory()) walk(full);
      else if (name.endsWith('.mp4')) out.push({ path: full, size: fs.statSync(full).size });
    }
  };
  walk(downloadsDir());
  return out;
});

ipcMain.handle('mpv', async (_event, { show, season, episode, url, subtitle }) => {
  const file = episodePath(show, season, episode);
  const track = subtitlePath(show, season, episode);
  // A stream can go straight to mpv, which is the only way to watch HEVC on a
  // Linux desktop without downloading first.
  const args = ['--fs', fs.existsSync(file) ? file : url || ''];
  if (!args[1]) throw new Error('this episode has no source');
  if (fs.existsSync(track)) args.push(`--sub-file=${track}`);
  else if (subtitle) args.push(`--sub-file=${subtitle}`);
  const child = spawn('mpv', args, { detached: true, stdio: 'ignore' });
  child.on('error', () => {});
  child.unref();
  return true;
});

// A downloaded episode cannot be played from file:// — that gives no range
// support, and seeking is the whole reason to keep it. So the app serves its own
// storage over loopback, which the page's player treats like any other URL.
let mediaServer = null;
let mediaPort = 0;

function startMediaServer() {
  if (mediaServer) return Promise.resolve(mediaPort);
  return new Promise((resolve) => {
    mediaServer = http.createServer((request, response) => {
      const parsedUrl = new URL(request.url, 'http://127.0.0.1');
      const file = path.resolve(parsedUrl.searchParams.get('path') || '');
      if (!file.startsWith(path.resolve(downloadsDir())) || !fs.existsSync(file)) {
        response.writeHead(404).end();
        return;
      }
      const stat = fs.statSync(file);
      const type = file.endsWith('.vtt') ? 'text/vtt' : 'video/mp4';
      const range = request.headers.range;
      if (range) {
        const [from, to] = range.replace('bytes=', '').split('-');
        const start = Number(from) || 0;
        const end = to ? Number(to) : stat.size - 1;
        response.writeHead(206, {
          'Content-Type': type,
          'Content-Range': `bytes ${start}-${end}/${stat.size}`,
          'Accept-Ranges': 'bytes',
          'Content-Length': end - start + 1
        });
        fs.createReadStream(file, { start, end }).pipe(response);
        return;
      }
      response.writeHead(200, { 'Content-Type': type, 'Content-Length': stat.size, 'Accept-Ranges': 'bytes' });
      fs.createReadStream(file).pipe(response);
    });
    mediaServer.listen(0, '127.0.0.1', () => {
      mediaPort = mediaServer.address().port;
      resolve(mediaPort);
    });
  });
}

ipcMain.handle('playable', async (_event, { show, season, episode }) => {
  const file = episodePath(show, season, episode);
  if (!fs.existsSync(file)) return null;
  const port = await startMediaServer();
  const track = subtitlePath(show, season, episode);
  return {
    video: `http://127.0.0.1:${port}/?path=${encodeURIComponent(file)}`,
    subtitle: fs.existsSync(track) ? `http://127.0.0.1:${port}/?path=${encodeURIComponent(track)}` : null
  };
});

ipcMain.handle('hybrid-play', async (_event, { url, subtitle, startMs }) => {
  playWithMpv(url, subtitle, startMs || 0);
});

ipcMain.handle('hybrid-stop', async () => {
  stopMpv();
});

ipcMain.handle('open', async (_event, target) => {
  await shell.openPath(target);
});

function reachable() {
  return new Promise((resolve) => {
    const request = https.get(SITE, { method: 'HEAD', headers: { 'User-Agent': 'SeriesDesktop/0.1' } }, (response) => {
      response.resume();
      resolve(response.statusCode < 500);
    });
    request.on('error', () => resolve(false));
    request.setTimeout(6000, () => { request.destroy(); resolve(false); });
  });
}

// Two windows, because the picture and the controls cannot share one: mpv draws
// into a native child window that sits above Chromium's surface, which would bury
// the video.js controls. So the picture gets a window underneath, and the page —
// transparent where the video is — sits on top of it carrying the controls.
let videoWindow = null;
let mpv = null;

function videoBounds() {
  if (!window || !videoWindow) return null;
  const b = window.getBounds();
  return { x: b.x, y: b.y, width: b.width, height: b.height };
}

function placeVideoWindow() {
  if (!window || !videoWindow) return;
  const b = window.getBounds();
  videoWindow.setBounds(b);
}

function stopMpv() {
  if (mpv) {
    mpv.kill();
    mpv = null;
  }
}

function playWithMpv(url, subtitle, startMs) {
  if (!videoWindow) return;
  stopMpv();
  const handle = videoWindow.getNativeWindowHandle();
  // Linux hands back the X11 window id, Windows an HWND — mpv takes either.
  const wid = process.platform === 'win32'
    ? handle.readBigUInt64LE(0).toString()
    : handle.readUInt32LE(0).toString();
  const b = videoWindow.getBounds();
  const args = [
    `--wid=${wid}`,
    '--no-input-default-bindings',
    '--no-osc',
    '--no-border',
    '--keep-open=no',
    `--geometry=${b.width}x${b.height}+0+0`
  ];
  if (startMs > 1000) args.push(`--start=${Math.round(startMs / 1000)}`);
  if (subtitle) args.push(`--sub-file=${subtitle}`);
  args.push(url);
  mpv = spawn('mpv', args, { stdio: 'ignore' });
  mpv.on('error', (error) => console.warn('mpv could not start:', error.message));
}

function createWindow() {
  videoWindow = new BrowserWindow({
    width: 1280,
    height: 860,
    frame: false,
    show: true,
    backgroundColor: '#000000',
    title: 'Series'
  });

  window = new BrowserWindow({
    width: 1280,
    height: 860,
    backgroundColor: '#00000000',
    transparent: true,
    frame: false,
    parent: videoWindow,
    title: 'Series',
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false
    }
  });

  window.on('move', placeVideoWindow);
  window.on('resize', placeVideoWindow);
  window.on('closed', () => {
    stopMpv();
    if (videoWindow) videoWindow.close();
  });
  videoWindow.on('closed', () => stopMpv());

  // Online the site is the app: same pages, same player, same gist login, and
  // the site's own storage keeps the login between launches. Offline there are
  // no pages to load at all, so the downloads folder gets its own page.
  reachable().then((there) => {
    if (there) window.loadURL(SITE);
    else window.loadFile(path.join(__dirname, 'offline.html'));
  });

  window.webContents.setWindowOpenHandler(({ url }) => {
    shell.openExternal(url);
    return { action: 'deny' };
  });
}

app.whenReady().then(() => {
  createWindow();
  app.on('activate', () => { if (BrowserWindow.getAllWindows().length === 0) createWindow(); });
});

app.on('window-all-closed', () => {
  stopMpv();
  if (process.platform !== 'darwin') app.quit();
});
