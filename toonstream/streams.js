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
    nm: "ToonStream Ruby [MULTI]",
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
    nm: "ToonStream Vidara [MULTI]",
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
    nm: "ToonStream Play [MULTI]",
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
  var hdrs = { "User-Agent": USER_AGENT, "Referer": "https://vidmoly.net/" };
  return {
    nm: "ToonStream Moly [MULTI]",
    type: "hls",
    url: m[1],
    headers: hdrs,
    qualities: ["Auto"],
    audios: ["Hindi / English / Original"],
    audioTag: "MULTI",
    subtitles: { embedded: [], external: [] }
  };
}

function handleStreams(req) {
  var path = String(req.id || "").trim();
  if (!path) return [];
  if (path.charAt(0) !== "/" && path.indexOf("http") !== 0) path = "/" + path;
  var mirrorUrl = TB_MIRROR + path.replace(/^https?:\/\/[^\/]+/i, "");

  var resp = httpGetText(mirrorUrl, {
    "User-Agent": USER_AGENT,
    "Referer": TS_BASE + "/"
  });
  if (resp.status < 200 || resp.status >= 300 || !resp.body) return [];

  var embeds = [];
  var seenEmbed = {};
  var re = /<iframe[^>]+(?:src|data-src)="([^"]+)"/gi;
  var m;
  while ((m = re.exec(resp.body)) !== null) {
    var eu = String(m[1] || "").trim();
    if (!eu || eu.indexOf("youtube.com") !== -1 || seenEmbed[eu]) continue;
    seenEmbed[eu] = true;
    embeds.push(eu);
  }

  // Order fastest/most-reliable resolvers first so playback starts instantaneously in real time
  var priority = ["rubystm", "streamruby", "vidara", "ravok", "vidmoly"];
  embeds.sort(function(a, b) {
    var ai = 99, bi = 99;
    for (var i = 0; i < priority.length; i++) {
      if (ai === 99 && a.toLowerCase().indexOf(priority[i]) !== -1) ai = i;
      if (bi === 99 && b.toLowerCase().indexOf(priority[i]) !== -1) bi = i;
    }
    return ai - bi;
  });

  var out = [];
  var seenUrls = {};
  embeds.forEach(function(eu) {
    var lower = eu.toLowerCase();
    var resolved = null;
    try {
      if (lower.indexOf("rubystm.") !== -1 || lower.indexOf("streamruby.") !== -1) {
        resolved = resolveRubyStm(eu);
      } else if (lower.indexOf("vidara.") !== -1) {
        resolved = resolveVidara(eu);
      } else if (lower.indexOf("ravok.") !== -1) {
        resolved = resolveRavok(eu);
      } else if (lower.indexOf("vidmoly.") !== -1) {
        resolved = resolveVidmoly(eu);
      }
    } catch (e) {}

    if (resolved && resolved.url && !seenUrls[resolved.url]) {
      seenUrls[resolved.url] = true;
      emitLive(out, resolved);
    }
  });

  return out;
}
