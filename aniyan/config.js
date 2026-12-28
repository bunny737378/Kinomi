var ANIYAN_BASE = "https://aniyan.to";
var USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";
var ANIYAN_HEADERS = {
  "User-Agent": USER_AGENT,
  "Accept": "application/json, text/plain, */*",
  "Referer": ANIYAN_BASE + "/"
};
var MEGAPLAY_ENC_KEY = "i?LMTAx0Q6,:}50U";
var MEGAPLAY_ENC_IV = "W0;27ToaUpl_P%'c";
var MEGAPLAY_TOKEN_SECRET = "MpCdnT0k3n!9f2K#xQ7vL5mR8wN1pY4s";

function httpGetJson(url, headers) {
  try {
    var raw = Network.get(url, JSON.stringify(headers || ANIYAN_HEADERS));
    var resp = JSON.parse(raw || "{}");
    if (resp.status >= 200 && resp.status < 300 && resp.body) {
      return JSON.parse(resp.body);
    }
  } catch (e) {}
  return null;
}

function httpGetText(url, headers) {
  try {
    var raw = Network.get(url, JSON.stringify(headers || ANIYAN_HEADERS));
    var resp = JSON.parse(raw || "{}");
    if (resp.status >= 200 && resp.status < 300 && resp.body) {
      return String(resp.body);
    }
  } catch (e) {}
  return "";
}

function stripHtml(text) {
  return String(text || "")
    .replace(/<[^>]*>/g, " ")
    .replace(/&amp;/g, "&")
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&quot;/g, '"')
    .replace(/&#0?39;/g, "'")
    .replace(/\s+/g, " ")
    .trim();
}

function isMovieType(t) {
  return String(t || "").toLowerCase().indexOf("movie") !== -1;
}

function toCardItem(node, isHorizontal) {
  if (!node || !node.slug) return null;
  var title = String(node.title || node.alternative || node.slug).trim();
  if (!title) return null;
  var poster = String(node.poster || node.background_image || "").trim();
  var bg = String(node.spotlight_bg || node.background_image || poster).trim();
  var scoreVal = null;
  if (node.score !== null && node.score !== undefined && String(node.score) !== "" && Number(node.score) > 0) {
    scoreVal = String(Number(node.score).toFixed(1));
  }
  var yearVal = Number(node.year || 0);
  var subCount = Number(node.sub_count !== undefined ? node.sub_count : (node.is_sub || 0));
  var dubCount = Number(node.dub_count !== undefined ? node.dub_count : (node.is_dub || 0));
  var epCount = Number(node.ep_count || subCount || dubCount || 0);
  return {
    id: String(node.slug),
    titel: title,
    Img: isHorizontal ? (bg || poster) : poster,
    Type: isMovieType(node.type) ? "movie" : "tv",
    year: yearVal > 1900 ? yearVal : null,
    score: scoreVal,
    hasSub: subCount > 0 || dubCount === 0,
    hasDub: dubCount > 0,
    subCount: subCount > 0 ? subCount : null,
    dubCount: dubCount > 0 ? dubCount : null,
    episodeCount: epCount > 0 ? epCount : null,
    isHorizontal: !!isHorizontal
  };
}

function getApisList() {
  return {
    provider: "aniyan",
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
