// Stream's page: the library, the player, adding videos, and the TV layout (inside the Android TV app).
// iOS only applies :active (the pressed look) once some touch listener exists.
document.addEventListener('touchstart', function () {}, { passive: true });
(function () {
  'use strict';
  var $ = function (id) { return document.getElementById(id); };
  var root = document.documentElement;
  // Inside the TV app: its bridge (window.StreamTV) plays videos with the TV's own player and installs updates.
  var bridge = window.StreamTV || null;
  var TV = root.classList.contains('tv');

  var data = null;            // the library as the server last gave it
  var lastAnswer = null;
  var csrf = null;
  var query = '';
  var busy = false;           // a change is on its way: the page keeps its message
  var sheet = null;           // the open sheet
  var player = null;          // the open player

  function el(tag, cls, text) {
    var e = document.createElement(tag);
    if (cls) { e.className = cls; }
    if (text != null) { e.textContent = text; }
    return e;
  }
  function svg(d, size, extra) {
    return '<svg viewBox="0 0 24 24" width="' + size + '" height="' + size + '" aria-hidden="true"><path d="' + d
      + '" fill="none" stroke="currentColor" stroke-width="' + (extra || 1.9) + '" stroke-linecap="round" stroke-linejoin="round"/></svg>';
  }

  // ── Figures ──
  function two(n) { return (n < 10 ? '0' : '') + n; }
  // 1:42:10, or 12:05 for something short.
  function clock(s) {
    s = Math.max(0, Math.round(s));
    var h = Math.floor(s / 3600), m = Math.floor(s % 3600 / 60), x = s % 60;
    return h ? h + ':' + two(m) + ':' + two(x) : m + ':' + two(x);
  }
  // What is left of a film: "34 min left", "1 h 12 min left".
  function left(s) {
    var m = Math.max(1, Math.round(s / 60));
    return (m >= 60 ? Math.floor(m / 60) + ' h ' + (m % 60 ? m % 60 + ' min' : '') : m + ' min').trim() + ' left';
  }
  function size(n) {
    // The next unit from 1000 on, so nothing reads "1006 KB".
    if (n >= 1048576000) { return (n / 1073741824).toFixed(n >= 10737418240 ? 0 : 1) + ' GB'; }
    if (n >= 1024000) { return Math.max(1, Math.round(n / 1048576)) + ' MB'; }
    return Math.max(1, Math.round(n / 1024)) + ' KB';
  }
  function sharp(v) {
    if (!v.height) { return ''; }
    var h = Math.min(v.width || v.height, v.height);
    return h >= 2000 ? '4K' : h >= 1400 ? '1440p' : h >= 1000 ? '1080p' : h >= 700 ? '720p' : h + 'p';
  }
  function started(v) { return !v.finished && v.position > 0; }

  // ── Asking the server ──
  // Signed out, the sign-in wall answers with a redirect to another site; followed, that fails like a lost
  // connection, so it is caught unfollowed and told apart.
  var SIGNED_OUT = 'Signed out. Sign in again to keep going.';
  var UNREACHABLE = 'No connection. Nothing was changed.';
  var DOWN = 'Stream isn’t answering right now.';
  // started: a request already on its way for the same thing (the one in <head>); a lost one is asked again.
  function call(path, options, early) {
    options.credentials = 'same-origin';
    options.redirect = 'manual';
    var go = function () { return fetch(path, options); };
    return (early ? early.catch(go) : go())
      .catch(function () { throw new Error(UNREACHABLE); })
      .then(function (r) {
        if (r.type === 'opaqueredirect' || r.status === 401) { throw new Error(SIGNED_OUT); }
        if (r.status >= 500 && r.status !== 507) { throw new Error(DOWN); }
        return r;
      });
  }
  // One ask at a time: two at once would each start a session of their own, and the token of the one that lost
  // is refused.
  var csrfAsk = null;
  function csrfToken(force) {
    if (csrf && !force) { return Promise.resolve(csrf); }
    if (csrfAsk) { return csrfAsk; }
    csrfAsk = call('/api/csrf', {})
      .then(function (r) { return r.ok ? r.json() : Promise.reject(new Error('That did not work (' + r.status + ').')); })
      .then(function (token) { csrf = token; csrfAsk = null; return token; }, function (e) { csrfAsk = null; throw e; });
    return csrfAsk;
  }
  // Sends one change and gives back the server's answer. A 403 is a token the server no longer
  // knows (its session ended: a long pause or a new release), so fetch a fresh one and try once more.
  function request(method, path, body, retry) {
    return csrfToken(retry).then(function (token) {
      var headers = {};
      headers[token.headerName] = token.token;
      var payload;
      if (body !== undefined) { headers['Content-Type'] = 'application/json'; payload = JSON.stringify(body); }
      return call(path, { method: method, headers: headers, body: payload });
    }).then(function (r) {
      if (r.status === 403 && !retry) { return request(method, path, body, true); }
      // Still refused with a fresh token: this sign-in may watch but not change anything.
      if (r.status === 403) { throw new Error('This account can only watch.'); }
      if (!r.ok) {
        return r.json().catch(function () { return {}; }).then(function (e) {
          var err = new Error(e.message && e.message !== 'No message available' ? e.message : 'That did not work (' + r.status + ').');
          err.status = r.status;
          throw err;
        });
      }
      return r.status === 204 ? null : r.json();
    });
  }

  // ── Things that come, go and move on the page ──
  // A card that appears above the library (a film on the TV, an upload, a message), a film added or deleted: whatever
  // has to make room slides to its new place instead of jumping there, and what is new fades in. Not on the TV, not
  // before the first library is drawn, and not for someone who asked for less motion.
  var CALM = matchMedia('(prefers-reduced-motion: reduce)');
  var QUICK = 180, PANEL = 320, IN = 'cubic-bezier(.2, .8, .2, 1)';
  var gliding = false, moves = [];
  function shows(e) { return !!e && e.getClientRects().length > 0; }
  function spots() {
    var at = new Map(), page = $('pages');
    // Each part's place inside the one that holds it, so a part that moves does not move its contents twice.
    function note(key, e, top, left) {
      var b = e.getBoundingClientRect();
      at.set(key, { e: e, x: b.left - left, y: b.top - top });
      return b;
    }
    var p = note('pages', page, 0, 0);
    ['ontv', 'up', 'hero-open', 'hero-side', 'search', 'continue', 'all'].forEach(function (id) {
      var e = id === 'hero-side' ? document.querySelector('.hero-side') : $(id);
      if (!shows(e)) { return; }
      var b = note(id, e, p.top, p.left);
      if (id !== 'continue' && id !== 'all') { return; }
      e.querySelectorAll('.tile').forEach(function (t) {
        if (t.getBoundingClientRect().top < innerHeight * 1.5) { note(t.dataset.key, t, b.top, b.left); }
      });
    });
    return at;
  }
  // Moves or fades a part by the numbers registered in the style sheet (which says why), so it is painted where it
  // is and never lifted out of the page. In a frame: x, y (px), show (0 to 1); anything else is a plain style. The styles it needs are there only
  // while something runs. An iPhone moves it by the real thing: it never blinks there, and stays smooth beside a busy page.
  var SMOOTH = !!window.CSS && CSS.supports('-webkit-touch-callout', 'none');
  function paint(e, frames, ms, easing) {
    var uses = {};
    var steps = frames.map(function (f) {
      var out = {};
      function real(style, value, byNumber) { uses[style] = byNumber; if (SMOOTH) { out[style] = value; } }
      Object.keys(f).forEach(function (k) {
        if (k === 'x' || k === 'y') { real('translate', (f.x || 0) + 'px ' + (f.y || 0) + 'px', 'var(--slide-x) var(--slide-y)'); if (!SMOOTH) { out['--slide-' + k] = f[k] + 'px'; } }
        else if (k === 'show') { real('opacity', f[k], 'var(--show)'); if (!SMOOTH) { out['--show'] = f[k]; } }
        else { out[k] = f[k]; }
      });
      return out;
    });
    if (!SMOOTH) { Object.keys(uses).forEach(function (k) { e.style[k] = uses[k]; }); }
    var run = { uses: uses, move: e.animate(steps, { duration: ms, easing: easing }) };
    (e.plays = e.plays || []).push(run);
    run.end = function () {
      if (e.plays.indexOf(run) < 0) { return; }
      e.plays.splice(e.plays.indexOf(run), 1);
      if (!SMOOTH) { Object.keys(uses).forEach(function (k) { if (!e.plays.some(function (p) { return p.uses[k]; })) { e.style[k] = ''; } }); }
    };
    run.move.quit = function () { run.end(); run.move.cancel(); };   // ends it here and now
    run.move.addEventListener('cancel', run.end);
    run.move.addEventListener('finish', run.end);
    return run.move;
  }
  function glide(change) {
    if (gliding || TV || !data || CALM.matches || !document.body.animate || document.visibilityState !== 'visible') { change(); return; }
    gliding = true;
    try {
      var was = spots();
      change();
      moves.forEach(function (m) { m.quit(); });
      moves = [];
      spots().forEach(function (now, key) {
        var old = was.get(key);
        if (!old) { moves.push(paint(now.e, [{ show: 0 }, { show: 1 }], QUICK, 'ease-out')); return; }
        var x = old.x - now.x, y = old.y - now.y;
        if (Math.abs(x) < 1 && Math.abs(y) < 1) { return; }
        moves.push(paint(now.e, [{ x: x, y: y }, { x: 0, y: 0 }], PANEL, IN));
      });
    } finally { gliding = false; }
  }
  // Sets a button's picture only when it is another one: drawn again every second, it would blink under a finger.
  function icon(b, html) { if (b.drawnIcon !== html) { b.drawnIcon = html; b.innerHTML = html; } }

  function problem(text) {
    var box = $('problem');
    if (box.hidden === !text && box.dataset.text === (text || '')) { return; }
    glide(function () { showProblem(box, text); });
  }
  function showProblem(box, text) {
    box.hidden = !text;
    box.dataset.text = text || '';
    // With nothing loaded the message is all there is, so it stands in the middle of the page, not under the name.
    var home = text && !data && !TV ? $('pages') : $('topbar');
    if (box.parentNode !== home) { home.appendChild(box); }
    box.textContent = text || '';
    // A home-screen app has no reload button: the way back to the sign-in page is right here.
    if (text === SIGNED_OUT) {
      // On the TV there is nothing to press but the remote: go straight to the sign-in page.
      if (TV) { location.replace('/'); return; }
      var again = el('button', 'btn small signin', 'Sign in');
      again.type = 'button';
      again.addEventListener('click', function () { location.reload(); });
      box.appendChild(again);
    }
    $('field').classList.toggle('fail', !!text);
    if (text) { document.querySelectorAll('.ghost').forEach(function (g) { g.remove(); }); }
  }

  // Opening from the home screen draws the library this phone was last shown, at once, instead of waiting for
  // the server (the shared opening keeps it, osmosisSnap). Every answer from the server replaces what is kept.
  var KEPT_FOR = 3 * 24 * 3600 * 1000;
  var drewKept = false;
  function keep(text) { try { if (window.osmosisSnap) { window.osmosisSnap.keep('library', text); } } catch (e) {} }
  function forgetKept() { try { if (window.osmosisSnap) { window.osmosisSnap.forget(); } } catch (e) {} }
  function drawKept() {
    var text = null;
    try { text = window.osmosisSnap ? window.osmosisSnap.get('library', KEPT_FOR) : null; } catch (e) {}
    if (!text) { return; }
    try {
      data = JSON.parse(text);
      lastAnswer = text;
      render();
      drewKept = true;
      window.osmosisSnap.drawn();
    } catch (e) { lastAnswer = null; data = null; }
  }

  // No connection, or Stream not answering: ask again by itself, after 1 s, then 2, 4… up to every 30 s, while
  // the app is on screen, so the message goes away once things work again without a tap.
  var retryIn = 0, retryTimer = null, pollTimer = null;
  function retryLater() {
    clearTimeout(retryTimer);
    retryIn = Math.min(30000, retryIn ? retryIn * 2 : 1000);
    retryTimer = setTimeout(function () {
      if (document.visibilityState !== 'visible') { return; }   // coming back asks again anyway
      load();
    }, retryIn);
  }

  function load() {
    var early = window.__boot;
    window.__boot = null;
    return call('/api/library', { cache: 'no-store' }, early && typeof early.then === 'function' ? early : null)
      .then(function (r) {
        if (r.ok) { return r.text(); }
        // Not allowed to look any more: what this phone kept goes too.
        if (r.status === 403) { forgetKept(); }
        return Promise.reject(new Error('Could not open the library (' + r.status + ').'));
      })
      .then(function (text) {
        var answer = JSON.parse(text);
        retryIn = 0;
        clearTimeout(retryTimer);
        if (!busy) { problem(null); }
        // Room on the disk moves by itself; it is no reason to draw the page again.
        var same = JSON.stringify(answer.videos) + answer.canEdit + answer.canWatch + JSON.stringify(answer.tvApp);
        keep(text);
        var waitOpening = drewKept;
        drewKept = false;
        var had = data;
        data = answer;
        placeLately();
        watchReading();
        tvRow();
        resumeAsked();
        // Coming back to the app asks again; an unchanged answer keeps the page as drawn, so nothing flickers.
        if (had && same === lastAnswer) { return; }
        lastAnswer = same;
        if (waitOpening && window.osmosisStartDone) { return window.osmosisStartDone.then(render); }
        render();
      })
      .catch(function (e) {
        if (e.message === SIGNED_OUT) { forgetKept(); }
        problem(e.message);
        if (e.message === UNREACHABLE || e.message === DOWN) { retryLater(); }
      });
  }
  // A video just added has no length or picture until the server has read the file: look again until it has.
  function watchReading() {
    clearTimeout(pollTimer);
    if (!data || !data.videos.some(function (v) { return !v.ready; })) { return; }
    pollTimer = setTimeout(function () { if (document.visibilityState === 'visible') { load(); } }, 2500);
  }

  // ── Drawing the library ──
  var PLAY = '<svg viewBox="0 0 24 24" width="34" height="34" aria-hidden="true"><path d="M8.5 5.5v13l10-6.5z" fill="currentColor" stroke="currentColor" stroke-width="1.6" stroke-linejoin="round"/></svg>';
  var TICK = svg('M5 12.5l4.5 4.5L19 7.5', 14, 2.8);
  var DOTS = '<svg viewBox="0 0 24 24" width="22" height="22" aria-hidden="true"><circle cx="5.5" cy="12" r="1.8" fill="currentColor"/><circle cx="12" cy="12" r="1.8" fill="currentColor"/><circle cx="18.5" cy="12" r="1.8" fill="currentColor"/></svg>';

  // One that has not changed keeps its element, and a changed one its picture, so drawing the library again never
  // makes the pictures blink.
  var drawn = {};
  function tile(v, place) {
    var key = place + ':' + v.id, say = JSON.stringify(v) + data.canEdit, old = drawn[key];
    if (old && old.say === say && !old.t.classList.contains('going')) { return old.t; }
    var t = makeTile(v, place, old && old.poster === v.poster ? old.t.querySelector('.pic img') : null);
    t.dataset.key = key;
    drawn[key] = { say: say, poster: v.poster, t: t };
    return t;
  }
  function makeTile(v, place, had) {
    var t = el('div', 'tile' + (v.finished ? ' done' : '') + (data.canEdit && !TV ? ' can' : ''));
    t.dataset.id = v.id;
    var b = el('button', 'play');
    b.type = 'button';
    b.dataset.key = place + ':' + v.id;
    b.setAttribute('aria-label', (started(v) ? 'Continue ' : 'Play ') + v.title);
    var pic = el('span', 'pic');
    if (had) {
      pic.appendChild(had);
    } else if (v.poster) {
      var img = el('img');
      img.alt = '';
      // On the TV every poster is fetched at once: a library drawn before the TV showed the page (it was still
      // behind "Can't reach Stream") kept its lazy posters blank.
      img.loading = TV ? 'eager' : 'lazy';
      img.decoding = 'async';
      img.src = v.poster;
      pic.appendChild(img);
    } else {
      var mark = el('span', 'mark');
      mark.innerHTML = PLAY;
      pic.appendChild(mark);
    }
    if (v.duration) {
      pic.appendChild(el('span', 'len', started(v) ? left(v.duration - v.position) : clock(v.duration)));
    }
    if (started(v) && v.duration) {
      var far = el('span', 'far');
      var fill = el('i');
      fill.style.setProperty('--p', Math.max(3, Math.min(100, v.position / v.duration * 100)).toFixed(1) + '%');
      far.appendChild(fill);
      pic.appendChild(far);
    }
    if (v.finished) {
      var seen = el('span', 'seen');
      seen.innerHTML = TICK;
      seen.setAttribute('aria-label', 'Watched');
      pic.appendChild(seen);
    }
    b.appendChild(pic);
    b.appendChild(el('span', 'name', v.title));
    b.addEventListener('click', function () { play(v); });
    t.appendChild(b);
    if (data.canEdit && !TV) {
      var more = el('button', 'more');
      more.type = 'button';
      more.setAttribute('aria-label', 'More for ' + v.title);
      more.innerHTML = DOTS;
      more.addEventListener('click', function () { openEdit(v); });
      t.appendChild(more);
    }
    return t;
  }

  // Whether this browser can play a file of this kind (MKV and the like only play in the TV app).
  var probe = null;
  function playsHere(v) {
    if (TV) { return true; }
    try { probe = probe || document.createElement('video'); return !v.type || probe.canPlayType(v.type) !== ''; } catch (e) { return true; }
  }
  // The film to watch next: the one left half-way most lately, else the newest not yet seen. One this browser
  // cannot play comes only when nothing else is left.
  function upNext(videos) {
    var going = videos.filter(started).sort(function (a, b) { return (b.watchedAt || 0) - (a.watchedAt || 0); });
    var fresh = videos.filter(function (v) { return v.ready !== false && !v.finished && !started(v); })
      .sort(function (a, b) { return (b.addedAt || 0) - (a.addedAt || 0); });
    var all = going.concat(fresh);
    return all.filter(playsHere)[0] || all[0] || null;
  }
  var heroVideo = null;
  function drawHero(v) {
    heroVideo = v;
    var box = $('hero');
    box.hidden = !v;
    if (!v) { return; }
    var go = started(v);
    if (box.dataset.id !== String(v.id) || box.dataset.poster !== (v.poster || '')) {
      box.dataset.id = v.id;
      box.dataset.poster = v.poster || '';
      var pic = $('hero-img');
      pic.replaceChildren();
      if (v.poster) { var img = el('img'); img.alt = ''; img.decoding = 'async'; img.src = v.poster; pic.appendChild(img); }
      else { var mark = el('span', 'mark'); mark.innerHTML = PLAY; pic.appendChild(mark); }
    }
    $('hero-name').textContent = v.title;
    $('hero-open').setAttribute('aria-label', (go ? 'Continue ' : 'Play ') + v.title);
    $('hero-play-text').textContent = go ? 'Resume' : 'Play';
    var far = $('hero-far');
    far.hidden = !v.duration;
    far.classList.toggle('going', go);
    if (v.duration) {
      $('hero-fill').style.setProperty('--p', (go ? Math.max(3, Math.min(100, v.position / v.duration * 100)) : 0).toFixed(1) + '%');
      $('hero-time').textContent = go ? left(v.duration - v.position) : clock(v.duration);
    }
    $('hero-tv').setAttribute('aria-label', 'Play ' + v.title + ' on the TV');
  }

  var drewFor = null;
  function render() {
    if (!data) { return; }
    // Typing in the search field shows its matches at once; everything else glides.
    if (drewFor === query) { glide(draw); } else { draw(); }
    drewFor = query;
  }
  function draw() {
    var kept = document.activeElement && document.activeElement.dataset ? document.activeElement.dataset.key : null;
    var videos = data.videos;
    var q = query.trim().toLowerCase();
    var shown = q ? videos.filter(function (v) { return v.title.toLowerCase().indexOf(q) >= 0; }) : videos;
    // Half-watched films first, the one watched last in front.
    var next = q || TV ? null : upNext(videos);
    drawHero(next);
    // The film up next is not offered a second time under Continue.
    var going = q ? [] : videos.filter(function (v) { return started(v) && v !== next; })
      .sort(function (a, b) { return (b.watchedAt || 0) - (a.watchedAt || 0); }).slice(0, TV ? 4 : 6);

    var rail = $('rail'), grid = $('grid');
    rail.replaceChildren.apply(rail, going.map(function (v) { return tile(v, 'c'); }));
    // Alone under Continue it takes the row, unless the film up next is already shown large above it.
    rail.classList.toggle('one', going.length === 1 && !next);
    $('continue').hidden = !going.length;
    grid.replaceChildren.apply(grid, shown.map(function (v) { return tile(v, 'a'); }));
    $('all-h').hidden = !(going.length || next) || !shown.length;
    $('all').hidden = !shown.length;

    // Search shows up once the library is long enough to need it; it never comes or goes while it is in use.
    $('search').hidden = TV || (videos.length < 9 && !q);

    var none = !videos.length, miss = !none && !shown.length;
    $('empty').hidden = !(none || miss);
    $('empty-title').textContent = miss ? 'No match' : 'No videos yet';
    $('empty-line').textContent = miss ? '' : TV ? 'Add them at ' + location.host : '';
    $('empty-add').hidden = !(none && data.canEdit && !TV);

    $('add').hidden = !data.canEdit || TV;
    $('tv').hidden = !data.canEdit || TV;
    drawTvNew();
    if (data.canEdit && !TV) {
      if (!tvStarted) { tvStarted = true; tvAsk(); }
      drawTv();
    }

    // Drawing again must not take the remote's (or the keyboard's) place away.
    var back = kept && document.querySelector('.play[data-key="' + kept + '"]');
    // The film just watched may have left "Continue": the place stays on it, in the library.
    if (!back && kept) { back = document.querySelector('.play[data-key="a:' + kept.split(':')[1] + '"]'); }
    if (TV) { if (!player) { focusOn(back || firstStop(), true); } }
    else if (back) { back.focus({ preventScroll: true }); }
  }

  // ── Playing ──
  function fileOf(v) { return '/api/videos/' + v.id + '/file'; }
  function play(v) {
    if (bridge && bridge.play) {
      // The TV's own player: it handles files a browser cannot (MKV, HEVC, surround sound).
      try { bridge.play(location.origin + fileOf(v), v.title, started(v) ? v.position : 0, String(v.id)); return; } catch (e) { /* fall through to the page's player */ }
    }
    openPlayer(v);
  }

  // Where the film was left. Sent while it plays, when it pauses and when the player closes; `last` rides on a
  // request the browser finishes even after the page is hidden or closed.
  function saveLeft(id, position, duration, last) {
    if (!data || !data.canWatch || !(position >= 0)) { return Promise.resolve(); }
    var body = { position: position, duration: duration > 0 && isFinite(duration) ? duration : null };
    if (last && csrf) {
      var headers = { 'Content-Type': 'application/json' };
      headers[csrf.headerName] = csrf.token;
      try {
        return fetch('/api/videos/' + id + '/position', { method: 'PUT', headers: headers, body: JSON.stringify(body), credentials: 'same-origin', keepalive: true })
          .catch(function () {});
      } catch (e) { return Promise.resolve(); }
    }
    return request('PUT', '/api/videos/' + id + '/position', body).catch(function () {});
  }
  // Where a film now stands, kept in the page's own copy of the library (the server's rules: near the end is
  // watched, the first seconds are no start).
  // Places noted here in the last seconds, laid again over a library answer that may have left the server before
  // they reached it (else a film blinks out of the TV's row and back).
  var placedLately = {};
  function place(id, position, duration, ended, when) {
    if (!data) { return; }
    when = when || Date.now();
    placedLately[id] = { position: position, duration: duration, ended: ended, when: when };
    data.videos.forEach(function (v) {
      if (String(v.id) !== String(id)) { return; }
      if (!v.duration && duration > 0 && isFinite(duration)) { v.duration = duration; }
      var d = v.duration;
      var done = ended || (d && position >= Math.max(d * 0.95, d - 120));
      if (done) { v.finished = true; v.position = 0; }
      else if (position < 15) { v.position = 0; }
      else { v.finished = false; v.position = position; }
      v.watchedAt = when;
    });
  }
  function placeLately() {
    var now = Date.now();
    Object.keys(placedLately).forEach(function (id) {
      var p = placedLately[id];
      if (now - p.when > 20000) { delete placedLately[id]; return; }
      place(id, p.position, p.duration, p.ended, p.when);
    });
  }
  // The page shows the new place at once, without waiting for the server.
  function noteLeft(id, position, duration, ended) {
    if (!data) { return; }
    place(id, position, duration, ended);
    lastAnswer = null;
    render();
    tvRow();
  }

  // ── The TV's home screen ──
  // The TV app (1.3 on) puts the films begun and not finished in the TV's "Continue watching" row; the page
  // tells it which, newest first, whenever that changes. Choosing one there opens the app, which asks the page
  // to play it (resume, below).
  var rowSent = null;
  function tvRow() {
    if (!bridge || !bridge.watchNext || !data || !data.canWatch) { return; }
    var list = data.videos.filter(function (v) { return v.ready && started(v) && v.duration > 0; })
      .sort(function (a, b) { return (b.watchedAt || 0) - (a.watchedAt || 0); })
      .slice(0, 10)
      .map(function (v) {
        return { id: String(v.id), title: v.title, position: Math.floor(v.position), duration: Math.floor(v.duration),
          watchedAt: v.watchedAt || 0, poster: v.poster ? location.origin + v.poster : null };
      });
    var text = JSON.stringify(list);
    if (text === rowSent) { return; }
    rowSent = text;
    try { bridge.watchNext(text); } catch (e) { rowSent = null; }
  }
  // A film chosen in the TV's row: played from where it was left once the library is here.
  var resumeId = null;
  function resumeAsked() {
    if (resumeId == null || !data) { return; }
    var id = resumeId, v = null;
    resumeId = null;
    data.videos.forEach(function (x) { if (String(x.id) === id) { v = x; } });
    if (v && v.ready && data.canWatch) { play(v); }
  }

  // The player's own controls: over the film, hidden while it plays, back on a tap. The keys and the time bar are the
  // remote's (back 10, play, forward 30; a picture of the film above the thumb while the bar is dragged).
  var I_PIP = '<svg viewBox="0 0 24 24" width="24" height="24" aria-hidden="true"><rect x="2.8" y="4.8" width="18.4" height="14.4" rx="2.6" fill="none" stroke="currentColor" stroke-width="1.9"/><rect x="11.6" y="11.2" width="7" height="5.4" rx="1.2" fill="currentColor"/></svg>';
  var I_AIRPLAY = '<svg viewBox="0 0 24 24" width="24" height="24" aria-hidden="true"><path d="M7.5 17H5.6A2.6 2.6 0 0 1 3 14.4V6.6A2.6 2.6 0 0 1 5.6 4h12.8A2.6 2.6 0 0 1 21 6.6v7.8a2.6 2.6 0 0 1-2.6 2.6h-1.9" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"/><path d="M12 14l4.6 6H7.4z" fill="currentColor" stroke="currentColor" stroke-width="1.2" stroke-linejoin="round"/></svg>';
  var I_CAST = '<svg viewBox="0 0 24 24" width="24" height="24" aria-hidden="true"><path d="M3 9.5V6.6A2.6 2.6 0 0 1 5.6 4h12.8A2.6 2.6 0 0 1 21 6.6v10.8a2.6 2.6 0 0 1-2.6 2.6H14M3 13.5a6.5 6.5 0 0 1 6.5 6.5M3 17.2A2.8 2.8 0 0 1 5.8 20" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"/><circle cx="3.4" cy="19.6" r="1.1" fill="currentColor"/></svg>';
  var I_FULL = svg('M4 9V5.6A1.6 1.6 0 0 1 5.6 4H9M15 4h3.4A1.6 1.6 0 0 1 20 5.6V9M20 15v3.4a1.6 1.6 0 0 1-1.6 1.6H15M9 20H5.6A1.6 1.6 0 0 1 4 18.4V15', 24, 2);
  var I_SMALL = svg('M9 4v3.4A1.6 1.6 0 0 1 7.4 9H4M20 9h-3.4A1.6 1.6 0 0 1 15 7.4V4M15 20v-3.4a1.6 1.6 0 0 1 1.6-1.6H20M4 15h3.4A1.6 1.6 0 0 1 9 16.6V20', 24, 2);
  var SPEAKER = '<path d="M4 9.3h3.2L11.6 5.6v12.8L7.2 14.7H4z" fill="currentColor" stroke="currentColor" stroke-width="1.4" stroke-linejoin="round"/>';
  var I_SOUND = '<svg viewBox="0 0 24 24" width="24" height="24" aria-hidden="true">' + SPEAKER + '<path d="M15 9.2a4 4 0 0 1 0 5.6M17.8 6.6a7.6 7.6 0 0 1 0 10.8" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"/></svg>';
  var I_MUTED = '<svg viewBox="0 0 24 24" width="24" height="24" aria-hidden="true">' + SPEAKER + '<path d="M15.5 9.5l5 5M20.5 9.5l-5 5" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"/></svg>';
  var FINE = window.matchMedia ? matchMedia('(hover: hover) and (pointer: fine)') : { matches: false };
  // An iPhone or iPad (an iPad says it is a Mac, with a touch screen); the lock screen's controls, where there are any.
  var IOS = /iP(hone|ad|od)/.test(navigator.userAgent) || (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1);
  var MS = 'mediaSession' in navigator ? navigator.mediaSession : null;

  function openPlayer(v) {
    if (player) { return; }
    var layer = el('div', 'player ctl');
    layer.setAttribute('role', 'dialog');
    layer.setAttribute('aria-modal', 'true');
    layer.setAttribute('aria-label', v.title);
    var stage = el('div', 'stage');
    var video = el('video');
    video.playsInline = true;
    video.setAttribute('playsinline', '');
    video.preload = 'metadata';
    if (v.poster) { video.poster = v.poster; }
    stage.appendChild(video);
    // Darkens the film a little under the controls; a clear layer over the film takes the taps (on an iPhone a
    // finger on the video itself goes to the video).
    var veil = el('div', 'pveil');
    var tap = el('div', 'ptap');
    var jump = el('div', 'pjump');
    jump.setAttribute('aria-hidden', 'true');
    var mid = el('div', 'pmid');
    var foot = el('div', 'pfoot');
    function key(cls, label, html, go, into) {
      var k = el('button', cls);
      k.type = 'button';
      k.setAttribute('aria-label', label);
      k.innerHTML = html;
      k.addEventListener('click', function (e) { e.stopPropagation(); go(); showCtl(); });
      into.appendChild(k);
      return k;
    }
    key('pkey', 'Back 10 seconds', skipIcon(true, 10), function () { skip(-10); }, mid);
    var pp = key('pkey big', 'Pause', I_PAUSE, toggle, mid);
    key('pkey', 'Forward 30 seconds', skipIcon(false, 30), function () { skip(30); }, mid);
    var seek = timeBar();
    var bar = seekBar(seek);
    var times = el('div', 'rtimes');
    var tAt = el('span'), tLeft = el('span');
    times.appendChild(tAt);
    times.appendChild(tLeft);
    var row = el('div', 'prow');
    key('pbtn close', 'Close the player', svg('M6 9l6 6 6-6', 24, 2.2), function () { shut(false); }, row);
    row.appendChild(el('span', 'ptitle', v.title));
    // Sound on and off where there is a mouse; a phone has its own buttons for that.
    var mute = FINE.matches && !TV ? key('pbtn', 'Sound off', I_SOUND, function () { video.muted = !video.muted; }, row) : null;
    // Picture in Picture, AirPlay (or Chrome's Cast) and full screen, where this browser offers them.
    // On an iPhone or iPad WebKit's own call is asked: it says no in a home-screen app, where Picture in Picture
    // does not work (the standard call claims it does and then fails), and it is the one that works in the browser.
    var webkitPip = typeof video.webkitSupportsPresentationMode === 'function' && typeof video.webkitSetPresentationMode === 'function';
    var canPip = !TV && (webkitPip ? video.webkitSupportsPresentationMode('picture-in-picture')
      : !!document.pictureInPictureEnabled && typeof video.requestPictureInPicture === 'function');
    function inPip() { return document.pictureInPictureElement === video || video.webkitPresentationMode === 'picture-in-picture'; }
    var pip = canPip ? key('pbtn', 'Picture in Picture', I_PIP, function () {
      try {
        if (webkitPip) { video.webkitSetPresentationMode(inPip() ? 'inline' : 'picture-in-picture'); }
        else if (inPip()) { document.exitPictureInPicture().catch(function () {}); }
        else { video.requestPictureInPicture().catch(function () {}); }
      } catch (e) {}
    }, row) : null;
    var airplay = !TV && !!window.WebKitPlaybackTargetAvailabilityEvent;
    var cast = !TV && (airplay || (video.remote && typeof video.remote.watchAvailability === 'function'))
      ? key('pbtn', airplay ? 'AirPlay' : 'Cast', airplay ? I_AIRPLAY : I_CAST, function () {
        try { if (airplay) { video.webkitShowPlaybackTargetPicker(); } else { video.remote.prompt().catch(function () {}); } } catch (e) {}
      }, row) : null;
    if (cast) { cast.hidden = true; }
    var canFull = !TV && !!(document.fullscreenEnabled || document.webkitFullscreenEnabled) && !!(layer.requestFullscreen || layer.webkitRequestFullscreen);
    function fullNow() { return (document.fullscreenElement || document.webkitFullscreenElement) === layer; }
    function toggleFull() {
      if (!canFull) { return; }
      try {
        if (fullNow()) { (document.exitFullscreen || document.webkitExitFullscreen).call(document); }
        else { var p = (layer.requestFullscreen || layer.webkitRequestFullscreen).call(layer); if (p && p.catch) { p.catch(function () {}); } }
      } catch (e) {}
    }
    var full = canFull ? key('pbtn', 'Full screen', I_FULL, toggleFull, row) : null;
    foot.appendChild(bar.box);
    foot.appendChild(times);
    foot.appendChild(row);
    stage.appendChild(veil);
    stage.appendChild(tap);
    stage.appendChild(jump);
    stage.appendChild(mid);
    stage.appendChild(foot);
    layer.appendChild(stage);

    var at = started(v) ? v.position : 0;
    var me = player = { v: v, layer: layer, video: video, sent: 0, closed: false, from: document.activeElement };

    // While the app is left, the film's sound plays on its own (see "Leaving the app" below): the controls, the lock
    // screen and the saved place then follow that.
    var ear = null;
    function media() { return me.handed ? ear : video; }
    // (Until the sound has arrived there, the place is where the film was left.)
    function now() { return me.handed && !ear.readyState ? me.handAt : media().currentTime || 0; }
    me.pos = now;
    function send(last) {
      if (!length() && !now()) { return; }
      me.sent = Date.now();
      saveLeft(v.id, now(), length(), last);
    }
    function length() { var d = video.duration; return d > 0 && isFinite(d) ? d : v.duration || 0; }
    function toggle() {
      var m = media();
      if (m.paused || m.ended) { var p = m.play(); if (p && p.catch) { p.catch(function () {}); } }
      else { me.askedPause = performance.now(); m.pause(); }
    }
    function skip(by) {
      var d = length(), to = Math.max(0, (me.want != null ? me.want : now()) + by);
      if (d > 0) { to = Math.min(to, Math.max(0, d - 1)); }
      goTo(to);
    }
    // The place asked for is kept until the film is there: two quick presses add up even while it still loads.
    function goTo(to) {
      me.want = to;
      try { media().currentTime = to; } catch (e) {}
      drawTime(to);
      tellState();
    }

    // ── What the controls show ──
    var dragging = false;
    function drawTime(t) {
      var d = length();
      if (d > 0) { seek.max = String(Math.max(1, Math.round(d))); }
      if (!dragging) { seek.value = String(Math.round(t)); }
      var shown = dragging ? +seek.value : t;
      tAt.textContent = clock(shown);
      tLeft.textContent = d > 0 ? '-' + clock(Math.max(0, d - shown)) : '';
      seek.style.setProperty('--p', (d > 0 ? Math.min(100, shown / d * 100) : 0).toFixed(2) + '%');
      seek.setAttribute('aria-valuetext', clock(shown) + (d > 0 ? ' of ' + clock(d) : ''));
    }
    // How far ahead the film has arrived, a lighter part of the bar.
    function drawLoaded() {
      var b = video.buffered, t = now(), end = 0, d = length();
      try { for (var i = 0; i < b.length; i++) { if (b.start(i) <= t + 1 && b.end(i) >= t) { end = b.end(i); } } } catch (e) {}
      seek.style.setProperty('--b', (d > 0 ? Math.min(100, end / d * 100) : 0).toFixed(2) + '%');
    }
    function drawPlay() {
      var playing = !video.paused && !video.ended;
      icon(pp, playing ? I_PAUSE : I_PLAY);
      pp.setAttribute('aria-label', playing ? 'Pause' : 'Play');
      // A ring turns round the key while the film is on its way.
      pp.classList.toggle('wait', playing && video.readyState < 3 && !me.cant);
    }
    function drawSound() {
      if (!mute) { return; }
      mute.innerHTML = video.muted ? I_MUTED : I_SOUND;
      mute.setAttribute('aria-label', video.muted ? 'Sound on' : 'Sound off');
    }
    drawTime(at);
    drawPlay();

    // ── Showing and hiding them ──
    // They stay while the film is paused, loading, dragged or can't play; otherwise they go 3 s after the last touch.
    var hideTimer = 0;
    function showCtl() {
      layer.classList.add('ctl');
      clearTimeout(hideTimer);
      hideTimer = setTimeout(function () { hideCtl(false); }, 3000);
    }
    function hideCtl(asked) {
      clearTimeout(hideTimer);
      if (me.cant || dragging || (!asked && (video.paused || pp.classList.contains('wait')))) { return; }
      layer.classList.remove('ctl');
    }
    // A tap on the film shows or hides them (a click with a mouse plays and pauses, as on a computer); a double
    // tap at either side jumps back 10 or on 30 seconds, as in the phone apps.
    var kind = 'mouse', lastTap = 0, tapSide = 0, before = true;
    tap.addEventListener('pointerdown', function (e) { kind = e.pointerType || 'mouse'; });
    tap.addEventListener('click', function (e) {
      if (kind === 'mouse') { toggle(); showCtl(); return; }
      var t = performance.now(), w = tap.clientWidth || 1, x = e.offsetX;
      var side = x < w * 0.36 ? -1 : x > w * 0.64 ? 1 : 0;
      if (side && side === tapSide && t - lastTap < 330) {
        lastTap = t;
        skip(side < 0 ? -10 : 30);
        hop(side);
        layer.classList.toggle('ctl', before);
        if (before) { showCtl(); }
        return;
      }
      lastTap = t;
      tapSide = side;
      before = layer.classList.contains('ctl');
      if (before) { hideCtl(true); } else { showCtl(); }
    });
    tap.addEventListener('dblclick', function () { if (kind === 'mouse') { toggleFull(); } });
    var hopTimer = 0;
    function hop(side) {
      jump.classList.toggle('l', side < 0);
      jump.classList.toggle('r', side > 0);
      icon(jump, skipIcon(side < 0, side < 0 ? 10 : 30));
      void jump.offsetWidth;
      jump.classList.add('go');
      clearTimeout(hopTimer);
      hopTimer = setTimeout(function () { jump.classList.remove('go'); }, 420);
    }
    layer.addEventListener('pointermove', function (e) { if (e.pointerType === 'mouse') { showCtl(); } });
    if (full) {
      me.onFull = function () {
        var on = fullNow();
        full.innerHTML = on ? I_SMALL : I_FULL;
        full.setAttribute('aria-label', on ? 'Leave full screen' : 'Full screen');
      };
      document.addEventListener('fullscreenchange', me.onFull);
      document.addEventListener('webkitfullscreenchange', me.onFull);
    }

    // ── The time bar ──
    function peek() { peekAt(bar, dragging, v.id); }
    function endDrag() { if (!dragging) { return; } dragging = false; peek(); showCtl(); }
    seek.addEventListener('pointerdown', function () { dragging = true; showCtl(); });
    seek.addEventListener('input', function () { dragging = true; drawTime(now()); peek(); showCtl(); });
    seek.addEventListener('change', function () { var to = +seek.value; dragging = false; peek(); goTo(to); showCtl(); });
    seek.addEventListener('blur', endDrag);
    // A tap that moves nothing sends no change (and iOS never focuses the bar): letting go ends the drag too.
    seek.addEventListener('pointerup', endDrag);
    seek.addEventListener('pointercancel', endDrag);
    // The pictures for the preview are asked for now, long before anyone drags.
    if (!TV) { askBoard(v.id, function () { if (player === me) { peek(); } }); }

    video.addEventListener('loadedmetadata', function () {
      // The address already asks for the place it was left (#t=); a browser that ignores that is moved there.
      if (at && Math.abs(now() - at) > 2) { try { video.currentTime = at; } catch (e) {} }
      drawTime(me.want != null ? me.want : now());
    });
    video.addEventListener('timeupdate', function () {
      if (me.want != null && !video.seeking && Math.abs(now() - me.want) < 1.5) { me.want = null; }
      if (me.want == null) { drawTime(now()); }
      drawLoaded();
      if (!video.paused && Date.now() - me.sent > 10000) { send(false); }
    });
    video.addEventListener('seeked', function () { me.want = null; drawTime(now()); drawLoaded(); drawPlay(); });
    video.addEventListener('progress', drawLoaded);
    video.addEventListener('durationchange', function () { drawTime(me.want != null ? me.want : now()); });
    ['play', 'playing', 'waiting', 'canplay', 'canplaythrough', 'loadeddata', 'seeking', 'stalled'].forEach(function (n) { video.addEventListener(n, drawPlay); });
    video.addEventListener('play', showCtl);
    video.addEventListener('pause', function () {
      // Not asked for by a tap or a key: iOS paused it (the app is being left, a call came in).
      if (performance.now() - (me.askedPause || -1e9) > 400) { me.sysPaused = performance.now(); }
      drawPlay();
      showCtl();
      if (!me.closed && !video.ended) { send(false); }
    });
    video.addEventListener('volumechange', drawSound);
    ['play', 'pause', 'seeked', 'durationchange', 'ratechange'].forEach(function (n) { video.addEventListener(n, function () { if (!me.handed) { tellState(); } }); });
    if (cast && airplay) {
      video.addEventListener('webkitplaybacktargetavailabilitychanged', function (e) { cast.hidden = e.availability !== 'available'; });
    } else if (cast) {
      try { video.remote.watchAvailability(function (yes) { cast.hidden = !yes; }).catch(function () {}); } catch (e) {}
    }
    // Watched to the end: it is marked watched and the library comes back, since there is nothing left to see here.
    video.addEventListener('ended', function () { shut(true); });
    // "Can't play here": shown when the browser says so, and also when it says nothing. An iPhone given an MKV or a
    // WebM file reports no fault and keeps loading for ever. So a kind the browser itself calls unplayable gets five
    // seconds to prove otherwise (Chrome does play some MKV files), any other kind fifteen, before the page says
    // it. If the film arrives after all, the words go.
    function cant() {
      if (me.closed || me.cant) { return; }
      var box = el('div', 'cant');
      box.innerHTML = '<svg viewBox="0 0 64 64" width="56" height="56" aria-hidden="true"><rect x="9" y="12" width="46" height="31" rx="7" fill="none" stroke="currentColor" stroke-width="4"/><path d="M26 22l12 12M38 22 26 34" fill="none" stroke="currentColor" stroke-width="4" stroke-linecap="round"/><path d="M23 52h18" fill="none" stroke="currentColor" stroke-width="4" stroke-linecap="round"/></svg>';
      box.appendChild(el('b', null, navigator.onLine === false ? 'No connection' : 'Can’t play here'));
      var tvOpen = !TV && navigator.onLine !== false && tvNow && tvNow.online && data && data.canEdit;
      if (tvOpen) {
        // The TV app is open now: the way on is one press.
        var send = el('button', 'btn primary tvsend');
        send.type = 'button';
        send.innerHTML = I_TV;
        send.appendChild(el('span', null, 'Play on TV'));
        send.addEventListener('click', function () { shut(false); tvPlay(v); openTv(); });
        box.appendChild(send);
      } else {
        box.appendChild(el('span', null, navigator.onLine === false ? '' : 'This file plays in the TV app.'));
      }
      stage.insertBefore(box, mid);
      me.cant = box;
      me.failed = true;
      layer.classList.add('cantplay');
      drawPlay();
      showCtl();
    }
    video.addEventListener('error', function () { if (video.error) { cant(); } });
    var known = '';
    try { known = video.canPlayType(v.type || ''); } catch (e) {}
    me.wait = setTimeout(function () { if (!video.readyState && !video.error) { cant(); } }, known ? 15000 : 5000);
    video.addEventListener('loadedmetadata', function () {
      clearTimeout(me.wait);
      if (me.cant && !video.error) { me.cant.remove(); me.cant = null; me.failed = false; layer.classList.remove('cantplay'); drawPlay(); }
    });

    function shut(ended) {
      if (me.closed) { return; }
      me.closed = true;
      player = null;
      root.classList.remove('film-open');
      var pos = ended ? (length() || now()) : now(), dur = length();
      if (!me.failed && (pos > 0 || ended)) {
        saveLeft(v.id, pos, dur, true);
        noteLeft(v.id, pos, dur, ended);
      }
      clearTimeout(me.wait);
      clearTimeout(hideTimer);
      // What shows closes first; the film is let go of after the fade, so a slow release never holds the player
      // on screen.
      try { video.pause(); } catch (e) {}
      if (ear) { try { ear.pause(); ear.removeAttribute('src'); ear.load(); } catch (e) {} }
      forgetSession();
      try { if (inPip()) { if (webkitPip) { video.webkitSetPresentationMode('inline'); } else { document.exitPictureInPicture().catch(function () {}); } } } catch (e) {}
      if (full) {
        if (fullNow()) { toggleFull(); }
        document.removeEventListener('fullscreenchange', me.onFull);
        document.removeEventListener('webkitfullscreenchange', me.onFull);
      }
      try { if (cast && !airplay) { video.remote.cancelWatchAvailability().catch(function () {}); } } catch (e) {}
      document.removeEventListener('keydown', keys, true);
      layer.classList.remove('on');
      setTimeout(function () {
        try { video.removeAttribute('src'); video.load(); } catch (e) {}
        layer.remove();
      }, 220);
      if (TV) { focusOn(document.querySelector('.play[data-key="' + (me.from && me.from.dataset ? me.from.dataset.key : '') + '"]') || firstStop(), true); }
      else if (me.from && me.from.isConnected && me.from.focus) { me.from.focus({ preventScroll: true }); }
      // The server's own word on where it stands, a moment later.
      setTimeout(load, 900);
    }
    me.shut = shut;
    // Keys: Escape closes; space (or K) plays and pauses, the arrows (or J and L) jump back 10 and on 30 seconds,
    // F is full screen, M the sound. On the TV (without its own player) the remote drives it: OK plays and pauses.
    function keys(e) {
      if (e.key === 'Escape' || (TV && (e.key === 'Backspace' || e.key === 'BrowserBack' || e.key === 'GoBack'))) { e.preventDefault(); e.stopPropagation(); shut(false); return; }
      if (e.metaKey || e.ctrlKey || e.altKey) { return; }
      var k = e.key, t = e.target, onButton = t && t.tagName === 'BUTTON' && layer.contains(t);
      var playKey = k === ' ' || k === 'k' || k === 'K' || k === 'MediaPlayPause' || (TV && (k === 'Enter' || e.keyCode === 23));
      if (playKey) {
        // Space on a focused button presses that button, as everywhere else.
        if (onButton && k === ' ' && layer.classList.contains('ctl')) { return; }
        toggle();
      }
      else if (k === 'ArrowLeft' || k === 'j' || k === 'J' || k === 'MediaRewind') { skip(-10); }
      else if (k === 'ArrowRight' || k === 'l' || k === 'L' || k === 'MediaFastForward') { skip(30); }
      else if ((k === 'f' || k === 'F') && full) { toggleFull(); }
      else if ((k === 'm' || k === 'M') && !TV) { video.muted = !video.muted; }
      else { if (!TV && k !== 'Shift') { showCtl(); } return; }
      e.preventDefault();
      e.stopPropagation();
      showCtl();
    }
    document.addEventListener('keydown', keys, true);

    // ── The lock screen, Control Centre and the Dynamic Island ──
    // They show the film (its name and poster) and their buttons drive it: play, pause, the jumps and the time bar.
    function tellState() {
      if (!MS || TV || me.closed) { return; }
      try { MS.playbackState = media().paused ? 'paused' : 'playing'; } catch (e) {}
      var d = length(), m = media();
      if (!(d > 0) || !MS.setPositionState) { return; }
      try { MS.setPositionState({ duration: d, playbackRate: m.playbackRate || 1, position: Math.min(d, Math.max(0, m.currentTime || 0)) }); } catch (e) {}
    }
    var ACTIONS = ['play', 'pause', 'seekbackward', 'seekforward', 'seekto'];
    function forgetSession() {
      if (!MS || TV) { return; }
      try { MS.metadata = null; } catch (e) {}
      try { MS.playbackState = 'none'; } catch (e) {}
      ACTIONS.forEach(function (n) { try { MS.setActionHandler(n, null); } catch (e) {} });
      try { if (MS.setPositionState) { MS.setPositionState(); } } catch (e) {}
    }
    if (MS && !TV) {
      try {
        MS.metadata = new MediaMetadata({ title: v.title, artist: 'Stream',
          artwork: v.poster ? [{ src: new URL(v.poster, location.href).href, type: 'image/jpeg' }] : [] });
      } catch (e) {}
      var handlers = {
        play: function () { var m = media(); if (m.paused || m.ended) { var q = m.play(); if (q && q.catch) { q.catch(function () {}); } } },
        pause: function () { var m = media(); if (!m.paused) { me.askedPause = performance.now(); m.pause(); } },
        // The lock screen draws its own jump buttons (15 seconds on an iPhone) and says how far: that is how far it goes.
        seekbackward: function (d) { skip(-(d && d.seekOffset > 0 ? d.seekOffset : 10)); },
        seekforward: function (d) { skip(d && d.seekOffset > 0 ? d.seekOffset : 30); },
        seekto: function (d) { if (d && d.seekTime >= 0) { goTo(Math.min(d.seekTime, Math.max(0, length() - 1))); } }
      };
      ACTIONS.forEach(function (n) { try { MS.setActionHandler(n, handlers[n]); } catch (e) {} });
    }

    // ── Leaving the app with the film playing (iPhone and iPad) ──
    // iOS stops a film, picture and sound, the moment its app is left or the screen locks, and nothing on a page can
    // change that for a video. Sound alone may go on: so on the way out the sound moves to a hidden audio player of
    // the same file, at the same moment, and on the way back the film carries on from where the sound got to. Where
    // the film plays on by itself (Picture in Picture, AirPlay) nothing moves.
    if (IOS && !TV) {
      ear = document.createElement('audio');
      ear.preload = 'none';
      ear.src = fileOf(v);
      // Loaded inside the tap that opened the player (nothing is fetched yet), so iOS lets it start later without one.
      try { ear.load(); } catch (e) {}
      ear.addEventListener('timeupdate', function () { if (me.handed && !ear.paused && Date.now() - me.sent > 10000) { send(false); } });
      ear.addEventListener('pause', function () { if (me.handed && !ear.ended) { send(false); } });
      ['play', 'pause', 'seeked', 'durationchange', 'ratechange'].forEach(function (n) { ear.addEventListener(n, function () { if (me.handed) { tellState(); } }); });
      ear.addEventListener('ended', function () { if (me.handed) { shut(true); } });
    }
    me.leave = function () {
      if (!ear || me.closed || me.failed || me.handed || inPip() || video.webkitCurrentPlaybackTargetIsWireless) { return; }
      // Playing now, or paused by iOS a moment ago (not by a tap).
      var playing = (!video.paused && !video.ended) || (me.sysPaused && performance.now() - me.sysPaused < 2000);
      if (!playing) { return; }
      var t = video.currentTime || 0;
      me.handAt = t;
      me.handed = true;
      if (ear.readyState) { try { ear.currentTime = t; } catch (e) {} }
      else { ear.src = fileOf(v) + '#t=' + t.toFixed(2); }
      var q = ear.play();
      var lost = function () { me.handed = false; tellState(); };
      if (q && q.then) { q.then(function () { if (me.handed) { me.askedPause = performance.now(); video.pause(); } }, lost); }
    };
    me.back = function () {
      if (!me.handed) { return; }
      var t = now(), going = !ear.paused && !ear.ended;
      me.handed = false;
      me.askedPause = performance.now();
      try { ear.pause(); } catch (e) {}
      goTo(t);
      if (going) { var q = video.play(); if (q && q.catch) { q.catch(drawPlay); } }
      else { video.pause(); }
      drawPlay();
      showCtl();
    };

    root.appendChild(layer);
    if (!TV) { root.classList.add('film-open'); }
    video.src = fileOf(v) + (at ? '#t=' + Math.floor(at) : '');
    requestAnimationFrame(function () { layer.classList.add('on'); });
    var p = video.play();
    if (p && p.catch) { p.catch(function () { drawPlay(); }); }
    drawPlay();
    showCtl();
    try { pp.focus({ preventScroll: true }); } catch (e) {}
  }
  // Leaving the page (another app, the lock button, closing the tab): where the film stands is sent on the way out.
  document.addEventListener('visibilitychange', function () {
    if (document.visibilityState === 'hidden') {
      if (player) { player.leave(); }
      if (player && !player.failed && player.pos() > 0) { saveLeft(player.v.id, player.pos(), player.video.duration, true); }
    } else {
      if (player) { player.back(); }
      if (!player && !sheet && !$('q').matches(':focus')) { load(); }
      tvAsk();
    }
  });
  addEventListener('pagehide', function () {
    if (player && !player.failed && player.pos() > 0) { saveLeft(player.v.id, player.pos(), player.video.duration, true); }
  });
  addEventListener('pageshow', function (e) { if (e.persisted) { load(); } });

  // ── Sheets ──
  function openSheet(title, done, build) {
    // One sheet giving way to another: the page stays dimmed, and the old one slides off as the new one comes up.
    var scrim = sheet ? sheet.scrim : null, dimmed = !!scrim;
    if (dimmed) { closeSheet(false, 0, true); } else { scrim = el('div', 'scrim'); }
    var panel = el('div', 'sheet');
    panel.setAttribute('role', 'dialog');
    panel.setAttribute('aria-modal', 'true');
    panel.setAttribute('aria-label', title);
    panel.tabIndex = -1;
    var grip = el('div', 'grip');
    grip.appendChild(el('div', 'grab'));
    var stop = el('div', 'stop');
    var cancel = el('button', 'tb l', done ? 'Cancel' : 'Close');
    cancel.type = 'button';
    stop.appendChild(cancel);
    stop.appendChild(el('h3', null, title));
    var ok = el('button', 'tb r', done ? 'Done' : '');
    ok.type = 'button';
    if (!done) { ok.style.visibility = 'hidden'; ok.tabIndex = -1; ok.setAttribute('aria-hidden', 'true'); }
    stop.appendChild(ok);
    grip.appendChild(stop);
    var body = el('div', 'body');
    panel.appendChild(grip);
    panel.appendChild(body);
    var me = sheet = { panel: panel, scrim: scrim, ok: ok, body: body, from: document.activeElement };
    build(body, me);
    cancel.addEventListener('click', function () { closeSheet(); });
    if (!dimmed) { scrim.addEventListener('click', function () { closeSheet(); }); }
    if (done) { ok.addEventListener('click', function () { done(me); }); }
    panel.addEventListener('keydown', function (e) { if (e.key === 'Escape') { e.stopPropagation(); closeSheet(); } });
    if (!dimmed) { root.appendChild(scrim); }
    root.appendChild(panel);
    requestAnimationFrame(function () { scrim.classList.add('on'); });
    if (window.osmosisSheet) {
      panel.classList.add('on');
      window.osmosisSheet(panel, { body: body, grips: '.grip', close: function (ms) { closeSheet(false, ms); } }).open();
    } else { requestAnimationFrame(function () { panel.classList.add('on'); }); }
    panel.focus({ preventScroll: true });
    return me;
  }
  function closeSheet(instant, ms, keepDim) {
    var me = sheet;
    if (!me) { return; }
    sheet = null;
    var panel = me.panel, scrim = me.scrim;
    // A field still being typed in lets go, so the keyboard leaves with the sheet.
    if (panel.contains(document.activeElement) && document.activeElement.blur) { document.activeElement.blur(); }
    var gone = function () { panel.remove(); if (!keepDim) { scrim.remove(); } };
    if (instant) { gone(); return; }
    if (!keepDim) { scrim.classList.remove('on'); }
    if (panel.osmosisSheet) { panel.classList.remove('on'); panel.osmosisSheet.close(typeof ms === 'number' ? ms : 0, gone); return; }
    panel.classList.remove('on');
    setTimeout(gone, 340);
  }
  function sheetProblem(me, text) {
    var n = me.body.querySelector('.notice');
    if (!n) { n = el('div', 'notice'); n.setAttribute('role', 'alert'); me.body.insertBefore(n, me.body.firstChild); }
    n.textContent = text;
  }

  // Rename or delete one video.
  function openEdit(v) {
    var input;
    function save(me) {
      var title = input.value.replace(/\s+/g, ' ').trim();
      if (!title || title === v.title) { closeSheet(); return; }
      if (me.saving) { return; }
      me.saving = true;
      me.ok.disabled = true;
      request('PATCH', '/api/videos/' + v.id, { title: title }).then(function () {
        closeSheet();
        return load();
      }).catch(function (e) { me.saving = false; me.ok.disabled = false; sheetProblem(me, e.message); });
    }
    openSheet('Video', save, function (body, me) {
      var label = el('label', 'f', 'Name');
      label.htmlFor = 'edit-name';
      input = el('input', 'in');
      input.id = 'edit-name';
      input.type = 'text';
      input.value = v.title;
      input.maxLength = 200;
      input.autocomplete = 'off';
      input.setAttribute('enterkeyhint', 'done');
      // Done on the keyboard saves, as leaving by the sheet's own Done does.
      input.addEventListener('keydown', function (e) {
        if (e.key === 'Enter' && !e.isComposing) { e.preventDefault(); input.blur(); save(me); }
      });
      body.appendChild(label);
      body.appendChild(input);

      var facts = el('ul', 'facts');
      function fact(icon, text) { if (!text) { return; } var li = el('li'); li.innerHTML = icon; li.appendChild(el('span', null, text)); facts.appendChild(li); }
      fact(svg('M12 7v5l3 2M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0z', 16), v.duration ? clock(v.duration) : '');
      fact('<svg viewBox="0 0 24 24" width="16" height="16" aria-hidden="true"><rect x="3" y="5" width="18" height="13" rx="2.5" fill="none" stroke="currentColor" stroke-width="1.9"/></svg>', sharp(v));
      fact(svg('M4 7c0-1.7 3.6-3 8-3s8 1.3 8 3-3.6 3-8 3-8-1.3-8-3zm0 0v10c0 1.7 3.6 3 8 3s8-1.3 8-3V7M4 12c0 1.7 3.6 3 8 3s8-1.3 8-3', 16), size(v.size));
      fact(svg('M7 3v3m10-3v3M4 9h16M5.5 5h13A1.5 1.5 0 0 1 20 6.5v12a1.5 1.5 0 0 1-1.5 1.5h-13A1.5 1.5 0 0 1 4 18.5v-12A1.5 1.5 0 0 1 5.500 5z', 16),
        new Date(v.addedAt).toLocaleDateString(undefined, { day: 'numeric', month: 'short', year: 'numeric' }));
      body.appendChild(facts);

      // The TV app is open: the film can go straight to it.
      if (tvNow && tvNow.online) {
        var send = el('button', 'btn primary wide tvsend');
        send.type = 'button';
        send.innerHTML = I_TV;
        send.appendChild(el('span', null, 'Play on TV'));
        send.addEventListener('click', function () { tvPlay(v); openTv(); });
        body.appendChild(send);
      }
      var del = el('button', 'btn danger wide', 'Delete video');
      del.type = 'button';
      del.addEventListener('click', function () { closeSheet(); remove(v); });
      body.appendChild(del);
    });
  }

  // Deleting happens at once, with a moment to take it back; the file goes only after that.
  function remove(v) {
    document.querySelectorAll('.tile[data-id="' + v.id + '"]').forEach(function (t) { t.classList.add('going'); });
    busy = true;
    request('DELETE', '/api/videos/' + v.id).then(function () {
      busy = false;
      problem(null);
      setTimeout(function () {
        data.videos = data.videos.filter(function (x) { return x.id !== v.id; });
        lastAnswer = null;
        render();
      }, 180);
      toast('Deleted', function () {
        request('POST', '/api/videos/' + v.id + '/restore').then(load).catch(function (e) { problem(e.status === 410 ? 'Too late to undo.' : e.message); });
      });
    }).catch(function (e) {
      busy = false;
      document.querySelectorAll('.tile.going').forEach(function (t) { t.classList.remove('going'); });
      problem(e.message);
    });
  }

  var toastTimer = null;
  function toast(text, undo) {
    clearTimeout(toastTimer);
    $('toast').classList.remove('going');
    $('toast-text').textContent = text;
    var u = $('toast-undo');
    u.hidden = !undo;
    u.onclick = undo ? function () { hideToast(); undo(); } : null;
    $('toast').hidden = false;
    toastTimer = setTimeout(hideToast, undo ? 10000 : 2500);
  }
  function hideToast() {
    clearTimeout(toastTimer);
    $('toast').classList.add('going');
    toastTimer = setTimeout(function () { $('toast').hidden = true; $('toast').classList.remove('going'); }, QUICK);
  }

  // ── The phone as the TV's remote ──
  // While the TV app is on screen it keeps a line open to the server; the owner's page asks every few seconds
  // whether it is, and what it plays. A film can then be sent to the TV, paused, skipped through and stopped.
  var tvNow = null;          // the server's answer: { online, version, account, playing: { id, position, duration, playing } }
  var tvAt = 0;              // when that answer came (performance.now())
  var tvGuess = null;        // what a press just asked for, shown until the TV says it is done (or 4 s pass)
  var tvAsking = false, tvPoll = null, tvTick = null, tvStarted = false;
  var I_PLAY = '<svg viewBox="0 0 24 24" width="28" height="28" aria-hidden="true"><path d="M8 5.5v13l10.5-6.5z" fill="currentColor" stroke="currentColor" stroke-width="1.6" stroke-linejoin="round"/></svg>';
  var I_PAUSE = '<svg viewBox="0 0 24 24" width="28" height="28" aria-hidden="true"><rect x="6.5" y="5" width="4" height="14" rx="1.3" fill="currentColor"/><rect x="13.5" y="5" width="4" height="14" rx="1.3" fill="currentColor"/></svg>';
  function skipIcon(back, n) {
    return '<svg viewBox="0 0 24 24" width="30" height="30" aria-hidden="true"><path d="' + (back ? 'M5 12.5a7.5 7.5 0 1 0 2.3-5.4M7 3v4.2h4.2' : 'M19 12.5a7.5 7.5 0 1 1-2.3-5.4M17 3v4.2h-4.2')
      + '" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"/><text x="12" y="15.6" text-anchor="middle" font-size="7.4" font-weight="800" fill="currentColor" font-family="Manrope, system-ui, sans-serif">' + n + '</text></svg>';
  }
  var I_TV = '<svg viewBox="0 0 24 24" width="16" height="16" aria-hidden="true"><rect x="3" y="4.5" width="18" height="12" rx="2.5" fill="none" stroke="currentColor" stroke-width="2.2"/><path d="M8.5 20h7" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round"/></svg>';

  function videoOf(id) { return data ? data.videos.filter(function (v) { return String(v.id) === String(id); })[0] : null; }
  // Where the film on the TV stands this moment: the last answer, moved on by the time since while it plays.
  function tvPlaying() { return tvNow && tvNow.online && tvNow.playing ? tvNow.playing : null; }
  function tvPos() {
    var p = tvPlaying();
    if (!p) { return 0; }
    var at = p.position + (p.playing ? (performance.now() - tvAt) / 1000 : 0);
    return p.duration > 0 ? Math.min(at, p.duration) : at;
  }
  function tvSet(s) {
    var now = performance.now();
    var g = tvGuess;
    if (g) {
      var p = s.online ? s.playing : null;
      var want = g.position == null ? null : g.position + (g.playing !== false && p && p.playing ? (now - g.at) / 1000 : 0);
      var met = g.stop ? !p : p && (g.id == null || p.id === g.id) && (g.playing == null || p.playing === g.playing)
        && (!g.seek || Math.abs(p.position - want) < 5);
      if (met || now > g.until || !s.online) { tvGuess = null; }
      else if (g.stop) { s.playing = null; }
      else {
        var d = p ? p.duration : g.duration || 0;
        s.playing = { id: g.id != null ? g.id : p && p.id, duration: d,
          position: want != null ? want : p ? p.position : 0,
          playing: g.playing != null ? g.playing : p ? p.playing : true };
        if (s.playing.id == null) { s.playing = null; }
      }
    }
    tvNow = s;
    tvAt = now;
    drawTv();
  }
  // Asks the server; every 4 s while the page shows, every second while the remote is open.
  function tvAsk() {
    clearTimeout(tvPoll);
    if (TV || !data || !data.canEdit || tvAsking || document.visibilityState !== 'visible') { return; }
    tvAsking = true;
    // An answer that never comes is given up after 8 s, and a failure anywhere still lines up the next ask.
    var ctl = window.AbortController ? new AbortController() : null;
    var giveUp = setTimeout(function () { if (ctl) { ctl.abort(); } }, 8000);
    call('/api/tv', { cache: 'no-store', signal: ctl ? ctl.signal : undefined })
      .then(function (r) { return r.ok ? r.json() : Promise.reject(new Error(String(r.status))); })
      .then(tvSet)
      .catch(function () {})
      .then(function () {
        clearTimeout(giveUp);
        tvAsking = false;
        tvPoll = setTimeout(tvAsk, sheet && sheet.remote ? 1000 : 4000);
      });
  }
  // One press: shown at once as asked, then confirmed by the TV.
  function tvSend(body, guess) {
    if (guess) {
      guess.at = performance.now();
      guess.until = guess.at + 4000;
      tvGuess = guess;
      var copy = JSON.parse(JSON.stringify(tvNow || { online: true, playing: null }));
      // Where the film stands this moment, not where it stood at the last answer.
      if (copy.playing) { copy.playing.position = tvPos(); }
      tvSet(copy);
    }
    return request('POST', '/api/tv/command', body).then(function () {
      clearTimeout(tvPoll);
      tvPoll = setTimeout(tvAsk, 600);
    }, function (e) {
      tvGuess = null;
      if (e.status === 409) { tvNow = { online: false, version: null, playing: null }; drawTv(); }
      if (sheet && sheet.remote) {
        sheetProblem(sheet, e.message);
        if (e.status === 409) { sheet.body.querySelector('.notice').dataset.off = '1'; }
      } else { toast(e.message); }
    });
  }
  function tvPlay(v) {
    tvSend({ action: 'play', id: v.id }, { id: v.id, position: started(v) ? v.position : 0, duration: v.duration || 0, playing: true });
  }
  function tvPause(on) {
    var p = tvPlaying();
    if (!p) { return; }
    tvSend({ action: on ? 'pause' : 'resume' }, { id: p.id, playing: !on });
  }
  function tvSkip(by) {
    var p = tvPlaying();
    if (!p) { return; }
    var to = Math.max(0, tvPos() + by);
    if (p.duration > 0) { to = Math.min(to, Math.max(0, p.duration - 1)); }
    tvSend({ action: 'seek', to: to }, { id: p.id, position: to, seek: true });
  }

  // Everything that shows the TV: the light on the bar's TV button, the strip above the library and the open remote.
  function drawTv() {
    if (TV || !data) { return; }
    var p = tvPlaying(), v = p && videoOf(p.id);
    var online = !!(tvNow && tvNow.online);
    $('hero-tv').hidden = !online || !data.canEdit;
    var btn = $('tv');
    btn.classList.toggle('live', online);
    btn.setAttribute('aria-label', online ? 'TV, on' : 'TV');
    var strip = $('ontv');
    if (strip.hidden !== !v) { glide(function () { strip.hidden = !v; }); }
    if (v) {
      if (strip.dataset.id !== String(v.id)) {
        strip.dataset.id = v.id;
        var pic = $('ontv-pic');
        pic.replaceChildren();
        if (v.poster) { var img = el('img'); img.alt = ''; img.src = v.poster; pic.appendChild(img); }
        $('ontv-name').textContent = v.title;
        $('ontv-open').setAttribute('aria-label', 'On the TV: ' + v.title + '. Open the remote');
      }
      var b = $('ontv-pp');
      icon(b, p.playing ? I_PAUSE : I_PLAY);
      b.setAttribute('aria-label', p.playing ? 'Pause the TV' : 'Play on the TV');
    }
    if (sheet && sheet.remote) { sheet.draw(); }
    drawTvTime();
    // While a film plays the times move on every half second, without asking the server.
    var moving = !!(p && p.playing);
    if (moving && !tvTick) { tvTick = setInterval(drawTvTime, 500); }
    if (!moving && tvTick) { clearInterval(tvTick); tvTick = null; }
  }
  function drawTvTime() {
    var p = tvPlaying();
    if (!p) { return; }
    var at = tvPos();
    if (!$('ontv').hidden) {
      $('ontv-time').textContent = p.duration > 0 ? left(p.duration - at) : clock(at);
      $('ontv-fill').style.setProperty('--p', (p.duration > 0 ? Math.min(100, at / p.duration * 100) : 0).toFixed(1) + '%');
    }
    if (sheet && sheet.remote && sheet.time) { sheet.time(at, p.duration); }
  }

  // ── The small pictures above the remote's time bar ──
  // The server makes a film's sheet of pictures the first time it is asked (202 until then), so the sheet
  // is asked for as soon as a film shows on the remote, long before anyone drags.
  var boards = {}, boardAsks = {};
  function boardOf(id) { return id != null ? boards[id] || null : null; }
  function askBoard(id, then) {
    if (id == null || boards[id] || boardAsks[id]) { return; }
    boardAsks[id] = true;
    var tries = 0;
    function done() { boardAsks[id] = false; }
    function ask() {
      fetch('/api/videos/' + encodeURIComponent(id) + '/storyboard', { credentials: 'same-origin' }).then(function (r) {
        if (r.status === 202 && ++tries < 60) { setTimeout(ask, Math.min(8000, 1500 + tries * 500)); return; }
        var every = +r.headers.get('X-Every'), count = +r.headers.get('X-Count'), columns = +r.headers.get('X-Columns');
        if (!r.ok || !(every > 0 && count > 0 && columns > 0)) { done(); return; }
        return r.blob().then(function (b) {
          boards[id] = { url: URL.createObjectURL(b), every: every, count: count, columns: columns };
          done();
          if (then) { then(); }
        });
      }).catch(done);
    }
    ask();
  }
  // A time bar (the remote's and the player's): drawn by hand, lit as far as the film is.
  function timeBar() {
    var seek = el('input', 'rseek');
    seek.type = 'range';
    seek.min = '0';
    seek.step = '1';
    seek.value = '0';
    seek.setAttribute('aria-label', 'Where the film is');
    return seek;
  }
  // The bar with its preview: while it is dragged, a small picture of the film at that moment rides above the thumb.
  function seekBar(seek) {
    var box = el('div', 'rbar');
    var peek = el('div', 'rpeek');
    peek.setAttribute('aria-hidden', 'true');
    var pic = el('div', 'rpeek-pic');
    var at = el('span', 'rpeek-at');
    peek.appendChild(pic);
    peek.appendChild(at);
    box.appendChild(peek);
    box.appendChild(seek);
    return { box: box, seek: seek, peek: peek, pic: pic, at: at };
  }
  function peekAt(bar, dragging, id) {
    var seek = bar.seek, peek = bar.peek, max = +seek.max || 0, at = +seek.value;
    if (!dragging || !(max > 0)) { peek.classList.remove('on'); return; }
    var b = boardOf(id);
    peek.classList.toggle('has-pic', !!b);
    if (b) {
      var i = Math.max(0, Math.min(b.count - 1, Math.floor(at / b.every)));
      var w = bar.pic.clientWidth || 160, h = bar.pic.clientHeight || 90;
      bar.pic.style.backgroundImage = 'url("' + b.url + '")';
      bar.pic.style.backgroundSize = (b.columns * w) + 'px ' + (Math.ceil(b.count / b.columns) * h) + 'px';
      bar.pic.style.backgroundPosition = (-(i % b.columns) * w) + 'px ' + (-Math.floor(i / b.columns) * h) + 'px';
    }
    bar.at.textContent = clock(at);
    // The thumb's centre, kept inside the bar so the picture never hangs over the edge.
    var width = seek.clientWidth, thumb = 22;
    var x = thumb / 2 + (at / max) * (width - thumb);
    var half = (peek.offsetWidth || 0) / 2;
    peek.style.left = (Math.max(half, Math.min(width - half, x)) - half) + 'px';
    peek.classList.add('on');
  }

  // The TV sheet: the remote while the TV app is open; otherwise how to open or install it.
  function openTv() {
    openSheet('TV', null, function (body, me) {
      me.remote = true;
      // ── The TV app is open: the film on it, its keys, and the library to send it something else ──
      var on = el('div', 'remote');
      var now = el('div', 'rnow part');
      var rpic = el('div', 'rpic');
      var rname = el('div', 'rname');
      var seek = timeBar();
      var times = el('div', 'rtimes');
      var tAt = el('span'), tLeft = el('span');
      times.appendChild(tAt);
      times.appendChild(tLeft);
      var keys = el('div', 'rkeys');
      function key(cls, label, html, go) {
        var k = el('button', 'rkey ' + cls);
        k.type = 'button';
        k.setAttribute('aria-label', label);
        k.innerHTML = html;
        k.addEventListener('click', go);
        keys.appendChild(k);
        return k;
      }
      key('', 'Back 10 seconds', skipIcon(true, 10), function () { tvSkip(-10); });
      var pp = key('big', 'Pause', I_PAUSE, function () { var p = tvPlaying(); if (p) { tvPause(p.playing); } });
      key('', 'Forward 30 seconds', skipIcon(false, 30), function () { tvSkip(30); });
      var stop = el('button', 'btn small rstop');
      stop.type = 'button';
      stop.innerHTML = '<svg viewBox="0 0 24 24" width="16" height="16" aria-hidden="true"><rect x="6" y="6" width="12" height="12" rx="2.5" fill="currentColor"/></svg>';
      stop.appendChild(el('span', null, 'Stop'));
      stop.addEventListener('click', function () { tvSend({ action: 'stop' }, { stop: true }); });
      // The film in one short row (picture, name, Stop), so the whole remote fits where the sheet opens and the
      // list below it starts in sight.
      var head = el('div', 'rhead');
      head.appendChild(rpic);
      head.appendChild(rname);
      head.appendChild(stop);
      now.appendChild(head);
      var bar = seekBar(seek);
      now.appendChild(bar.box);
      now.appendChild(times);
      now.appendChild(keys);
      var idle = el('div', 'rnone');
      idle.innerHTML = '<svg viewBox="0 0 64 64" width="52" height="52" aria-hidden="true"><rect x="9" y="12" width="46" height="31" rx="7" fill="none" stroke="currentColor" stroke-width="4"/><path d="M23 52h18" fill="none" stroke="currentColor" stroke-width="4" stroke-linecap="round"/></svg>';
      idle.appendChild(el('b', null, 'Pick a film'));
      on.appendChild(now);
      on.appendChild(idle);
      var rest = el('div', 'part');
      rest.appendChild(el('h2', null, 'Play on TV'));
      on.appendChild(rest);
      var list = el('ul', 'rlist');
      // Half-watched films first, the one watched last on top; then the rest as the library shows them.
      var going = data.videos.filter(started).sort(function (a, b) { return (b.watchedAt || 0) - (a.watchedAt || 0); });
      going.concat(data.videos.filter(function (v) { return !started(v); })).forEach(function (v) {
        var li = el('li');
        var row = el('button', 'rrow');
        row.type = 'button';
        row.dataset.id = v.id;
        row.setAttribute('aria-label', 'Play ' + v.title + ' on the TV');
        var t = el('span', 'th');
        if (v.poster) { var img = el('img'); img.alt = ''; img.loading = 'lazy'; img.src = v.poster; t.appendChild(img); }
        row.appendChild(t);
        row.appendChild(el('b', null, v.title));
        if (v.duration) { row.appendChild(el('span', null, started(v) ? left(v.duration - v.position) : clock(v.duration))); }
        row.addEventListener('click', function () { tvPlay(v); body.scrollTo({ top: 0, behavior: 'smooth' }); });
        li.appendChild(row);
        list.appendChild(li);
      });
      rest.appendChild(list);

      // ── The TV app is not open ──
      var off = el('div', 'roff');
      var closed = el('div', 'rnone');
      closed.innerHTML = idle.innerHTML.replace('<b>Pick a film</b>', '');
      closed.appendChild(el('b', null, 'Open Stream on the TV'));
      off.appendChild(closed);
      var how = el('div', 'part');
      how.appendChild(el('h2', null, 'Install'));
      off.appendChild(how);
      var steps = el('ol', 'steps');
      function step(n, words, value) {
        var li = el('li');
        li.appendChild(el('span', 'n', String(n)));
        li.appendChild(el('span', 'w', words));
        if (value) {
          var b = el('button', 'v', value);
          b.type = 'button';
          b.setAttribute('aria-label', 'Copy ' + value);
          b.addEventListener('click', function () {
            if (navigator.clipboard && navigator.clipboard.writeText) { navigator.clipboard.writeText(value).then(function () { toast('Copied'); }, function () {}); }
          });
          li.appendChild(b);
        }
        steps.appendChild(li);
      }
      step(1, 'On the TV, open the Downloader app');
      step(2, 'Type this address', location.host + '/tv.apk');
      step(3, 'Install, open Stream, sign in as', (tvNow && tvNow.account) || 'tv');
      how.appendChild(steps);
      body.appendChild(on);
      body.appendChild(off);

      var dragging = false, shownId = null;
      function showPeek() { peekAt(bar, dragging, shownId); }
      function endDrag() { dragging = false; showPeek(); }
      seek.addEventListener('pointerdown', function () { dragging = true; });
      seek.addEventListener('input', function () {
        dragging = true;
        tAt.textContent = clock(+seek.value);
        seek.style.setProperty('--p', (+seek.max > 0 ? Math.min(100, +seek.value / +seek.max * 100) : 0).toFixed(2) + '%');
        showPeek();
      });
      seek.addEventListener('change', function () {
        endDrag();
        var p = tvPlaying();
        if (p) { tvSend({ action: 'seek', to: +seek.value }, { id: p.id, position: +seek.value, seek: true }); }
      });
      seek.addEventListener('blur', endDrag);
      // A tap that moves nothing sends no change (and iOS never focuses the bar): letting go ends the drag too.
      seek.addEventListener('pointerup', endDrag);
      seek.addEventListener('pointercancel', endDrag);
      me.time = function (at, duration) {
        if (duration > 0) { seek.max = String(Math.round(duration)); }
        if (!dragging) { seek.value = String(Math.round(at)); tAt.textContent = clock(at); }
        tLeft.textContent = duration > 0 ? '-' + clock(Math.max(0, duration - at)) : '';
        seek.style.setProperty('--p', (duration > 0 ? Math.min(100, (dragging ? +seek.value : at) / duration * 100) : 0).toFixed(2) + '%');
      };
      me.draw = function () {
        var online = !!(tvNow && tvNow.online);
        on.hidden = !online;
        off.hidden = online;
        var p = tvPlaying(), v = p && videoOf(p.id);
        var swap = me.drawn && now.hidden !== !v;
        me.drawn = true;
        now.hidden = !v;
        idle.hidden = !!v;
        if (swap && now.animate) { paint(v ? now : idle, [{ show: 0 }, { show: 1 }], QUICK, 'ease-out'); }
        if (v && shownId !== v.id) {
          shownId = v.id;
          rpic.replaceChildren();
          if (v.poster) { var img = el('img'); img.alt = ''; img.src = v.poster; rpic.appendChild(img); }
          rname.textContent = v.title;
          askBoard(v.id, function () { if (me.remote && shownId === v.id) { showPeek(); } });
        }
        if (!v) { shownId = null; }
        if (p) {
          icon(pp, p.playing ? I_PAUSE : I_PLAY);
          pp.setAttribute('aria-label', p.playing ? 'Pause' : 'Play');
          me.time(tvPos(), p.duration);
        }
        list.querySelectorAll('.rrow').forEach(function (r) { r.classList.toggle('on', !!v && r.dataset.id === String(v.id)); });
        var n = body.querySelector('.notice');
        if (n && online && n.dataset.off) { n.remove(); }
      };
      me.draw();
    });
    tvAsk();
  }

  // ── Adding videos ──
  // Cloudflare refuses any request over 100 MB, so a film goes up in slices; 16 MB keeps a slice that breaks
  // off on a weak connection cheap to send again. A slice that broke carries on where the server says it stopped.
  var SLICE = 16 * 1048576;
  var queue = [], sending = false, sentFiles = 0, xhrNow = null, tries = 0;
  function uploadId() {
    var a = new Uint8Array(16);
    crypto.getRandomValues(a);
    return Array.prototype.map.call(a, function (x) { return ('0' + x.toString(16)).slice(-2); }).join('');
  }
  function showUpload(extra) {
    var s = queue[0];
    if ($('up').hidden !== !s) { glide(function () { $('up').hidden = !s; }); }
    if (!s) { $('add-text').textContent = 'Add'; return; }
    var total = sentFiles + queue.length;
    var share = s.file.size ? Math.min(100, (s.held + (extra || 0)) / s.file.size * 100) : 100;
    $('up-name').textContent = s.file.name;
    $('up-count').textContent = total > 1 ? (sentFiles + 1) + ' of ' + total : Math.floor(share) + '%';
    $('up-fill').style.setProperty('--p', share.toFixed(1) + '%');
    $('up-bar').setAttribute('aria-valuenow', Math.floor(share));
    $('add-text').textContent = sending ? Math.floor(share) + '%' : 'Add';
  }
  function stuck(why) {
    sending = false;
    xhrNow = null;
    glide(function () {
      $('up').classList.add('stuck');
      $('up-say').textContent = why;
      $('up-say').hidden = false;
      $('up-retry').hidden = false;
    });
    showUpload();
  }
  function unstick() {
    if (!$('up').classList.contains('stuck')) { return; }
    glide(function () {
      $('up').classList.remove('stuck');
      $('up-say').hidden = true;
      $('up-retry').hidden = true;
    });
  }
  // A file that can never go up (not a video, no room): it leaves the queue, the rest carry on.
  function drop(why) {
    queue.shift();
    problem(why);
    tries = 0;
    next();
  }
  function next() {
    var s = queue[0];
    if (!s) {
      sending = false;
      xhrNow = null;
      sentFiles = 0;
      showUpload();
      return;
    }
    sending = true;
    unstick();
    if (!s.id) { s.id = uploadId(); s.held = 0; }
    showUpload();
    csrfToken(s.fresh).then(function (token) {
      if (queue[0] !== s) { return; }
      var end = Math.min(s.held + SLICE, s.file.size);
      // XHR rather than fetch: it reports how much has gone up, the difference between "working" and "broken".
      var xhr = xhrNow = new XMLHttpRequest();
      xhr.open('PUT', '/api/upload/' + s.id + '?offset=' + s.held + '&size=' + s.file.size);
      xhr.withCredentials = true;
      xhr.setRequestHeader('Content-Type', 'application/octet-stream');
      xhr.setRequestHeader('Accept', 'application/json');
      xhr.setRequestHeader('X-File-Name', encodeURIComponent(s.file.name));
      xhr.setRequestHeader(token.headerName, token.token);
      xhr.upload.onprogress = function (e) { if (e.lengthComputable && xhrNow === xhr) { showUpload(e.loaded); } };
      function again(why) {
        if (xhrNow !== xhr) { return; }
        // Three more goes, a little further apart each time, before handing the choice back.
        if (++tries > 3) { tries = 0; stuck(why); return; }
        setTimeout(function () { if (queue[0] === s && xhrNow === xhr) { next(); } }, 1000 * Math.pow(3, tries - 1));
      }
      xhr.onload = function () {
        if (xhrNow !== xhr) { return; }
        var res = null;
        try { res = JSON.parse(xhr.responseText); } catch (e) { /* handled below */ }
        if (xhr.status === 409 && res && typeof res.received === 'number') { s.held = res.received; again('The upload was interrupted.'); return; }
        if (xhr.status === 401) { stuck('Signed out.'); problem(SIGNED_OUT); return; }
        if (xhr.status === 403) {
          // A token the server no longer knows: once with a fresh one, then it is this account that may not add.
          if (!s.fresh) { s.fresh = true; next(); return; }
          queue.length = 0; sending = false; showUpload(); problem('This account can only watch.'); return;
        }
        if (xhr.status === 415) { drop(s.file.name + ' is not a video.'); return; }
        if (xhr.status === 507) { drop('Not enough room on the server for ' + s.file.name + '.'); return; }
        if (xhr.status < 200 || xhr.status >= 300 || !res) { again('The upload failed (' + xhr.status + ').'); return; }
        tries = 0;
        s.fresh = false;
        if (res.done) {
          queue.shift();
          sentFiles++;
          // The new video shows up at once; its picture follows when the server has read the file.
          load();
        } else if (res.received > s.held) {
          s.held = res.received;
        } else { again('The upload failed.'); return; }   // nothing arrived: never send the same slice forever
        next();
      };
      // A run-out sign-in also lands here (the wall's redirect cannot be followed by an upload), so ask the
      // server once which it is before trying again.
      xhr.onerror = function () {
        if (xhrNow !== xhr) { return; }
        call('/api/csrf', {}).then(function () { again('The upload failed. Check the connection.'); }, function (e) {
          if (e.message === SIGNED_OUT) { stuck('Signed out.'); problem(SIGNED_OUT); } else { again('No connection.'); }
        });
      };
      xhr.send(s.file.slice(s.held, end));
    }).catch(function (e) { stuck(e.message); });
  }
  function addFiles(files) {
    var bad = null;
    Array.prototype.forEach.call(files, function (f) {
      if (data && f.size > data.room) { bad = 'Not enough room on the server for ' + f.name + ' (' + size(Math.max(0, data.room)) + ' free).'; return; }
      queue.push({ file: f, held: 0 });
    });
    problem(bad);
    if (!sending && !$('up').classList.contains('stuck')) { next(); } else { showUpload(); }
  }
  function pick() { $('file').value = ''; $('file').click(); }
  $('add').addEventListener('click', pick);
  $('empty-add').addEventListener('click', pick);
  $('file').addEventListener('change', function () { if (this.files && this.files.length) { addFiles(this.files); } });
  $('up-retry').addEventListener('click', function () { tries = 0; next(); });
  $('up-stop').addEventListener('click', function () {
    // Stops the film that is going up; what is queued behind it carries on.
    var x = xhrNow;
    xhrNow = null;
    if (x) { try { x.abort(); } catch (e) {} }
    queue.shift();
    tries = 0;
    unstick();
    next();
  });
  // Closing the tab half-way through a film: the browser asks first.
  addEventListener('beforeunload', function (e) { if (sending) { e.preventDefault(); e.returnValue = ''; } });
  // Dropping files onto the page adds them, on a computer.
  addEventListener('dragover', function (e) { if (data && data.canEdit && !TV) { e.preventDefault(); } });
  addEventListener('drop', function (e) {
    if (!data || !data.canEdit || TV) { return; }
    e.preventDefault();
    if (e.dataTransfer && e.dataTransfer.files.length) { addFiles(e.dataTransfer.files); }
  });

  // ── Search ──
  var q = $('q');
  q.addEventListener('input', function () { query = q.value; render(); });
  q.addEventListener('keydown', function (e) {
    if (e.isComposing) { return; }
    // Search on the keyboard puts the keyboard away and keeps the results.
    if (e.key === 'Enter') { e.preventDefault(); q.blur(); }
    else if (e.key === 'Escape') { if (q.value) { q.value = ''; query = ''; render(); } else { q.blur(); } }
  });
  $('tv').addEventListener('click', openTv);
  $('hero-open').addEventListener('click', function () { if (heroVideo) { play(heroVideo); } });
  $('hero-play').addEventListener('click', function () { if (heroVideo) { play(heroVideo); } });
  $('hero-tv').addEventListener('click', function () { if (heroVideo) { tvPlay(heroVideo); openTv(); } });
  $('ontv-open').addEventListener('click', openTv);
  $('ontv-pp').addEventListener('click', function () { var p = tvPlaying(); if (p) { tvPause(p.playing); } });

  // ── The TV: one lit tile, moved with the remote's arrows ──
  function stops() { return Array.prototype.slice.call(document.querySelectorAll('#pages .tvnew, #pages .play')).filter(function (b) { return b.offsetParent !== null; }); }
  function firstStop() { return document.querySelector('#pages .play') || document.querySelector('#pages .tvnew'); }
  function focusOn(b, quiet) {
    if (!b) { return; }
    b.focus({ preventScroll: true });
    var pages = $('pages'), all = stops();
    // The top row brings the page's very top back with it; any other row is brought to the middle.
    var r = b.getBoundingClientRect(), first = all[0] ? all[0].getBoundingClientRect() : r;
    if (Math.abs(r.top - first.top) < 4) { pages.scrollTo({ top: 0, behavior: quiet ? 'auto' : 'smooth' }); }
    else { b.scrollIntoView({ block: 'center', behavior: quiet ? 'auto' : 'smooth' }); }
  }
  function move(dir) {
    var all = stops(), cur = document.activeElement;
    if (!all.length) { return; }
    if (all.indexOf(cur) < 0) { focusOn(all[0]); return; }
    var c = cur.getBoundingClientRect(), best = null, bestScore = Infinity;
    all.forEach(function (b) {
      if (b === cur) { return; }
      var r = b.getBoundingClientRect(), score;
      if (dir === 'left' || dir === 'right') {
        // Only along the same row.
        if (Math.min(r.bottom, c.bottom) - Math.max(r.top, c.top) < Math.min(r.height, c.height) / 2) { return; }
        var dx = dir === 'right' ? r.left - c.left : c.left - r.left;
        if (dx <= 1) { return; }
        score = dx;
      } else {
        var dy = dir === 'down' ? r.top - c.top : c.top - r.top;
        if (dy <= 1) { return; }
        // The nearest row first, then the tile most nearly above or below.
        score = dy * 4 + Math.abs((r.left + r.width / 2) - (c.left + c.width / 2));
        if (r.width > c.width * 2 || c.width > r.width * 2) { score = dy * 4; }
      }
      if (score < bestScore) { bestScore = score; best = b; }
    });
    if (best) { focusOn(best); }
  }
  if (TV) {
    document.addEventListener('keydown', function (e) {
      if (player) { return; }
      var dir = { ArrowLeft: 'left', ArrowRight: 'right', ArrowUp: 'up', ArrowDown: 'down' }[e.key];
      if (dir) { e.preventDefault(); move(dir); return; }
      if (e.key === 'Enter' || e.keyCode === 23) {
        var a = document.activeElement;
        if (a && a.click && stops().indexOf(a) >= 0) { e.preventDefault(); a.click(); }
      }
    });
    // Coming back to the TV after a while: the library is asked for again.
    setInterval(function () { if (!player && document.visibilityState === 'visible') { load(); } }, 60000);
  }

  // A newer TV app than the one running: one button above the library installs it.
  var updating = '';
  function drawTvNew() {
    var old = document.querySelector('.tvnew');
    var have = 0;
    try { have = bridge && bridge.version ? +bridge.version() : 0; } catch (e) {}
    var want = TV && bridge && bridge.update && data.tvApp && data.tvApp.code > have;
    if (!want) { if (old) { old.remove(); } return; }
    var b = old || el('button', 'tvnew');
    b.type = 'button';
    b.innerHTML = svg('M12 4v11m0 0-4-4m4 4 4-4M5 19h14', 24, 2.1);
    b.appendChild(el('b', null, updating || 'Update the app'));
    b.appendChild(el('span', null, 'Version ' + data.tvApp.name));
    if (!old) {
      b.addEventListener('click', function () {
        updating = 'Downloading';
        drawTvNew();
        try { bridge.update(location.origin + '/tv.apk'); } catch (e) { updating = ''; drawTvNew(); }
      });
      $('pages').insertBefore(b, $('pages').firstChild);
    }
  }

  // What the TV app calls: its player reporting where the film stands, its Back button, and an update's progress.
  window.streamTv = {
    progress: function (id, position, duration) {
      saveLeft(id, position, duration, false);
      place(id, position, duration, false);
      tvRow();
    },
    closed: function (id, position, duration, ended) {
      var pos = ended && duration > 0 ? duration : position;
      saveLeft(id, pos, duration, false).then(function () { setTimeout(load, 300); });
      noteLeft(id, pos, duration, !!ended);
    },
    // A film chosen in the TV's "Continue watching" row.
    resume: function (id) {
      resumeId = String(id);
      resumeAsked();
    },
    // Back on the remote: true when the page had something to close; otherwise the app leaves.
    back: function () {
      if (player) { player.shut(false); return true; }
      return false;
    },
    updateState: function (state, percent) {
      updating = state === 'downloading' ? 'Downloading ' + Math.round(percent || 0) + '%' : state === 'installing' ? 'Installing' : state === 'failed' ? 'Update failed. Try again' : '';
      if (data) { drawTvNew(); }
    },
    // What the TV's player is doing (id null: nothing), passed on so the owner's phone can show it.
    state: function (id, position, duration, playing) {
      tvLast = id == null ? null : { id: +id, position: position, duration: duration, playing: !!playing };
      tvTell();
    },
    // The app left the screen (Home, the TV asleep) or came back: the line to the phone closes and opens with it.
    away: function (gone) {
      tvAway = !!gone;
      // Back: a new key, so the "gone" sent for the old one, if it arrives late, cannot close this line.
      if (!gone) { tvWait = 0; tvKey = null; tvListen(); return; }
      clearTimeout(tvAgain);
      if (tvLine) { tvLine.close(); tvLine = null; }
      if (tvKey) { request('POST', '/api/tv/state', { tv: tvKey, gone: true }).catch(function () {}); }
    }
  };

  // ── The TV listens for the phone ──
  // TV apps from 1.1 on (they can be steered from the page: StreamTV.control) keep a line open to the server while
  // they are on screen. The phone's presses arrive down it; what the player does goes back up as it happens.
  var tvKey = null, tvLine = null, tvWait = 0, tvAgain = null, tvAway = false, tvLast = null;
  function tvListen() {
    clearTimeout(tvAgain);
    if (!TV || !bridge || !bridge.control || tvAway || tvLine || !window.EventSource) { return; }
    if (!tvKey) { tvKey = uploadId().slice(0, 16); }
    var v = 0;
    try { v = +bridge.version() || 0; } catch (e) {}
    var line = tvLine = new EventSource('/api/tv/listen?tv=' + tvKey + '&v=' + v);
    line.addEventListener('hello', function () { tvWait = 0; tvTell(); });
    line.addEventListener('command', function (e) {
      var c = null;
      try { c = JSON.parse(e.data); } catch (x) {}
      if (c) { tvDo(c); }
    });
    line.onerror = function () {
      // Still connecting: the browser tries again by itself. Closed for good (refused, signed out): later, by hand.
      if (line.readyState !== 2 || tvLine !== line) { return; }
      tvLine = null;
      tvWait = Math.min(30000, tvWait ? tvWait * 2 : 2000);
      tvAgain = setTimeout(tvListen, tvWait);
    };
  }
  // One report at a time, the newest sent next: two in flight can land in either order, and a "playing" landing
  // after the "stopped" left the phone showing a film the TV had closed.
  var tvTelling = 0, tvTellAgain = false;
  function tvTell() {
    if (!tvKey || tvAway) { return; }
    // A report stuck for 8 s (a dead connection) no longer holds the next one back.
    if (tvTelling && Date.now() - tvTelling < 8000) { tvTellAgain = true; return; }
    var mine = tvTelling = Date.now();
    tvTellAgain = false;
    var s = tvLast || {};
    function next() { if (tvTelling !== mine) { return; } tvTelling = 0; if (tvTellAgain) { tvTell(); } }
    request('POST', '/api/tv/state', { tv: tvKey, id: s.id == null ? null : s.id, position: s.position, duration: s.duration, playing: !!s.playing })
      .then(next, next);
  }
  function tvDo(c) {
    if (c.action === 'play') {
      // The library asked for again first, so the film starts where it was last left, on any screen.
      load().then(function () { var v = videoOf(c.id); if (v) { play(v); } });
      return;
    }
    try { bridge.control(String(c.action), typeof c.to === 'number' ? c.to : -1); } catch (e) {}
  }

  // ── Start ──
  drawKept();
  load();
  tvListen();
  // The token every change needs is fetched ahead, so the first save of a film's place is not held up by it.
  var opened = window.osmosisStartDone || Promise.resolve();
  opened.then(function () { setTimeout(function () { if (data && (data.canWatch || data.canEdit)) { csrfToken().catch(function () {}); } }, 1500); });
})();
