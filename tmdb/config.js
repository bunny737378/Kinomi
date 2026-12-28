var TMDB_PROXY = "https://www.viduki.net/api/tmdb";
var TMDB_IMG_W500 = "https://image.tmdb.org/t/p/w500";
var TMDB_IMG_W1280 = "https://image.tmdb.org/t/p/w1280";
var CINEFORK_ORIGIN = "https://cinefork.net";
var CNO_ORIGIN = "https://cno.to";
var USER_AGENT = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36";

var TMDB_HEADERS = {
  "User-Agent": USER_AGENT,
  "Accept": "application/json",
  "Referer": "https://www.viduki.net/"
};

var CINEFORK_HEADERS = {
  "User-Agent": USER_AGENT,
  "Accept": "*/*",
  "Origin": CINEFORK_ORIGIN,
  "Referer": CINEFORK_ORIGIN + "/"
};

function httpGetJson(url, headers) {
  try {
    var raw = Network.get(url, JSON.stringify(headers || TMDB_HEADERS));
    var resp = JSON.parse(raw || "{}");
    if (resp.status >= 200 && resp.status < 300 && resp.body) {
      return JSON.parse(resp.body);
    }
  } catch (e) {}
  return null;
}

function httpGetText(url, headers) {
  try {
    var raw = Network.get(url, JSON.stringify(headers || TMDB_HEADERS));
    var resp = JSON.parse(raw || "{}");
    return {
      status: resp.status || 0,
      body: String(resp.body || "")
    };
  } catch (e) {
    return { status: 0, body: "" };
  }
}

function tmdbGet(path) {
  var sep = path.indexOf("?") >= 0 ? "&" : "?";
  return httpGetJson(TMDB_PROXY + "/" + path + sep + "language=en-US", TMDB_HEADERS);
}

function tmdbPoster(p) {
  return p ? (TMDB_IMG_W500 + p) : "";
}

function tmdbBackdrop(p) {
  return p ? (TMDB_IMG_W1280 + p) : "";
}

function extractYear(dateStr) {
  if (!dateStr) return null;
  var m = String(dateStr).match(/^(\d{4})/);
  return m ? parseInt(m[1], 10) : null;
}

function toTmdbCard(item, forceType, preferHorizontal) {
  if (!item || !item.id) return null;
  var mType = forceType || item.media_type || (item.first_air_date ? "tv" : "movie");
  if (mType !== "movie" && mType !== "tv") return null;
  var title = String(item.title || item.name || item.original_title || item.original_name || "").trim();
  if (!title) return null;
  var poster = tmdbPoster(item.poster_path);
  var bg = tmdbBackdrop(item.backdrop_path);
  var img = preferHorizontal ? (bg || poster) : (poster || bg);
  if (!img) return null;
  var score = (typeof item.vote_average === "number" && item.vote_average > 0)
    ? item.vote_average.toFixed(1)
    : null;
  var year = extractYear(item.release_date || item.first_air_date);
  return {
    id: mType + "::" + String(item.id),
    titel: title,
    Img: img,
    Type: mType,
    score: score,
    year: year,
    hasSub: false,
    hasDub: false,
    isHorizontal: !!preferHorizontal
  };
}

function parseTmdbId(rawId, fallbackType) {
  var s = String(rawId || "").trim();
  var parts = s.split("::");
  if (parts.length >= 2 && (parts[0] === "movie" || parts[0] === "tv")) {
    return {
      mediaType: parts[0],
      id: parts[1],
      season: parts[2] ? parseInt(parts[2], 10) : 1,
      episode: parts[3] ? parseInt(parts[3], 10) : 1
    };
  }
  return {
    mediaType: (String(fallbackType || "").toLowerCase() === "movie") ? "movie" : "tv",
    id: parts[0],
    season: 1,
    episode: 1
  };
}

function getApisList() {
  return {
    provider: "tmdb",
    apis: {
      qsearch: true,
      parallelStreams: true,
      searchtext: [{}]
    }
  };
}

function getCatalog() {
  return typeof CATALOG_DATA !== "undefined" ? CATALOG_DATA : {};
}

function handleRequest(reqJsonStr) {
  var req = JSON.parse(reqJsonStr || "{}");
  var type = req.request_type;
  var res = {};
  try {
    if (type === "catalog") res = getCatalog();
    else if (type === "home") res = handleHome(req);
    else if (type === "meta") res = handleMeta(req);
    else if (type === "season_info" || type === "season_ep_info") res = handleSeasons(req);
    else if (type === "stream_servers") res = handleStreamServers(req);
    else if (type === "stream_resolve") res = handleStreamResolve(req);
    else if (type === "stream") res = handleStreams(req);
    else if (type === "qsearch" || type === "allsearch" || type === "msearch" || type === "tvsearch") res = handleSearch(req);
    else if (type === "apislist") res = getApisList();
    else res = { error: "Unknown request_type: " + type };
  } catch (e) {
    res = { error: String(e) };
  }
  return JSON.stringify(res);
}
