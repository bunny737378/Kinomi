var EE3_LANG_NAMES = {
  en: "English",
  es: "Spanish",
  fr: "French",
  de: "German",
  it: "Italian",
  pt: "Portuguese",
  hi: "Hindi",
  ja: "Japanese",
  ko: "Korean",
  zh: "Chinese",
  ru: "Russian",
  ar: "Arabic",
  nl: "Dutch",
  sv: "Swedish",
  pl: "Polish",
  tr: "Turkish",
  ta: "Tamil",
  te: "Telugu"
};

function ee3EmitLive(out, obj) {
  out.push(obj);
  try {
    if (typeof StreamEmitter !== "undefined" && StreamEmitter && typeof StreamEmitter.emit === "function") {
      StreamEmitter.emit(JSON.stringify(obj));
    }
  } catch (e) {}
}

function ee3SubLabel(fileName) {
  var name = String(fileName || "");
  var code = name.split(".")[0].toLowerCase();
  var base = EE3_LANG_NAMES[code] || code.toUpperCase() || "Subtitle";
  if (name.toLowerCase().indexOf("synced") !== -1) return base + " (Synced)";
  return base;
}

function ee3BuildSubtitles(tmdbId, subFiles) {
  var out = [];
  if (!tmdbId || !Array.isArray(subFiles)) return out;
  for (var i = 0; i < subFiles.length; i++) {
    var f = String(subFiles[i] || "").trim();
    if (!f) continue;
    var code = f.split(".")[0].toLowerCase() || "en";
    out.push({
      lang: code,
      label: ee3SubLabel(f),
      url: EE3_ORIGIN + "/api/subtitles/" + encodeURIComponent(String(tmdbId)) + "/" + encodeURIComponent(f) + "?v=0"
    });
  }
  return out;
}

function handleStreamServers(req) {
  var id = String(req.id || "").trim();
  if (!id) return [];
  return [{ kind: "ee3_direct", id: id, name: "Direct" }];
}

function handleStreamResolve(req) {
  var desc = null;
  try {
    desc = typeof req.server === "string" ? JSON.parse(req.server) : req.server;
  } catch (e) { return []; }
  var id = (desc && desc.id) ? String(desc.id).trim() : String(req.id || "").trim();
  if (!id) return [];

  var cookie = ee3GetCookie(false);
  if (!cookie) return [];

  var json = ee3GetJson(EE3_ORIGIN + "/movies/" + encodeURIComponent(id) + "/__data.json", true);
  var decoded = ee3DecodePageNode(json, 2);
  if (!decoded || !decoded.status) return [];

  var st = decoded.status;
  if (st.state !== "ready" || !st.localUrl) return [];

  // Re-read cookie in case ee3GetJson refreshed it
  cookie = ee3GetCookie(false);
  if (!cookie) return [];

  var localUrl = String(st.localUrl);
  var streamUrl = localUrl.indexOf("http") === 0 ? localUrl : (EE3_ORIGIN + localUrl);
  var quality = st.quality ? String(st.quality).trim() : "1080p";
  var movie = decoded.movie || {};
  var td = movie.tmdb_data || {};
  var tmdbId = movie.tmdb_id || td.id || "";
  var origLang = String(td.original_language || "en").toLowerCase();
  var langLabel = EE3_LANG_NAMES[origLang] || "English";
  var langTag = origLang.toUpperCase();

  var extSubs = ee3BuildSubtitles(tmdbId, decoded.subtitles);
  var hdrs = {
    "Cookie": cookie,
    "Referer": EE3_ORIGIN + "/movies/" + encodeURIComponent(id),
    "User-Agent": EE3_UA
  };

  var out = [];
  ee3EmitLive(out, {
    nm: "Direct " + quality,
    type: "mp4",
    url: streamUrl,
    headers: hdrs,
    qualities: [quality],
    audios: [langLabel],
    audioTag: langTag,
    subtitles: {
      embedded: [],
      external: extSubs
    }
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
