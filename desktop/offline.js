// Offline is what the downloads folder holds: the site itself lives on GitHub,
// so with no network there are no pages to load, only local files.
const player = document.getElementById('player');
const list = document.getElementById('list');
const now = document.getElementById('now');
const count = document.getElementById('count');

function label(relative) {
  return relative.replace(/\.mp4$/, '').replace(/\//g, ' · ');
}

async function play(path, title) {
  now.textContent = title;
  player.src = await window.series.playable(path);
  const played = player.play();
  if (played && played.catch) played.catch(() => {});
}

async function boot() {
  const files = await window.series.downloads();
  count.textContent = files.length === 1 ? '1 episode' : files.length + ' episodes';
  if (!files.length) {
    list.textContent = 'Nothing downloaded yet.';
    return;
  }
  for (const file of files) {
    const title = label(file.title);
    const row = document.createElement('div');
    row.className = 'row';
    const grow = document.createElement('div');
    grow.className = 'grow';
    const name = document.createElement('div');
    name.textContent = title;
    const meta = document.createElement('div');
    meta.className = 'small';
    meta.textContent = Math.round(file.size / 1048576) + ' MB';
    grow.appendChild(name);
    grow.appendChild(meta);
    row.appendChild(grow);
    row.addEventListener('click', () => play(file.path, title));
    list.appendChild(row);
  }
} 

boot();
