function handleHome(req) {
  var feed = String(req.id || "type=movie").trim();
  var page = parseInt(req.page || "1", 10);
  if (isNaN(page) || page < 1) page = 1;
  var isHoriz = !!req.horizontal;
  var out = [];
  var seen = {};
  var pagesToFetch = page === 1 ? [1, 2] : [page];
  var maxPages = 1;
  for (var pi = 0; pi < pagesToFetch.length; pi++) {
    var pNum = pagesToFetch[pi];
    var url = HD4U_ORIGIN + "/api/search.php?" + feed + "&page=" + encodeURIComponent(String(pNum));
    var json = hd4uGetJson(url, HD4U_HEADERS);
    var items = (json && Array.isArray(json.items)) ? json.items : [];
    if (json && typeof json.pages === "number" && json.pages > maxPages) maxPages = json.pages;
    for (var i = 0; i < items.length; i++) {
      var card = hd4uToCard(items[i], isHoriz);
      if (card && !seen[card.id]) {
        seen[card.id] = true;
        out.push(card);
      }
    }
    if (pNum >= maxPages || items.length === 0) break;
  }
  var lastFetched = page === 1 ? Math.min(2, maxPages) : page;
  return {
    data: out,
    hasNext: lastFetched < maxPages && out.length > 0
  };
}

function handleSearch(req) {
  var q = String(req.searchKey || req.query || "").trim();
  if (!q) return { data: [], hasNext: false };
  var page = parseInt(req.page || "1", 10);
  if (isNaN(page) || page < 1) page = 1;
  var url = HD4U_ORIGIN + "/api/search.php?q=" + encodeURIComponent(q) + "&page=" + encodeURIComponent(String(page));
  if (req.request_type === "msearch") url += "&type=movie";
  else if (req.request_type === "tvsearch") url += "&type=series";
  var json = hd4uGetJson(url, HD4U_HEADERS);
  var items = (json && Array.isArray(json.items)) ? json.items : [];
  var out = [];
  for (var i = 0; i < items.length; i++) {
    var card = hd4uToCard(items[i], false);
    if (card) out.push(card);
  }
  var pages = (json && typeof json.pages === "number") ? json.pages : 1;
  return {
    data: out,
    hasNext: page < pages && out.length > 0
  };
}
