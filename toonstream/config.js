var TS_BASE = "https://toonstream.us";
var TB_MIRROR = "https://tooniboy.xyz";
var USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";
var TS_HEADERS = {
  "User-Agent": USER_AGENT,
  "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
  "Referer": TS_BASE + "/"
};

function httpGetText(url, headers) {
  try {
    var raw = Network.get(url, JSON.stringify(headers || TS_HEADERS));
    var resp = JSON.parse(raw || "{}");
    return {
      status: resp.status || 0,
      body: String(resp.body || "")
    };
  } catch (e) {
    return { status: 0, body: "" };
  }
}

function httpPostText(url, headers, body) {
  try {
    var raw = Network.post(url, JSON.stringify(headers || TS_HEADERS), String(body || ""));
    var resp = JSON.parse(raw || "{}");
    return {
      status: resp.status || 0,
      body: String(resp.body || "")
    };
  } catch (e) {
    return { status: 0, body: "" };
  }
}

function decodeEntities(text) {
  return String(text || "")
    .replace(/&amp;/g, "&")
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&quot;/g, '"')
    .replace(/&#0?39;/g, "'")
    .replace(/&#8217;/g, "'")
    .replace(/&#8211;/g, "-")
    .replace(/&nbsp;/g, " ");
}

function stripTags(text) {
  return decodeEntities(String(text || "").replace(/<[^>]*>/g, " ")).replace(/\s+/g, " ").trim();
}

function absUrl(url, base) {
  var u = String(url || "").trim();
  if (!u) return "";
  if (/^https?:\/\//i.test(u)) return u;
  if (u.indexOf("//") === 0) return "https:" + u;
  if (u.charAt(0) === "/") return (base || TS_BASE) + u;
  return (base || TS_BASE) + "/" + u;
}

function parseArticles(html) {
  var items = [];
  var seen = {};
  var re = /<article[^>]*>[\s\S]*?<\/article>/gi;
  var m;
  while ((m = re.exec(html)) !== null) {
    var blk = m[0];
    var hrefM = blk.match(/href="([^"]*\/(?:series|movies)\/[^"]+)"/i);
    if (!hrefM) continue;
    var path = hrefM[1].replace(/^https?:\/\/[^\/]+/i, "").trim();
    if (!path || path.indexOf("/category/") === 0 || path === "/movies/" || path === "/series/") continue;
    if (seen[path]) continue;
    seen[path] = true;

    var titleM = blk.match(/<h[23][^>]*class="[^"]*entry-title[^"]*"[^>]*>([\s\S]*?)<\/h[23]>/i);
    var imgM = blk.match(/<img[^>]+(?:data-src|src)="([^"]+)"/i);
    var altM = blk.match(/<img[^>]+alt="([^"]+)"/i);
    var scoreM = blk.match(/TMDB<\/span>\s*([0-9.]+)/i);
    var title = titleM ? stripTags(titleM[1]) : (altM ? decodeEntities(altM[1]).trim() : "");
    if (!title) continue;
    var img = imgM ? absUrl(imgM[1], TS_BASE) : "";
    if (img.indexOf("data:image") === 0) img = "";
    var isMovie = path.indexOf("/movies/") !== -1;
    var scoreVal = null;
    if (scoreM) {
      var n = parseFloat(scoreM[1]);
      if (!isNaN(n) && n > 0) scoreVal = n.toFixed(1);
    }
    items.push({
      id: path,
      titel: title,
      Img: img,
      Type: isMovie ? "movie" : "tv",
      score: scoreVal,
      hasSub: false,
      hasDub: false,
      isHorizontal: false
    });
  }
  return items;
}

function getApisList() {
  return {
    provider: "toonstream",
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
