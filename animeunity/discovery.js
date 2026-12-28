function handleHome(req) {
  var cid = String(req.id || "home").trim();
  var pageNum = parseInt(req.page || "1", 10);
  if (isNaN(pageNum) || pageNum < 1) pageNum = 1;

  var routes = {
    home: AU_BASE + "/",
    latest: AU_BASE + "/archive?sort_by=latest",
    topday: AU_BASE + "/top-anime?period=day",
    ongoing: AU_BASE + "/archive?status=ongoing",
    upcoming: AU_BASE + "/archive?status=upcoming",
    movies: AU_BASE + "/archive?type=movie",
    tv: AU_BASE + "/archive?type=tv"
  };

  if (cid === "home" && pageNum > 1) {
    return { data: [], hasNext: false };
  }

  var url = routes[cid] || AU_BASE + "/";
  if (cid !== "home" && pageNum > 1) {
    url += (url.indexOf("?") >= 0 ? "&" : "?") + "page=" + pageNum;
  }

  var resp = httpGetText(url);
  if (resp.status < 200 || resp.status >= 300 || !resp.body) {
    return { data: [], hasNext: false };
  }

  var items = parseCards(resp.body);
  if (cid === "home") items = items.slice(0, 30);
  var hasNext = cid !== "home" && items.length > 0 && resp.body.indexOf("page=" + (pageNum + 1)) !== -1;
  return { data: items, hasNext: hasNext };
}

function searchToCard(node) {
  if (!node || node.id === undefined || node.id === null || !node.slug) return null;
  var title = String(node.title || node.title_it || node.title_ja || node.slug).trim();
  if (!title) return null;

  var poster = node.images && node.images.poster ? String(node.images.poster) : "";
  var hasSub = false;
  var hasDub = false;
  var epCount = 0;
  if (Array.isArray(node.variants)) {
    node.variants.forEach(function(v) {
      if (!v) return;
      if (v.language === "ita") hasDub = true;
      if (v.language === "jpn") hasSub = true;
      var c = Number(v.episodes_count || 0);
      if (c > epCount) epCount = c;
    });
  } else {
    hasSub = true;
  }

  var yearVal = Number(node.year || 0);
  var totalEps = Number(node.total_episodes || 0);
  return {
    id: "/anime/" + node.id + "-" + node.slug,
    titel: title,
    Img: poster,
    Type: node.type === "movie" ? "movie" : "tv",
    year: yearVal > 1900 ? yearVal : null,
    score: formatScore10(node.score),
    hasSub: hasSub,
    hasDub: hasDub,
    episodeCount: epCount > 0 ? epCount : (totalEps > 0 ? totalEps : null),
    isHorizontal: false
  };
}

function handleSearch(req) {
  var q = String(req.searchKey || "").trim();
  if (!q) return { data: [], hasNext: false };

  var json = httpGetJson(AU_BASE + "/api/search?q=" + encodeURIComponent(q), AU_API_HEADERS);
  if (!json || !Array.isArray(json.data)) {
    return { data: [], hasNext: false };
  }

  var items = [];
  json.data.forEach(function(node) {
    var card = searchToCard(node);
    if (card) items.push(card);
  });

  var rt = String(req.request_type || "allsearch");
  if (rt === "msearch") {
    items = items.filter(function(c) { return c.Type === "movie"; });
  } else if (rt === "tvsearch") {
    items = items.filter(function(c) { return c.Type === "tv"; });
  }

  if (rt === "qsearch") items = items.slice(0, 8);
  return { data: items, hasNext: false };
}