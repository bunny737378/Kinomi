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

function ee3FetchSubtitlesList(tmdbId, initialFiles) {
  var files = Array.isArray(initialFiles) ? initialFiles.slice() : [];
  if (!tmdbId) return files;
  if (files.length === 0) {
    var fetched = ee3GetJson(EE3_ORIGIN + "/api/subtitles/" + encodeURIComponent(String(tmdbId)), true);
    if (Array.isArray(fetched) && fetched.length > 0) {
      files = fetched;
    } else {
      // Request subtitles on demand just like the website player does
      ee3PostJson(EE3_ORIGIN + "/api/subtitles/" + encodeURIComponent(String(tmdbId)) + "/request", {}, "/");
      var fetched2 = ee3GetJson(EE3_ORIGIN + "/api/subtitles/" + encodeURIComponent(String(tmdbId)), true);
      if (Array.isArray(fetched2) && fetched2.length > 0) files = fetched2;
    }
  }
  return files;
}

function ee3EnsureReadyStatus(id, initialStatus) {
  var st = initialStatus || {};
  if (st.state === "ready" && st.localUrl) return st;

  var moviePath = "/movies/" + encodeURIComponent(id);
  var playUrl = EE3_ORIGIN + "/api/movies/" + encodeURIComponent(id) + "/play";
  var statusUrl = EE3_ORIGIN + "/api/movies/" + encodeURIComponent(id) + "/status";

  // Check if film is permanently unavailable right now
  if (st.state === "failed" && st.retryable === false) return null;

  // Trigger preparation if not started or retryable failure
  if (!st.state || st.state === "none" || (st.state === "failed" && st.retryable !== false)) {
    var retryFlag = st.state === "failed";
    var pRes = ee3PostJson(playUrl, { retry: retryFlag }, moviePath);
    if (pRes && pRes.data) {
      st = pRes.data;
    }
    if (st.state === "ready" && st.localUrl) return st;
    if (st.state === "failed" && st.retryable === false) return null;
  }

  // Poll /status every 2.5 seconds until ready (up to ~6.5 minutes)
  var maxPolls = 156;
  var retriedOnce = (st.state === "failed");
  for (var i = 0; i < maxPolls; i++) {
    ee3Sleep(2500);
    var polled = ee3GetJson(statusUrl, true);
    if (!polled || typeof polled !== "object") continue;
    st = polled;
    if (st.state === "ready" && st.localUrl) return st;
    if (st.state === "failed") {
      if (st.retryable === true && !retriedOnce) {
        retriedOnce = true;
        var rRes = ee3PostJson(playUrl, { retry: true }, moviePath);
        if (rRes && rRes.data) st = rRes.data;
        if (st.state === "ready" && st.localUrl) return st;
        continue;
      }
      return null;
    }
    if (st.state === "none") {
      // Server reset or hasn't started yet; trigger once
      var p2 = ee3PostJson(playUrl, { retry: false }, moviePath);
      if (p2 && p2.data) st = p2.data;
      if (st.state === "ready" && st.localUrl) return st;
      if (st.state === "failed" && st.retryable === false) return null;
    }
  }
  return null;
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
  if (!decoded) return [];

  var st = ee3EnsureReadyStatus(id, decoded.status || {});
  if (!st || st.state !== "ready" || !st.localUrl) return [];

  // Re-read cookie in case polling refreshed session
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
  var subFiles = ee3FetchSubtitlesList(tmdbId, decoded.subtitles);
  var extSubs = ee3BuildSubtitles(tmdbId, subFiles);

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
