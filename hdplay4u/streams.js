function hd4uEmitLive(out, obj) {
  out.push(obj);
  try {
    if (typeof StreamEmitter !== "undefined" && StreamEmitter && typeof StreamEmitter.emit === "function") {
      StreamEmitter.emit(JSON.stringify(obj));
    }
  } catch (e) {}
}

function hd4uSwapHost(url, newOrigin) {
  var cleanOrigin = String(newOrigin || "").replace(/\/+$/, "");
  if (!cleanOrigin) return url;
  var m = String(url).match(/^https?:\/\/[^\/]+(\/.*)$/);
  if (!m) return url;
  return cleanOrigin + m[1];
}

function hd4uParseMaster(url) {
  var res = hd4uGetText(url, HD4U_STREAM_HEADERS);
  if (res.status < 200 || res.status >= 300 || res.body.indexOf("#EXTM3U") === -1) {
    return null;
  }
  var qualities = [];
  var reRes = /RESOLUTION=\d+x(\d+)/gi;
  var m;
  while ((m = reRes.exec(res.body)) !== null) {
    var q = m[1] + "p";
    if (qualities.indexOf(q) === -1) qualities.push(q);
  }
  var reId = /STABLE-VARIANT-ID="([^"]+)"/gi;
  while ((m = reId.exec(res.body)) !== null) {
    var qid = String(m[1]);
    if (qualities.indexOf(qid) === -1) qualities.push(qid);
  }
  qualities.sort(function(a, b) { return parseInt(b, 10) - parseInt(a, 10); });

  var audios = [];
  var reAudio = /#EXT-X-MEDIA:TYPE=AUDIO,[^\r\n]*NAME="([^"]+)"/gi;
  while ((m = reAudio.exec(res.body)) !== null) {
    var name = String(m[1]).trim();
    if (name && audios.indexOf(name) === -1) audios.push(name);
  }

  return {
    qualities: qualities.length > 0 ? qualities : ["Auto"],
    audios: audios
  };
}

function hd4uAudioTag(audios) {
  if (!audios || audios.length === 0) return "MULTI";
  var joined = audios.join(" ").toLowerCase();
  var hasHi = joined.indexOf("hindi") !== -1;
  var hasEn = joined.indexOf("english") !== -1;
  if (audios.length >= 2) return hasHi ? "MULTI-HI" : "MULTI";
  if (hasHi) return "HI";
  if (hasEn) return "EN";
  return "AUDIO";
}

function hd4uWatchUrl(parsed) {
  if (parsed.mediaType === "tv") {
    return HD4U_ORIGIN + "/series/" + encodeURIComponent(parsed.id) + "/s-" + parsed.season + "/ep-" + parsed.episode;
  }
  return HD4U_ORIGIN + "/watch/" + encodeURIComponent(parsed.id);
}

function handleStreamServers(req) {
  var parsed = hd4uParseId(req.id, req.type);
  if (!parsed.id) return [];

  var watchUrl = hd4uWatchUrl(parsed);
  var pageRes = hd4uGetText(watchUrl, HD4U_HEADERS);
  if (pageRes.status < 200 || pageRes.status >= 300 || !pageRes.body) return [];
  var pa = hd4uParsePaPlay(pageRes.body);
  if (!pa || !pa.k) return [];

  var ops = hd4uSolvePow(pa.k);
  if (!Array.isArray(ops)) return [];

  var primaryUrls = [];
  var mirrorOrigins = [];
  for (var i = 0; i < ops.length; i++) {
    var pair = ops[i];
    if (!Array.isArray(pair) || pair.length < 2) continue;
    var p = pair[0];
    var v = pair[1];
    if (Array.isArray(p) && p.join(".") === "p.rv" && Array.isArray(v)) {
      for (var r = 0; r < v.length; r++) {
        var o = String(v[r] || "").replace(/\/+$/, "");
        if (o.indexOf("http") === 0 && mirrorOrigins.indexOf(o) === -1) {
          mirrorOrigins.push(o);
        }
      }
    } else if (Array.isArray(p) && p.length === 4 && p[0] === "p" && p[1] === "streams" && p[3] === "m3u8_url") {
      var u = String(v || "").trim();
      if (u.indexOf("http") === 0 && primaryUrls.indexOf(u) === -1) {
        primaryUrls.push(u);
      }
    }
  }
  if (primaryUrls.length === 0) return [];

  var out = [];
  for (var s = 0; s < primaryUrls.length; s++) {
    var baseUrl = primaryUrls[s];
    var sfx = primaryUrls.length > 1 ? (" #" + (s + 1)) : "";
    out.push({
      kind: "hd4u_hls",
      name: "Direct" + sfx,
      url: baseUrl
    });
    for (var mIdx = 0; mIdx < mirrorOrigins.length && mIdx < 3; mIdx++) {
      var swapped = hd4uSwapHost(baseUrl, mirrorOrigins[mIdx]);
      if (swapped !== baseUrl) {
        out.push({
          kind: "hd4u_hls",
          name: "Mirror " + (mIdx + 2) + sfx,
          url: swapped
        });
      }
    }
  }
  return out;
}

function handleStreamResolve(req) {
  var desc = null;
  try {
    desc = typeof req.server === "string" ? JSON.parse(req.server) : req.server;
  } catch (e) { return []; }
  if (!desc || !desc.url) return [];

  var info = hd4uParseMaster(String(desc.url));
  if (!info) return [];

  var out = [];
  hd4uEmitLive(out, {
    nm: String(desc.name || "Direct"),
    type: "hls",
    url: String(desc.url),
    headers: HD4U_STREAM_HEADERS,
    qualities: info.qualities,
    audios: info.audios,
    audioTag: hd4uAudioTag(info.audios),
    subtitles: { embedded: [], external: [] }
  });
  return out;
}

function handleStreams(req) {
  var servers = handleStreamServers(req);
  var out = [];
  for (var i = 0; i < servers.length; i++) {
    var items = handleStreamResolve({ server: servers[i] });
    if (Array.isArray(items)) {
      for (var j = 0; j < items.length; j++) out.push(items[j]);
    }
  }
  return out;
}
