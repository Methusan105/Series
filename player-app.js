// ============================================================
// Every episode page loads this instead of carrying its own copy of
// the player. It wires video.js, the keyboard shortcuts, progress
// load/save, dead-source recovery and the download button.
// The page supplies the markup only: <video id="my-video"> with its
// <source> elements, plus a footer button calling downloadVideo().
// ============================================================
(function () {
  'use strict';

  var video = document.getElementById('my-video');
  var player = videojs("my-video");
  var pageLoadTime = new Date().getTime();
  var saveInterval = 120000;

  document.addEventListener('DOMContentLoaded', function () {
    // A keypress belongs to the player only when the player has the page to
    // itself: not while a field is focused, and not while the sign-in dialog is
    // open over it.
    function playerOwnsKey(event) {
      var el = event.target;
      if (el && el.nodeType === 1) {
        var tag = el.tagName;
        if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || el.isContentEditable) return false;
      }
      return !document.getElementById('seriesAuthOverlay');
    }

    document.addEventListener("keydown", function (event) {
      if (!playerOwnsKey(event)) return;
      if (event.key === " ") { event.preventDefault(); togglePause(); }
      if (event.key === "f") { fullscr(); }
      if (event.key === "ArrowLeft") { seekBackward(); }
      if (event.key === "ArrowRight") { seekForward(); }
      if (event.key === "m" || event.key === "M") { toggleMute(); }
      if (event.key === "c" || event.key === "C") { toggleCaptions(); }
      if (event.key === "ArrowUp") { volumeUp(); }
      if (event.key === "ArrowDown") { volumeDown(); }
      if (event.key === "n" || event.key === "N") { stepEpisode(1); }
      if (event.key === "p" || event.key === "P") { stepEpisode(-1); }
      if (event.key === "r" || event.key === "R") { reloadSource(); }
      if (event.key === "v" || event.key === "V") { toggleProgress(); }
    });
    // n and p walk the season this page belongs to. The page carries a link for
    // the next episode, so follow it and keep its own clear-progress behaviour;
    // the previous one is derived, because the markup has no link for it.
    function stepEpisode(delta) {
      var match = /^(.*\/)(\d+)\.html$/.exec(window.location.pathname);
      if (!match) return;
      if (delta > 0) {
        var next = document.querySelector('a.next-episode');
        // On a season's last episode that link leaves for the show's menu, so a
        // forward step stops instead of wandering out of the season.
        if (!next || !/\/\d+\.html$/.test(next.getAttribute('href') || '')) return;
        next.click();
        return;
      }
      var previous = parseInt(match[2], 10) - 1;
      if (previous < 1) return;
      window.location.href = match[1] + previous + '.html';
    }
    function reloadSource() {
      if (typeof window.refreshVideo === "function") { window.refreshVideo(); return; }
      video.load();
      var resumed = video.play();
      if (resumed && resumed.catch) resumed.catch(function () {});
    }
    function togglePause() { if (player.paused()) player.play(); else player.pause(); }
    function fullscr() { if (player.isFullscreen()) player.exitFullscreen(); else player.requestFullscreen(); }
    function seekForward() { player.currentTime(player.currentTime() + 5); }
    function seekBackward() { player.currentTime(player.currentTime() - 5); }
    function toggleMute() { player.muted(!player.muted()); }

    // Overlays belong inside the player element: fullscreen moves only that
    // element onto the screen, so anything parked on .video-container vanishes
    // the moment it matters most.
    function overlayHost() {
      if (player && typeof player.el === 'function' && player.el()) return player.el();
      return document.querySelector('.video-container') || document.body;
    }

    // Arriving from a link is not a gesture, so a browser will refuse sound.
    // Ask for unmuted playback first, then fall back to muted rather than leave
    // a still frame on screen, and say why it is quiet.
    function autoplayFromHere() {
      if (!video.paused || recovering) return;
      var started = video.play();
      if (!started || !started.catch) return;
      started.catch(function () {
        if (video.muted) return;
        video.muted(true);
        var retry = video.play();
        if (retry && retry.catch) retry.catch(function () {});
        showMutedNotice();
      });
    }

    function showMutedNotice() {
      if (document.getElementById('mutedNotice')) return;
      var note = document.createElement('p');
      note.id = 'mutedNotice';
      note.className = 'muted-notice';
      note.setAttribute('role', 'status');
      note.textContent = 'Started muted — press M for sound.';
      overlayHost().appendChild(note);
      setTimeout(function () { if (note.parentNode) note.remove(); }, 8000);
    }

    // v puts the playhead where it is, on the page, without hunting for the
    // control bar: the numbers a viewer actually asks for mid-episode.
    var progressBadge = null;

    function toggleProgress() {
      if (progressBadge) { progressBadge.remove(); progressBadge = null; return; }
      progressBadge = document.createElement('div');
      progressBadge.id = 'progress-badge';
      progressBadge.className = 'progress-badge';
      progressBadge.setAttribute('role', 'status');
      overlayHost().appendChild(progressBadge);
      renderProgress();
    }

    // A TV remote has no V key, so on a TV the badge gets a button of its own.
    // Everywhere else it stays a shortcut only, which keeps the footer short.
    function addProgressButton() {
      if (!document.documentElement.classList.contains('device-tv')) return;
      var footer = document.querySelector('.player-footer');
      if (!footer || document.getElementById('progress-btn')) return;
      var button = document.createElement('button');
      button.id = 'progress-btn';
      button.type = 'button';
      button.className = 'progress-btn';
      button.textContent = 'Watch Progress';
      button.addEventListener('click', toggleProgress);
      footer.appendChild(button);
    }
    addProgressButton();

    function renderProgress() {
      if (!progressBadge) return;
      var pos = video.currentTime || 0;
      var total = typeof player.duration === 'function' ? player.duration() : 0;
      if (total && isFinite(total)) {
        var percent = Math.round((pos / total) * 100);
        progressBadge.textContent = formatClock(pos) + ' of ' + formatClock(total) + ' · ' + percent + '%';
      } else {
        progressBadge.textContent = formatClock(pos);
      }
    }
    function toggleCaptions() { var tracks = player.textTracks(); for (var i = 0; i < tracks.length; i++) { if (tracks[i].kind === "captions" || tracks[i].kind === "subtitles") { tracks[i].mode = (tracks[i].mode === "showing") ? "hidden" : "showing"; } } }
    function volumeUp() { player.volume(Math.min(1, player.volume() + 0.1)); }
    function volumeDown() { player.volume(Math.max(0, player.volume() - 0.1)); }

    var isVideoPaused = false;

    // ---- dead source recovery state ------------------------------------
    var loadGraceMs = 10000;   // no metadata within this = suspect dead
    var recoveryAttempts = 0;
    var recoveryMax = 3;       // hard cap: a dead link must not loop forever
    var recovering = false;
    var pendingSeek = null;
    var lastKnownProgress = 0;
    var progressReady = false;
    var pendingRecovery = null;

    SeriesAuth.require(function () {
      setupVideoPlayback();
    });

    function setupVideoPlayback() {
      SeriesAuth.fetchProgress(SeriesAuth.get(), function (progressData) {
        if (progressData && progressData.progress) {
          lastKnownProgress = parseFloat(progressData.progress);
          seekTo(lastKnownProgress);
        }
        markProgressReady();
        autoplayFromHere();
      });
      // Never let a slow progress read block dead-source recovery forever.
      setTimeout(markProgressReady, 3000);
      setInterval(saveProgress, saveInterval);
      // A page can also end without pausing — the tab closed, the phone locked, the
      // app switched away from. Save there too, or the note in the page overstates
      // what the player does.
      window.addEventListener('pagehide', saveProgress);
      window.addEventListener('beforeunload', saveProgress);
      document.addEventListener('visibilitychange', function () {
        if (document.visibilityState === 'hidden') saveProgress();
      });

      // A dead/unreachable source makes the browser fire an error; cover the
      // network (2), decode (3) and unsupported-source (4) cases.
      video.addEventListener('error', function () {
        if (video.error && (video.error.code === 2 || video.error.code === 3 || video.error.code === 4)) {
          recoverFromDeadSource('media error ' + video.error.code);
        }
      });

      video.addEventListener('loadedmetadata', function () {
        if (pendingSeek != null) {
          seekTo(pendingSeek);
          pendingSeek = null;
        }
        recoveryAttempts = 0;
        recovering = false;
      });

      // With <source> children the error fires on the <source> element,
      // not always on the video, so listen there too for fast detection.
      var sourceEls = video.querySelectorAll('source');
      for (var si = 0; si < sourceEls.length; si++) {
        sourceEls[si].addEventListener('error', function () {
          setTimeout(function () {
            if (video.readyState < 1) {
              recoverFromDeadSource('source unavailable');
            }
          }, 500);
        });
      }

      // Early detection: a dead source never produces metadata. Don't wait
      // for the browser's slow error - check ourselves after a short grace.
      setTimeout(function () {
        if (!video.error && video.readyState < 1) {
          recoverFromDeadSource('no media data after load');
        }
      }, loadGraceMs);

      video.addEventListener('timeupdate', function () {
        if (video.paused && !isVideoPaused) { isVideoPaused = true; saveProgress(); }
        renderProgress();
      });
      video.addEventListener('play', function () { isVideoPaused = false; });
    }

    function markProgressReady() {
      if (progressReady) return;
      progressReady = true;
      if (pendingRecovery) {
        var reason = pendingRecovery;
        pendingRecovery = null;
        recoverFromDeadSource(reason);
      }
    }

    function saveProgress() {
      if (recovering) return;
      persistPosition(video.currentTime);
    }

    function persistPosition(pos) {
      var creds = SeriesAuth.get();
      var now = new Date().getTime();
      SeriesAuth.writeProgress(creds, {
        "progress": pos,
        "url": window.location.href,
        "duration": typeof player.duration === 'function' ? player.duration() : null,
        "timeOnPage": (now - pageLoadTime) / 1000
      });
    }

    function seekTo(t) {
      if (typeof t !== 'number' || !isFinite(t) || t < 0) return;
      try { video.currentTime = t; } catch (e) { pendingSeek = t; }
    }

    function recoverFromDeadSource(reason) {
      if (!progressReady) { pendingRecovery = reason; return; }
      if (recovering) return;
      recovering = true;
      var savedPos = video.currentTime || lastKnownProgress || 0;
      persistPosition(savedPos);   // save BEFORE refreshing
      console.warn('Dead video source (' + reason + '); saved ' + Math.round(savedPos) + 's, refreshing.');
      refreshAndRestore(savedPos);
    }

    function refreshAndRestore(savedPos) {
      pendingSeek = null;
      video.load();
      SeriesAuth.fetchProgress(SeriesAuth.get(), function (progressData) {
        var target = savedPos > 0 ? savedPos : ((progressData && progressData.progress) ? parseFloat(progressData.progress) : 0);
        if (target) {
          pendingSeek = target;
          seekTo(target);
        }
        var p = video.play();
        if (p && p.catch) p.catch(function () {});
      });

      var waited = 0;
      var poll = setInterval(function () {
        if (video.readyState >= 1) {
          clearInterval(poll);
          recovering = false;
          recoveryAttempts = 0;
        } else if (video.error) {
          clearInterval(poll);
          retryOrGiveUp(savedPos);
        } else if ((waited += 400) >= 10000) {
          clearInterval(poll);
          retryOrGiveUp(savedPos);
        }
      }, 400);
    }

    function retryOrGiveUp(savedPos) {
      recoveryAttempts += 1;
      if (recoveryAttempts < recoveryMax) {
        setTimeout(function () { refreshAndRestore(savedPos); }, recoveryAttempts * 2000);
      } else {
        recovering = false;
        console.error('Video source is dead after ' + recoveryMax + ' attempts; progress saved at ' + Math.round(savedPos) + 's.');
        showSourceError(savedPos);
      }
    }

    // Three silent retries leave a black frame, which reads as a broken page.
    function showSourceError(savedPos) {
      if (document.getElementById('sourceError')) return;
      var box = document.createElement('div');
      box.id = 'sourceError';
      box.className = 'source-error';
      box.setAttribute('role', 'alert');
      box.innerHTML = [
        '<strong>This episode won\u2019t play right now.</strong>',
        '<span>Your position is saved at ' + formatClock(savedPos) + '. Try again in a moment.</span>'
      ].join('');
      var retry = document.createElement('button');
      retry.type = 'button';
      retry.textContent = 'Try again';
      retry.className = 'source-error-retry';
      retry.addEventListener('click', function () {
        box.remove();
        recoveryAttempts = 0;
        refreshAndRestore(savedPos);
      });
      box.appendChild(retry);
      overlayHost().appendChild(box);
    }

    function formatClock(seconds) {
      var total = Math.max(0, Math.round(seconds || 0));
      var h = Math.floor(total / 3600);
      var m = Math.floor((total % 3600) / 60);
      var s = total % 60;
      var pad = function (n) { return (n < 10 ? '0' : '') + n; };
      return h ? h + ':' + pad(m) + ':' + pad(s) : m + ':' + pad(s);
    }

    // Reloading the source takes a few seconds, so it is offered as a button as
    // well as being used automatically when a source dies.
    window.refreshVideo = function () {
      var savedPos = video.currentTime || lastKnownProgress || 0;
      persistPosition(savedPos);
      recovering = false;
      recoveryAttempts = 0;
      refreshAndRestore(savedPos);
    };
  });

    function downloadVideo() {
     var sourceEl = video.querySelector('source');
     if (!sourceEl) {
      alert('No video source found');
      return;
     }
     var videoUrl = sourceEl.src;
     var fileName = videoUrl.split('/').pop() || 'video.mp4';

     var a = document.createElement('a');
     a.href = videoUrl;
     a.download = fileName;
     a.target = '_blank';
     a.rel = 'noopener noreferrer';
     document.body.appendChild(a);
     a.click();
     document.body.removeChild(a);
    }

  // What happens to your place is written into the page by this script rather
  // than into two thousand pages by hand, the same way the Refresh button is.
  (function addSaveNote() {
    function insert() {
      var hint = document.querySelector('.video-container .hint');
      if (!hint || document.getElementById('save-note')) return;
      var note = document.createElement('p');
      note.id = 'save-note';
      note.className = 'save-note';
      note.textContent = 'Your place is saved when you pause and every 2 minutes while you watch \u2014 to your account, or to this browser if you are signed out.';
      hint.insertAdjacentElement('beforebegin', note);
    }
    if (document.readyState === 'loading') {
      document.addEventListener('DOMContentLoaded', insert);
    } else {
      insert();
    }
  })();

  // The footer is written into every page by hand, so the button lives here
  // instead of being duplicated two thousand times.
  (function addRefreshButton() {
    function insert() {
      var download = document.querySelector('.player-footer .preload-btn');
      if (!download || document.getElementById('refresh-video')) return;
      var button = document.createElement('button');
      button.id = 'refresh-video';
      button.type = 'button';
      button.className = 'refresh-btn';
      button.textContent = 'Refresh Video';
      button.addEventListener('click', function () {
        button.disabled = true;
        button.textContent = 'Refreshing\u2026';
        if (typeof window.refreshVideo === 'function') {
          window.refreshVideo();
        } else {
          video.load();
          var resume = video.play();
          if (resume && resume.catch) resume.catch(function () {});
        }
        setTimeout(function () {
          button.disabled = false;
          button.textContent = 'Refresh Video';
        }, 6000);
      });
      download.insertAdjacentElement('afterend', button);
    }
    if (document.readyState === 'loading') {
      document.addEventListener('DOMContentLoaded', insert);
    } else {
      insert();
    }
  })();

  // Playback.js looks for window.player, and the footer calls downloadVideo().
  window.player = player;
  window.downloadVideo = downloadVideo;
})();
