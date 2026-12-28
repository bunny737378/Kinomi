var URL = "https://anidap.lol";
var GQL = "https://graphql.anidap.lol/graphql";
var CHAD_API = "https://chad.anidap.lol/rest/api";
var SOURCES_API = "https://pp.animex.one/rest/api";
var ANIEMBED_ORIGIN = "https://aniembed.se";
var ANIEMBED_REFERER = "https://aniembed.se/";
var USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

var HEADERS = {
  "User-Agent": USER_AGENT,
  "Referer": "https://anidap.lol/",
  "Origin": "https://anidap.lol",
  "Content-Type": "application/json",
  "Accept": "application/json"
};

var EMBED_HEADERS = {
  "User-Agent": USER_AGENT,
  "Referer": ANIEMBED_REFERER,
  "Origin": ANIEMBED_ORIGIN,
  "Accept": "application/json"
};

var TOKEN_HOSTS = {
  zuna: "https://sv.123movieshd.se",
  yuki: "https://sc.123movieshd.se",
  beep: "https://sc.123movieshd.se",
  kite: "https://sc.123movieshd.se"
};

var CARD_FIELDS = [
  "id",
  "anilistId",
  "titleEnglish",
  "titleRomaji",
  "format",
  "status",
  "episodeCount",
  "subCount",
  "dubCount",
  "averageScore",
  "seasonYear",
  "season",
  "duration",
  "coverImage",
  "bannerImage",
  "backdropUrl",
  "color",
  "genres",
  "studios",
  "description"
].join("\n");

function gqlPost(query, variables) {
  var payload = JSON.stringify({
    query: query,
    variables: variables || {}
  });
  var respRaw = Network.post(GQL, JSON.stringify(HEADERS), payload);
  var resp = JSON.parse(respRaw || "{}");
  var body = JSON.parse(resp.body || "{}");
  return body.data || {};
}

function pickTitle(node, fallbackId) {
  if (!node) return fallbackId || "";
  var en = typeof node.titleEnglish === "string" ? node.titleEnglish.trim() : "";
  var ro = typeof node.titleRomaji === "string" ? node.titleRomaji.trim() : "";
  var raw = typeof node.title === "string" ? node.title.trim() : "";
  return en || ro || raw || fallbackId || "";
}

function pickCover(coverObj, fallback) {
  if (!coverObj) return fallback || "";
  if (typeof coverObj === "string") return coverObj || fallback || "";
  return coverObj.extraLarge || coverObj.large || coverObj.medium || fallback || "";
}

function stripHtml(text) {
  if (!text) return "";
  return String(text)
    .replace(/<br\s*\/?>/gi, "\n")
    .replace(/<[^>]+>/g, "")
    .replace(/&quot;/g, "\"")
    .replace(/&#039;|&apos;/g, "'")
    .replace(/&amp;/g, "&")
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/\n{3,}/g, "\n\n")
    .trim();
}

function isMovieFormat(fmt) {
  var f = String(fmt || "").toUpperCase();
  return f === "MOVIE";
}

function formatScore10(avgScore) {
  if (typeof avgScore !== "number" || avgScore <= 0) return null;
  var ten = avgScore > 10 ? (avgScore / 10.0) : avgScore;
  return ten.toFixed(1);
}

function toCardItem(node, preferHorizontal) {
  if (!node || !node.id) return null;
  var title = pickTitle(node, node.id);
  var poster = pickCover(node.coverImage, "");
  var backdrop = node.backdropUrl || node.bannerImage || "";
  var img = preferHorizontal ? (backdrop || poster) : (poster || backdrop);
  if (!img || !title) return null;
  var subCnt = typeof node.subCount === "number" ? node.subCount : null;
  var dubCnt = typeof node.dubCount === "number" ? node.dubCount : null;
  var epCnt = typeof node.episodeCount === "number" ? node.episodeCount : null;
  return {
    titel: title,
    Img: img,
    id: String(node.id),
    Type: isMovieFormat(node.format) ? "movie" : "tv",
    score: formatScore10(node.averageScore),
    year: typeof node.seasonYear === "number" ? node.seasonYear : null,
    hasSub: subCnt !== null ? subCnt > 0 : true,
    hasDub: dubCnt !== null ? dubCnt > 0 : false,
    subCount: subCnt,
    dubCount: dubCnt,
    episodeCount: epCnt,
    isHorizontal: !!preferHorizontal
  };
}

function getApisList() {
  return {
    provider: "anidap",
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
