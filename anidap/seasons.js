function handleSeasons(req) {
  var cid = (req.id || "").trim();
  var mt = req.type || "tv";
  var rt = req.request_type || "season_info";
  if (!cid) return {};

  try {
    var detailData = gqlPost(
      "query ($id: String!) { anime(id: $id) { id anilistId format episodeCount subCount dubCount } }",
      { id: cid }
    );
    var animeInfo = detailData.anime || {};
    var slug = animeInfo.id || cid;
    var anilistId = typeof animeInfo.anilistId === "number" ? animeInfo.anilistId : "";
    var subCount = typeof animeInfo.subCount === "number" ? animeInfo.subCount : 9999;
    var dubCount = typeof animeInfo.dubCount === "number" ? animeInfo.dubCount : 0;

    var epRespRaw = Network.get(CHAD_API + "/episodes?id=" + encodeURIComponent(slug), JSON.stringify(HEADERS));
    var epBody = JSON.parse(epRespRaw || "{}");
    var epList = [];
    try {
      var parsed = JSON.parse(epBody.body || "[]");
      if (Array.isArray(parsed)) epList = parsed;
      else if (parsed && Array.isArray(parsed.data)) epList = parsed.data;
    } catch (e) {
      epList = [];
    }

    var eps = [];
    if (epList.length > 0) {
      epList.forEach(function(e, idx) {
        var epNum = Number(e.number || (idx + 1));
        if (!epNum || epNum <= 0) return;
        var titles = e.titles || {};
        var epTitle = (titles.en && String(titles.en).trim()) ||
          (e.title && String(e.title).trim()) ||
          ("Episode " + epNum);
        var hasSub = typeof e.hasSub === "boolean" ? e.hasSub : (subCount > 0 && epNum <= subCount);
        var hasDub = typeof e.hasDub === "boolean" ? e.hasDub : (epNum <= dubCount);
        var tags = [];
        if (hasSub) tags.push("SUB");
        if (hasDub) tags.push("DUB");
        if (e.isFiller) tags.push("Filler");
        eps.push({
          ep_no: epNum,
          id: slug + "::" + epNum + "::" + anilistId,
          title: epTitle,
          img: e.img || "",
          plot: stripHtml(e.description || ""),
          tags: tags,
          hasSub: hasSub,
          hasDub: hasDub,
          isFiller: !!e.isFiller
        });
      });
    } else {
      var count = Number(animeInfo.episodeCount || 1);
      if (mt === "movie" || count <= 1) count = 1;
      for (var k = 1; k <= count; k++) {
        eps.push({
          ep_no: k,
          id: slug + "::" + k + "::" + anilistId,
          title: mt === "movie" ? "Full Movie" : ("Episode " + k),
          img: "",
          plot: "",
          tags: [],
          hasSub: subCount > 0 && k <= subCount,
          hasDub: k <= dubCount,
          isFiller: false
        });
      }
    }

    eps.sort(function(a, b) { return a.ep_no - b.ep_no; });
    if (rt === "season_ep_info") {
      return { episodes: eps };
    }

    var seasonLabel = mt === "movie" ? "Full Movie" : ("Episodes 1 - " + eps.length);
    return {
      seasons: [{
        season_no: "1",
        name: "Season 1",
        id: [{ name: seasonLabel, id: slug }]
      }],
      episodes: eps
    };
  } catch (e) {
    return {};
  }
}
