function handleHome(req) {
  var cid = String(req.id || "home").trim();
  var pageNum = parseInt(req.page || "1", 10);
  if (isNaN(pageNum) || pageNum < 1) pageNum = 1;

  var url = TS_BASE + "/home";
  if (cid !== "home") {
    url = TS_BASE + "/" + cid + "?type=all&page=" + pageNum;
  } else if (pageNum > 1) {
    return { data: [], hasNext: false };
  }

  var resp = httpGetText(url);
  if (resp.status < 200 || resp.status >= 300 || !resp.body) {
    return { data: [], hasNext: false };
  }
  var items = parseArticles(resp.body);
  var hasNext = (cid !== "home") && (resp.body.indexOf("page=" + (pageNum + 1)) !== -1);
  return { data: items, hasNext: hasNext };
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
            hasSub: true,
            hasDub: true
          });
        });
        return { data: quickOut.slice(0, 8), hasNext: false };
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
