function handleHome(req) {
  var cid = String(req.id || "trending").trim();
  var pageNum = parseInt(req.page || "1", 10);
  if (isNaN(pageNum) || pageNum < 1) pageNum = 1;

  if (cid === "spotlight" && pageNum === 1) {
    var homeData = httpGetJson(ANIYAN_BASE + "/data/home");
    if (!homeData || !Array.isArray(homeData.anime)) return { data: [], hasNext: false };
    var byId = {};
    homeData.anime.forEach(function(item) {
      if (item && item.id) byId[String(item.id)] = item;
    });
    var ids = (homeData.lists && Array.isArray(homeData.lists.spotlight)) ? homeData.lists.spotlight : [];
    var out = [];
    ids.forEach(function(id) {
      var card = toCardItem(byId[String(id)], true);
      if (card) out.push(card);
    });
    if (out.length === 0) {
      homeData.anime.slice(0, 10).forEach(function(item) {
        var card = toCardItem(item, true);
        if (card) out.push(card);
      });
    }
    return { data: out, hasNext: false };
  }

  var viewMap = {
    spotlight: "trending",
    trending: "trending",
    latest: "latest",
    new: "new",
    popular: "popular",
    ongoing: "ongoing",
    completed: "completed"
  };
  var view = viewMap[cid] || "trending";
  var url = ANIYAN_BASE + "/data/browse?view=" + encodeURIComponent(view) + "&page=" + pageNum;
  var data = httpGetJson(url);
  if (!data || !Array.isArray(data.anime)) return { data: [], hasNext: false };

  var items = [];
  data.anime.forEach(function(node) {
    var card = toCardItem(node, cid === "spotlight");
    if (card) items.push(card);
  });
  var total = Number(data.total || 0);
  var hasNext = total > 0 ? (pageNum * 21 < total) : (items.length >= 21);
  return { data: items, hasNext: hasNext };
}

function handleSearch(req) {
  var q = String(req.searchKey || "").trim();
  if (!q) return { data: [], hasNext: false };
  var rt = String(req.request_type || "allsearch");
  var pageNum = parseInt(req.page || "1", 10);
  if (isNaN(pageNum) || pageNum < 1) pageNum = 1;

  if (rt === "qsearch") {
    var sq = httpGetJson(ANIYAN_BASE + "/data/suggest?q=" + encodeURIComponent(q));
    var sList = (sq && Array.isArray(sq.anime)) ? sq.anime : [];
    var sOut = [];
    sList.forEach(function(node) {
      var card = toCardItem(node, false);
      if (card) sOut.push(card);
    });
    return { data: sOut.slice(0, 10), hasNext: false };
  }

  var url = ANIYAN_BASE + "/data/browse?view=search&keyword=" + encodeURIComponent(q) + "&page=" + pageNum;
  var data = httpGetJson(url);
  if (!data || !Array.isArray(data.anime)) return { data: [], hasNext: false };
  var out = [];
  data.anime.forEach(function(node) {
    var card = toCardItem(node, false);
    if (card) out.push(card);
  });
  var total = Number(data.total || 0);
  var hasNext = total > 0 ? (pageNum * 21 < total) : (out.length >= 21);
  return { data: out, hasNext: hasNext };
}
