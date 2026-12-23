(function () {
  if (window.__clintVt) return;
  var B = window.ClintVideoBridge;
  if (!B) return;
  var isTop = window === window.top;
  var TAKE_SITE = true;
  var rid = Math.random().toString(36).slice(2);
  var seq = 0, cand = null, candId = "", act = null, lastAct = null, pinned = false, saved = null, fit = "fit", timer = 0, scrollTimer = 0, scrolling = false, last = "";
  var want = "play", resumeTimer = 0;
  var nativePlay = HTMLMediaElement.prototype.play;
  var nativePause = HTMLMediaElement.prototype.pause;
  var CSS = "video[data-clint-vt]{position:fixed!important;left:0!important;top:0!important;right:0!important;bottom:0!important;width:100%!important;height:100%!important;min-width:0!important;min-height:0!important;max-width:none!important;max-height:none!important;margin:0!important;padding:0!important;box-sizing:border-box!important;transform:none!important;z-index:2147483647!important;background:#000!important;object-fit:contain!important;visibility:visible!important;opacity:1!important}" +
    "video[data-clint-vt=fill]{object-fit:fill!important}" +
    "video[data-clint-vt=cover]{object-fit:cover!important}" +
    "video[data-clint-vt=none]{object-fit:none!important}" +
    "video[data-clint-vt=r169]{object-fit:fill!important;padding:max(0px,calc((var(--cvt-h,100vh) - var(--cvt-w,100vw) * 0.5625)/2)) max(0px,calc((var(--cvt-w,100vw) - var(--cvt-h,100vh) * 1.7778)/2))!important}" +
    "video[data-clint-vt=r43]{object-fit:fill!important;padding:max(0px,calc((var(--cvt-h,100vh) - var(--cvt-w,100vw) * 0.75)/2)) max(0px,calc((var(--cvt-w,100vw) - var(--cvt-h,100vh) * 1.3333)/2))!important}" +
    "html[data-clint-vt-pin] video[data-clint-vt]{left:var(--cvt-l,0px)!important;top:var(--cvt-t,0px)!important;width:var(--cvt-w,100%)!important;height:var(--cvt-h,100%)!important;right:auto!important;bottom:auto!important}" +
    "html[data-clint-vt-pin],html[data-clint-vt-pin] body{background:#000!important}" +
    "html[data-clint-vt-solo] *{visibility:hidden!important}" +
    "html[data-clint-vt-solo] video[data-clint-vt]{visibility:visible!important}" +
    "[data-clint-vt-anc]{transform:none!important;translate:none!important;scale:none!important;rotate:none!important;filter:none!important;backdrop-filter:none!important;perspective:none!important;contain:none!important;will-change:auto!important;content-visibility:visible!important;clip-path:none!important;mask:none!important}";
  var sheet = null, styleEl = null;
  var blur = null;
  var subs = new WeakMap();
  var THUMB_RE = /thumb|thumbnail|sprite|storyboard|scrub|trickplay|preview|\.bif\b/i;
  var IMG_RE = /\.(?:jpe?g|png|webp|gif|avif|bmp)(?:[?#]|$)|#xywh=/i;
  var thumbTimer = 0, thumbCanvas = null, thumbCtx = null, thumbSrc = "", thumbTainted = false, thumbCount = 0;
  var thumbBuckets = {}, lastThumbSig = "";

  function absUrl(u) {
    if (!u || typeof u !== "string") return "";
    var s = u.trim();
    if (!s || /^(blob|data|javascript|about):/i.test(s)) return "";
    try {
      var r = new URL(s, document.baseURI);
      return r.protocol === "http:" || r.protocol === "https:" ? r.href : "";
    } catch (e) { return ""; }
  }

  function pushThumbUrl(out, seen, raw) {
    var u = absUrl(raw);
    if (!u || seen[u] || out.length >= 12) return;
    seen[u] = 1;
    out.push(u);
  }

  function collectThumbTracks(v) {
    var out = [], seen = {};
    try {
      var els = v.getElementsByTagName("track");
      for (var i = 0; i < els.length; i++) {
        var el = els[i];
        var kind = (el.getAttribute("kind") || "").toLowerCase();
        var src = el.getAttribute("src") || el.src || "";
        var label = el.getAttribute("label") || "";
        if (kind === "thumbnails" || kind === "metadata" || THUMB_RE.test(src + " " + label)) {
          pushThumbUrl(out, seen, src);
        }
      }
    } catch (e) {}
    try {
      var jw = window.jwplayer;
      if (typeof jw === "function") {
        for (var j = 0; j < 4; j++) {
          var p = jw(j);
          if (!p) break;
          var cfg = typeof p.getConfig === "function" ? p.getConfig() : null;
          var list = (cfg && cfg.tracks) || [];
          for (var k = 0; k < list.length; k++) {
            var tr = list[k];
            if (tr && (String(tr.kind || "").toLowerCase() === "thumbnails" || THUMB_RE.test((tr.file || "") + " " + (tr.label || "")))) {
              pushThumbUrl(out, seen, tr.file);
            }
          }
          var pl = typeof p.getPlaylist === "function" ? p.getPlaylist() : null;
          if (pl && pl.length) {
            for (var m = 0; m < pl.length && m < 10; m++) {
              var tracks = pl[m] && pl[m].tracks;
              if (!tracks) continue;
              for (var n = 0; n < tracks.length; n++) {
                var ptr = tracks[n];
                if (ptr && (String(ptr.kind || "").toLowerCase() === "thumbnails" || THUMB_RE.test((ptr.file || "") + " " + (ptr.label || "")))) {
                  pushThumbUrl(out, seen, ptr.file);
                }
              }
            }
          }
        }
      }
    } catch (e) {}
    try {
      var vjs = window.videojs;
      var players = vjs && typeof vjs.getPlayers === "function" ? vjs.getPlayers() : null;
      if (players) {
        var keys = Object.keys(players);
        for (var q = 0; q < keys.length && q < 4; q++) {
          var vpl = players[keys[q]];
          var opts = vpl && vpl.options_;
          if (opts && opts.tracks) {
            for (var r = 0; r < opts.tracks.length; r++) {
              var ot = opts.tracks[r];
              if (ot && (String(ot.kind || "").toLowerCase() === "thumbnails" || THUMB_RE.test((ot.src || "") + " " + (ot.label || "")))) {
                pushThumbUrl(out, seen, ot.src);
              }
            }
          }
        }
      }
    } catch (e) {}
    try {
      var plyr = window.player;
      if (plyr && plyr.config && plyr.config.previewThumbnails && plyr.config.previewThumbnails.src) {
        var psrc = plyr.config.previewThumbnails.src;
        if (typeof psrc === "string") pushThumbUrl(out, seen, psrc);
        else if (Array.isArray(psrc)) {
          for (var s = 0; s < psrc.length; s++) pushThumbUrl(out, seen, psrc[s]);
        }
      }
    } catch (e) {}
    try {
      if (window.performance && typeof window.performance.getEntriesByType === "function") {
        var entries = window.performance.getEntriesByType("resource");
        var start = Math.max(0, entries.length - 250);
        for (var eIdx = start; eIdx < entries.length; eIdx++) {
          var name = entries[eIdx] && entries[eIdx].name;
          if (!name || typeof name !== "string") continue;
          if (THUMB_RE.test(name) && /\.(?:vtt|bif|json)(?:[?#]|$)/i.test(name)) {
            pushThumbUrl(out, seen, name);
          } else if (/\.(?:vtt)(?:[?#]|$)/i.test(name) && THUMB_RE.test(name)) {
            pushThumbUrl(out, seen, name);
          }
        }
      }
    } catch (e) {}
    return out;
  }

  function resolveCuePayload(payload, baseUrl) {
    var m = payload.match(/#xywh=[^\s]*/i);
    var rawUrl = m ? payload.slice(0, m.index).trim() : payload.split("#")[0].trim();
    var frag = m ? m[0] : "";
    if (!rawUrl || /^(blob|data|javascript|about):/i.test(rawUrl)) return payload;
    try {
      return new URL(rawUrl, baseUrl || document.baseURI).href.split("#")[0] + frag;
    } catch (e) {
      return payload;
    }
  }

  function collectThumbCues(v) {
    var out = [];
    try {
      for (var i = 0; i < v.textTracks.length; i++) {
        var t = v.textTracks[i];
        if (!t || (t.kind !== "metadata" && t.kind !== "thumbnails")) continue;
        var cues = t.cues;
        if (!cues || !cues.length) continue;
        var base = absUrl(trackSrc(v, t)) || document.baseURI;
        var imgCount = 0;
        var limit = Math.min(cues.length, 1200);
        var buf = [];
        for (var j = 0; j < limit; j++) {
          var c = cues[j];
          var txt = c && typeof c.text === "string" ? c.text.trim() : "";
          if (!txt) continue;
          if (IMG_RE.test(txt)) imgCount++;
          buf.push([c.startTime, c.endTime, resolveCuePayload(txt, base)]);
        }
        if (buf.length && imgCount * 2 >= buf.length) {
          out = buf;
          break;
        }
      }
    } catch (e) {}
    return out;
  }

  function resetPassiveThumb(src) {
    if (src === thumbSrc) return;
    thumbSrc = src;
    thumbTainted = false;
    thumbCount = 0;
    thumbBuckets = {};
    lastThumbSig = "";
  }

  function capturePassiveThumb() {
    var v = act;
    if (!v || !B.thumbFrame || thumbTainted || thumbCount >= 180) return;
    if (v.paused || v.ended || v.readyState < 2 || !(v.videoWidth > 0) || !(v.videoHeight > 0)) return;
    var dur = v.duration;
    if (!isFinite(dur) || dur <= 0) return;
    var src = v.currentSrc || v.src || "";
    resetPassiveThumb(src);
    if (thumbTainted) return;
    var step = dur <= 5400 ? 1 : 2;
    var bucket = Math.floor((v.currentTime || 0) / step) * step;
    if (thumbBuckets[bucket]) return;
    try {
      var w = 192;
      var h = Math.max(1, Math.round(w * v.videoHeight / v.videoWidth));
      if (h > 192) { h = 192; w = Math.max(1, Math.round(h * v.videoWidth / v.videoHeight)); }
      if (!thumbCanvas) {
        thumbCanvas = document.createElement("canvas");
        thumbCtx = thumbCanvas.getContext("2d");
      }
      if (!thumbCtx) return;
      if (thumbCanvas.width !== w) thumbCanvas.width = w;
      if (thumbCanvas.height !== h) thumbCanvas.height = h;
      thumbCtx.drawImage(v, 0, 0, w, h);
      var dataUrl = thumbCanvas.toDataURL("image/jpeg", 0.58);
      if (dataUrl && dataUrl.length < 160000) {
        thumbBuckets[bucket] = 1;
        thumbCount++;
        B.thumbFrame(Math.round(bucket * 1000), dataUrl);
      }
    } catch (e) {
      thumbTainted = true;
    }
  }

  var audioEngine = null;

  function findHlsInstance(v) {
    var keys = ["hls", "hlsPlayer", "hlsInstance", "__hls__", "_hls"];
    var i, obj;
    for (i = 0; i < keys.length; i++) {
      try {
        obj = window[keys[i]];
        if (obj && obj.audioTracks && typeof obj.audioTrack === "number") return obj;
      } catch (e) {}
    }
    var el = v;
    for (var depth = 0; el && depth < 8; depth++) {
      for (i = 0; i < keys.length; i++) {
        try {
          obj = el[keys[i]];
          if (obj && obj.audioTracks && typeof obj.audioTrack === "number") return obj;
        } catch (e) {}
      }
      try {
        if (el.player && el.player.hls && el.player.hls.audioTracks && typeof el.player.hls.audioTrack === "number") {
          return el.player.hls;
        }
      } catch (e) {}
      el = el.parentElement;
    }
    try {
      if (window.player && window.player.hls && window.player.hls.audioTracks) return window.player.hls;
      if (window.art && window.art.hls && window.art.hls.audioTracks) return window.art.hls;
    } catch (e) {}
    try {
      var vjs = window.videojs;
      var players = vjs && typeof vjs.getPlayers === "function" ? vjs.getPlayers() : null;
      if (players) {
        var pkeys = Object.keys(players);
        for (i = 0; i < pkeys.length && i < 6; i++) {
          var p = players[pkeys[i]];
          var tech = p && typeof p.tech === "function" ? p.tech(true) : null;
          var h = tech && ((tech.vhs && tech.vhs.playlists) ? null : tech.hls || tech.hls_);
          if (h && h.audioTracks && typeof h.audioTrack === "number") return h;
        }
      }
    } catch (e) {}
    return null;
  }

  function findShakaInstance(v) {
    var candidates = [window.shakaPlayer, window.player, v && v.shaka, v && v.shakaPlayer];
    var el = v;
    for (var d = 0; el && d < 6; d++) {
      candidates.push(el.shaka, el.shakaPlayer, el.player);
      el = el.parentElement;
    }
    for (var i = 0; i < candidates.length; i++) {
      var p = candidates[i];
      try {
        if (p && typeof p.getAudioLanguagesAndRoles === "function" && typeof p.selectAudioLanguage === "function") {
          return p;
        }
      } catch (e) {}
    }
    return null;
  }

  function findDashInstance(v) {
    var candidates = [window.dashPlayer, window.dash, window.player, v && v.dash];
    var el = v;
    for (var d = 0; el && d < 6; d++) {
      candidates.push(el.dash, el.dashPlayer, el.player);
      el = el.parentElement;
    }
    for (var i = 0; i < candidates.length; i++) {
      var p = candidates[i];
      try {
        if (p && typeof p.getTracksFor === "function" && typeof p.setCurrentTrack === "function") {
          return p;
        }
      } catch (e) {}
    }
    return null;
  }

  function collectAudioTracks(v) {
    audioEngine = null;
    var out = [], i;

    // 1. Native HTML5 video.audioTracks
    try {
      if (v.audioTracks && v.audioTracks.length > 1) {
        for (i = 0; i < v.audioTracks.length; i++) {
          var nt = v.audioTracks[i];
          out.push({ i: i, l: String(nt.label || ""), g: String(nt.language || ""), on: !!nt.enabled });
        }
        audioEngine = { kind: "native", ref: v.audioTracks };
        return out;
      }
    } catch (e) {}

    // 2. HLS.js (used by FlyStream, yflix, ArtPlayer, Plyr, custom React players)
    try {
      var hls = findHlsInstance(v);
      if (hls && hls.audioTracks && hls.audioTracks.length > 1) {
        var cur = hls.audioTrack;
        for (i = 0; i < hls.audioTracks.length; i++) {
          var ht = hls.audioTracks[i];
          out.push({ i: i, l: String(ht.name || ht.label || ""), g: String(ht.lang || ""), on: i === cur });
        }
        audioEngine = { kind: "hls", ref: hls };
        return out;
      }
    } catch (e) {}

    // 3. JWPlayer
    try {
      var jw = window.jwplayer;
      if (typeof jw === "function") {
        for (i = 0; i < 6; i++) {
          var jp = jw(i);
          if (!jp || typeof jp.getAudioTracks !== "function") break;
          var jts = jp.getAudioTracks() || [];
          if (jts.length > 1) {
            var jcur = typeof jp.getCurrentAudioTrack === "function" ? jp.getCurrentAudioTrack() : 0;
            for (var j = 0; j < jts.length; j++) {
              var jt = jts[j] || {};
              out.push({ i: j, l: String(jt.name || jt.label || ""), g: String(jt.language || ""), on: j === jcur });
            }
            audioEngine = { kind: "jw", ref: jp };
            return out;
          }
        }
      }
    } catch (e) {}

    // 4. Video.js
    try {
      var vjs = window.videojs;
      var players = vjs && typeof vjs.getPlayers === "function" ? vjs.getPlayers() : null;
      if (players) {
        var pkeys = Object.keys(players);
        for (i = 0; i < pkeys.length && i < 6; i++) {
          var vp = players[pkeys[i]];
          var vat = vp && typeof vp.audioTracks === "function" ? vp.audioTracks() : null;
          if (vat && vat.length > 1) {
            for (var k = 0; k < vat.length; k++) {
              var vt = vat[k];
              out.push({ i: k, l: String(vt.label || ""), g: String(vt.language || ""), on: !!vt.enabled });
            }
            audioEngine = { kind: "native", ref: vat };
            return out;
          }
        }
      }
    } catch (e) {}

    // 5. Shaka Player
    try {
      var shaka = findShakaInstance(v);
      if (shaka) {
        var slist = shaka.getAudioLanguagesAndRoles() || [];
        if (slist.length > 1) {
          var activeLang = "", activeRole = "";
          if (typeof shaka.getVariantTracks === "function") {
            var variants = shaka.getVariantTracks() || [];
            for (i = 0; i < variants.length; i++) {
              if (variants[i] && variants[i].active) {
                activeLang = variants[i].language || "";
                activeRole = (variants[i].roles && variants[i].roles[0]) || "";
                break;
              }
            }
          }
          for (i = 0; i < slist.length; i++) {
            var item = slist[i] || {};
            var lang = String(item.language || "");
            var role = String(item.role || "");
            out.push({ i: i, l: String(item.label || role || ""), g: lang, on: lang === activeLang && (!activeRole || role === activeRole) });
          }
          audioEngine = { kind: "shaka", ref: shaka, list: slist };
          return out;
        }
      }
    } catch (e) {}

    // 6. dash.js
    try {
      var dash = findDashInstance(v);
      if (dash) {
        var dts = dash.getTracksFor("audio") || [];
        if (dts.length > 1) {
          var dcur = typeof dash.getCurrentTrackFor === "function" ? dash.getCurrentTrackFor("audio") : null;
          for (i = 0; i < dts.length; i++) {
            var dt = dts[i] || {};
            var label = dt.labels && dt.labels[0] && dt.labels[0].text ? dt.labels[0].text : (dt.label || "");
            out.push({ i: i, l: String(label || ""), g: String(dt.lang || ""), on: dcur === dt || (dcur && dt.id !== undefined && dcur.id === dt.id) });
          }
          audioEngine = { kind: "dash", ref: dash, list: dts };
          return out;
        }
      }
    } catch (e) {}

    return out;
  }

  function switchAudioTrack(idx) {
    var eng = audioEngine;
    if (!eng || idx < 0) return;
    try {
      if (eng.kind === "native") {
        for (var i = 0; i < eng.ref.length; i++) eng.ref[i].enabled = (i === idx);
      } else if (eng.kind === "hls") {
        eng.ref.audioTrack = idx;
      } else if (eng.kind === "jw") {
        eng.ref.setCurrentAudioTrack(idx);
      } else if (eng.kind === "shaka") {
        var item = eng.list && eng.list[idx];
        if (item) eng.ref.selectAudioLanguage(item.language || "", item.role || "");
      } else if (eng.kind === "dash") {
        var tr = eng.list && eng.list[idx];
        if (tr) eng.ref.setCurrentTrack(tr);
      }
    } catch (e) {}
    setTimeout(push, 250);
  }

  function ownTrack(v) {
    var o = subs.get(v);
    return o ? o.t : null;
  }

  function setOwnSub(v, data) {
    var o = subs.get(v);
    if (!o) {
      if (!data) return;
      o = { t: v.addTextTrack("subtitles", "", ""), id: "" };
      subs.set(v, o);
    }
    var t = o.t;
    o.id = "";
    t.mode = "hidden";
    try { while (t.cues && t.cues.length) t.removeCue(t.cues[0]); } catch (e) {}
    if (!data) { t.mode = "disabled"; return; }
    var list = data.c || [];
    for (var i = 0; i < list.length; i++) {
      var c = list[i];
      try { t.addCue(new VTTCue(c[0], c[1], c[2])); } catch (e) {}
    }
    o.id = String(data.id || "");
    t.mode = "showing";
  }

  function ownSubId(v) {
    var o = subs.get(v);
    return o && o.id && o.t.mode === "showing" ? o.id : "";
  }

  function trackSrc(v, k) {
    var els = v.getElementsByTagName("track");
    for (var i = 0; i < els.length; i++) if (els[i].track === k) return els[i].src || "";
    return "";
  }

  function pageSubs(v, on) {
    var own = ownTrack(v);
    for (var j = 0; j < v.textTracks.length; j++) {
      var t = v.textTracks[j];
      if (t === own || (t.kind !== "subtitles" && t.kind !== "captions")) continue;
      t.mode = j === on ? "showing" : "disabled";
    }
  }

  function ensureCss() {
    try {
      if (!sheet) {
        sheet = new CSSStyleSheet();
        sheet.replaceSync(CSS);
      }
      var list = Array.prototype.slice.call(document.adoptedStyleSheets);
      if (list.indexOf(sheet) < 0) document.adoptedStyleSheets = list.concat([sheet]);
      return;
    } catch (e) {}
    try {
      if (styleEl && styleEl.isConnected) return;
      styleEl = document.createElement("style");
      styleEl.textContent = CSS;
      (document.head || document.documentElement).appendChild(styleEl);
    } catch (e) {}
  }

  function call(m, a) {
    try { B[m](a); } catch (e) {}
  }

  function fsEl() {
    return document.fullscreenElement || document.mozFullScreenElement || null;
  }

  function visible(v) {
    var r = v.getBoundingClientRect();
    var w = Math.min(r.right, window.innerWidth) - Math.max(r.left, 0);
    var h = Math.min(r.bottom, window.innerHeight) - Math.max(r.top, 0);
    return w > 0 && h > 0 ? w * h : 0;
  }

  function pick() {
    var list = document.getElementsByTagName("video"), best = null, ba = 0;
    for (var i = 0; i < list.length; i++) {
      var v = list[i];
      if ((v.muted && v.loop) || v.readyState < 1) continue;
      if (v.paused && !(v.currentTime > 0)) continue;
      var r = v.getBoundingClientRect();
      if (r.width < 160 || r.height < 90) continue;
      var a = visible(v);
      if (!v.paused) a *= 4;
      if (a > ba) { best = v; ba = a; }
    }
    return best;
  }

  function toDevice(l, t, r, b) {
    var vv = window.visualViewport, s = vv ? vv.scale : 1, ox = vv ? vv.offsetLeft : 0, oy = vv ? vv.offsetTop : 0;
    var d = (window.devicePixelRatio || 1) * s;
    return [Math.round((l - ox) * d), Math.round((t - oy) * d), Math.round((r - ox) * d), Math.round((b - oy) * d)];
  }

  function own() {
    var v = act ? null : pick();
    if (v !== cand) { cand = v; candId = v ? rid + "-" + (++seq) : ""; }
    if (!v) return null;
    var r = v.getBoundingClientRect();
    return { id: candId, r: [r.left, r.top, r.right, r.bottom] };
  }

  function report() {
    var mine = own();
    if (!isTop) return;
    var out = [];
    if (mine) out.push({ id: mine.id, r: toDevice(mine.r[0], mine.r[1], mine.r[2], mine.r[3]) });
    var json = scrolling || fsEl() ? "[]" : JSON.stringify(out);
    if (json !== last) { last = json; call("candidates", json); }
  }

  var pending = 0;
  function schedule() {
    if (pending) return;
    pending = setTimeout(function () { pending = 0; report(); }, 150);
  }

  function owner() {
    var f = fsEl();
    if (!f) return null;
    if (f.tagName === "VIDEO") return f;
    var whole = f === document.documentElement || f === document.body;
    var min = window.innerWidth * window.innerHeight / 4;
    var list = f.getElementsByTagName("video"), best = null, bs = -1;
    for (var i = 0; i < list.length; i++) {
      var v = list[i], r = v.getBoundingClientRect(), s = r.width * r.height;
      if (whole && ((v.muted && v.loop) || (v.paused && !(v.currentTime > 0)) || visible(v) < min)) continue;
      if (v.videoWidth > 0) s += 1e8;
      if (!v.paused) s += 1e9;
      if (s > bs) { best = v; bs = s; }
    }
    return best;
  }

  function retarget() {
    if (!act || (act.isConnected && !act.ended && (!act.paused || want === "pause"))) return false;
    var list = document.getElementsByTagName("video");
    for (var i = 0; i < list.length; i++) {
      var v = list[i];
      if (v !== act && !v.paused && !v.ended && v.readyState > 1 && !(v.muted && v.loop)) {
        attach(v);
        return true;
      }
    }
    return false;
  }

  function overlayBlur(v) {
    var root = v.parentNode;
    if (!root || !root.querySelectorAll) return "";
    var list = root.querySelectorAll("*");
    for (var i = 0; i < list.length && i < 400; i++) {
      var el = list[i];
      if (el === v) continue;
      var cs = getComputedStyle(el);
      var bf = cs.backdropFilter || "";
      if (bf.indexOf("blur(") < 0 || cs.pointerEvents !== "none") continue;
      var r = el.getBoundingClientRect();
      if (r.width >= 1 && r.height >= 1) return bf;
    }
    return "";
  }

  function syncBlur() {
    var v = act;
    if (!v) return;
    var bf = "";
    try { bf = overlayBlur(v); } catch (e) {}
    if (bf === (blur ? blur.f : "")) return;
    if (!bf) { clearBlur(); return; }
    if (!blur) blur = { v: v, f: "", prev: v.style.getPropertyValue("filter"), prio: v.style.getPropertyPriority("filter") };
    blur.f = bf;
    v.style.setProperty("filter", bf, "important");
  }

  function clearBlur() {
    var b = blur;
    if (!b) return;
    blur = null;
    if (b.prev) b.v.style.setProperty("filter", b.prev, b.prio);
    else b.v.style.removeProperty("filter");
  }

  function push() {
    if (retarget()) return;
    var v = act;
    if (!v) return;
    fitPin();
    syncBlur();
    var d = v.duration, b = 0;
    try { if (v.buffered.length) b = v.buffered.end(v.buffered.length - 1); } catch (e) {}
    var tt = [], cs = "";
    try {
      var own = ownTrack(v);
      cs = ownSubId(v);
      for (var i = 0; i < v.textTracks.length; i++) {
        var k = v.textTracks[i];
        if (k === own || (k.kind !== "subtitles" && k.kind !== "captions")) continue;
        tt.push({ i: i, l: k.label || "", g: k.language || "", s: trackSrc(v, k), on: k.mode === "showing" });
      }
    } catch (e) {}
    var payload = {
      tt: tt,
      cs: cs,
      p: v.paused || v.ended,
      t: v.currentTime || 0,
      d: isFinite(d) ? d : -1,
      b: b,
      r: v.playbackRate || 1,
      w: v.videoWidth || 0,
      h: v.videoHeight || 0,
      f: fit
    };
    try {
      var rawSrc = v.currentSrc || v.src || "";
      resetPassiveThumb(rawSrc);
      var directSrc = absUrl(rawSrc);
      if (directSrc) payload.src = directSrc;
      payload.pu = location.href || "";
      payload.ua = navigator.userAgent || "";
      var th = collectThumbTracks(v);
      var tc = collectThumbCues(v);
      var at = collectAudioTracks(v);
      if (at.length) payload.at = at;
      var sig = directSrc + "|" + th.join(",") + "|" + tc.length;
      if (sig !== lastThumbSig) {
        lastThumbSig = sig;
        if (th.length) payload.th = th;
        if (tc.length) payload.tc = tc;
      }
    } catch (e) {}
    call("state", JSON.stringify(payload));
  }

  function attach(target) {
    var v = target || owner();
    if (!v || v === act) return;
    detach(true);
    ensureCss();
    act = v;
    lastAct = v;
    saved = { controls: v.controls };
    v.controls = false;
    want = v.paused ? "pause" : "play";
    try {
      v.pause = function () {
        if (this === act && want === "play") return;
        return nativePause.apply(this, arguments);
      };
    } catch (e) {}
    v.setAttribute("data-clint-vt", fit);
    markAncestors(v, true);
    document.documentElement.setAttribute("data-clint-vt-solo", "");
    blockExit(true);
    lastThumbSig = "";
    timer = setInterval(push, 500);
    thumbTimer = setInterval(capturePassiveThumb, 1000);
    capturePassiveThumb();
    push();
  }

  function detach(silent) {
    if (!act) return;
    var v = act;
    act = null;
    audioEngine = null;
    try { setOwnSub(v, null); } catch (e) {}
    clearBlur();
    clearInterval(timer);
    clearInterval(thumbTimer);
    thumbTimer = 0;
    lastThumbSig = "";
    clearTimeout(resumeTimer);
    try { delete v.pause; } catch (e) {}
    blockExit(false);
    v.removeAttribute("data-clint-vt");
    markAncestors(v, false);
    document.documentElement.removeAttribute("data-clint-vt-solo");
    v.controls = saved.controls;
    if (!silent) call("detached", rid);
    schedule();
  }

  function onFullscreen() {
    if (fsEl()) {
      if (TAKE_SITE || act) attach();
    } else setTimeout(function () { if (!pinned && !fsEl()) detach(false); }, 300);
  }

  var PIN_VARS = ["--cvt-l", "--cvt-t", "--cvt-w", "--cvt-h"];

  function fitPin() {
    if (!pinned) return;
    var vv = window.visualViewport, s = document.documentElement.style, i;
    if (!vv || !(vv.width > 0) || !(vv.height > 0)) {
      for (i = 0; i < 4; i++) s.removeProperty(PIN_VARS[i]);
      return;
    }
    var box = [Math.max(0, vv.offsetLeft), Math.max(0, vv.offsetTop), vv.width, vv.height];
    for (i = 0; i < 4; i++) s.setProperty(PIN_VARS[i], box[i] + "px");
    if (!act) return;
    var r = act.getBoundingClientRect(), dx = box[0] - r.left, dy = box[1] - r.top;
    if (Math.abs(dx) > 0.5) s.setProperty(PIN_VARS[0], (box[0] + dx) + "px");
    if (Math.abs(dy) > 0.5) s.setProperty(PIN_VARS[1], (box[1] + dy) + "px");
  }

  function markAncestors(v, on) {
    for (var el = v.parentElement; el && el !== document.documentElement; el = el.parentElement) {
      if (on) el.setAttribute("data-clint-vt-anc", "");
      else el.removeAttribute("data-clint-vt-anc");
    }
  }

  var EXIT_NAMES = ["exitFullscreen", "mozCancelFullScreen", "webkitExitFullscreen"];

  function blockExit(on) {
    EXIT_NAMES.forEach(function (n) {
      try {
        if (on) document[n] = function () { return n === "exitFullscreen" ? Promise.resolve() : undefined; };
        else delete document[n];
      } catch (e) {}
    });
  }

  function pin() {
    var v = act || lastAct;
    if (!v || !v.isConnected) return;
    pinned = true;
    attach(v);
    fitPin();
    document.documentElement.setAttribute("data-clint-vt-pin", "");
    push();
  }

  function release() {
    pinned = false;
    lastAct = null;
    for (var i = 0; i < 4; i++) document.documentElement.style.removeProperty(PIN_VARS[i]);
    document.documentElement.removeAttribute("data-clint-vt-pin");
    if (!fsEl()) detach(true);
  }

  function enter(id) {
    if (!isTop || !cand || id !== candId) return;
    lastAct = cand;
    pin();
  }

  function cmd(c, x) {
    var v = act;
    if (!v) return;
    try {
      if (c === "play") { want = "play"; resume(true); }
      else if (c === "pause") { want = "pause"; clearTimeout(resumeTimer); nativePause.call(v); }
      else if (c === "seek") v.currentTime = Math.max(0, x);
      else if (c === "skip") v.currentTime = Math.max(0, (v.currentTime || 0) + x);
      else if (c === "rate") v.playbackRate = x;
      else if (c === "fit") { fit = String(x); v.setAttribute("data-clint-vt", fit); }
      else if (c === "sub") {
        setOwnSub(v, null);
        pageSubs(v, x);
      }
      else if (c === "subcues") {
        pageSubs(v, -1);
        setOwnSub(v, x);
      }
      else if (c === "audio") {
        switchAudioTrack(x);
      }
    } catch (e) {}
    push();
  }

  function resume(force) {
    var v = act;
    if (!v || want !== "play" || !v.paused || (v.ended && force !== true)) return;
    try {
      var p = nativePlay.call(v);
      if (p && p.catch) p.catch(function () {});
    } catch (e) {}
  }

  ["play", "playing", "pause", "ended", "loadedmetadata", "emptied", "volumechange"].forEach(function (n) {
    document.addEventListener(n, function (e) {
      if (act && e.target === act) {
        if (n === "play") want = "play";
        if (n === "pause" && want === "play") {
          clearTimeout(resumeTimer);
          resumeTimer = setTimeout(resume, 250);
        }
        push();
      } else schedule();
    }, true);
  });
  ["seeked", "ratechange", "durationchange"].forEach(function (n) {
    document.addEventListener(n, function (e) { if (act && e.target === act) push(); }, true);
  });
  document.addEventListener("fullscreenchange", onFullscreen, true);
  window.addEventListener("resize", function () { fitPin(); schedule(); });
  if (window.visualViewport) {
    window.visualViewport.addEventListener("resize", fitPin);
    window.visualViewport.addEventListener("scroll", fitPin);
  }
  window.addEventListener("scroll", function () {
    if (!isTop) { schedule(); return; }
    if (!scrolling) { scrolling = true; report(); }
    clearTimeout(scrollTimer);
    scrollTimer = setTimeout(function () { scrolling = false; report(); }, 250);
  }, { capture: true, passive: true });
  setInterval(report, 1500);

  var api = { cmd: cmd, pin: pin, release: release };

  function relay(name, args) {
    for (var i = 0; i < window.frames.length; i++) {
      try { window.frames[i].postMessage({ __clintVtRun: name, a: args }, "*"); } catch (e) {}
    }
  }

  function exposed(name) {
    return function () {
      var args = Array.prototype.slice.call(arguments);
      api[name].apply(null, args);
      relay(name, args);
    };
  }

  window.addEventListener("message", function (e) {
    var m = e.data;
    if (!m || typeof m !== "object" || e.source !== window.parent || window === window.parent) return;
    if (typeof m.__clintVtRun !== "string" || !Object.prototype.hasOwnProperty.call(api, m.__clintVtRun)) return;
    var args = Array.isArray(m.a) ? m.a : [];
    api[m.__clintVtRun].apply(null, args);
    relay(m.__clintVtRun, args);
  });

  function refresh() {
    last = "";
    schedule();
  }

  window.__clintVt = { enter: enter, cmd: exposed("cmd"), pin: exposed("pin"), release: exposed("release"), refresh: refresh };
  if (fsEl() && TAKE_SITE) attach();
  schedule();
})();
