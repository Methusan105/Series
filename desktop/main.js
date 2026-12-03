const { app, BrowserWindow, ipcMain, shell } = require('electron');
const fs = require('fs');
const path = require('path');
const http = require('http');
const https = require('https');
const { spawn } = require('child_process');
const { URL } = require('url');

const INDEXES = [
  'https://methusan105.github.io/Series/library.json',
  'https://raw.githubusercontent.com/Methusan105/Series/main/library.json'
];

const userDir = () => app.getPath('userData');
const downloadsDir = () => path.join(userDir(), 'downloads');
const settingsFile = () => path.join(userDir(), 'settings.json');

let window = null;
let libraryCache = null;

function readJson(file, fallback) {
  try {
    return JSON.parse(fs.readFileSync(file, 'utf8'));
  } catch (error) {
    return fallback;
  }
}

function writeJson(file, value) {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, JSON.stringify(value, null, 1));
}

function getJson(url, headers = {}) {
  return new Promise((resolve, reject) => {
    const request = https.get(url, { headers: { 'User-Agent': 'SeriesDesktop/0.1', ...headers } }, (response) => {
      if (response.statusCode >= 300 && response.statusCode < 400 && response.headers.location) {
        response.resume();
        getJson(response.headers.location, headers).then(resolve, reject);
        return;
      }
      if (response.statusCode !== 200) {
        response.resume();
        reject(new Error(`HTTP ${response.statusCode} from ${new URL(url).host}`));
        return;
      }
      let body = '';
      response.setEncoding('utf8');
      response.on('data', (chunk) => { body += chunk; });
      response.on('end', () => resolve(body));
    });
    request.on('error', reject);
    request.setTimeout(30000, () => request.destroy(new Error('timed out')));
  });
}

function sendJson(url, method, token, payload) {
  return new Promise((resolve, reject) => {
    const target = new URL(url);
    const body = payload === undefined ? null : JSON.stringify(payload);
    const request = https.request(
      {
        hostname: target.hostname,
        path: target.pathname + target.search,
        method,
        headers: {
          'User-Agent': 'SeriesDesktop/0.1',
          Accept: 'application/vnd.github+json',
          Authorization: `token ${token}`,
          ...(body ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body) } : {})
        }
      },
      (response) => {
        let data = '';
        response.setEncoding('utf8');
        response.on('data', (chunk) => { data += chunk; });
        response.on('end', () => {
          if (response.statusCode < 200 || response.statusCode >= 300) {
            reject(new Error(`GitHub returned ${response.statusCode}: ${data.slice(0, 160)}`));
            return;
          }
          resolve(data);
        });
      }
    );
    request.on('error', reject);
    if (body) request.write(body);
    request.end();
  });
}

function progressFile() {
  return path.join(userDir(), 'video_progress.json');
}

function readProgress() {
  return readJson(progressFile(), {});
}

function writeProgress(store) {
  writeJson(progressFile(), store);
}

function requireSettings() {
  const settings = readJson(settingsFile(), {});
  if (!settings.gistId || !settings.token) throw new Error('no gist configured');
  return settings;
}

/** Where an episode's file lives, and whether it is already whole. */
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

    const start = () => {
      const headers = { 'User-Agent': 'SeriesDesktop/0.1' };
      if (already > 0) headers.Range = `bytes=${already}-`;
      https.get(url, { headers }, (response) => {
        if (response.statusCode >= 300 && response.statusCode < 400 && response.headers.location) {
          response.resume();
          downloadFile(response.headers.location, target, onProgress).then(resolve, reject);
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
        out.on('finish', () => {
          out.close(() => {
            if (total > 0 && fs.statSync(partial).size !== total) {
              reject(new Error(`download stopped at ${fs.statSync(partial).size} of ${total}`));
              return;
            }
            if (fs.existsSync(target)) fs.unlinkSync(target);
            fs.renameSync(partial, target);
            resolve(target);
          });
        });
        out.on('error', reject);
      }).on('error', reject);
    };

    start();
  });
}

async function fetchSubtitle(url, target) {
  try {
    const text = await getJson(url);
    if (text && text.trim().length) fs.writeFileSync(target, text);
  } catch (error) {
    console.warn('subtitle skipped:', error.message);
  }
}

// Offline episodes are played through a local server so the video element can
// seek: a file:// URL gives no range support, and seeking is the whole point.
let mediaServer = null;
let mediaPort = 0;

function startMediaServer() {
  if (mediaServer) return Promise.resolve(mediaPort);
  return new Promise((resolve) => {
    mediaServer = http.createServer((request, response) => {
      const url = new URL(request.url, 'http://127.0.0.1');
      const file = url.searchParams.get('path') || '';
      const resolved = path.resolve(file);
      if (!resolved.startsWith(path.resolve(downloadsDir())) || !fs.existsSync(resolved)) {
        response.writeHead(404).end();
        return;
      }
      const stat = fs.statSync(resolved);
      const range = request.headers.range;
      const type = resolved.endsWith('.vtt') ? 'text/vtt' : 'video/mp4';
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
        fs.createReadStream(resolved, { start, end }).pipe(response);
        return;
      }
      response.writeHead(200, {
        'Content-Type': type,
        'Content-Length': stat.size,
        'Accept-Ranges': 'bytes'
      });
      fs.createReadStream(resolved).pipe(response);
    });
    mediaServer.listen(0, '127.0.0.1', () => {
      mediaPort = mediaServer.address().port;
      resolve(mediaPort);
    });
  });
}

function createWindow() {
  window = new BrowserWindow({
    width: 1280,
    height: 820,
    backgroundColor: '#0b0b0b',
    title: 'Series',
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false
    }
  });
  window.loadFile(path.join(__dirname, 'renderer', 'index.html'));
}

ipcMain.handle('library', async () => {
  if (libraryCache) return libraryCache;
  const problems = [];
  for (const url of INDEXES) {
    try {
      const body = await getJson(url);
      const parsed = JSON.parse(body);
      libraryCache = parsed;
      writeJson(path.join(userDir(), 'library.json'), parsed);
      return parsed;
    } catch (error) {
      problems.push(`${error.message} (${new URL(url).host})`);
    }
  }
  const cached = readJson(path.join(userDir(), 'library.json'), null);
  if (cached) return cached;
  throw new Error(`library.json is not published yet — ${problems.join('; ')}`);
});

ipcMain.handle('downloaded', async () => {
  const out = [];
  const walk = (dir) => {
    if (!fs.existsSync(dir)) return;
    for (const name of fs.readdirSync(dir)) {
      const full = path.join(dir, name);
      if (fs.statSync(full).isDirectory()) walk(full);
      else if (name.endsWith('.mp4')) {
        out.push({ path: full, size: fs.statSync(full).size, title: path.relative(downloadsDir(), full) });
      }
    }
  };
  walk(downloadsDir());
  return out.sort((a, b) => a.title.localeCompare(b.title));
});

ipcMain.handle('download', async (event, { show, season, episode, sources, subtitle }) => {
  const target = episodePath(show, season, episode);
  const sender = event.sender;
  await downloadFile(sources[0], target, (fraction) => {
    sender.send('download-progress', { show, season, episode, fraction });
  });
  if (subtitle) await fetchSubtitle(subtitle, subtitlePath(show, season, episode));
  return target;
});

ipcMain.handle('remove', async (_event, { show, season, episode }) => {
  for (const file of [episodePath(show, season, episode), subtitlePath(show, season, episode)]) {
    if (fs.existsSync(file)) fs.unlinkSync(file);
  }
  return true;
});

ipcMain.handle('playable', async (_event, { show, season, episode }) => {
  const file = episodePath(show, season, episode);
  if (!fs.existsSync(file)) return null;
  const port = await startMediaServer();
  return {
    video: `http://127.0.0.1:${port}/?path=${encodeURIComponent(file)}`,
    subtitle: fs.existsSync(subtitlePath(show, season, episode))
      ? `http://127.0.0.1:${port}/?path=${encodeURIComponent(subtitlePath(show, season, episode))}`
      : null
  };
});

ipcMain.handle('settings:get', async () => readJson(settingsFile(), { username: '', gistId: '', token: '' }));

ipcMain.handle('settings:set', async (_event, settings) => {
  writeJson(settingsFile(), {
    username: String(settings.username || ''),
    gistId: String(settings.gistId || ''),
    token: String(settings.token || '')
  });
  return true;
});

ipcMain.handle('sync:pull', async () => {
  const settings = requireSettings();
  const body = JSON.parse(await getJson(`https://api.github.com/gists/${settings.gistId}`, {
    Authorization: `token ${settings.token}`
  }));
  const file = body.files && body.files['video_progress.json'];
  if (!file) throw new Error('the gist has no video_progress.json');
  let content = file.content;
  if (file.truncated && file.raw_url) content = await getJson(file.raw_url, { Authorization: `token ${settings.token}` });
  const remote = JSON.parse(content);
  const local = readProgress();
  const merged = { ...remote };
  const ours = local.series || {};
  const theirs = (remote && remote.series) || {};
  const bucket = { ...theirs };
  for (const [url, entry] of Object.entries(ours)) {
    const existing = bucket[url];
    if (!existing || (entry.updatedAt || 0) > (existing.updatedAt || 0)) bucket[url] = entry;
  }
  merged.series = bucket;
  writeProgress(merged);
  return `pulled ${Object.keys(bucket).length} entries`;
});

ipcMain.handle('sync:push', async () => {
  const settings = requireSettings();
  const existing = JSON.parse(await getJson(`https://api.github.com/gists/${settings.gistId}`, {
    Authorization: `token ${settings.token}`
  }));
  const current = existing.files && existing.files['video_progress.json']
    ? JSON.parse(existing.files['video_progress.json'].content)
    : {};
  const local = readProgress();
  current.series = local.series || {};
  await sendJson(`https://api.github.com/gists/${settings.gistId}`, 'PATCH', settings.token, {
    files: { 'video_progress.json': { content: JSON.stringify(current) } }
  });
  return `pushed ${Object.keys(current.series).length} entries`;
});

ipcMain.handle('open-external', async (_event, url) => { await shell.openExternal(url); });

ipcMain.handle('mpv', async (_event, { show, season, episode, subtitle }) => {
  const file = episodePath(show, season, episode);
  if (!fs.existsSync(file)) throw new Error('download it first');
  const args = ['--fs', file];
  const track = subtitlePath(show, season, episode);
  if (fs.existsSync(track)) args.push(`--sub-file=${track}`);
  const child = spawn('mpv', args, { detached: true, stdio: 'ignore' });
  child.unref();
  return true;
});

app.whenReady().then(() => {
  createWindow();
  app.on('activate', () => { if (BrowserWindow.getAllWindows().length === 0) createWindow(); });
});

app.on('window-all-closed', () => { if (process.platform !== 'darwin') app.quit(); });
