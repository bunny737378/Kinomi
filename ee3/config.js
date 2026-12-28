var EE3_ORIGIN = "https://ee3.me";
var EE3_TMDB_W500 = "https://image.tmdb.org/t/p/w500";
var EE3_TMDB_W1280 = "https://image.tmdb.org/t/p/w1280";
var EE3_UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";

var _memCookie = "";
var _memCookieExp = 0;

function ee3StoreGet(key) {
  try {
    if (typeof Storage !== "undefined" && Storage && typeof Storage.get === "function") {
      return String(Storage.get(key) || "").trim();
    }
  } catch (e) {}
  return "";
}

function ee3StoreSet(key, val) {
  try {
    if (typeof Storage !== "undefined" && Storage && typeof Storage.set === "function") {
      Storage.set(key, String(val || ""));
    }
  } catch (e) {}
}

function ee3StoreRemove(key) {
  try {
    if (typeof Storage !== "undefined" && Storage && typeof Storage.remove === "function") {
      Storage.remove(key);
    }
  } catch (e) {}
}

function ee3FormEncode(obj) {
  var parts = [];
  for (var k in obj) {
    if (Object.prototype.hasOwnProperty.call(obj, k)) {
      parts.push(encodeURIComponent(k) + "=" + encodeURIComponent(String(obj[k])));
    }
  }
  return parts.join("&");
}

function ee3ExtractSessionCookie(headersObj) {
  if (!headersObj) return "";
  var raw = "";
  for (var k in headersObj) {
    if (Object.prototype.hasOwnProperty.call(headersObj, k)) {
      if (String(k).toLowerCase() === "set-cookie") {
        raw = String(headersObj[k] || "");
        break;
      }
    }
  }
  if (!raw) return "";
  var m = raw.match(/(session=[^;\s,]+)/i);
  return m ? m[1] : "";
}

function ee3ClearSession() {
  _memCookie = "";
  _memCookieExp = 0;
  ee3StoreRemove("sessionCookie");
  ee3StoreRemove("sessionCookieExp");
}

function ee3Login() {
  var user = ee3StoreGet("username");
  var pass = ee3StoreGet("password");
  if (!user || !pass) return "";

  try {
    var hdrs = {
      "User-Agent": EE3_UA,
      "Content-Type": "application/x-www-form-urlencoded",
      "Origin": EE3_ORIGIN,
      "Referer": EE3_ORIGIN + "/login",
      "x-sveltekit-action": "true",
      "Accept": "application/json"
    };
    var body = ee3FormEncode({
      username: user,
      password: pass,
      redirectTo: ""
    });
    var raw = Network.post(EE3_ORIGIN + "/login", JSON.stringify(hdrs), body);
    var resp = JSON.parse(raw || "{}");
    var cookie = ee3ExtractSessionCookie(resp.headers);
    if (cookie && resp.status >= 200 && resp.status < 400) {
      var exp = Date.now() + (6 * 24 * 60 * 60 * 1000);
      _memCookie = cookie;
      _memCookieExp = exp;
      ee3StoreSet("sessionCookie", cookie);
      ee3StoreSet("sessionCookieExp", String(exp));
      return cookie;
    }
  } catch (e) {}
  return "";
}

function ee3GetCookie(forceRefresh) {
  var saved = ee3StoreGet("sessionCookie");
  var savedUser = ee3StoreGet("username");
  if (!saved && !savedUser) {
    _memCookie = "";
    _memCookieExp = 0;
    return "";
  }
  if (!forceRefresh) {
    var now = Date.now();
    if (saved && _memCookie === saved && now < _memCookieExp - 60000) return _memCookie;
    var savedExp = parseInt(ee3StoreGet("sessionCookieExp") || "0", 10);
    if (saved && savedExp > 0 && now < savedExp - 60000) {
      _memCookie = saved;
      _memCookieExp = savedExp;
      return saved;
    }
  }
  return ee3Login();
}

function ee3IsLoginRedirect(body) {
  if (!body) return false;
  var head = String(body).slice(0, 600).toLowerCase();
  if (head.indexOf("<!doctype html") === -1) return false;
  return head.indexOf("login") !== -1 || head.indexOf("sign in") !== -1 || head.indexOf("password") !== -1;
}

function ee3GetJson(url, retryOnAuth) {
  var cookie = ee3GetCookie(false);
  if (!cookie) return null;
  try {
    var hdrs = {
      "User-Agent": EE3_UA,
      "Cookie": cookie,
      "Accept": "application/json",
      "Referer": EE3_ORIGIN + "/"
    };
    var raw = Network.get(url, JSON.stringify(hdrs));
    var resp = JSON.parse(raw || "{}");
    var body = String(resp.body || "");
    if ((resp.status === 401 || resp.status === 403 || ee3IsLoginRedirect(body)) && retryOnAuth !== false) {
      ee3ClearSession();
      var refreshed = ee3GetCookie(true);
      if (!refreshed) return null;
      return ee3GetJson(url, false);
    }
    if (resp.status >= 200 && resp.status < 300 && body) {
      return JSON.parse(body);
    }
  } catch (e) {}
  return null;
}

function decodeSvelteData(dataArr, idx, depth) {
  var d = depth || 0;
  if (d > 12) return null;
  if (typeof idx !== "number" || idx < 0 || idx >= dataArr.length) return idx;
  var val = dataArr[idx];
  if (val === null || val === undefined) return val;
  var t = typeof val;
  if (t === "boolean" || t === "number" || t === "string") return val;
  if (Array.isArray(val)) {
    if (val.length === 2 && (val[0] === "Date" || val[0] === "URL")) return val[1];
    if (val.length === 2 && val[0] === "Set" && Array.isArray(val[1])) {
      var sOut = [];
      for (var s = 0; s < val[1].length; s++) {
        sOut.push(decodeSvelteData(dataArr, val[1][s], d + 1));
      }
      return sOut;
    }
    var arrOut = [];
    for (var i = 0; i < val.length; i++) {
      arrOut.push(decodeSvelteData(dataArr, val[i], d + 1));
    }
    return arrOut;
  }
  if (t === "object") {
    var objOut = {};
    for (var k in val) {
      if (Object.prototype.hasOwnProperty.call(val, k)) {
        objOut[k] = decodeSvelteData(dataArr, val[k], d + 1);
      }
    }
    return objOut;
  }
  return val;
}

function ee3DecodePageNode(json, nodeIndex) {
  if (!json || !Array.isArray(json.nodes)) return null;
  var idx = typeof nodeIndex === "number" ? nodeIndex : 2;
  var node = json.nodes[idx];
  if (!node || !Array.isArray(node.data) || node.data.length === 0) return null;
  return decodeSvelteData(node.data, 0, 0);
}

function ee3Poster(p) {
  return p ? (EE3_TMDB_W500 + p) : "";
}

function ee3Backdrop(p) {
  return p ? (EE3_TMDB_W1280 + p) : "";
}

function ee3Year(dateStr) {
  if (!dateStr) return null;
  var m = String(dateStr).match(/^(\d{4})/);
  return m ? parseInt(m[1], 10) : null;
}

function toEe3Card(item, preferHorizontal) {
  if (!item || !item.id) return null;
  var td = item.tmdb_data || item;
  var title = String(td.title || item.title || "").trim();
  if (!title) return null;
  var poster = ee3Poster(td.poster_path || item.poster_path);
  var bg = ee3Backdrop(td.backdrop_path || item.backdrop_path);
  var img = preferHorizontal ? (bg || poster) : (poster || bg);
  if (!img) return null;
  var vote = typeof td.vote_average === "number" ? td.vote_average : (typeof item.vote_average === "number" ? item.vote_average : 0);
  var score = vote > 0 ? vote.toFixed(1) : null;
  var year = ee3Year(td.release_date || item.release_date);
  return {
    id: String(item.id),
    titel: title,
    Img: img,
    Type: "movie",
    score: score,
    year: year,
    hasSub: false,
    hasDub: false,
    isHorizontal: !!preferHorizontal
  };
}

function getApisList() {
  return {
    provider: "ee3",
    apis: {
      qsearch: true,
      parallelStreams: true,
      resolveTimeoutMs: 420000,
      settings: true,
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


function ee3Sleep(ms) {
  var delay = parseInt(ms, 10);
  if (isNaN(delay) || delay <= 0) return;
  try {
    if (typeof Utils !== "undefined" && Utils && typeof Utils.sleep === "function") {
      Utils.sleep(delay);
      return;
    }
  } catch (e) {}
  var end = Date.now() + delay;
  while (Date.now() < end) {}
}

function ee3PostJson(url, bodyObj, refererPath) {
  var cookie = ee3GetCookie(false);
  if (!cookie) return { status: 401, data: null };
  var hdrs = {
    "User-Agent": EE3_UA,
    "Accept": "application/json",
    "Content-Type": "application/json",
    "Origin": EE3_ORIGIN,
    "Referer": EE3_ORIGIN + (refererPath || "/"),
    "Cookie": cookie
  };
  var raw = Network.post(url, JSON.stringify(hdrs), bodyObj ? JSON.stringify(bodyObj) : "{}");
  var resp = {};
  try { resp = JSON.parse(raw || "{}"); } catch (e) {}
  if (resp.status === 401 || resp.status === 403) {
    cookie = ee3GetCookie(true);
    if (cookie) {
      hdrs["Cookie"] = cookie;
      raw = Network.post(url, JSON.stringify(hdrs), bodyObj ? JSON.stringify(bodyObj) : "{}");
      try { resp = JSON.parse(raw || "{}"); } catch (e) {}
    }
  }
  var parsed = null;
  if (resp.body) {
    try { parsed = JSON.parse(resp.body); } catch (e) {}
  }
  return { status: resp.status || 0, data: parsed };
}
