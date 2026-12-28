function handleMeta(req) {
  var slug = String(req.id || "").trim();
  if (!slug) return {};
  var data = httpGetJson(ANIYAN_BASE + "/data/anime?slug=" + encodeURIComponent(slug));
  if (!data || !Array.isArray(data.anime) || data.anime.length === 0) return {};

  var node = data.anime[0];
  var poster = String(node.poster || "").trim();
  var bg = String(node.spotlight_bg || node.background_image || poster).trim();
  var tags = [];
  if (Array.isArray(node.genres)) {
    node.genres.forEach(function(g) {
      var gName = (g && typeof g === "object") ? (g.name || g.title || g.slug) : g;
      if (gName && tags.indexOf(String(gName)) === -1) tags.push(String(gName));
    });
  }
  if (Array.isArray(node.studios)) {
    node.studios.forEach(function(s) {
      var sName = (s && typeof s === "object") ? (s.name || s.slug) : s;
      if (sName && tags.indexOf(String(sName)) === -1) tags.push(String(sName));
    });
  }

  var scoreVal = null;
  if (node.score !== null && node.score !== undefined && Number(node.score) > 0) {
    scoreVal = String(Number(node.score).toFixed(1));
  }

  var durNum = null;
  if (node.duration) {
    var dm = String(node.duration).match(/\d+/);
    if (dm) durNum = Number(dm[0]);
  }

  var recommend = [];
  var seen = {};
  var extraLists = [];
  if (Array.isArray(data.related)) extraLists = extraLists.concat(data.related);
  if (Array.isArray(data.seasons)) extraLists = extraLists.concat(data.seasons);
  extraLists.forEach(function(r) {
    if (!r || !r.slug || r.slug === node.slug || seen[r.slug]) return;
    seen[r.slug] = true;
    var card = toCardItem(r, false);
    if (card) {
      recommend.push({
        id: card.id,
        titel: card.titel,
        Img: card.Img,
        Type: card.Type,
        score: card.score,
        year: card.year,
        hasSub: card.hasSub,
        hasDub: card.hasDub,
        subCount: card.subCount,
        dubCount: card.dubCount,
        episodeCount: card.episodeCount
      });
    }
  });

  return {
    basic: {
      Id: String(node.slug),
      AnilistId: typeof node.ani_id === "number" ? node.ani_id : null,
      Title: String(node.title || node.alternative || slug).trim(),
      Type: isMovieType(node.type) ? "movie" : "tv",
      Img: poster,
      Bg: bg,
      Year: Number(node.year || 0) > 1900 ? Number(node.year) : null,
      Score: scoreVal,
      Duration: durNum,
      Rating: node.rating || null,
      Status: node.status || null,
      Tags: tags,
      Plot: stripHtml(node.description || node.short_description || "")
    },
    actors: [],
    recommend: recommend
  };
}
