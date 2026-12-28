function handleHome(req) {
  var feedId = String(req.id || "trending/all/day").trim();
  var page = parseInt(req.page || "1", 10);
  if (isNaN(page) || page < 1) page = 1;
  var isHoriz = feedId === "trending/all/day" && !!req.horizontal;
  var forceType = null;
  if (feedId.indexOf("movie/") === 0 || feedId.indexOf("trending/movie/") === 0) forceType = "movie";
  else if (feedId.indexOf("tv/") === 0 || feedId.indexOf("trending/tv/") === 0) forceType = "tv";
  var pagesToFetch = (page === 1 && !isHoriz) ? [1, 2] : [page];
  var items = [];
  var seen = {};
  var totalPages = 1;
  for (var pi = 0; pi < pagesToFetch.length; pi++) {
    var pNum = pagesToFetch[pi];
    var json = tmdbGet(feedId + "?page=" + encodeURIComponent(String(pNum)));
    var results = (json && Array.isArray(json.results)) ? json.results : [];
    if (json && typeof json.total_pages === "number" && json.total_pages > totalPages) {
      totalPages = json.total_pages;
    }
    for (var i = 0; i < results.length; i++) {
      var card = toTmdbCard(results[i], forceType, isHoriz);
      if (card && !seen[card.id]) {
        seen[card.id] = true;
        items.push(card);
      }
    }
    if (pNum >= totalPages || results.length === 0) break;
  }
  var lastFetched = (page === 1 && !isHoriz) ? Math.min(2, totalPages) : page;
  return {
    data: items,
    hasNext: lastFetched < totalPages && items.length > 0
  };
}

function handleSearch(req) {
  var q = String(req.searchKey || req.query || "").trim();
  if (!q) return { data: [], hasNext: false };
  var page = parseInt(req.page || "1", 10);
  if (isNaN(page) || page < 1) page = 1;
  var ep = "search/multi";
  if (req.request_type === "msearch") ep = "search/movie";
  else if (req.request_type === "tvsearch") ep = "search/tv";
  var forceType = ep === "search/movie" ? "movie" : (ep === "search/tv" ? "tv" : null);
  var json = tmdbGet(ep + "?query=" + encodeURIComponent(q) + "&page=" + encodeURIComponent(String(page)));
  var results = (json && Array.isArray(json.results)) ? json.results : [];
  var items = [];
  results.forEach(function(item) {
    var card = toTmdbCard(item, forceType, false);
    if (card) items.push(card);
  });
  var totalPages = (json && typeof json.total_pages === "number") ? json.total_pages : 1;
  return {
    data: items,
    hasNext: page < totalPages && items.length > 0
  };
}
