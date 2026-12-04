package com.castbrowser

/**
 * Runs at document start in every frame (including the cross-site iframes most video sites use).
 * When a real video starts playing, it pauses it and reports the video, its <track> subtitles and
 * any JW Player config to the app, which then opens its own player.
 */
object InjectedScript {
    val JS = """
(function () {
  if (window.__castBrowserInjected) return;
  window.__castBrowserInjected = true;
  var forced = true;

  function bridge() { return window.CastBridge; }
  function send(obj) {
    try {
      obj.frame = location.href;
      var b = bridge();
      if (b) b.postMessage(JSON.stringify(obj));
    } catch (e) {}
  }
  var origFetch = window.fetch ? window.fetch.bind(window) : null;

  function toB64(buf) {
    var bytes = new Uint8Array(buf), parts = [], chunk = 0x8000;
    for (var i = 0; i < bytes.length; i += chunk) {
      parts.push(String.fromCharCode.apply(null, bytes.subarray(i, i + chunk)));
    }
    return btoa(parts.join(''));
  }

  // The app asks this frame to download something, so the request is exactly what the
  // page's own player would send (same origin, Referer, cookies, browser fingerprint).
  function doFetch(m) {
    var headers = {};
    if (m.range) headers['Range'] = m.range;
    function done(status, type, range, url, b64) {
      try {
        bridge().postMessage('R|' + m.id + '|' + status + '|' + encodeURIComponent(type || '') + '|' +
          encodeURIComponent(range || '') + '|' + encodeURIComponent(url || '') + '|' + (b64 || ''));
      } catch (e) {}
    }
    if (!origFetch) { done(0, 'no fetch', '', '', ''); return; }
    origFetch(m.url, { headers: headers, credentials: 'same-origin' })
      .then(function (r) {
        return r.arrayBuffer().then(function (buf) {
          done(r.status, r.headers.get('content-type'), r.headers.get('content-range'), r.url, toB64(buf));
        });
      })
      .catch(function (e) { done(0, String((e && e.message) || e), '', '', ''); });
  }

  try {
    var b0 = bridge();
    if (b0) b0.onmessage = function (ev) {
      var d = ev.data;
      if (d === '1' || d === '0') { forced = (d === '1'); return; }
      if (typeof d === 'string' && d.charAt(0) === '{') {
        try { var m = JSON.parse(d); if (m.op === 'fetch') doFetch(m); } catch (e) {}
      }
    };
  } catch (e) {}
  send({ type: 'hello' });

  function abs(u) { try { return new URL(u, location.href).href; } catch (e) { return u || ''; } }

  function pushTrack(out, url, label, lang) {
    if (!url) return;
    var low = String(url).toLowerCase();
    if (low.indexOf('thumb') >= 0 || low.indexOf('sprite') >= 0) return;
    out.push({ url: abs(url), label: label || lang || 'Subtitle', lang: lang || '' });
  }

  function tracksOf(v) {
    var out = [];
    try {
      var ts = v.querySelectorAll('track');
      for (var i = 0; i < ts.length; i++) {
        var t = ts[i];
        var k = (t.kind || 'subtitles').toLowerCase();
        if (k === 'metadata' || k === 'chapters' || k === 'descriptions') continue;
        pushTrack(out, t.src, t.label, t.srclang);
      }
    } catch (e) {}
    return out;
  }

  function jwItem() {
    try {
      if (typeof window.jwplayer === 'function') {
        var p = window.jwplayer();
        if (p && p.getPlaylistItem) return p.getPlaylistItem();
      }
    } catch (e) {}
    return null;
  }

  function handle(v) {
    if (!v || v.tagName !== 'VIDEO' || !forced) return;
    var now = Date.now();
    if (v.__cbLast && now - v.__cbLast < 1500) return;
    // Muted autoplay before you touched the page = background preview, leave it alone.
    var active = navigator.userActivation ? navigator.userActivation.hasBeenActive : true;
    if (v.muted && !active) return;
    // Short clips are almost always ads or previews.
    if (isFinite(v.duration) && v.duration > 0 && v.duration < 40) return;
    v.__cbLast = now;

    var src = v.currentSrc || v.src || '';
    var out = {
      type: 'play',
      src: (src && src.indexOf('blob:') !== 0 && src.indexOf('data:') !== 0) ? abs(src) : '',
      tracks: tracksOf(v),
      title: document.title || ''
    };
    var it = jwItem();
    if (it) {
      if (it.file && !out.src) out.jwFile = abs(it.file);
      if (it.sources && it.sources.length && !out.src && !out.jwFile) out.jwFile = abs(it.sources[0].file);
      var jt = it.tracks || [];
      for (var i = 0; i < jt.length; i++) {
        var k = (jt[i].kind || 'captions').toLowerCase();
        if (k === 'captions' || k === 'subtitles') pushTrack(out.tracks, jt[i].file, jt[i].label, jt[i].language);
      }
      if (it.title) out.title = it.title;
    }
    try { v.pause(); } catch (e) {}
    send(out);
  }

  document.addEventListener('play', function (ev) { handle(ev.target); }, true);

  // Videos inside shadow DOM don't send 'play' to the document, so also watch play() calls.
  try {
    var origPlay = HTMLMediaElement.prototype.play;
    HTMLMediaElement.prototype.play = function () {
      var self = this;
      var r = origPlay.apply(this, arguments);
      try { if (self.tagName === 'VIDEO') setTimeout(function () { if (!self.paused) handle(self); }, 0); } catch (e) {}
      return r;
    };
  } catch (e) {}

  // Watch what the page's own player downloads. Playlists are recognised by their content
  // ("#EXTM3U"), not their name, and sent to the app together with the body, so the app has
  // the exact playlist the player got. 16-byte responses are HLS decryption keys.
  function head7(txt, ab) {
    if (txt != null) return String(txt).slice(0, 7);
    if (ab && ab.byteLength >= 7) return String.fromCharCode.apply(null, new Uint8Array(ab, 0, 7));
    return '';
  }
  function classify(u, st, ct, txt, ab) {
    try {
      if (!u || String(u).indexOf('http') !== 0) return;
      if (head7(txt, ab) === '#EXTM3U') {
        var body = txt != null ? String(txt) : new TextDecoder().decode(ab);
        send({ type: 'net', url: u, status: st, ct: ct || '', kind: 'playlist', body: body });
      } else if (ab && ab.byteLength === 16 && st >= 200 && st < 300) {
        send({ type: 'net', url: u, status: st, ct: ct || '', kind: 'key', body: toB64(ab) });
      } else if (st >= 400 || st === 0 || /m3u8|\.key|\.ts(\?|$)/i.test(u)) {
        send({ type: 'net', url: u, status: st, ct: ct || '', kind: 'other',
               size: ab ? ab.byteLength : (txt ? String(txt).length : 0) });
      }
    } catch (e) {}
  }
  try {
    var XO = XMLHttpRequest.prototype.open, XS = XMLHttpRequest.prototype.send;
    XMLHttpRequest.prototype.open = function (m, u) { this.__cbUrl = abs(u); return XO.apply(this, arguments); };
    XMLHttpRequest.prototype.send = function () {
      var x = this;
      try {
        x.addEventListener('loadend', function () {
          try {
            var rt = x.responseType, txt = null, ab = null;
            if (rt === '' || rt === 'text') txt = x.responseText;
            else if (rt === 'arraybuffer') ab = x.response;
            classify(x.responseURL || x.__cbUrl, x.status, x.getResponseHeader('content-type'), txt, ab);
          } catch (e) {}
        });
      } catch (e) {}
      return XS.apply(this, arguments);
    };
  } catch (e) {}
  try {
    if (origFetch) {
      window.fetch = function (input, init) {
        var p = origFetch(input, init);
        try {
          var url = abs(typeof input === 'string' ? input : (input && input.url));
          p.then(function (r) {
            try {
              var ct = r.headers.get('content-type') || '';
              var len = +(r.headers.get('content-length') || 0);
              if (/m3u8/i.test(url) || ((!len || len < 2000000) && /mpegurl|text|octet|json/i.test(ct))) {
                r.clone().arrayBuffer().then(function (ab) { classify(url, r.status, ct, null, ab); }, function () {});
              } else {
                classify(url, r.status, ct, null, null);
              }
            } catch (e) {}
          }, function () { classify(url, 0, '', null, null); });
        } catch (e) {}
        return p;
      };
    }
  } catch (e) {}

  // hls.js: report the playlist it loads, even when the URL doesn't end in .m3u8.
  var hooked = false;
  function hookHls() {
    try {
      if (!hooked && window.Hls && window.Hls.prototype && window.Hls.prototype.loadSource) {
        var o = window.Hls.prototype.loadSource;
        window.Hls.prototype.loadSource = function (u) {
          send({ type: 'media', url: abs(u), kind: 'HLS' });
          return o.apply(this, arguments);
        };
        hooked = true;
      }
    } catch (e) {}
  }
  hookHls();
  var n = 0;
  var iv = setInterval(function () { hookHls(); if (hooked || ++n > 60) clearInterval(iv); }, 500);
})();
""".trimIndent()
}
