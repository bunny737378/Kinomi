function handleMeta(req) {
  var cid = (req.id || "").trim();
  if (!cid) return {};

  try {
    var linkedFields = [
      "animeId", "anilistId", "title", "titleEnglish", "titleRomaji",
      "relation", "relationType", "format", "status", "episodeCount",
      "averageScore", "seasonYear", "image", "coverImage", "subCount", "dubCount"
    ].join(" ");

    var query = [
      "query AnimeDetail($id: String!) {",
      "  anime(id: $id) {",
      CARD_FIELDS,
      "    rating",
      "    source",
      "    popularity",
      "    trailerId",
      "    relations { " + linkedFields + " }",
      "    recommendations { " + linkedFields + " }",
      "    seasons { " + linkedFields + " }",
      "  }",
      "}"
    ].join("\n");

    var data = gqlPost(query, { id: cid });
    var node = data.anime;
    if (!node || !node.id) return {};

    var title = pickTitle(node, cid);
    var poster = pickCover(node.coverImage, "");
    var bg = node.bannerImage || node.backdropUrl || poster;
    var tags = [];
    if (Array.isArray(node.genres)) {
      node.genres.forEach(function(g) {
        if (g && tags.indexOf(String(g)) === -1) tags.push(String(g));
      });
    }
    if (Array.isArray(node.studios)) {
      node.studios.forEach(function(s) {
        if (s && tags.indexOf(String(s)) === -1) tags.push(String(s));
      });
    }

    var recommend = [];
    var seenIds = {};
    var recLists = [].concat(
      Array.isArray(node.recommendations) ? node.recommendations : [],
      Array.isArray(node.relations) ? node.relations : [],
      Array.isArray(node.seasons) ? node.seasons : []
    );
    recLists.forEach(function(r) {
      if (!r) return;
      var rid = String(r.animeId || r.id || "");
      if (!rid || rid === node.id || seenIds[rid]) return;
      var rTitle = pickTitle(r, rid);
      var rImg = pickCover(r.coverImage, r.image || "");
      if (!rTitle || !rImg) return;
      seenIds[rid] = true;
      recommend.push({
        titel: rTitle,
        Img: rImg,
        id: rid,
        Type: isMovieFormat(r.format) ? "movie" : "tv",
        score: formatScore10(r.averageScore),
        year: typeof r.seasonYear === "number" ? r.seasonYear : null,
        hasSub: typeof r.subCount === "number" ? r.subCount > 0 : true,
        hasDub: typeof r.dubCount === "number" ? r.dubCount > 0 : false,
        subCount: typeof r.subCount === "number" ? r.subCount : null,
        dubCount: typeof r.dubCount === "number" ? r.dubCount : null,
        episodeCount: typeof r.episodeCount === "number" ? r.episodeCount : null
      });
    });

    return {
      basic: {
        Id: String(node.id),
        AnilistId: typeof node.anilistId === "number" ? node.anilistId : null,
        Title: title,
        Type: isMovieFormat(node.format) ? "movie" : "tv",
        Img: poster,
        Bg: bg,
        Year: typeof node.seasonYear === "number" ? node.seasonYear : null,
        Score: formatScore10(node.averageScore),
        Duration: typeof node.duration === "number" ? node.duration : null,
        Rating: node.rating || null,
        Status: node.status || null,
        Tags: tags,
        Plot: stripHtml(node.description || "")
      },
      actors: [],
      recommend: recommend
    };
  } catch (e) {
    return {};
  }
}
