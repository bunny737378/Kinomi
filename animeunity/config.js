var AU_BASE = "https://animeunity.cv";
var USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";
var AU_HEADERS = {
  "User-Agent": USER_AGENT,
  "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
  "Referer": AU_BASE + "/"
};
var AU_API_HEADERS = {
  "User-Agent": USER_AGENT,
  "Accept": "application/json, text/plain, */*",
  "Referer": AU_BASE + "/",
  "X-Requested-With": "XMLHttpRequest"
};

function httpGetText(url, headers) {
  try {
    var raw = Network.get(url, JSON.stringify(headers || AU_HEADERS));
    var resp = JSON.parse(raw || "{}");
    return {
      status: resp.status || 0,
      body: String(resp.body || "")
    };
  } catch (e) {
    return { status: 0, body: "" };
  }
}

function httpGetJson(url, headers) {
  try {
    var resp = httpGetText(url, headers || AU_API_HEADERS);
    if (resp.status >= 200 && resp.status < 300 && resp.body) {
      return JSON.parse(resp.body);
    }
  } catch (e) {}
  return null;
}

function decodeEntities(text) {
  return String(text || "")
    .replace(/&amp;/g, "&")
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&quot;/g, '"')
    .replace(/&#0?39;/g, "'")
    .replace(/&#x27;/gi, "'")
    .replace(/&apos;/g, "'")
    .replace(/&#8217;/g, "'")
    .replace(/&#8211;/g, "-")
    .replace(/&nbsp;/g, " ")
    .replace(/&#(\d+);/g, function(m, n) { return String.fromCharCode(parseInt(n, 10)); })
    .replace(/&#x([0-9a-fA-F]+);/g, function(m, n) { return String.fromCharCode(parseInt(n, 16)); });
}

function stripTags(text) {
  return decodeEntities(String(text || "").replace(/<[^>]*>/g, " ")).replace(/\s+/g, " ").trim();
}

function absUrl(url, base) {
  var u = String(url || "").trim();
  if (!u) return "";
  if (/^https?:\/\//i.test(u)) return u;
  if (u.indexOf("//") === 0) return "https:" + u;
  if (u.charAt(0) === "/") return (base || AU_BASE) + u;
  return (base || AU_BASE) + "/" + u;
}

function animeLocalId(path) {
  var s = String(path || "");
  var m = s.match(/\/anime\/(\d+)(?:-|\/|$)/) || s.match(/^(\d+)(?:-|\/|$)/);
  return m ? m[1] : "";
}

function animeSlug(path) {
  var s = String(path || "");
  var m = s.match(/\/anime\/\d+-([a-z0-9\-]+)/i) || s.match(/^\d+-([a-z0-9\-]+)/i);
  return m ? m[1] : "";
}

function formatScore10(val) {
  if (val === null || val === undefined || val === "") return null;
  var n = parseFloat(String(val).replace(",", "."));
  if (isNaN(n) || n <= 0) return null;
  if (n > 10 && n <= 100) n = n / 10;
  return n.toFixed(1);
}

function isMovieType(t) {
  var s = String(t || "").toLowerCase();
  return s.indexOf("movie") !== -1 || s.indexOf("film") !== -1;
}

function isBadCardTitle(text) {
  var t = String(text || "").replace(/\s+/g, " ").trim();
  if (!t || t.length > 90) return true;
  if (/^[\d\s.,%:\-]+$/.test(t)) return true;
  if (/^(ep\.?|episode)\s*\d+$/i.test(t)) return true;
  if (/^(sub|dub|ita|jpn|tv|film|movie|ona|ova|special|cm|pv)$/i.test(t)) return true;
  if (/^(19|20)\d{2}$/.test(t)) return true;
  return false;
}

function parseCards(html) {
  html = String(html || "");
  var items = [];
  var seen = {};
  var re = /<a\b[^>]*href="([^"]*?\/anime\/(\d+-[a-z0-9\-]+)(?:\/\d+)?)"[^>]*>([\s\S]*?)<\/a>/gi;
  var m;
  while ((m = re.exec(html)) !== null) {
    var path = "/anime/" + m[2];
    var inner = m[3] || "";
    var imgM = inner.match(/<img\b[^>]*?(?:data-src|src)="([^"]+)"/i);
    var altM = inner.match(/<img\b[^>]*?\balt="([^"]*)"/i);
    var text = stripTags(inner);
    var item = seen[path] || null;

    if (!item) {
      var altText = altM ? decodeEntities(altM[1]).replace(/\s+/g, " ").trim() : "";
      if (!imgM && isBadCardTitle(altText) && isBadCardTitle(text)) continue;
      item = {
        id: path,
        titel: "",
        Img: "",
        Type: "tv",
        year: null,
        score: null,
        hasSub: false,
        hasDub: false,
        isHorizontal: false
      };
      seen[path] = item;
      items.push(item);
    }

    if (imgM && !item.Img) {
      var imgUrl = absUrl(decodeEntities(imgM[1]), AU_BASE);
      if (imgUrl.indexOf("data:image") !== 0) item.Img = imgUrl;
    }
    if (altM) {
      var altTitle = decodeEntities(altM[1]).replace(/\s+/g, " ").trim();
      if (altTitle && !isBadCardTitle(altTitle)) item.titel = altTitle;
    }
    if (!item.titel && !isBadCardTitle(text)) item.titel = text;

    if (text && text.length < 200) {
      if (item.year === null) {
        var yM = text.match(/\b((?:19|20)\d{2})\b/);
        if (yM) item.year = Number(yM[1]);
      }
      if (item.score === null) {
        var sM = text.match(/\b(\d{1,2})[.,](\d{2})\b/);
        if (sM) {
          item.score = formatScore10(sM[1] + "." + sM[2]);
        } else {
          var pM = text.match(/\b(\d{1,3})\s*%/);
          if (pM) item.score = formatScore10(Number(pM[1]));
        }
      }
    }
    if (text && text.length < 120) {
      if (/\b(film|movie)\b/i.test(text)) item.Type = "movie";
      if (/\bsub\b/i.test(text)) item.hasSub = true;
      if (/\bdub\b/i.test(text)) item.hasDub = true;
    }
  }

  var out = [];
  items.forEach(function(c) {
    if (c && c.titel) out.push(c);
  });
  return out;
}

function getApisList() {
  return {
    provider: "animeunity",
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