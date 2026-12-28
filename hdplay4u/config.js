var HD4U_ORIGIN = "https://hdplay4u.net";
var HD4U_TMDB_W500 = "https://image.tmdb.org/t/p/w500";
var HD4U_TMDB_W1280 = "https://image.tmdb.org/t/p/w1280";
var HD4U_UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
var HD4U_SEAL_KEY = "f7329be5140bfa12d1865b74cb5b39a310bf83344e86a977dce89065d549f926";

var HD4U_HEADERS = {
  "User-Agent": HD4U_UA,
  "Referer": HD4U_ORIGIN + "/",
  "Accept": "application/json,text/html,*/*"
};

var HD4U_STREAM_HEADERS = {
  "User-Agent": HD4U_UA,
  "Referer": HD4U_ORIGIN + "/",
  "Origin": HD4U_ORIGIN
};

function hd4uGetText(url, headers) {
  try {
    var raw = Network.get(url, JSON.stringify(headers || HD4U_HEADERS));
    var resp = JSON.parse(raw || "{}");
    return {
      status: resp.status || 0,
      body: String(resp.body || "")
    };
  } catch (e) {
    return { status: 0, body: "" };
  }
}

function hd4uGetJson(url, headers) {
  var res = hd4uGetText(url, headers);
  if (res.status >= 200 && res.status < 300 && res.body) {
    try {
      return JSON.parse(res.body);
    } catch (e) {}
  }
  return null;
}

function hd4uParsePaPlay(html) {
  if (!html) return null;
  var marker = "window.__PA_PLAY__";
  var idx = html.indexOf(marker);
  if (idx === -1) return null;
  var eq = html.indexOf("=", idx);
  if (eq === -1) return null;
  var start = html.indexOf("{", eq);
  if (start === -1) return null;
  var depth = 0;
  var inStr = false;
  var esc = false;
  for (var i = start; i < html.length; i++) {
    var ch = html.charAt(i);
    if (esc) { esc = false; continue; }
    if (inStr) {
      if (ch === "\\") esc = true;
      else if (ch === "\"") inStr = false;
      continue;
    }
    if (ch === "\"") { inStr = true; continue; }
    if (ch === "{") depth++;
    else if (ch === "}") {
      depth--;
      if (depth === 0) {
        try {
          return JSON.parse(html.slice(start, i + 1));
        } catch (e) {
          return null;
        }
      }
    }
  }
  return null;
}

function hd4uSolvePow(kObj) {
  if (!kObj || !kObj.s || !kObj.c || !kObj.b) return null;
  var maxN = typeof kObj.m === "number" && kObj.m > 0 ? kObj.m : 200000;
  try {
    if (typeof CryptoBridge !== "undefined" && CryptoBridge && typeof CryptoBridge.solveSha256PowXor === "function") {
      var decStr = String(CryptoBridge.solveSha256PowXor(String(kObj.s), String(kObj.c), maxN, String(kObj.b), HD4U_SEAL_KEY) || "");
      if (decStr) return JSON.parse(decStr);
    }
  } catch (e) {}
  return null;
}

function hd4uParseId(rawId, fallbackType) {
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
    mediaType: String(fallbackType || "").toLowerCase() === "movie" ? "movie" : "tv",
    id: parts[0],
    season: 1,
    episode: 1
  };
}

function hd4uImg(path, isBackdrop) {
  if (!path) return "";
  var s = String(path).trim();
  if (s.indexOf("http") === 0) return s;
  if (s.charAt(0) !== "/") s = "/" + s;
  return (isBackdrop ? HD4U_TMDB_W1280 : HD4U_TMDB_W500) + s;
}

function hd4uToCard(item, preferHorizontal) {
  if (!item || !item.title) return null;
  var imdb = String(item.imdb_id || item.imdb || item.key || "").trim();
  if (!imdb) return null;
  var isSeries = String(item.media_type || "").toLowerCase() === "series" || String(item.watch || "").indexOf("/series/") === 0;
  var mType = isSeries ? "tv" : "movie";
  var poster = hd4uImg(item.poster || item.poster_sm || item.poster_url || item.poster_path, false);
  var bg = hd4uImg(item.backdrop || item.backdrop_path, true);
  var img = preferHorizontal ? (bg || poster) : (poster || bg);
  if (!img) return null;
  var yearNum = parseInt(String(item.year || "").slice(0, 4), 10);
  var langs = Array.isArray(item.langs || item.languages) ? (item.langs || item.languages) : [];
  var hasDub = false;
  for (var i = 0; i < langs.length; i++) {
    var code = String(langs[i] || "").toUpperCase();
    if (code === "HI" || code === "TA" || code === "TE" || code === "ML" || code === "KN") {
      hasDub = true;
      break;
    }
  }
  return {
    id: mType + "::" + imdb,
    titel: String(item.title).trim(),
    Img: img,
    Type: mType,
    score: null,
    year: isNaN(yearNum) ? null : yearNum,
    hasSub: false,
    hasDub: false,
    isHorizontal: !!preferHorizontal
  };
}

function getApisList() {
  return {
    provider: "hdplay4u",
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
