var _cachedCineKeyHex = "";

function emitLive(out, obj) {
  out.push(obj);
  try {
    if (typeof StreamEmitter !== "undefined" && StreamEmitter && typeof StreamEmitter.emit === "function") {
      StreamEmitter.emit(JSON.stringify(obj));
    }
  } catch (e) {}
}

function getCineforkKeyHex() {
  if (_cachedCineKeyHex) return _cachedCineKeyHex;
  try {
    if (typeof Network !== "undefined" && Network.getBinaryBase64 &&
        typeof CryptoBridge !== "undefined" && CryptoBridge.extractWasmCustomSectionHex) {
      var raw = JSON.parse(Network.getBinaryBase64(CINEFORK_ORIGIN + "/wasm/crypto.wasm", JSON.stringify(CINEFORK_HEADERS)) || "{}");
      if (raw.status === 200 && raw.bodyBase64) {
        var hex = String(CryptoBridge.extractWasmCustomSectionHex(raw.bodyBase64, "cinekey") || "").trim();
        if (hex.length === 64) {
          _cachedCineKeyHex = hex;
          return hex;
        }
      }
    }
  } catch (e) {}
  return "";
}

function fetchCineforkJson(path) {
  try {
    if (typeof Network === "undefined" || !Network.getBinaryBase64 ||
        typeof CryptoBridge === "undefined" || !CryptoBridge.chacha20XorBase64) {
      return null;
    }
    var keyHex = getCineforkKeyHex();
    if (!keyHex) return null;
    var raw = JSON.parse(Network.getBinaryBase64(CINEFORK_ORIGIN + path, JSON.stringify(CINEFORK_HEADERS)) || "{}");
    if (raw.status !== 200 || !raw.bodyBase64) return null;
    var decoded = String(CryptoBridge.chacha20XorBase64(keyHex, raw.bodyBase64, 1, 13, 1) || "").trim();
    if (!decoded) return null;
    return JSON.parse(decoded);
  } catch (e) {
    return null;
  }
}

function parseHlsQualities(url, hdrs) {
  var qs = [];
  try {
    var resp = httpGetText(url, hdrs);
    if (resp.status >= 200 && resp.status < 300 && resp.body.indexOf("#EXTM3U") !== -1) {
      var re = /RESOLUTION=\d+x(\d+)/gi;
      var m;
      while ((m = re.exec(resp.body)) !== null) {
        var q = m[1] + "p";
        if (qs.indexOf(q) === -1) qs.push(q);
      }
      qs.sort(function(a, b) { return parseInt(b, 10) - parseInt(a, 10); });
      return qs.length > 0 ? qs : ["Auto"];
    }
  } catch (e) {}
  return [];
}

function checkHlsPlayable(url, hdrs) {
  var resp = httpGetText(url, hdrs);
  if (resp.status >= 200 && resp.status < 300 && resp.body.indexOf("#EXTM3U") !== -1) {
    return parseQualitiesFromBody(resp.body);
  }
  return null;
}

function parseQualitiesFromBody(body) {
  var qs = [];
  var re = /RESOLUTION=\d+x(\d+)/gi;
  var m;
  while ((m = re.exec(body)) !== null) {
    var q = m[1] + "p";
    if (qs.indexOf(q) === -1) qs.push(q);
  }
  qs.sort(function(a, b) { return parseInt(b, 10) - parseInt(a, 10); });
  return qs.length > 0 ? qs : ["Auto"];
}

function handleStreamServers(req) {
  var parsed = parseTmdbId(req.id, req.type);
  if (!parsed.id) return [];
  var id = encodeURIComponent(parsed.id);
  var s = encodeURIComponent(String(parsed.season || 1));
  var e = encodeURIComponent(String(parsed.episode || 1));
  var isMovie = parsed.mediaType === "movie";

  var servers = [
    {
      kind: "cf_sources",
      name: "Lyra",
      path: isMovie
        ? "/api/ext/flux/api/movie/" + id + "?server=Lyra&worker=1&data=en"
        : "/api/ext/flux/api/tv/" + id + "/" + s + "/" + e + "?server=Lyra&worker=1&data=en",
      audioTag: "EN"
    },
    {
      kind: "cf_multi",
      name: "VidShared",
      path: isMovie
        ? "/api/ext/drift/api/movie/" + id + "?server=vs&worker=1&data=en"
        : "/api/ext/drift/api/tv/" + id + "/" + s + "/" + e + "?server=vs&worker=1&data=en",
      audioTag: "MULTI"
    },
    {
      kind: "cf_multi",
      name: "TodayFiles",
      path: isMovie
        ? "/api/ext/ember/api/movie/" + id + "?server=td&worker=1&data=en"
        : "/api/ext/ember/api/tv/" + id + "/" + s + "/" + e + "?server=td&worker=1&data=en",
      audioTag: "MULTI"
    },
    {
      kind: "cf_sources",
      name: "Nova",
      path: isMovie
        ? "/api/ext/astro/api/movie/" + id + "?server=nova&worker=1&data=en"
        : "/api/ext/astro/api/tv/" + id + "/" + s + "/" + e + "?server=nova&worker=1&data=en",
      audioTag: "EN"
    },
    {
      kind: "cf_sources",
      name: "Atlas",
      path: isMovie
        ? "/api/ext/astro/api/movie/" + id + "?server=atlas&worker=1&data=en"
        : "/api/ext/astro/api/tv/" + id + "/" + s + "/" + e + "?server=atlas&worker=1&data=en",
      audioTag: "EN"
    },
    {
      kind: "cf_play4u",
      name: "Play4u",
      path: isMovie
        ? "/api/ext/cobalt/api/movie/" + id + "?worker=1&data=en"
        : "/api/ext/cobalt/api/tv/" + id + "/" + s + "/" + e + "?worker=1&data=en",
      audioTag: "MULTI"
    },
    {
      kind: "cf_xpass",
      name: "XPass",
      path: isMovie
        ? "/api/ext/krypton/movie/" + id + "?server=1&worker=1&data=en"
        : "/api/ext/krypton/tv/" + id + "/" + s + "/" + e + "?server=1&worker=1&data=en"
    }
  ];
  return servers;
}

function resolveCineforkSources(desc) {
  var data = fetchCineforkJson(desc.path);
  if (!data || !Array.isArray(data.sources) || data.sources.length === 0) return [];
  var hdrs = { "User-Agent": USER_AGENT, "Origin": CINEFORK_ORIGIN, "Referer": CINEFORK_ORIGIN + "/" };
  var out = [];
  data.sources.forEach(function(src) {
    var u = String((src && src.url) || "").trim();
    if (!u) return;
    var qs = checkHlsPlayable(u, hdrs);
    if (!qs) return;
    var lang = String((src && src.language) || "English").trim();
    out.push({
      nm: String(desc.name || src.name || "HD"),
      type: "hls",
      url: u,
      headers: hdrs,
      qualities: qs,
      audios: [lang],
      audioTag: String(desc.audioTag || "EN"),
      subtitles: { embedded: [], external: [] }
    });
  });
  return out;
}

function resolveCineforkMulti(desc) {
  var data = fetchCineforkJson(desc.path);
  if (!data || !Array.isArray(data.servers) || data.servers.length === 0) return [];
  var hdrs = { "User-Agent": USER_AGENT, "Origin": CINEFORK_ORIGIN, "Referer": CINEFORK_ORIGIN + "/" };
  var out = [];
  data.servers.forEach(function(srv) {
    var u = String((srv && (srv.hls || srv.url)) || "").trim();
    if (!u) return;
    var qs = checkHlsPlayable(u, hdrs);
    if (!qs) return;
    var title = String(srv.file_title || "").toLowerCase();
    var isMulti = title.indexOf("hindi") !== -1 || title.indexOf("dual") !== -1 || title.indexOf("multi") !== -1;
    var label = String(desc.name || srv.name || "Server") + (isMulti ? " [HI/EN]" : "");
    out.push({
      nm: label,
      type: "hls",
      url: u,
      headers: hdrs,
      qualities: qs,
      audios: [isMulti ? "Hindi / English" : "Original"],
      audioTag: isMulti ? "MULTI" : "EN",
      subtitles: { embedded: [], external: [] }
    });
  });
  return out;
}

function resolveCineforkPlay4u(desc) {
  var data = fetchCineforkJson(desc.path);
  var m3u8 = data && data.stream && data.stream.m3u8 ? String(data.stream.m3u8).trim() : "";
  if (!m3u8) return [];
  var hdrs = { "User-Agent": USER_AGENT, "Origin": CINEFORK_ORIGIN, "Referer": CINEFORK_ORIGIN + "/" };
  var qs = checkHlsPlayable(m3u8, hdrs);
  if (!qs) return [];
  return [{
    nm: "Play4u [MULTI]",
    type: "hls",
    url: m3u8,
    headers: hdrs,
    qualities: qs,
    audios: ["Hindi / English / Multi"],
    audioTag: "MULTI",
    subtitles: { embedded: [], external: [] }
  }];
}

function resolveCineforkXpass(desc) {
  var data = fetchCineforkJson(desc.path);
  if (!data || !Array.isArray(data.servers)) return [];
  var out = [];
  var xHdrs = { "User-Agent": USER_AGENT, "Origin": "https://play.xpass.top", "Referer": "https://play.xpass.top/" };
  // Skip fake decoy TOK servers; probe real mirrors until up to 3 playable HLS streams are found
  var candidates = data.servers.filter(function(s) {
    if (!s || !s.url) return false;
    var n = String(s.name || "").toUpperCase();
    return n.indexOf("TOK") !== 0 && n.indexOf("VXR") !== 0 && n.indexOf("VRK") !== 0;
  }).slice(0, 6);

  for (var i = 0; i < candidates.length && out.length < 3; i++) {
    var srv = candidates[i];
    var plJson = httpGetJson(String(srv.url), xHdrs);
    if (!plJson || !Array.isArray(plJson.playlist) || !plJson.playlist[0]) continue;
    var srcs = plJson.playlist[0].sources;
    if (!Array.isArray(srcs) || !srcs[0] || !srcs[0].file) continue;
    var fileUrl = String(srcs[0].file).trim();
    if (fileUrl.indexOf("http") !== 0) continue;
    var qs = checkHlsPlayable(fileUrl, xHdrs);
    if (!qs) continue;
    out.push({
      nm: String(srv.name || "Mirror").trim(),
      type: "hls",
      url: fileUrl,
      headers: xHdrs,
      qualities: qs,
      audios: ["English"],
      audioTag: "EN",
      subtitles: { embedded: [], external: [] }
    });
  }
  return out;
}

function handleStreamResolve(req) {
  var desc = null;
  try {
    desc = typeof req.server === "string" ? JSON.parse(req.server) : req.server;
  } catch (e) { return []; }
  if (!desc || !desc.kind) return [];

  var results = [];
  try {
    if (desc.kind === "cf_sources") results = resolveCineforkSources(desc);
    else if (desc.kind === "cf_multi") results = resolveCineforkMulti(desc);
    else if (desc.kind === "cf_play4u") results = resolveCineforkPlay4u(desc);
    else if (desc.kind === "cf_xpass") results = resolveCineforkXpass(desc);
  } catch (e) {}

  var out = [];
  results.forEach(function(item) {
    if (item && item.url) emitLive(out, item);
  });
  return out;
}

function handleStreams(req) {
  var list = handleStreamServers(req);
  var out = [];
  list.forEach(function(desc) {
    var res = handleStreamResolve({ server: desc });
    if (Array.isArray(res)) {
      res.forEach(function(s) { out.push(s); });
    }
  });
  return out;
}
