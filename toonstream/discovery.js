function handleHome(req) {
  var cid = String(req.id || "home").trim();
  var pageNum = parseInt(req.page || "1", 10);
  if (isNaN(pageNum) || pageNum < 1) pageNum = 1;
  if (cid === "home") {
    if (pageNum > 1) return { data: [], hasNext: false };
    var resp = httpGetText(TS_BASE + "/home");
    if (resp.status < 200 || resp.status >= 300 || !resp.body) return { data: [], hasNext: false };
    return { data: parseArticles(resp.body), hasNext: false };
  }
  var pagesToFetch = pageNum === 1 ? [1, 2] : [pageNum];
  var out = [];
  var seen = {};
  var hasMore = false;
  for (var pi = 0; pi < pagesToFetch.length; pi++) {
    var p = pagesToFetch[pi];
    var url = TS_BASE + "/" + cid + "?type=all&page=" + p;
    var r = httpGetText(url);
    if (r.status < 200 || r.status >= 300 || !r.body) break;
    var items = parseArticles(r.body);
    for (var i = 0; i < items.length; i++) {
      if (items[i] && !seen[items[i].id]) {
        seen[items[i].id] = true;
        out.push(items[i]);
      }
    }
    hasMore = r.body.indexOf("page=" + (p + 1)) !== -1;
    if (!hasMore || items.length === 0) break;
  }
  return { data: out, hasNext: hasMore };
}

function handleSearch(req) {
  var q = String(req.searchKey || "").trim();
  if (!q) return { data: [], hasNext: false };
  var rt = String(req.request_type || "allsearch");
  if (rt === "qsearch") {
    var apiResp = httpGetText(TS_BASE + "/search/all?q=" + encodeURIComponent(q), {
      "User-Agent": USER_AGENT,
      "Accept": "application/json",
      "Referer": TS_BASE + "/home"
    });
    if (apiResp.status >= 200 && apiResp.status < 300 && apiResp.body) {
      try {
        var json = JSON.parse(apiResp.body);
        var arr = Array.isArray(json.data) ? json.data : [];
        var quickOut = [];
        arr.forEach(function(item) {
          if (!item || !item.url || !item.title) return;
          quickOut.push({
            id: String(item.url),
            titel: String(item.title).trim(),
            Img: "",
            Type: String(item.type || "").toLowerCase() === "movie" ? "movie" : "tv",
            hasSub: false,
            hasDub: false
          });
        });
        return { data: quickOut.slice(0, 10), hasNext: false };
      } catch (e) {}
    }
  }
  var pageNum = parseInt(req.page || "1", 10);
  if (isNaN(pageNum) || pageNum < 1) pageNum = 1;
  var searchUrl = TS_BASE + "/s?q=" + encodeURIComponent(q);
  if (pageNum > 1) searchUrl += "&page=" + pageNum;
  var resp = httpGetText(searchUrl);
  if (resp.status < 200 || resp.status >= 300 || !resp.body) {
    return { data: [], hasNext: false };
  }
  var items = parseArticles(resp.body);
  var hasNext = resp.body.indexOf("page=" + (pageNum + 1)) !== -1;
  return { data: items, hasNext: hasNext };
}
