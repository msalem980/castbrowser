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
  try {
    var b0 = bridge();
    if (b0) b0.onmessage = function (ev) { forced = (ev.data === '1'); };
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
