const { app, BrowserWindow, ipcMain, shell, session } = require('electron');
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

ipcMain.handle('open', async (_event, target) => {
  await shell.openPath(target);
});

function createWindow() {
  window = new BrowserWindow({
    width: 1280,
    height: 860,
    backgroundColor: '#0b0b0b',
    title: 'Series',
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false
    }
  });

  // The site is the app: same pages, same player, same gist login. That also
  // means the site's own localStorage keeps the login between launches, because
  // the window has its own persistent profile.
  window.loadURL(SITE);

  window.webContents.setWindowOpenHandler(({ url }) => {
    shell.openExternal(url);
    return { action: 'deny' };
  });
}

app.whenReady().then(() => {
  createWindow();
  app.on('activate', () => { if (BrowserWindow.getAllWindows().length === 0) createWindow(); });
});

app.on('window-all-closed', () => { if (process.platform !== 'darwin') app.quit(); });
