
function tsVerifyM3u8(url, headers) {
  if (!url) return false;
  var resp = httpGetText(url, headers || { "User-Agent": USER_AGENT });
  if (resp.status >= 200 && resp.status < 300 && String(resp.body || "").indexOf("#EXTM3U") !== -1) {
    return true;
  }
  if (resp.status === 400 || resp.status === 403 || resp.status === 404 || resp.status === 410 || resp.status >= 500) {
    return false;
  }
  return true;
}

function emitLive(out, obj) {
  out.push(obj);
  try {
    if (typeof StreamEmitter !== "undefined" && StreamEmitter && typeof StreamEmitter.emit === "function") {
      StreamEmitter.emit(JSON.stringify(obj));
    }
  } catch (e) {}
}

function parseQualities(m3u8Url, headers) {
  var qs = [];
  try {
    var resp = httpGetText(m3u8Url, headers);
    if (resp.status >= 200 && resp.status < 300 && resp.body.indexOf("#EXTM3U") !== -1) {
      var re = /RESOLUTION=\d+x(\d+)/gi;
      var m;
      while ((m = re.exec(resp.body)) !== null) {
        var q = m[1] + "p";
        if (qs.indexOf(q) === -1) qs.push(q);
      }
      qs.sort(function(a, b) { return parseInt(b, 10) - parseInt(a, 10); });
    }
  } catch (e) {}
  return qs.length > 0 ? qs : ["Auto"];
}

function unpackDeanEdwards(packed) {
  try {
    var m = String(packed || "").match(/eval\(function\(p,a,c,k,e,[dr]\)\{.*?\}\('([\s\S]*?)',\s*(\d+),\s*(\d+),\s*'([\s\S]*?)'\.split\('\|'\)/);
    if (!m) return "";
    var p = m[1], a = parseInt(m[2], 10), c = parseInt(m[3], 10), k = m[4].split("|");
    function encodeBase(n, base) {
      var chars = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
      if (n === 0) return "0";
      var out = "";
      while (n > 0) { out = chars.charAt(n % base) + out; n = Math.floor(n / base); }
      return out;
    }
    while (c--) {
      if (k[c]) {
        p = p.replace(new RegExp("\\b" + encodeBase(c, a) + "\\b", "g"), k[c]);
      }
    }
    return p;
  } catch (e) { return ""; }
}

function resolveRubyStm(embedUrl) {
  var m = embedUrl.match(/\/e\/([a-zA-Z0-9]+)/);
  if (!m) return null;
  var code = m[1];
  var origin = "https://rubystm.com";
  var body = "op=embed&file_code=" + encodeURIComponent(code) + "&auto=1&referer=" + encodeURIComponent(TB_MIRROR + "/");
  var resp = httpPostText(origin + "/dl", {
    "User-Agent": USER_AGENT,
    "Origin": origin,
    "Referer": embedUrl,
    "Content-Type": "application/x-www-form-urlencoded"
  }, body);
  if (resp.status < 200 || resp.status >= 300 || !resp.body) return null;
  var hm = resp.body.match(/https?:\/\/[^\s"'<>]+\.m3u8[^\s"'<>]*/i);
  if (!hm) return null;
  var hdrs = { "User-Agent": USER_AGENT, "Origin": origin, "Referer": origin + "/" };
  return {
    nm: "Ruby [MULTI]",
    type: "hls",
    url: hm[0],
    headers: hdrs,
    qualities: parseQualities(hm[0], hdrs),
    audios: ["Hindi / English / Original"],
    audioTag: "MULTI",
    subtitles: { embedded: [], external: [] }
  };
}

function resolveVidara(embedUrl) {
  var m = embedUrl.match(/\/e\/([a-zA-Z0-9]+)/);
  if (!m) return null;
  var code = m[1];
  var origin = "https://vidara.to";
  var resp = httpPostText(origin + "/api/stream", {
    "User-Agent": USER_AGENT,
    "Origin": origin,
    "Referer": embedUrl,
    "Content-Type": "application/json"
  }, JSON.stringify({ filecode: code, device: "desktop" }));
  if (resp.status < 200 || resp.status >= 300 || !resp.body) return null;
  var json = null;
  try { json = JSON.parse(resp.body); } catch (e) { return null; }
  var streamUrl = String((json && (json.streaming_url || json.url || json.file)) || "").trim();
  if (!streamUrl) return null;
  var subs = [];
  if (json && Array.isArray(json.subtitles)) {
    json.subtitles.forEach(function(tr) {
      if (!tr || !tr.file_path) return;
      var lbl = String(tr.language || "English").trim();
      subs.push({ label: lbl, lang: lbl.toLowerCase().slice(0, 2), url: String(tr.file_path) });
    });
  }
  var hdrs = { "User-Agent": USER_AGENT, "Origin": origin, "Referer": origin + "/" };
  return {
    nm: "Vidara [MULTI]",
    type: "hls",
    url: streamUrl,
    headers: hdrs,
    qualities: parseQualities(streamUrl, hdrs),
    audios: ["Hindi / English / Original"],
    audioTag: "MULTI",
    subtitles: { embedded: [], external: subs }
  };
}

function resolveRavok(embedUrl) {
  var m = embedUrl.match(/\/video\/([a-fA-F0-9]+)/);
  if (!m) return null;
  var hash = m[1];
  var originMatch = embedUrl.match(/^(https?:\/\/[^\/]+)/i);
  var origin = originMatch ? originMatch[1] : "https://ravok.buzz";
  var body = "hash=" + encodeURIComponent(hash) + "&r=" + encodeURIComponent(TB_MIRROR + "/");
  var resp = httpPostText(origin + "/player/index.php?data=" + encodeURIComponent(hash) + "&do=getVideo", {
    "User-Agent": USER_AGENT,
    "Origin": origin,
    "Referer": embedUrl,
    "X-Requested-With": "XMLHttpRequest",
    "Content-Type": "application/x-www-form-urlencoded"
  }, body);
  if (resp.status < 200 || resp.status >= 300 || !resp.body) return null;
  var json = null;
  try { json = JSON.parse(resp.body); } catch (e) { return null; }
  var streamUrl = String((json && (json.securedLink || json.videoSource)) || "").replace(/\\\//g, "/").trim();
  if (!streamUrl) return null;
  var hdrs = { "User-Agent": USER_AGENT, "Origin": origin, "Referer": origin + "/" };
  return {
    nm: "Play [MULTI]",
    type: "hls",
    url: streamUrl,
    headers: hdrs,
    qualities: parseQualities(streamUrl, hdrs),
    audios: ["Hindi / English / Original"],
    audioTag: "MULTI",
    subtitles: { embedded: [], external: [] }
  };
}

function resolveVidmoly(embedUrl) {
  var resp = httpGetText(embedUrl, { "User-Agent": USER_AGENT, "Referer": TB_MIRROR + "/" });
  if (resp.status < 200 || resp.status >= 300 || !resp.body) return null;
  var m = resp.body.replace(/\\\//g, "/").match(/sources\s*:\s*\[\s*\{\s*file\s*:\s*['"]([^'"]+\.m3u8[^'"]*)['"]/i);
  if (!m) return null;
  var vmOrigin = embedUrl.indexOf("vidmoly.biz") !== -1 ? "https://vidmoly.biz" : "https://vidmoly.net";
  var hdrs = { "User-Agent": USER_AGENT, "Origin": vmOrigin, "Referer": vmOrigin + "/" };
  return {
    nm: "Moly [MULTI]",
    type: "hls",
    url: m[1],
    headers: hdrs,
    qualities: ["Auto"],
    audios: ["Hindi / English / Original"],
    audioTag: "MULTI",
    subtitles: { embedded: [], external: [] }
  };
}

function resolvePackedEmbed(embedUrl, labelName) {
  var originMatch = embedUrl.match(/^(https?:\/\/[^\/]+)/i);
  var origin = originMatch ? originMatch[1] : "";
  var resp = httpGetText(embedUrl, { "User-Agent": USER_AGENT, "Referer": TB_MIRROR + "/" });
  if (resp.status < 200 || resp.status >= 300 || !resp.body) return null;
  var text = resp.body;
  var unpacked = unpackDeanEdwards(text);
  var pool = unpacked ? (unpacked + "\n" + text) : text;
  var hm = pool.replace(/\\\//g, "/").match(/https?:\/\/[^\s"'<>]+\.m3u8[^\s"'<>]*/i);
  if (!hm) return null;
  var hdrs = { "User-Agent": USER_AGENT, "Origin": origin, "Referer": origin + "/" };
  return {
    nm: labelName + " [MULTI]",
    type: "hls",
    url: hm[0],
    headers: hdrs,
    qualities: parseQualities(hm[0], hdrs),
    audios: ["Hindi / English / Original"],
    audioTag: "MULTI",
    subtitles: { embedded: [], external: [] }
  };
}

function resolveFileSunnySubs(embedUrl) {
  var m = embedUrl.match(/filesunny[^\/]*\/([a-zA-Z0-9_-]+)/i);
  if (!m) return [];
  var originMatch = embedUrl.match(/^(https?:\/\/[^\/]+)/i);
  var origin = originMatch ? originMatch[1] : "https://filesunny-play.com";
  var resp = httpGetText(origin + "/api/stream?s=" + encodeURIComponent(m[1]), {
    "User-Agent": USER_AGENT,
    "Referer": embedUrl,
    "Accept": "application/json"
  });
  if (resp.status < 200 || resp.status >= 300 || !resp.body) return [];
  try {
    var json = JSON.parse(resp.body);
    var subs = (json && json.data && Array.isArray(json.data.subtitles)) ? json.data.subtitles : [];
    var out = [];
    subs.forEach(function(tr) {
      if (!tr || !tr.url) return;
      out.push({
        label: String(tr.label || tr.lang || "Subtitle").trim(),
        lang: String(tr.lang || "en").trim().toLowerCase(),
        url: String(tr.url).trim()
      });
    });
    return out;
  } catch (e) { return []; }
}

function classifyHost(url) {
  var lower = String(url || "").toLowerCase();
  if (lower.indexOf("rubystm.") !== -1 || lower.indexOf("streamruby.") !== -1) return "ruby";
  if (lower.indexOf("vidara.") !== -1) return "vidara";
  if (lower.indexOf("ravok.") !== -1) return "ravok";
  if (lower.indexOf("vidmoly.") !== -1) return "vidmoly";
  if (lower.indexOf("filesunny") !== -1) return "filesunny";
  if (lower.indexOf("streamhg.") !== -1 || lower.indexOf("hanerix.") !== -1 || lower.indexOf("wishfast.") !== -1 || lower.indexOf("streamwish.") !== -1) return "packed:StreamHG";
  if (lower.indexOf("earnvids.") !== -1 || lower.indexOf("morencius.") !== -1 || lower.indexOf("vidhide.") !== -1) return "packed:EarnVids";
  if (lower.indexOf("lulustream.") !== -1 || lower.indexOf("luplaylu.") !== -1) return "packed:Lulu";
  if (lower.indexOf("bysetayico.") !== -1 || lower.indexOf("filemoon.") !== -1) return "packed:Byse";
  if (lower.indexOf("voe.sx") !== -1) return "packed:VOE";
  return "";
}

function handleStreamServers(req) {
  var path = String(req.id || "").trim();
  if (!path) return [];
  if (path.charAt(0) !== "/" && path.indexOf("http") !== 0) path = "/" + path;
  var mirrorUrl = TB_MIRROR + path.replace(/^https?:\/\/[^\/]+/i, "");
  var resp = httpGetText(mirrorUrl, {
    "User-Agent": USER_AGENT,
    "Referer": TS_BASE + "/"
  });
  if (resp.status < 200 || resp.status >= 300 || !resp.body) return [];

  var descriptors = [];
  var fastSubs = [];
  var seenEmbed = {};
  var re = /<iframe[^>]+(?:src|data-src)="([^"]+)"/gi;
  var m;
  while ((m = re.exec(resp.body)) !== null) {
    var eu = String(m[1] || "").trim();
    if (!eu || eu.indexOf("youtube.com") !== -1 || seenEmbed[eu]) continue;
    seenEmbed[eu] = true;
    var kind = classifyHost(eu);
    if (!kind) continue;
    if (kind === "filesunny") {
      descriptors.push({ kind: "filesunny_subs", url: eu });
    } else {
      descriptors.push({ kind: kind, url: eu });
    }
  }
  return { servers: descriptors, subtitles: fastSubs };
}

function handleStreamResolve(req) {
  var desc = null;
  try {
    desc = typeof req.server === "string" ? JSON.parse(req.server) : req.server;
  } catch (e) { return []; }
  if (!desc || !desc.url || !desc.kind) return [];
  var eu = String(desc.url);
  var kind = String(desc.kind);

  if (kind === "filesunny_subs") {
    var subs = resolveFileSunnySubs(eu);
    if (subs.length > 0) {
      try {
        if (typeof StreamEmitter !== "undefined" && StreamEmitter && typeof StreamEmitter.emitSubs === "function") {
          StreamEmitter.emitSubs(JSON.stringify(subs));
        }
      } catch (e) {}
    }
    return [];
  }

  var resolved = null;
  try {
    if (kind === "ruby") resolved = resolveRubyStm(eu);
    else if (kind === "vidara") resolved = resolveVidara(eu);
    else if (kind === "ravok") resolved = resolveRavok(eu);
    else if (kind === "vidmoly") resolved = resolveVidmoly(eu);
    else if (kind.indexOf("packed:") === 0) resolved = resolvePackedEmbed(eu, kind.slice(7));
  } catch (e) {}

  if (!resolved || !resolved.url) return [];
  if (resolved.type === "hls" && !tsVerifyM3u8(resolved.url, resolved.headers)) return [];
  var out = [];
  emitLive(out, resolved);
  return out;
}

function handleStreams(req) {
  var info = handleStreamServers(req);
  var list = Array.isArray(info) ? info : (info && Array.isArray(info.servers) ? info.servers : []);
  var out = [];
  var seen = {};
  list.forEach(function(desc) {
    var res = handleStreamResolve({ server: desc });
    if (Array.isArray(res)) {
      res.forEach(function(s) {
        if (s && s.url && !seen[s.url]) {
          seen[s.url] = true;
          out.push(s);
        }
      });
    }
  });
  return out;
}
