function ee3SortQueryForFeed(feedName, page) {
  var yr = new Date().getFullYear() - 1;
  var base = EE3_ORIGIN + "/api/movies?perPage=50&page=" + encodeURIComponent(String(page));
  if (feedName === "Popular") return base + "&sort=-popularity";
  if (feedName === "Top Rated") return base + "&sort=-tmdb_data.vote_average&min_vote_count=1000&min_rating=7";
  if (feedName === "Trending") return base + "&sort=-vote_count&year_from=" + String(yr);
  if (feedName === "Quick Watches") return base + "&sort=-vote_count&max_runtime=100";
  if (feedName === "Hidden Gems") return base + "&sort=-tmdb_data.vote_average&max_vote_count=1000&min_rating=7";
  if (feedName === "recently_added" || feedName === "New Releases") return base + "&sort=-release_date";
  if (feedName.indexOf("genre:") === 0) {
    return base + "&genre=" + encodeURIComponent(feedName.slice(6)) + "&sort=-popularity";
  }
  return base + "&sort=-popularity";
}

function handleHome(req) {
  var feedId = String(req.id || "hp:Popular").trim();
  var page = parseInt(req.page || "1", 10);
  if (isNaN(page) || page < 1) page = 1;
  var feedName = feedId.indexOf("hp:") === 0 ? feedId.slice(3) : feedId;
  var isHoriz = feedName === "Trending" && page === 1 && !!req.horizontal;
  if (page === 1 && feedName.indexOf("genre:") !== 0 && feedName !== "New Releases") {
    var hpJson = ee3GetJson(EE3_ORIGIN + "/__data.json", true);
    var decoded = ee3DecodePageNode(hpJson, 2);
    if (decoded) {
      var list = [];
      if (feedName === "recently_added") {
        list = Array.isArray(decoded.recently_added) ? decoded.recently_added : [];
      } else if (Array.isArray(decoded.homepage_lists)) {
        for (var i = 0; i < decoded.homepage_lists.length; i++) {
          var lst = decoded.homepage_lists[i];
          if (lst && lst.name === feedName && lst.expand && Array.isArray(lst.expand.movies)) {
            list = lst.expand.movies;
            break;
          }
        }
      }
      if (list.length >= 20) {
        var cards = [];
        for (var j = 0; j < list.length; j++) {
          var c = toEe3Card(list[j], isHoriz);
          if (c) cards.push(c);
        }
        return { data: cards, hasNext: true };
      }
    }
  }
  var apiUrl = ee3SortQueryForFeed(feedName, page);
  var json = ee3GetJson(apiUrl, true);
  var items = (json && Array.isArray(json.items)) ? json.items : [];
  var out = [];
  for (var k = 0; k < items.length; k++) {
    var card = toEe3Card(items[k], isHoriz);
    if (card) out.push(card);
  }
  var totalPages = (json && typeof json.totalPages === "number") ? json.totalPages : 1;
  return {
    data: out,
    hasNext: page < totalPages && out.length > 0
  };
}

function handleSearch(req) {
  var q = String(req.searchKey || req.query || "").trim();
  if (!q) return { data: [], hasNext: false };
  var page = parseInt(req.page || "1", 10);
  if (isNaN(page) || page < 1) page = 1;
  var url = EE3_ORIGIN + "/api/movies?query=" + encodeURIComponent(q) + "&page=" + encodeURIComponent(String(page)) + "&perPage=50";
  var json = ee3GetJson(url, true);
  var items = (json && Array.isArray(json.items)) ? json.items : [];
  var out = [];
  for (var i = 0; i < items.length; i++) {
    var card = toEe3Card(items[i], false);
    if (card) out.push(card);
  }
  var totalPages = (json && typeof json.totalPages === "number") ? json.totalPages : 1;
  return {
    data: out,
    hasNext: page < totalPages && out.length > 0
  };
}
